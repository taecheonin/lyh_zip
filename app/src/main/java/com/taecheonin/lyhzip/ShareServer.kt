package com.taecheonin.lyhzip

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.UUID
import java.util.concurrent.Executors

/**
 * 폰 안에서 도는 작은 웹서버.
 * 같은 Wi-Fi에 있는 사람이 http://폰IP:8080/ 에 접속해 공유 중인 압축 파일을 내려받는다.
 * 파일마다 켜기/끄기를 설정할 수 있고, 앱이 꺼지면 서버도 멈춘다.
 */
object ShareServer {

    const val PORT = 8080

    class Shared(val id: String, val uri: Uri, val name: String, var enabled: Boolean)

    private val lock = Any()
    private val shared = LinkedHashMap<String, Shared>()
    private val pool = Executors.newCachedThreadPool()
    private var appContext: Context? = null

    @Volatile
    private var server: ServerSocket? = null

    val isRunning: Boolean get() = server != null

    fun list(): List<Shared> = synchronized(lock) { shared.values.toList() }

    /** 파일을 공유 목록에 넣는다. 이미 있으면 다시 켠다. */
    fun add(context: Context, items: List<ZipTools.OutputZip>) {
        appContext = context.applicationContext
        synchronized(lock) {
            items.forEach { item ->
                val existing = shared.values.firstOrNull { it.uri == item.uri }
                if (existing != null) {
                    existing.enabled = true
                } else {
                    val id = UUID.randomUUID().toString().substring(0, 8)
                    shared[id] = Shared(id, item.uri, item.name, true)
                }
            }
        }
    }

    /**
     * 압축 파일 전체 목록 중 [enabledUris] 에 든 것만 공유한다.
     * 목록에 없던 파일은 추가하고, 나머지는 공유를 끈다.
     */
    fun sync(context: Context, zips: List<ZipTools.OutputZip>, enabledUris: Set<Uri>) {
        appContext = context.applicationContext
        synchronized(lock) {
            zips.forEach { zip ->
                val existing = shared.values.firstOrNull { it.uri == zip.uri }
                when {
                    zip.uri in enabledUris && existing != null -> existing.enabled = true
                    zip.uri in enabledUris -> {
                        val id = UUID.randomUUID().toString().substring(0, 8)
                        shared[id] = Shared(id, zip.uri, zip.name, true)
                    }
                    existing != null -> existing.enabled = false
                }
            }
        }
    }

    /** 이 목록에 든 항목만 켜고, 나머지는 끈다. */
    fun setEnabled(enabledIds: Set<String>) {
        synchronized(lock) { shared.values.forEach { it.enabled = it.id in enabledIds } }
    }

    @Synchronized
    fun start() {
        if (server != null) return
        val s = ServerSocket(PORT)
        server = s
        Thread {
            try {
                while (!s.isClosed) {
                    val client = s.accept()
                    pool.execute { handle(client) }
                }
            } catch (_: Exception) {
                // 서버가 닫히면 accept 가 실패하며 여기로 온다
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    fun stop() {
        server?.close()
        server = null
    }

    /** 같은 Wi-Fi에서 쓰는 폰의 IP 주소. */
    fun localIp(): String? = try {
        Collections.list(NetworkInterface.getNetworkInterfaces())
            .flatMap { Collections.list(it.inetAddresses) }
            .firstOrNull { !it.isLoopbackAddress && it is Inet4Address }
            ?.hostAddress
    } catch (_: Exception) {
        null
    }

    private fun handle(socket: Socket) {
        socket.use { sock ->
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            while (true) {
                val line = reader.readLine()
                if (line.isNullOrEmpty()) break
            }
            val out = sock.getOutputStream().buffered()
            val parts = requestLine.split(' ')
            if (parts.size < 2 || parts[0] != "GET") {
                respond(out, "405 Method Not Allowed", "text/plain; charset=utf-8", "GET만 지원합니다".toByteArray(StandardCharsets.UTF_8))
            } else {
                val path = parts[1].substringBefore('?')
                when {
                    path == "/" || path == "/index.html" ->
                        respond(out, "200 OK", "text/html; charset=utf-8", indexHtml().toByteArray(StandardCharsets.UTF_8))
                    path.startsWith("/f/") -> sendFile(out, path.removePrefix("/f/"))
                    else -> respond(out, "404 Not Found", "text/plain; charset=utf-8", "찾을 수 없습니다".toByteArray(StandardCharsets.UTF_8))
                }
            }
            out.flush()
        }
    }

    private fun sendFile(out: OutputStream, id: String) {
        val item = synchronized(lock) { shared[id] }
        val ctx = appContext
        val input = if (item != null && item.enabled && ctx != null) ctx.contentResolver.openInputStream(item.uri) else null
        if (item == null || input == null) {
            respond(out, "404 Not Found", "text/plain; charset=utf-8", "공유가 꺼져 있거나 파일이 없습니다".toByteArray(StandardCharsets.UTF_8))
            return
        }
        input.use {
            val size = sizeOf(ctx!!, item.uri)
            val encodedName = URLEncoder.encode(item.name, "UTF-8").replace("+", "%20")
            val length = if (size >= 0) "Content-Length: $size\r\n" else ""
            val head = "HTTP/1.1 200 OK\r\nContent-Type: application/zip\r\n$length" +
                "Content-Disposition: attachment; filename*=UTF-8''$encodedName\r\nConnection: close\r\n\r\n"
            out.write(head.toByteArray(StandardCharsets.UTF_8))
            it.copyTo(out)
        }
    }

    private fun sizeOf(context: Context, uri: Uri): Long =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
        } ?: -1L

    private fun respond(out: OutputStream, status: String, type: String, body: ByteArray) {
        val head = "HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(StandardCharsets.UTF_8))
        out.write(body)
    }

    private fun indexHtml(): String {
        val items = list().filter { it.enabled }
        val rows = if (items.isEmpty()) {
            "<p>지금 공유 중인 파일이 없습니다.</p>"
        } else {
            "<ul>" + items.joinToString("") { "<li><a href=\"/f/${it.id}\">${esc(it.name)}</a></li>" } + "</ul>"
        }
        return "<!DOCTYPE html><html><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<title>이영훈닷컴ZIP 공유</title></head>" +
            "<body style=\"font-family:sans-serif;padding:16px;font-size:18px\">" +
            "<h2>이영훈닷컴ZIP 공유 파일</h2>$rows</body></html>"
    }

    private fun esc(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}

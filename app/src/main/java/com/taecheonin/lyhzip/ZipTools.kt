package com.taecheonin.lyhzip

import android.content.ClipData
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 압축 풀기 / 압축하기 로직.
 *
 * 한글 호환 정책
 * - 압축할 때: ZIP 파일명을 UTF-8 로 기록한다 (EFS 플래그 설정).
 *   Windows, macOS, Linux, 7-Zip 등 어디서 열어도 한글이 깨지지 않는다.
 * - 풀 때: UTF-8 로 먼저 읽고, 깨지면 Windows 한글(CP949/MS949)로 다시 읽는다.
 *   (Windows 탐색기로 만든 옛 ZIP 대응)
 * - 파일명은 NFC 로 정규화한다. macOS 는 한글을 자모 분해(NFD)로 저장하므로
 *   그대로 두면 안드로이드에서 글자가 흩어져 보인다.
 *
 * 저장 위치: Download/이영훈닷컴ZIP/ (Android 10 이상은 MediaStore, 9 이하는 직접 쓰기)
 */
object ZipTools {

    const val FOLDER_NAME = "이영훈닷컴ZIP"
    private const val ROOT = "$FOLDER_NAME/" // Download 아래 상대 경로

    /** Android 9 이하는 파일을 직접 쓰므로 저장소 권한이 필요하다. */
    fun needsStoragePermission(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

    private fun isZipHeader(h: ByteArray): Boolean =
        h.size >= 4 && h[0] == 0x50.toByte() && h[1] == 0x4B.toByte() &&
            ((h[2] == 0x03.toByte() && h[3] == 0x04.toByte()) ||
                (h[2] == 0x05.toByte() && h[3] == 0x06.toByte()))

    /** 확장자가 아니라 파일 내용(ZIP 시그니처 "PK")으로 압축 파일인지 판단한다. */
    fun isZip(context: Context, uri: Uri): Boolean {
        val head = ByteArray(4)
        val read = context.contentResolver.openInputStream(uri)?.use { input ->
            var total = 0
            while (total < head.size) {
                val n = input.read(head, total, head.size - total)
                if (n <= 0) break
                total += n
            }
            total
        } ?: 0
        return read == 4 && isZipHeader(head)
    }

    fun displayName(context: Context, uri: Uri): String {
        val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c ->
                if (c.moveToFirst()) {
                    val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (i >= 0 && !c.isNull(i)) c.getString(i) else null
                } else null
            }
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: "file"
        return nfc(name)
    }

    /** 선택한 파일들을 ZIP 하나로 묶어 저장한다. 저장된 경로(Download/...)를 돌려준다. */
    fun compress(context: Context, uris: List<Uri>): String {
        require(uris.isNotEmpty()) { "압축할 파일이 없습니다" }
        val names = uris.map { displayName(context, it) }
        val zipName = if (uris.size == 1) {
            "${stripExt(names[0])}.zip"
        } else {
            "이영훈닷컴_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".zip"
        }

        return writeFile(context, ROOT, zipName) { os ->
            ZipOutputStream(os).use { zos ->
                val used = HashSet<String>()
                uris.forEachIndexed { index, uri ->
                    var entryName = names[index]
                    if (!used.add(entryName)) {
                        entryName = "${index + 1}_$entryName"
                        used.add(entryName)
                    }
                    zos.putNextEntry(ZipEntry(entryName))
                    context.contentResolver.openInputStream(uri)?.use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
        }
    }

    /** ZIP 을 Download/이영훈닷컴ZIP/<압축파일명>/ 아래에 풀고, 풀린 폴더 경로를 돌려준다. */
    fun extract(context: Context, uri: Uri): String {
        val baseName = stripExt(displayName(context, uri)).ifBlank { "압축풀기" }
        val dirRel = "$ROOT$baseName/"

        val tmp = File(context.cacheDir, "in_${System.nanoTime()}.zip")
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { input.copyTo(it) }
            } ?: throw IllegalStateException("파일을 열 수 없습니다")

            val reader = ZipReader(tmp)
            for (entry in reader.entries) {
                if (entry.isDirectory) continue
                val name = nfc(entry.name.replace('\\', '/')).trimStart('/')
                val fileName = name.substringAfterLast('/')
                val dir = name.substringBeforeLast('/', "")
                // 경로 탈출(../) 방지, 빈 이름 무시
                if (fileName.isEmpty() || name.split('/').any { it == ".." }) continue
                val relDir = if (dir.isEmpty()) dirRel else "$dirRel$dir/"
                reader.openEntry(entry).use { input ->
                    writeFile(context, relDir, fileName) { os -> input.copyTo(os) }
                }
            }
        } finally {
            tmp.delete()
        }
        return "Download/$dirRel"
    }

    private fun addDirFiles(zos: ZipOutputStream, dir: File, prefix: String) {
        zos.putNextEntry(ZipEntry("$prefix/"))
        zos.closeEntry()
        for (child in dir.listFiles().orEmpty()) {
            val path = "$prefix/${nfc(child.name)}"
            when {
                child.isDirectory -> addDirFiles(zos, child, path)
                child.isFile -> {
                    zos.putNextEntry(ZipEntry(path))
                    FileInputStream(child).use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
        }
    }

    /**
     * 여러 폴더·파일을 한 번에 ZIP 으로 묶는다 (Android 9 이하 탐색기용).
     * 폴더는 구조 그대로, 파일은 그대로 들어간다.
     */
    fun compressSelection(context: Context, items: List<File>): String {
        require(items.isNotEmpty()) { "압축할 항목이 없습니다" }
        val zipName = if (items.size == 1) {
            "${nfc(items[0].name)}.zip".let { if (items[0].isDirectory) it else "${stripExt(nfc(items[0].name))}.zip" }
        } else {
            "이영훈닷컴_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".zip"
        }
        return writeFile(context, ROOT, zipName) { os ->
            ZipOutputStream(os).use { zos ->
                val used = HashSet<String>()
                items.forEachIndexed { index, item ->
                    var top = nfc(item.name)
                    if (!used.add(top)) {
                        top = "${index + 1}_$top"
                        used.add(top)
                    }
                    if (item.isDirectory) {
                        addDirFiles(zos, item, top)
                    } else {
                        zos.putNextEntry(ZipEntry(top))
                        FileInputStream(item).use { it.copyTo(zos) }
                        zos.closeEntry()
                    }
                }
            }
        }
    }

    /** 블루투스로 보낼 수 있는 항목: 이영훈닷컴ZIP 폴더의 압축 파일(.zip)만. */
    data class OutputZip(val name: String, val uri: Uri)

    fun listOutputZips(context: Context): List<OutputZip> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) listZipsViaMediaStore(context) else listZipsViaFiles(context)

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun listZipsViaMediaStore(context: Context): List<OutputZip> {
        val out = ArrayList<OutputZip>()
        val projection = arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME)
        val selection = "${MediaStore.Downloads.RELATIVE_PATH} = ? AND ${MediaStore.Downloads.DISPLAY_NAME} LIKE ?"
        val args = arrayOf("Download/$ROOT", "%.zip")
        context.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, selection, args,
            "${MediaStore.Downloads.DISPLAY_NAME} ASC"
        )?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.Downloads._ID)
            val nameCol = c.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
            while (c.moveToNext()) {
                val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(idCol))
                out.add(OutputZip(c.getString(nameCol), uri))
            }
        }
        return out
    }

    private fun listZipsViaFiles(context: Context): List<OutputZip> {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FOLDER_NAME)
        return dir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".zip", ignoreCase = true) }
            .sortedBy { it.name }
            .map { OutputZip(it.name, FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it)) }
    }

    /**
     * 압축 파일을 블루투스로 보내는 인텐트.
     * 블루투스 전송 기능(com.android.bluetooth)이 있으면 바로 그쪽으로 보내고, 없으면 공유 목록을 띄운다.
     */
    fun bluetoothIntent(context: Context, uris: List<Uri>): Intent {
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        }
        intent.type = "application/zip"
        intent.clipData = ClipData.newUri(context.contentResolver, "압축 파일", uris[0]).also { cd ->
            uris.drop(1).forEach { cd.addItem(ClipData.Item(it)) }
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return if (isInstalled(context, BLUETOOTH_PACKAGE)) {
            intent.setPackage(BLUETOOTH_PACKAGE)
            intent
        } else {
            Intent.createChooser(intent, "압축 파일 보내기")
        }
    }

    private fun isInstalled(context: Context, pkg: String): Boolean = try {
        context.packageManager.getPackageInfo(pkg, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    private const val BLUETOOTH_PACKAGE = "com.android.bluetooth"

    /** Download/<relDir>/<fileName> 에 쓴다. 실제 저장된 경로(Download/...)를 돌려준다. */
    private fun writeFile(context: Context, relDir: String, fileName: String, block: (OutputStream) -> Unit): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            writeViaMediaStore(context, relDir, fileName, block)
        } else {
            writeToDisk(context, relDir, fileName, block)
        }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun writeViaMediaStore(context: Context, relDir: String, fileName: String, block: (OutputStream) -> Unit): String {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.RELATIVE_PATH, "Download/$relDir")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("저장 위치를 열 수 없습니다")
        try {
            val os = resolver.openOutputStream(uri) ?: throw IllegalStateException("파일을 쓸 수 없습니다")
            os.use(block)
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return "Download/$relDir" + displayName(context, uri)
    }

    private fun writeToDisk(context: Context, relDir: String, fileName: String, block: (OutputStream) -> Unit): String {
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val dir = File(downloads, relDir).apply { mkdirs() }
        val target = uniqueFile(dir, fileName)
        FileOutputStream(target).use(block)
        MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), null, null)
        return "Download/$relDir${target.name}"
    }

    /** 같은 이름이 있으면 "이름 (1).ext" 처럼 바꾼다. */
    private fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        val base = stripExt(name)
        val ext = name.substring(base.length)
        var n = 1
        while (f.exists()) {
            f = File(dir, "$base ($n)$ext")
            n++
        }
        return f
    }

    private fun nfc(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFC)

    private fun stripExt(name: String): String {
        val i = name.lastIndexOf('.')
        return if (i > 0) name.substring(0, i) else name
    }
}

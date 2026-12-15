package com.taecheonin.lyhzip

import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.ZipException

/**
 * ZIP 읽기 (안드로이드 API 23 호환).
 *
 * java.util.zip 의 문자셋 지정 생성자는 API 24 이상이라 직접 중앙 디렉터리를 읽는다.
 *
 * 파일명 인코딩 (파일 단위로 결정)
 * - 파일명 UTF-8 플래그(bit 11)가 있는 항목은 UTF-8
 * - 나머지는 모든 파일명이 UTF-8 로 올바르면 UTF-8, 아니면 Windows 한글(CP949/MS949)
 */
class ZipReader(private val file: File) {

    class Entry(
        val name: String,
        val isDirectory: Boolean,
        val encrypted: Boolean,
        val method: Int,
        val compressedSize: Long,
        val localHeaderOffset: Long,
    )

    private class RawEntry(
        val nameBytes: ByteArray,
        val utf8Flag: Boolean,
        val encrypted: Boolean,
        val method: Int,
        val compressedSize: Long,
        val localHeaderOffset: Long,
    )

    val entries: List<Entry>

    init {
        val raw = readCentralDirectory()
        val archiveUtf8 = raw.all { it.utf8Flag || isValidUtf8(it.nameBytes) }
        val legacy = legacyKoreanCharset()
        entries = raw.map { r ->
            val cs = if (r.utf8Flag || archiveUtf8) Charsets.UTF_8 else legacy
            val name = String(r.nameBytes, cs)
            Entry(
                name = name,
                isDirectory = name.endsWith('/') || name.endsWith('\\'),
                encrypted = r.encrypted,
                method = r.method,
                compressedSize = r.compressedSize,
                localHeaderOffset = r.localHeaderOffset,
            )
        }
    }

    /** 항목의 압축 해제된 데이터 스트림. 호출한 쪽에서 닫아야 한다. */
    fun openEntry(e: Entry): InputStream {
        if (e.encrypted) throw ZipException("암호가 걸린 ZIP 파일은 풀 수 없습니다")
        val fis = FileInputStream(file)
        try {
            val hdr = ByteArray(30)
            fis.channel.position(e.localHeaderOffset)
            readFully(fis, hdr)
            if (u32(hdr, 0) != 0x04034b50L) throw ZipException("ZIP 데이터가 손상되었습니다")
            val dataStart = e.localHeaderOffset + 30 + u16(hdr, 26) + u16(hdr, 28)
            fis.channel.position(dataStart)
            val limited = LimitedInputStream(fis, e.compressedSize)
            return when (e.method) {
                0 -> limited
                8 -> InflatingStream(limited, Inflater(true))
                else -> throw ZipException("지원하지 않는 압축 방식입니다 (${e.method})")
            }
        } catch (t: Throwable) {
            fis.close()
            throw t
        }
    }

    private fun readCentralDirectory(): List<RawEntry> {
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            if (len < 22) throw ZipException("ZIP 파일이 아닙니다")

            // 파일 끝의 "end of central directory" 를 찾는다 (주석이 최대 65535 바이트)
            val tailSize = minOf(len, 22L + 0xFFFF).toInt()
            val tail = ByteArray(tailSize)
            raf.seek(len - tailSize)
            raf.readFully(tail)
            val eocd = (tailSize - 22 downTo 0).firstOrNull { u32(tail, it) == 0x06054b50L }
                ?: throw ZipException("ZIP 파일이 아닙니다")

            val total = u16(tail, eocd + 10)
            val cdSize = u32(tail, eocd + 12)
            val cdOffset = u32(tail, eocd + 16)
            if (total == 0xFFFF || cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) {
                throw ZipException("ZIP64 형식은 지원하지 않습니다")
            }
            if (cdSize > Int.MAX_VALUE) throw ZipException("ZIP 목록이 너무 큽니다")

            val cd = ByteArray(cdSize.toInt())
            raf.seek(cdOffset)
            raf.readFully(cd)

            val out = ArrayList<RawEntry>(total)
            var p = 0
            repeat(total) {
                if (u32(cd, p) != 0x02014b50L) throw ZipException("ZIP 목록이 손상되었습니다")
                val flags = u16(cd, p + 8)
                val nameLen = u16(cd, p + 28)
                val extraLen = u16(cd, p + 30)
                val commentLen = u16(cd, p + 32)
                out.add(
                    RawEntry(
                        nameBytes = cd.copyOfRange(p + 46, p + 46 + nameLen),
                        utf8Flag = flags and 0x800 != 0,
                        encrypted = flags and 0x1 != 0,
                        method = u16(cd, p + 10),
                        compressedSize = u32(cd, p + 20),
                        localHeaderOffset = u32(cd, p + 42),
                    )
                )
                p += 46 + nameLen + extraLen + commentLen
            }
            return out
        }
    }

    private class LimitedInputStream(private val input: InputStream, private var remaining: Long) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = input.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val n = input.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n > 0) remaining -= n
            return n
        }

        override fun close() = input.close()
    }

    private class InflatingStream(input: InputStream, private val inflater: Inflater) :
        InflaterInputStream(input, inflater, 64 * 1024) {
        override fun close() {
            super.close()
            inflater.end()
        }
    }

    private companion object {
        fun u16(b: ByteArray, i: Int): Int = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)

        fun u32(b: ByteArray, i: Int): Long =
            (u16(b, i).toLong() and 0xFFFF) or ((u16(b, i + 2).toLong() and 0xFFFF) shl 16)

        fun readFully(input: InputStream, buf: ByteArray) {
            var total = 0
            while (total < buf.size) {
                val n = input.read(buf, total, buf.size - total)
                if (n < 0) throw ZipException("ZIP 데이터가 손상되었습니다")
                total += n
            }
        }

        fun isValidUtf8(bytes: ByteArray): Boolean = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
            true
        } catch (_: CharacterCodingException) {
            false
        }

        fun legacyKoreanCharset(): Charset =
            listOf("x-windows-949", "MS949", "EUC-KR")
                .firstOrNull { Charset.isSupported(it) }
                ?.let { Charset.forName(it) }
                ?: Charsets.UTF_8
    }
}

package io.greycode.vos.engine.rom

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Inspects ROM image containers (zip, Android sparse image, raw ext2/3/4) and expands
 * Android sparse images (`0xED26FF3A`) to raw ext4 images compatible with `vine_ext4_extract`.
 */
object SparseImage {
    private const val SPARSE_MAGIC = 0xED26FF3A.toInt()
    private const val ZIP_LOCAL_MAGIC = 0x04034B50
    private const val EXT_SUPERBLOCK_OFFSET = 1024L
    private const val EXT_MAGIC_OFFSET_IN_SB = 56
    private const val EXT_MAGIC = 0xEF53

    private const val CHUNK_RAW = 0xCAC1
    private const val CHUNK_FILL = 0xCAC2
    private const val CHUNK_DONT_CARE = 0xCAC3
    private const val CHUNK_CRC32 = 0xCAC4

    fun isZip(file: File): Boolean = readMagicLe32(file) == ZIP_LOCAL_MAGIC

    fun isSparse(file: File): Boolean = readMagicLe32(file) == SPARSE_MAGIC

    fun isExt4(file: File): Boolean {
        if (!file.isFile || file.length() < EXT_SUPERBLOCK_OFFSET + 64) return false
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(EXT_SUPERBLOCK_OFFSET + EXT_MAGIC_OFFSET_IN_SB)
                val b0 = raf.read()
                val b1 = raf.read()
                if (b0 < 0 || b1 < 0) false else ((b1 shl 8) or b0) == EXT_MAGIC
            }
        }.getOrDefault(false)
    }

    /** Expands [img] in place if it is an Android sparse image; no-op for raw ext4 images. */
    fun unsparseInPlaceIfNeeded(img: File, progress: (Float, String) -> Unit = { _, _ -> }) {
        if (!isSparse(img)) return
        val tmp = File(img.path + ".raw.part")
        try {
            unsparse(img, tmp, progress)
            if (!img.delete() && img.exists()) throw IOException("Could not replace sparse ${img.name}")
            if (!tmp.renameTo(img)) throw IOException("Could not finalize ${img.name}")
        } finally {
            tmp.delete()
        }
    }

    /** Converts Android sparse image [src] into raw ext4 image [dst], keeping DONT_CARE/zero-fill ranges sparse. */
    fun unsparse(src: File, dst: File, progress: (Float, String) -> Unit = { _, _ -> }) {
        FileInputStream(src).use { fin ->
            val hdrBytes = readExact(fin, 28, "truncated sparse header")
            val hdr = ByteBuffer.wrap(hdrBytes).order(ByteOrder.LITTLE_ENDIAN)
            val magic = hdr.int
            val major = hdr.short.toInt() and 0xFFFF
            hdr.short // minor
            val fileHdrSz = hdr.short.toInt() and 0xFFFF
            val chunkHdrSz = hdr.short.toInt() and 0xFFFF
            val blkSz = hdr.int.toLong() and 0xFFFFFFFFL
            val totalBlks = hdr.int.toLong() and 0xFFFFFFFFL
            val totalChunks = hdr.int.toLong() and 0xFFFFFFFFL

            if (magic != SPARSE_MAGIC) throw IOException("${src.name} is not an Android sparse image")
            if (major != 1) throw IOException("Unsupported sparse image version $major")
            if (fileHdrSz < 28 || chunkHdrSz < 12) throw IOException("Invalid sparse header sizes")
            if (blkSz == 0L || blkSz % 4L != 0L) throw IOException("Invalid sparse block size $blkSz")
            if (fileHdrSz > 28) skipExact(fin, (fileHdrSz - 28).toLong())

            RandomAccessFile(dst, "rw").use { out ->
                out.setLength(0L)
                val buf = ByteArray(1 shl 20)
                val chunkHdrBuf = ByteArray(12)
                val fillWord = ByteArray(4)
                var outBlock = 0L

                for (i in 0 until totalChunks) {
                    readIntoExact(fin, chunkHdrBuf, "truncated sparse chunk header")
                    val ch = ByteBuffer.wrap(chunkHdrBuf).order(ByteOrder.LITTLE_ENDIAN)
                    val chunkType = ch.short.toInt() and 0xFFFF
                    ch.short // reserved
                    val chunkSz = ch.int.toLong() and 0xFFFFFFFFL
                    val totalSz = ch.int.toLong() and 0xFFFFFFFFL
                    if (chunkHdrSz > 12) skipExact(fin, (chunkHdrSz - 12).toLong())

                    val outBytes = chunkSz * blkSz
                    when (chunkType) {
                        CHUNK_RAW -> {
                            out.seek(outBlock * blkSz)
                            var left = outBytes
                            while (left > 0) {
                                val want = minOf(left, buf.size.toLong()).toInt()
                                val n = fin.read(buf, 0, want)
                                if (n <= 0) throw IOException("Unexpected EOF in RAW sparse chunk")
                                out.write(buf, 0, n)
                                left -= n
                            }
                            outBlock += chunkSz
                        }
                        CHUNK_FILL -> {
                            readIntoExact(fin, fillWord, "truncated FILL sparse chunk")
                            val isZero = fillWord[0] == 0.toByte() && fillWord[1] == 0.toByte() &&
                                fillWord[2] == 0.toByte() && fillWord[3] == 0.toByte()
                            if (!isZero && outBytes > 0) {
                                out.seek(outBlock * blkSz)
                                var j = 0
                                while (j + 4 <= buf.size) {
                                    buf[j] = fillWord[0]
                                    buf[j + 1] = fillWord[1]
                                    buf[j + 2] = fillWord[2]
                                    buf[j + 3] = fillWord[3]
                                    j += 4
                                }
                                var left = outBytes
                                while (left > 0) {
                                    val want = minOf(left, buf.size.toLong()).toInt()
                                    out.write(buf, 0, want)
                                    left -= want
                                }
                            }
                            outBlock += chunkSz
                        }
                        CHUNK_DONT_CARE -> {
                            val extra = totalSz - chunkHdrSz
                            if (extra > 0) skipExact(fin, extra)
                            outBlock += chunkSz
                        }
                        CHUNK_CRC32 -> {
                            val extra = totalSz - chunkHdrSz
                            if (extra > 0) skipExact(fin, extra)
                        }
                        else -> throw IOException("Unknown sparse chunk type 0x${chunkType.toString(16)}")
                    }
                    if (totalChunks > 0 && (i % 32L == 0L || i == totalChunks - 1)) {
                        progress((i + 1).toFloat() / totalChunks, "Expanding ${src.name}")
                    }
                }
                out.setLength(totalBlks * blkSz)
            }
        }
    }

    private fun readMagicLe32(file: File): Int {
        if (!file.isFile || file.length() < 4) return 0
        return runCatching {
            FileInputStream(file).use { fin ->
                val b = ByteArray(4)
                if (fin.read(b) != 4) 0
                else ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).int
            }
        }.getOrDefault(0)
    }

    private fun readExact(fin: FileInputStream, len: Int, errMsg: String): ByteArray {
        val out = ByteArray(len)
        readIntoExact(fin, out, errMsg)
        return out
    }

    private fun readIntoExact(fin: FileInputStream, dst: ByteArray, errMsg: String) {
        var off = 0
        while (off < dst.size) {
            val n = fin.read(dst, off, dst.size - off)
            if (n < 0) throw IOException(errMsg)
            off += n
        }
    }

    private fun skipExact(fin: FileInputStream, count: Long) {
        var left = count
        while (left > 0) {
            val skipped = fin.skip(left)
            if (skipped > 0) {
                left -= skipped
            } else {
                if (fin.read() < 0) throw IOException("Unexpected EOF skipping sparse metadata")
                left -= 1
            }
        }
    }
}

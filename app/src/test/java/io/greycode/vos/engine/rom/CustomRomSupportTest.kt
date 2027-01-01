package io.greycode.vos.engine.rom

import io.greycode.vos.vm.VmConfig
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CustomRomSupportTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun fakeExt4Bytes(sizeBytes: Int = 8192, tag: Byte = 0x42): ByteArray {
        val b = ByteArray(sizeBytes)
        b[0] = tag
        // ext2/3/4 superblock magic 0xEF53 at offset 1024 + 56 = 1080
        b[1080] = 0x53
        b[1081] = 0xEF.toByte()
        b[sizeBytes - 1] = (tag + 1).toByte()
        return b
    }

    private fun toAndroidSparse(raw: ByteArray, blkSz: Int = 4096): ByteArray {
        require(raw.size % blkSz == 0)
        val totalBlks = raw.size / blkSz
        require(totalBlks >= 2)
        // Chunk 0: RAW (first block), Chunk 1: DONT_CARE (remaining blocks), or FILL if block 1 non-zero
        val out = ArrayList<Byte>()
        fun putBytes(arr: ByteArray) {
            for (byte in arr) out.add(byte)
        }
        val hdr = ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN)
        hdr.putInt(0xED26FF3A.toInt())
        hdr.putShort(1)
        hdr.putShort(0)
        hdr.putShort(28)
        hdr.putShort(12)
        hdr.putInt(blkSz)
        hdr.putInt(totalBlks)
        hdr.putInt(2)
        hdr.putInt(0)
        putBytes(hdr.array())

        val c1 = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        c1.putShort(0xCAC1.toShort())
        c1.putShort(0)
        c1.putInt(1)
        c1.putInt(12 + blkSz)
        putBytes(c1.array())
        putBytes(raw.copyOfRange(0, blkSz))

        val remBlks = totalBlks - 1
        val c2 = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        c2.putShort(0xCAC1.toShort())
        c2.putShort(0)
        c2.putInt(remBlks)
        c2.putInt(12 + remBlks * blkSz)
        putBytes(c2.array())
        putBytes(raw.copyOfRange(blkSz, raw.size))
        return out.toByteArray()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun sparseImageUnsparsesToExactRawExt4() {
        val raw = fakeExt4Bytes(8192, tag = 0x11)
        val sparseFile = tmp.newFile("sparse.img").apply { writeBytes(toAndroidSparse(raw)) }
        assertTrue(SparseImage.isSparse(sparseFile))
        assertFalse(SparseImage.isExt4(sparseFile))

        val outFile = tmp.newFile("raw.img")
        SparseImage.unsparse(sparseFile, outFile)
        assertTrue(SparseImage.isExt4(outFile))
        assertEquals(raw.toList(), outFile.readBytes().toList())
    }

    @Test
    fun customInstallerSupportsRawAndSparseImgPair() {
        val rawSys = fakeExt4Bytes(8192, tag = 0x21)
        val rawVen = fakeExt4Bytes(8192, tag = 0x31)
        val sysFile = tmp.newFile("system.img").apply { writeBytes(rawSys) }
        val venFile = tmp.newFile("vendor_sparse.img").apply { writeBytes(toAndroidSparse(rawVen)) }
        val dest = tmp.newFolder("guest_raw")

        CustomRomInstaller.install(sysFile, venFile, dest, "RawPair", sdkHint = 34)

        assertTrue(SparseImage.isExt4(File(dest, "system.img")))
        assertTrue(SparseImage.isExt4(File(dest, "vendor.img")))
        assertEquals(rawSys.toList(), File(dest, "system.img").readBytes().toList())
        assertEquals(rawVen.toList(), File(dest, "vendor.img").readBytes().toList())
        assertEquals(34, CustomRomInstaller.readManifestApiLevel(dest))
    }

    @Test
    fun customInstallerSupportsSingleCombinedZipAndNestedPaths() {
        val rawSys = fakeExt4Bytes(8192, tag = 0x41)
        val rawVen = fakeExt4Bytes(8192, tag = 0x51)
        val zipFile = tmp.newFile("combined.zip")
        ZipOutputStream(zipFile.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("images/system.img"))
            zos.write(toAndroidSparse(rawSys))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("images/vendor.img"))
            zos.write(rawVen)
            zos.closeEntry()
        }
        val dest = tmp.newFolder("guest_zip")

        CustomRomInstaller.install(zipFile, null, dest, "ZipRom", sdkHint = null)

        assertTrue(SparseImage.isExt4(File(dest, "system.img")))
        assertTrue(SparseImage.isExt4(File(dest, "vendor.img")))
        assertEquals(rawSys.toList(), File(dest, "system.img").readBytes().toList())
        assertEquals(rawVen.toList(), File(dest, "vendor.img").readBytes().toList())
        assertEquals(33, CustomRomInstaller.readManifestApiLevel(dest))
    }

    @Test
    fun customInstallerSupportsSeparateSystemZipAndVendorZip() {
        val rawSys = fakeExt4Bytes(8192, tag = 0x61)
        val rawVen = fakeExt4Bytes(8192, tag = 0x71)
        val sysZip = tmp.newFile("sys.zip")
        val venZip = tmp.newFile("ven.zip")
        ZipOutputStream(sysZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("system.img"))
            zos.write(rawSys)
            zos.closeEntry()
        }
        ZipOutputStream(venZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("vendor.img"))
            zos.write(rawVen)
            zos.closeEntry()
        }
        val dest = tmp.newFolder("guest_two_zips")

        CustomRomInstaller.install(sysZip, venZip, dest, "TwoZips", sdkHint = 36)

        assertEquals(rawSys.toList(), File(dest, "system.img").readBytes().toList())
        assertEquals(rawVen.toList(), File(dest, "vendor.img").readBytes().toList())
        assertEquals(36, CustomRomInstaller.readManifestApiLevel(dest))
    }

    @Test
    fun customInstallerSupportsVromWithManifestSha256() {
        val rawSys = fakeExt4Bytes(8192, tag = 0x15)
        val rawVen = fakeExt4Bytes(8192, tag = 0x25)
        val vrom = tmp.newFile("custom.vrom")
        val manifest = """
            {"kind":"waydroid","apiLevel":35,"sha256":{"system.img":"${sha256Hex(rawSys)}","vendor.img":"${sha256Hex(rawVen)}"}}
        """.trimIndent()
        ZipOutputStream(vrom.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(manifest.toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("system.img"))
            zos.write(rawSys)
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("vendor.img"))
            zos.write(rawVen)
            zos.closeEntry()
        }
        val dest = tmp.newFolder("guest_vrom")

        CustomRomInstaller.install(vrom, null, dest, "VromTest", sdkHint = null)

        assertEquals(35, CustomRomInstaller.readManifestApiLevel(dest))
        assertEquals(rawSys.toList(), File(dest, "system.img").readBytes().toList())
        assertEquals(rawVen.toList(), File(dest, "vendor.img").readBytes().toList())
    }

    @Test
    fun httpUrlValidationAndVmConfigSerialization() {
        assertTrue(RomStore.isHttpUrl("https://example.com/system.zip"))
        assertTrue(RomStore.isHttpUrl("  http://mirror.local:8080/vendor.img "))
        assertFalse(RomStore.isHttpUrl("ftp://example.com/system.img"))
        assertFalse(RomStore.isHttpUrl("content://com.android.providers.downloads/1"))
        assertFalse(RomStore.isHttpUrl("https://"))

        val cfg = VmConfig(
            id = "vm9",
            name = "Custom",
            romId = "a13imp",
            customSystemSource = "https://example.com/system.zip",
            customVendorSource = "https://example.com/vendor.img",
            customSdk = 34,
            preset = "balanced",
            res = "1080×2400",
            root = true,
            xposed = true,
            gms = false,
            keepAlive = true,
        )
        val encoded = Json.encodeToString(cfg)
        val decoded = Json.decodeFromString<VmConfig>(encoded)
        assertEquals(cfg, decoded)
    }
}

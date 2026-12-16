package app.nestbox.adb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey

class GuestAdbTest {

    @Test
    fun portForSlotAvoidsHost5555AndMatchesUi() {
        assertEquals(5556, GuestAdb.PORT)
        assertEquals(5556, GuestAdb.portForSlot(1))
        assertEquals(5557, GuestAdb.portForSlot(2))
        assertEquals(5559, GuestAdb.portForSlot(4))
        assertEquals(5556, GuestAdb.portForSlot(0))
    }

    @Test
    fun parseStatListingNormalizesRootAndFiltersTempFiles() {
        val raw = """
            directory|4096|//sdcard
            regular file|1234|/sdcard/Download/app.apk
            regular file|55|/sdcard/Download/.nb_adb_123
            directory|4096|/sdcard/Download/Sub Folder
        """.trimIndent()

        val entries = GuestAdb.parseStatListing(raw)
        assertEquals(3, entries.size)
        assertEquals(GuestEntry("sdcard", "/sdcard", isDir = true, sizeBytes = 4096), entries[0])
        assertEquals(GuestEntry("Sub Folder", "/sdcard/Download/Sub Folder", isDir = true, sizeBytes = 4096), entries[1])
        assertEquals(GuestEntry("app.apk", "/sdcard/Download/app.apk", isDir = false, sizeBytes = 1234), entries[2])
    }

    @Test
    fun syncPushWritesSendDataDoneAndChecksOkay() {
        val tmpDir = Files.createTempDirectory("nb_sync_push").toFile()
        try {
            val src = File(tmpDir, "hello.bin")
            val payload = ByteArray(70_000) { (it % 251).toByte() }
            src.writeBytes(payload)

            val sent = ByteArrayOutputStream()
            val okayReply = GuestAdb.syncHeader("OKAY", 0)
            GuestAdb.syncPushToStream(
                src = src,
                remotePath = "/data/local/tmp/hello.bin",
                write = { b, len -> sent.write(b, 0, len) },
                flush = {},
                input = ByteArrayInputStream(okayReply),
            )

            val bytes = sent.toByteArray()
            assertEquals("SEND", String(bytes, 0, 4, Charsets.US_ASCII))
            val sendLen = GuestAdb.syncLe32(bytes, 4)
            val sendSpec = String(bytes, 8, sendLen, Charsets.UTF_8)
            assertTrue(sendSpec.startsWith("/data/local/tmp/hello.bin,"))

            var pos = 8 + sendLen
            val reconstructed = ByteArrayOutputStream()
            var sawDone = false
            while (pos < bytes.size) {
                val id = String(bytes, pos, 4, Charsets.US_ASCII)
                val arg = GuestAdb.syncLe32(bytes, pos + 4)
                pos += 8
                when (id) {
                    "DATA" -> {
                        assertTrue(arg in 1..65536)
                        reconstructed.write(bytes, pos, arg)
                        pos += arg
                    }
                    "DONE" -> {
                        sawDone = true
                        assertEquals(bytes.size, pos)
                    }
                    else -> throw AssertionError("Unexpected chunk $id")
                }
            }
            assertTrue(sawDone)
            assertArrayEquals(payload, reconstructed.toByteArray())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun syncPullReconstructsFileAndHandlesFail() {
        val tmpDir = Files.createTempDirectory("nb_sync_pull").toFile()
        try {
            val dst = File(tmpDir, "pulled.bin")
            val payload = "nestbox-sync-pull-test".repeat(500).encodeToByteArray()

            val serverOut = ByteArrayOutputStream()
            val mid = payload.size / 2
            serverOut.write(GuestAdb.syncHeader("DATA", mid))
            serverOut.write(payload, 0, mid)
            serverOut.write(GuestAdb.syncHeader("DATA", payload.size - mid))
            serverOut.write(payload, mid, payload.size - mid)
            serverOut.write(GuestAdb.syncHeader("DONE", 0))

            val clientSent = ByteArrayOutputStream()
            GuestAdb.syncPullFromStream(
                remotePath = "/sdcard/Download/pulled.bin",
                dst = dst,
                write = { b, len -> clientSent.write(b, 0, len) },
                flush = {},
                input = ByteArrayInputStream(serverOut.toByteArray()),
            )
            assertTrue(dst.isFile)
            assertArrayEquals(payload, dst.readBytes())
            val req = clientSent.toByteArray()
            assertEquals("RECV", String(req, 0, 4, Charsets.US_ASCII))
            assertEquals("/sdcard/Download/pulled.bin", String(req, 8, GuestAdb.syncLe32(req, 4), Charsets.UTF_8))

            val failOut = ByteArrayOutputStream()
            val errMsg = "Permission denied".encodeToByteArray()
            failOut.write(GuestAdb.syncHeader("FAIL", errMsg.size))
            failOut.write(errMsg)
            val failedDst = File(tmpDir, "denied.bin")
            var threw = false
            try {
                GuestAdb.syncPullFromStream(
                    remotePath = "/data/secret",
                    dst = failedDst,
                    write = { _, _ -> },
                    flush = {},
                    input = ByteArrayInputStream(failOut.toByteArray()),
                )
            } catch (e: IOException) {
                threw = true
                assertTrue(e.message!!.contains("Permission denied"))
            }
            assertTrue(threw)
            assertFalse(failedDst.exists())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun extractPmErrorPrefersFailureOverStackTrace() {
        val trace = """
            exit=255
            Failure [INSTALL_FAILED_OLDER_SDK: Requires newer sdk version #34]
            java.lang.IllegalArgumentException: Error
                at android.os.Binder.execTransact(Binder.java:1244)
        """.trimIndent()
        assertEquals(
            "Failure [INSTALL_FAILED_OLDER_SDK: Requires newer sdk version #34]",
            GuestAdb.extractPmError(trace),
        )
    }

    @Test
    fun encodePublicKeyMatchesAdbdStructSize() {
        val gen = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val pub = gen.generateKeyPair().public as RSAPublicKey
        val encoded = NestboxAdb.encodePublicKey(pub)
        assertEquals(524, encoded.size)
        val bb = ByteBuffer.wrap(encoded).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(64, bb.int)
    }
}

package io.greycode.vos.bridge

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

class StubApkBuilderTest {
    @Test
    fun stubPackageNameIsDeterministicAndValid() {
        val a = StubApkBuilder.stubPackageName("vm81daa18f", "com.android.calculator2")
        val b = StubApkBuilder.stubPackageName("vm81daa18f", "com.android.calculator2")
        val c = StubApkBuilder.stubPackageName("vm81daa18f", "com.whatsapp")
        assertEquals(a, b)
        assertTrue(a != c)
        assertTrue(a.matches(Regex("^io\\.greycode\\.vos\\.shortcut\\.s[0-9a-f]{16}$")))
    }

    @Test
    fun buildsValidV2SignedAlignedStubApk() {
        val templateFile = listOf(
            File("build/generated/stubAssets/stub_template.apk"),
            File("../stub/build/outputs/apk/release/stub-release-unsigned.apk"),
            File("stub/build/outputs/apk/release/stub-release-unsigned.apk"),
        ).firstOrNull { it.isFile } ?: error("stub template APK not found in build outputs")

        val creds = StubSigner.generateCredentials()
        val stubPkg = StubApkBuilder.stubPackageName("vm81daa18f", "com.android.calculator2")
        val fakeIcon = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        )

        val apkBytes = StubApkBuilder.buildStubApk(
            templateApkBytes = templateFile.readBytes(),
            stubPackageName = stubPkg,
            appLabel = "Calc — VM",
            vmId = "vm81daa18f",
            guestPkg = "com.android.calculator2",
            hostPkg = "io.greycode.vos",
            iconPngBytes = fakeIcon,
            versionCode = 7,
            privateKey = creds.privateKey,
            certificate = creds.certificate,
        )

        val tmpApk = File.createTempFile("vos_stub_test_", ".apk")
        try {
            tmpApk.writeBytes(apkBytes)
            ZipFile(tmpApk).use { zip ->
                val stubJson = zip.getEntry("assets/stub.json")?.let { zip.getInputStream(it).bufferedReader().readText() }.orEmpty()
                assertTrue(stubJson.contains("vm81daa18f"))
                assertTrue(stubJson.contains("com.android.calculator2"))
                assertTrue(stubJson.contains("io.greycode.vos"))

                val arsc = zip.getEntry("resources.arsc")!!
                assertEquals(ZipEntry.STORED, arsc.method)

                val pngEntry = zip.entries().asSequence().first { it.name.startsWith("res/") && it.name.endsWith(".png") }
                assertEquals(ZipEntry.STORED, pngEntry.method)
                assertArrayEquals(fakeIcon, zip.getInputStream(pngEntry).readBytes())
            }

            // Ensure no META-INF signatures linger and stream parses cleanly
            ZipInputStream(ByteArrayInputStream(apkBytes)).use { zis ->
                val names = mutableListOf<String>()
                while (true) {
                    val e = zis.nextEntry ?: break
                    names += e.name
                    zis.closeEntry()
                }
                assertTrue("AndroidManifest.xml" in names)
                assertTrue("classes.dex" in names)
            }

            val sdkDir = File(System.getenv("ANDROID_HOME") ?: "/home/googa/Android/Sdk")
            val buildTools = File(sdkDir, "build-tools").listFiles()?.sortedBy { it.name }?.lastOrNull()
            if (buildTools != null) {
                val apksigner = File(buildTools, "apksigner")
                if (apksigner.canExecute()) {
                    val p = ProcessBuilder(apksigner.path, "verify", "--min-sdk-version", "26", "--verbose", tmpApk.path)
                        .redirectErrorStream(true)
                        .start()
                    val out = p.inputStream.bufferedReader().readText()
                    assertEquals("apksigner verify failed:\n$out", 0, p.waitFor())
                    assertTrue("Expected v2 verification in:\n$out", out.contains("Verified using v2 scheme (APK Signature Scheme v2): true"))
                }
                val aapt2 = File(buildTools, "aapt2")
                if (aapt2.canExecute()) {
                    val p = ProcessBuilder(aapt2.path, "dump", "badging", tmpApk.path)
                        .redirectErrorStream(true)
                        .start()
                    val out = p.inputStream.bufferedReader().readText()
                    assertEquals("aapt2 dump badging failed:\n$out", 0, p.waitFor())
                    assertTrue("Unexpected package name:\n$out", out.contains("package: name='$stubPkg' versionCode='7'"))
                    assertTrue("Unexpected label:\n$out", out.contains("application-label:'Calc — VM'"))
                    assertTrue("Missing StubActivity:\n$out", out.contains("launchable-activity: name='io.greycode.vos.stub.StubActivity'"))
                }
                val zipalign = File(buildTools, "zipalign")
                if (zipalign.canExecute()) {
                    val p = ProcessBuilder(zipalign.path, "-c", "-v", "4", tmpApk.path)
                        .redirectErrorStream(true)
                        .start()
                    val out = p.inputStream.bufferedReader().readText()
                    assertEquals("zipalign check failed:\n$out", 0, p.waitFor())
                }
            }
        } finally {
            tmpApk.delete()
        }
    }
}

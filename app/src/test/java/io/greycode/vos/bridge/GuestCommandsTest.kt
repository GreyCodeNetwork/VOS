package io.greycode.vos.bridge

import io.greycode.vos.vm.SpoofProfile
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class GuestCommandsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun apk(vararg entries: String): File = tmp.newFile().also { f ->
        ZipOutputStream(f.outputStream()).use { z -> entries.forEach { z.putNextEntry(ZipEntry(it)); z.closeEntry() } }
    }

    @Test
    fun quoteKeepsApostrophesInsideOneWord() {
        assertEquals("'O'\\''Two'", Spoof.quote("O'Two"))
        val out = ProcessBuilder("sh", "-c", "printf %s " + Spoof.quote("a'; echo b")).start().inputStream.bufferedReader().readText()
        assertEquals("a'; echo b", out)
    }

    @Test
    fun theClockIsToldBeforeThePropertyChanges() {
        val cmds = Spoof.liveCommands(SpoofProfile(region = "JP"))
        assertEquals("cmd alarm set-timezone Asia/Tokyo", cmds[0])
        assertEquals("setprop persist.sys.timezone Asia/Tokyo", cmds[1])
    }

    @Test
    fun appsForAnotherProcessorAreRefusedWithAReason() {
        val only64 = listOf("arm64-v8a")
        val old = apk("lib/armeabi-v7a/libgame.so", "classes.dex")
        assertContains(assertNotNull(HostApps.cpuMismatch(listOf(old), only64)), "32-bit only")
        assertNull(HostApps.cpuMismatch(listOf(old), listOf("arm64-v8a", "armeabi-v7a")))
        // Native code in a split counts; no native code runs everywhere
        assertNull(HostApps.cpuMismatch(listOf(apk("classes.dex"), apk("lib/arm64-v8a/libgame.so")), only64))
        assertNull(HostApps.cpuMismatch(listOf(apk("classes.dex")), only64))
        // An unknown guest is asked by the package manager instead
        assertNull(HostApps.cpuMismatch(listOf(old), emptyList()))
    }

    @Test
    fun deviceSerialIsDeterministicPerMachineAndIdsValidate() {
        val p = SpoofProfile()
        val s1 = Spoof.serial("vm-alpha", p)
        val s2 = Spoof.serial("vm-alpha", p)
        val s3 = Spoof.serial("vm-beta", p)
        assertEquals(s1, s2)
        assertEquals(14, s1.length)
        assert(s1 != s3)

        assertEquals("ABC12345", Spoof.Id.Serial.parse("  abc12345 "))
        assertNull(Spoof.Id.Serial.parse("short"))
        assertNull(Spoof.Id.Serial.parse("bad-serial!"))

        assertEquals("0123456789abcdef", Spoof.Id.AndroidId.parse("0123456789ABCDEF"))
        assertNull(Spoof.Id.AndroidId.parse("0123"))
        assertNull(Spoof.Id.AndroidId.parse("0123456789abcdeg"))

        val rnd = Spoof.randomIdentity(p)
        assertNotNull(Spoof.Id.Serial.parse(assertNotNull(rnd.serial)))
        assertNotNull(Spoof.Id.AndroidId.parse(assertNotNull(rnd.androidId)))
    }
}

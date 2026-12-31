package io.greycode.vos.host

import io.greycode.vos.host.DeviceCompat.Renderer
import io.greycode.vos.vm.VmConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceCompatTest {
    private fun oem(maker: String, brand: String = maker, props: Map<String, String> = emptyMap()) =
        DeviceCompat.detectOem(maker, brand) { props[it].orEmpty() }

    @Test
    fun detectsPhoneMakers() {
        assertEquals(HostInfo.Oem.Samsung, oem("samsung"))
        assertEquals(HostInfo.Oem.Vivo, oem("vivo", "iQOO"))
        assertEquals(HostInfo.Oem.Huawei, oem("HONOR"))
        assertEquals(HostInfo.Oem.Transsion, oem("INFINIX MOBILITY LIMITED", "Infinix"))
        assertEquals(HostInfo.Oem.Transsion, oem("TECNO MOBILE LIMITED", "TECNO"))
        assertEquals(HostInfo.Oem.Asus, oem("asus"))
        assertEquals(HostInfo.Oem.Other, oem("Google", "google"))
        assertEquals(HostInfo.Oem.Xiaomi, oem("Xiaomi", "Redmi", mapOf("ro.miui.ui.version.name" to "V14")))
        assertEquals(HostInfo.Oem.ColorOS, oem("OnePlus", props = mapOf("ro.build.version.oplusrom" to "V15")))
        assertEquals(HostInfo.Oem.ColorOS, oem("OPPO", props = mapOf("ro.build.version.opporom" to "V11")))
        // A custom ROM on a Xiaomi phone has none of Xiaomi's settings screens
        assertEquals(HostInfo.Oem.Other, oem("Xiaomi"))
    }

    @Test
    fun blocksOnlyPhonesThatCannotRunTheGuest() {
        assertNull(DeviceCompat.blocker(isArm64 = true, pageSize = 4096))
        assertNotNull(DeviceCompat.blocker(isArm64 = false, pageSize = 4096))
        assertTrue(DeviceCompat.blocker(isArm64 = true, pageSize = 16384)!!.contains("16 KB"))
    }

    @Test
    fun processLimitStartsWithAndroid12() {
        assertFalse(DeviceCompat.hasProcessLimit(29))
        assertFalse(DeviceCompat.hasProcessLimit(30))
        assertTrue(DeviceCompat.hasProcessLimit(31))
    }

    private fun cpu(features: String, vararg parts: String) = parts.withIndex().joinToString("\n\n") { (i, p) ->
        "processor\t: $i\nFeatures\t: $features\nCPU implementer\t: 0x41\nCPU part\t: $p"
    }

    @Test
    fun softwareRenderingIsUnsafeOnlyWhereSveIsHidden() {
        assertTrue(DeviceCompat.softwareRenderingSafe(cpu("fp asimd", "0xd05", "0xd0d"))) // A55 + A77
        assertFalse(DeviceCompat.softwareRenderingSafe(cpu("fp asimd", "0xd46", "0xd4e"))) // A510 + X3, SVE off
        assertTrue(DeviceCompat.softwareRenderingSafe(cpu("fp asimd sve sve2", "0xd46", "0xd4e")))
        assertFalse(DeviceCompat.softwareRenderingSafe(""))
    }

    @Test
    fun rendererFallsBackOnlyWhenSoftwareWorks() {
        assertEquals(Renderer.Gpu, DeviceCompat.chooseRenderer(true, true, false, true))
        assertEquals(Renderer.SoftwareChosen, DeviceCompat.chooseRenderer(false, true, false, false))
        assertEquals(Renderer.SoftwareNoVulkan, DeviceCompat.chooseRenderer(true, false, false, true))
        assertEquals(Renderer.SoftwareGpuFailed, DeviceCompat.chooseRenderer(true, true, true, true))
        assertEquals(Renderer.Gpu, DeviceCompat.chooseRenderer(true, false, true, false))
        assertTrue(DeviceCompat.mayBeGpuFailure("The GPU server exited (139)"))
        assertFalse(DeviceCompat.mayBeGpuFailure("binderd exited (1)"))
    }

    @Test
    fun defaultResolutionKeepsTheScreenShape() {
        assertEquals(1080 to 2400, DeviceCompat.defaultResolution(1080, 2400, 8))
        assertEquals(1080 to 2374, DeviceCompat.defaultResolution(1264, 2780, 16))
        assertEquals(720 to 1600, DeviceCompat.defaultResolution(1080, 2400, 4))
        assertEquals(1080 to 1728, DeviceCompat.defaultResolution(2560, 1600, 8))
    }

    @Test
    fun presetsLeaveMemoryForThePhone() {
        val vm = VmConfig(
            id = "vm1", name = "Test", romId = "a13gapps", preset = "perf", res = "1080×2400",
            root = false, xposed = false, gms = false, keepAlive = true,
        )
        assertEquals(4, vm.effectiveRamGb(16))
        assertEquals(4, vm.effectiveRamGb(8))
        assertEquals(3, vm.effectiveRamGb(6))
        assertEquals(2, vm.effectiveRamGb(4))
        // The user's own choice is kept
        assertEquals(4, vm.copy(ramGb = 4).effectiveRamGb(6))
    }

    @Test fun classifiesGpuFamilies() {
        assertEquals(DeviceCompat.GpuFamily.ADRENO, DeviceCompat.gpuFamily("Adreno (TM) 740"))
        assertEquals(DeviceCompat.GpuFamily.MALI_CSF, DeviceCompat.gpuFamily("Immortalis-G925 MC12"))
        assertEquals(DeviceCompat.GpuFamily.MALI_CSF, DeviceCompat.gpuFamily("Mali-G715 MC7"))
        assertEquals(DeviceCompat.GpuFamily.MALI_JM, DeviceCompat.gpuFamily("Mali-G76 MP16"))
        assertEquals(DeviceCompat.GpuFamily.XCLIPSE, DeviceCompat.gpuFamily("Samsung Xclipse 940"))
        assertEquals(DeviceCompat.GpuFamily.POWERVR, DeviceCompat.gpuFamily("PowerVR Rogue GE8320"))
        assertEquals(DeviceCompat.GpuFamily.SOFTWARE, DeviceCompat.gpuFamily("SwiftShader"))
    }
}

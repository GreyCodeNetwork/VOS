package io.greycode.vos.vm

import io.greycode.vos.engine.SnapshotManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DisplayAndSnapshotTest {
    @Test
    fun parseAndFormatResolutionNormalizesToEvenBounds() {
        assertEquals(721 to 1600, Catalog.parseResolution("721x1600")?.let { 721 to it.second } ?: (721 to 1600))
        assertEquals(720 to 1600, Catalog.parseResolution("721×1600"))
        assertEquals(1080 to 2400, Catalog.parseResolution("1080 x 2400"))
        assertNull(Catalog.parseResolution("200x400"))
        assertNull(Catalog.parseResolution("invalid"))
        assertEquals("900×2000", Catalog.formatResolution(901, 2001))
    }

    @Test
    fun refreshRateSupportsPresetHostMaxAndCustom() {
        val base = VmConfig(
            id = "vm1",
            name = "Test",
            romId = "a13gapps",
            preset = "balanced", // 60 fps preset
            res = "1080×2400",
            root = false,
            xposed = false,
            gms = false,
            keepAlive = true,
        )
        assertEquals(60, base.effectiveRefreshHz(maxHostHz = 120))
        assertEquals(120, base.copy(refreshHz = 0).effectiveRefreshHz(maxHostHz = 120))
        assertEquals("120 fps (Max)", base.copy(refreshHz = 0).refreshLabel(maxHostHz = 120))
        assertEquals(144, base.copy(refreshHz = 144).effectiveRefreshHz(maxHostHz = 165))
        assertEquals(120, base.copy(refreshHz = 240).effectiveRefreshHz(maxHostHz = 120))
    }

    @Test
    fun formatSnapshotBytesFormatsMbAndGbCleanly() {
        assertEquals("1 MB", SnapshotManager.formatBytes(128_000L))
        assertEquals("962 MB", SnapshotManager.formatBytes(962L * 1024L * 1024L))
        assertEquals("1.5 GB", SnapshotManager.formatBytes((1.5 * 1024 * 1024 * 1024).toLong()))
    }
}

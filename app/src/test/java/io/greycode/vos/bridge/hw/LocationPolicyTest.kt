package io.greycode.vos.bridge.hw

import io.greycode.vos.vm.HardwareProfile
import io.greycode.vos.vm.SpoofProfile
import io.greycode.vos.vm.VmConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationPolicyTest {

    private fun vm(mode: String, lat: Double? = null, lng: Double? = null) = VmConfig(
        id = "vm1",
        name = "Machine 1",
        engine = "modern",
        romId = "a13gapps",
        preset = "balanced",
        res = "720×1600",
        root = false,
        xposed = false,
        gms = false,
        keepAlive = false,
        spoof = SpoofProfile(place = if (lat != null) "Custom pin" else "Real location", lat = lat, lng = lng),
        hardware = HardwareProfile(locationMode = mode),
    )

    @Test
    fun neverPollsHostGpsUnlessGuestRequestsLocation() {
        assertFalse(HwBridgeServer.shouldPollHostLocation(vm("host_gps"), hasActiveGnssClient = false))
        assertFalse(HwBridgeServer.shouldPollHostLocation(vm("auto"), hasActiveGnssClient = false))
    }

    @Test
    fun pollsOnlyWhenGuestRequestsAndHostModeActive() {
        assertTrue(HwBridgeServer.shouldPollHostLocation(vm("host_gps"), hasActiveGnssClient = true))
        assertTrue(HwBridgeServer.shouldPollHostLocation(vm("auto"), hasActiveGnssClient = true))
        assertFalse(HwBridgeServer.shouldPollHostLocation(vm("auto", 35.6812, 139.7671), hasActiveGnssClient = true))
        assertFalse(HwBridgeServer.shouldPollHostLocation(vm("spoof"), hasActiveGnssClient = true))
        assertFalse(HwBridgeServer.shouldPollHostLocation(vm("off"), hasActiveGnssClient = true))
    }
}

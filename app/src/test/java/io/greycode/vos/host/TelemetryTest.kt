package io.greycode.vos.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemetryTest {
    @Test fun classifiesThermalSensors() {
        assertEquals(Telemetry.SensorKind.CPU, Telemetry.sensorKind("cpu-0-0"))
        assertEquals(Telemetry.SensorKind.CPU, Telemetry.sensorKind("soc_max"))
        assertEquals(Telemetry.SensorKind.CPU, Telemetry.sensorKind("mtktscpu"))
        assertEquals(Telemetry.SensorKind.GPU, Telemetry.sensorKind("gpuss-0-usr"))
        assertEquals(Telemetry.SensorKind.GPU, Telemetry.sensorKind("g3d"))
        assertEquals(Telemetry.SensorKind.NONE, Telemetry.sensorKind("cpu-0-trip"))
        assertEquals(Telemetry.SensorKind.NONE, Telemetry.sensorKind("battery"))
    }

    @Test fun computesChipTempHandlingMillidegreesAndDegrees() {
        val readings = listOf(
            Telemetry.SensorKind.CPU to 45_000L,
            Telemetry.SensorKind.CPU to 55_000L,
            Telemetry.SensorKind.CPU to -40_000L, // ignored
            Telemetry.SensorKind.GPU to 62L,
            Telemetry.SensorKind.NONE to 99_000L,
        )
        assertEquals(62f, Telemetry.chipTempC(readings), 0.01f)
    }

    @Test fun powerMeterDetectsMicroAndMilliAmps() {
        val micro = Telemetry.PowerMeter()
        val w = micro.update(-1_500_000, 4000, plugged = false)
        assertEquals(6.0f, w, 0.01f)
        assertEquals(-1f, micro.update(1_500_000, 4200, plugged = true), 0.01f)

        val milli = Telemetry.PowerMeter()
        var last = 0f
        repeat(9) { last = milli.update(-1000, 4000, plugged = false) }
        assertEquals(0f, last, 0.001f)
        last = milli.update(-1000, 4000, plugged = false)
        assertEquals(4.0f, last, 0.01f)
    }

    @Test fun parsesStatTicksWithParensInComm() {
        val stat = "1234 (my (weird) proc) S 1 1 1 0 -1 0 0 0 0 0 120 30 0 0 20 0 1 0"
        assertEquals(150L, Telemetry.parseStatTicks(stat))
        assertEquals(0L, Telemetry.parseStatTicks("bad"))
    }

    @Test fun computesCpuLoadAcrossExitingAndNewProcesses() {
        val prev = mapOf(10 to 100L, 20 to 500L)
        val cur = mapOf(10 to 180L, 30 to 40L) // pid 20 exited, pid 30 new
        val pct = Telemetry.cpuLoadPercent(prev, cur, elapsedMs = 1000L, cores = 4, hz = 100)
        assertEquals(20f, pct, 0.01f)
        assertTrue(Telemetry.cpuLoadPercent(mapOf(1 to 0L), mapOf(1 to 9999L), 100L, 1, 100) == 100f)
    }

    @Test fun formatsBytesAndRates() {
        assertEquals("0 B", Telemetry.formatBytes(-5))
        assertEquals("512 B", Telemetry.formatBytes(512))
        assertEquals("1.5 KB", Telemetry.formatBytes(1536))
        assertEquals("2 MB/s", Telemetry.formatRate(2L * 1024 * 1024))
    }
}

package io.greycode.vos.host

import kotlin.math.abs

/**
 * Pure telemetry helpers (no Android classes so they can be unit tested).
 *
 * Adapted from Droidmony's Meter.kt: SoC/GPU thermal-zone classification,
 * auto-scaling battery power estimation (µA vs mA), safe /proc/PID/stat tick
 * parsing, and per-process CPU load calculation.
 */
object Telemetry {
    enum class SensorKind { NONE, CPU, GPU }

    private val CPU_RE = Regex("cpu-?\\d.*|mtktscpu.*|soc_max|big|mid|little", RegexOption.IGNORE_CASE)
    private val GPU_RE = Regex("gpu(ss)?-?\\d*(-usr)?|g3d", RegexOption.IGNORE_CASE)

    /**
     * Classifies a `/sys/class/thermal/thermal_zoneX/type` name.
     * Entries containing "trip" are thresholds rather than live sensors.
     */
    fun sensorKind(name: String): SensorKind {
        val n = name.trim()
        if (n.isEmpty() || n.contains("trip", ignoreCase = true)) return SensorKind.NONE
        return when {
            CPU_RE.matches(n) -> SensorKind.CPU
            GPU_RE.matches(n) -> SensorKind.GPU
            else -> SensorKind.NONE
        }
    }

    /**
     * Computes chip temperature (°C) from `(kind, rawValue)` readings.
     * Kernel thermal zones report millidegrees (> 1000) or whole degrees; values
     * outside 5..130 °C belong to disabled sensors and are ignored.
     * Returns the hotter of the CPU mean and GPU mean, or 0f when unavailable.
     */
    fun chipTempC(readings: List<Pair<SensorKind, Long>>): Float {
        fun mean(kind: SensorKind): Float {
            val valid = readings.asSequence()
                .filter { it.first == kind }
                .map { if (it.second > 1000L) it.second / 1000f else it.second.toFloat() }
                .filter { it in 5f..130f }
                .toList()
            return if (valid.isEmpty()) 0f else valid.sum() / valid.size
        }
        return maxOf(mean(SensorKind.CPU), mean(SensorKind.GPU))
    }

    /**
     * Estimates device power draw in Watts from `BATTERY_PROPERTY_CURRENT_NOW` and voltage (mV).
     * Android specifies µA, but several OEM kernels report mA: one reading >= 20_000 locks in µA,
     * while ten positive small readings in a row select mA. Until determined, returns 0f.
     * Returns `-1f` while plugged in (charging current is not power consumption).
     */
    class PowerMeter {
        private var isMicroAmps = false
        private var smallSamples = 0
        private var smoothed = 0f

        fun update(currentNow: Int, millivolts: Int, plugged: Boolean): Float {
            val raw = if (currentNow == Int.MIN_VALUE) 0.0 else abs(currentNow.toDouble())
            if (raw >= 20_000.0) {
                isMicroAmps = true
            } else if (raw > 0.0) {
                smallSamples++
            }
            if (plugged) {
                smoothed = 0f
                return -1f
            }
            if (raw == 0.0 || millivolts <= 0 || (!isMicroAmps && smallSamples < 10)) {
                return smoothed
            }
            val amps = raw / if (isMicroAmps) 1e6 else 1e3
            val watts = (amps * (millivolts / 1000.0)).toFloat()
            smoothed = if (smoothed == 0f) watts else smoothed * 0.6f + watts * 0.4f
            return smoothed
        }
    }

    /**
     * Parses combined user + kernel CPU ticks from `/proc/<pid>/stat`.
     * Uses `substringAfterLast(") ")` so process names containing spaces or
     * parentheses are handled safely.
     */
    fun parseStatTicks(stat: String): Long {
        val after = stat.substringAfterLast(") ", "")
        if (after.isEmpty()) return 0L
        val fields = after.split(' ')
        if (fields.size < 13) return 0L
        val utime = fields[11].toLongOrNull() ?: return 0L
        val stime = fields[12].toLongOrNull() ?: return 0L
        return utime + stime
    }

    /**
     * Computes aggregate CPU usage (0..100%) across all host cores between two snapshots.
     * Processes that exited or reused PIDs with lower tick counts are skipped safely.
     */
    fun cpuLoadPercent(
        previous: Map<Int, Long>,
        current: Map<Int, Long>,
        elapsedMs: Long,
        cores: Int,
        hz: Int = 100,
    ): Float {
        if (elapsedMs <= 0L || cores <= 0 || hz <= 0) return 0f
        var deltaTicks = 0L
        for ((pid, cur) in current) {
            val prev = previous[pid] ?: continue
            if (cur > prev) deltaTicks += (cur - prev)
        }
        val pct = (deltaTicks * 1000f) / hz / elapsedMs / cores * 100f
        return pct.coerceIn(0f, 100f)
    }

    /** Formats a byte count compactly (e.g. "512 B", "42 KB", "3.4 MB", "1.2 GB"). */
    fun formatBytes(bytes: Long): String {
        val b = bytes.coerceAtLeast(0L)
        if (b < 1024L) return "$b B"
        var value = b / 1024.0
        val units = arrayOf("KB", "MB", "GB")
        for (i in units.indices) {
            if (value < 1000.0 || i == units.lastIndex) {
                val tenths = (value * 10.0).toLong()
                return if (value >= 100.0 || tenths % 10L == 0L) {
                    "${value.toLong()} ${units[i]}"
                } else {
                    "${tenths / 10L}.${tenths % 10L} ${units[i]}"
                }
            }
            value /= 1024.0
        }
        return "$b B"
    }

    /** Formats a throughput value (e.g. "128 KB/s"). */
    fun formatRate(bytesPerSec: Long): String = "${formatBytes(bytesPerSec)}/s"
}

package io.greycode.vos.bridge.hw

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import io.greycode.vos.vm.HardwareProfile
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

/**
 * Provides host or simulated IMU/environment sensor readings for NB_CH_SENSORS.
 */
class SensorBridge(private val context: Context) {
    private var thread: HandlerThread? = null
    private val latest = ConcurrentHashMap<Int, FloatArray>()
    private val enabledTypes = ConcurrentHashMap.newKeySet<Int>()

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            latest[event.sensor.type] = event.values.copyOf()
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    fun setEnabled(type: Int, enabled: Boolean, rateHz: Int, hw: HardwareProfile) {
        if (hw.sensorMode != "host") return
        val sm = context.getSystemService(SensorManager::class.java) ?: return
        val sensor = sm.getDefaultSensor(type) ?: return
        if (enabled) {
            if (!enabledTypes.add(type)) return
            val t = thread ?: HandlerThread("vos-sensors").apply { start() }.also { thread = it }
            val periodUs = (1_000_000 / rateHz.coerceIn(1, 100))
            sm.registerListener(listener, sensor, periodUs, Handler(t.looper))
        } else {
            if (!enabledTypes.remove(type)) return
            sm.unregisterListener(listener, sensor)
        }
    }

    fun batchJson(hw: HardwareProfile): String {
        if (hw.sensorMode == "off") return """{"events":[]}"""
        val nowNs = System.nanoTime()
        return buildJsonObject {
            put("timestampNs", nowNs)
            put("events", buildJsonArray {
                val accel = if (hw.sensorMode == "host") latest[Sensor.TYPE_ACCELEROMETER] else null
                val gyro = if (hw.sensorMode == "host") latest[Sensor.TYPE_GYROSCOPE] else null
                val mag = if (hw.sensorMode == "host") latest[Sensor.TYPE_MAGNETIC_FIELD] else null
                addEvent(Sensor.TYPE_ACCELEROMETER, accel ?: floatArrayOf(0f, 0f, 9.80665f))
                addEvent(Sensor.TYPE_GYROSCOPE, gyro ?: floatArrayOf(0f, 0f, 0f))
                addEvent(Sensor.TYPE_MAGNETIC_FIELD, mag ?: floatArrayOf(0f, 25f, -40f))
            })
        }.toString()
    }

    private fun kotlinx.serialization.json.JsonArrayBuilder.addEvent(type: Int, values: FloatArray) {
        add(buildJsonObject {
            put("type", type)
            put("x", values.getOrElse(0) { 0f })
            put("y", values.getOrElse(1) { 0f })
            put("z", values.getOrElse(2) { 0f })
        })
    }

    fun stop() {
        runCatching { context.getSystemService(SensorManager::class.java)?.unregisterListener(listener) }
        enabledTypes.clear()
        latest.clear()
        thread?.quitSafely()
        thread = null
    }
}

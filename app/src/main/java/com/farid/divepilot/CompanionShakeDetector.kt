package com.farid.divepilot

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.sqrt

/**
 * Battery-safe optional Shake Trigger (OFF by default).
 * Uses SENSOR_DELAY_NORMAL and MUST be unregistered on ACTION_SCREEN_OFF or hide.
 */
class CompanionShakeDetector(
    context: Context,
    private val onShake: () -> Unit
) : SensorEventListener {
    private val sensorManager = context.applicationContext.getSystemService(SensorManager::class.java)
    private val accelerometer: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private var registered = false
    private var lastShakeMs = 0L

    fun start() {
        if (registered || accelerometer == null || sensorManager == null) return
        registered = sensorManager.registerListener(
            this,
            accelerometer,
            SensorManager.SENSOR_DELAY_NORMAL
        )
    }

    fun stop() {
        if (!registered || sensorManager == null) return
        try {
            sensorManager.unregisterListener(this)
        } catch (_: Exception) {}
        registered = false
    }

    override fun onSensorChanged(event: SensorEvent?) {
        val e = event ?: return
        if (e.values.size < 3) return
        val gx = e.values[0] / SensorManager.GRAVITY_EARTH
        val gy = e.values[1] / SensorManager.GRAVITY_EARTH
        val gz = e.values[2] / SensorManager.GRAVITY_EARTH
        val gForce = sqrt(gx * gx + gy * gy + gz * gz)
        if (gForce > 2.35f) {
            val now = System.currentTimeMillis()
            if (now - lastShakeMs > 2200L) {
                lastShakeMs = now
                onShake()
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}

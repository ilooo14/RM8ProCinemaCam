package com.rm8pro.cinemacam

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.tan

class GyroStabilizerEngine(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyroSensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    @Volatile
    var isEnabled: Boolean = true

    // Margin crop 1.18x (~15% ruang kompensasi gerak)
    var cropZoom: Float = 1.18f

    // Redaman halus agar getaran hilang namun panning tetap natural
    var smoothingDamping: Float = 0.965f

    // Orientasi sensor fisik Realme 8 Pro (umumnya 90 derajat)
    @Volatile
    var sensorOrientationDeg: Int = 90

    // Sudut pandang lensa utama 26mm Samsung HM2 pada rasio 16:9
    private val halfFovHorizontalRad = Math.toRadians(34.5)
    private val halfFovVerticalRad = Math.toRadians(21.0)

    private var lastTimestampNs: Long = 0L
    private var angleX: Float = 0f // Pitch (radian)
    private var angleY: Float = 0f // Yaw (radian)
    private var angleZ: Float = 0f // Roll (radian)

    private var biasX = 0f
    private var biasY = 0f
    private var biasZ = 0f

    fun start() {
        reset()
        gyroSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST)
        }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
    }

    fun reset() {
        lastTimestampNs = 0L
        angleX = 0f
        angleY = 0f
        angleZ = 0f
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!isEnabled) {
            reset()
            return
        }

        if (lastTimestampNs != 0L) {
            val dt = (event.timestamp - lastTimestampNs) * 1e-9f
            if (dt in 0.0001f..0.05f) {
                var gx = event.values[0]
                var gy = event.values[1]
                var gz = event.values[2]

                if (event.values.size >= 6) {
                    gx -= event.values[3]
                    gy -= event.values[4]
                    gz -= event.values[5]
                } else {
                    if (abs(gx) < 0.015f && abs(gy) < 0.015f && abs(gz) < 0.015f) {
                        biasX = 0.995f * biasX + 0.005f * gx
                        biasY = 0.995f * biasY + 0.005f * gy
                        biasZ = 0.995f * biasZ + 0.005f * gz
                    }
                    gx -= biasX
                    gy -= biasY
                    gz -= biasZ
                }

                angleX = smoothingDamping * (angleX + gx * dt)
                angleY = smoothingDamping * (angleY + gy * dt)
                angleZ = smoothingDamping * (angleZ + gz * dt)
            }
        }
        lastTimestampNs = event.timestamp
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /**
     * Menghasilkan parameter geser dalam ruang koordinat sensor sebelum uSTMatrix:
     * floatArrayOf(shiftU, shiftV, rollRad, scale)
     */
    fun getTransformParams(): FloatArray {
        if (!isEnabled) {
            return floatArrayOf(0f, 0f, 0f, 1.0f)
        }

        val maxShift = (1.0f - (1.0f / cropZoom)) * 0.5f

        val pitchShift = (tan(angleX.toDouble()) / tan(halfFovHorizontalRad)).toFloat() * 0.5f
        val yawShift = (tan(angleY.toDouble()) / tan(halfFovVerticalRad)).toFloat() * 0.5f

        // Petakan sumbu sesuai orientasi fisik sensor (90/270 deg = landscape sensor di bodi portrait)
        val rawU: Float
        val rawV: Float
        if (sensorOrientationDeg == 90 || sensorOrientationDeg == 270) {
            rawU = -pitchShift
            rawV = yawShift
        } else {
            rawU = yawShift
            rawV = -pitchShift
        }

        val clampedU = rawU.coerceIn(-maxShift, maxShift)
        val clampedV = rawV.coerceIn(-maxShift, maxShift)
        val clampedRoll = angleZ.coerceIn(-0.08f, 0.08f)

        return floatArrayOf(clampedU, clampedV, clampedRoll, cropZoom)
    }
}

package com.shaketolight

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import kotlin.math.sqrt

/** Shake detection with proximity-based pocket suppression. No accessibility content is read. */
class ShakeAccessibilityService : AccessibilityService(), SensorEventListener {
    private lateinit var sensorManager: SensorManager
    private lateinit var cameraManager: CameraManager
    private var flashCameraId: String? = null
    private var torchOn = false

    private var proximitySensor: Sensor? = null
    private var motionSensor: Sensor? = null
    private var gyroscopeSensor: Sensor? = null
    private var usesLinearAcceleration = false
    private var hasProximityReading = false
    private var proximityNear = true // Fail closed until the sensor reports that the phone is uncovered.
    private var gravityInitialized = false
    private val gravity = FloatArray(3)
    private var rotationRate = 0f
    private var lastRotationAt = 0L

    private var peakArmed = true
    private var peakCount = 0
    private var lastPeakAt = 0L
    private var lastToggleAt = 0L
    private val firstPeakVector = FloatArray(3)

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (cameraId == flashCameraId) torchOn = enabled
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceInfo = serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE or
                AccessibilityServiceInfo.FLAG_REQUEST_MULTI_FINGER_GESTURES
        }

        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        cameraManager = getSystemService(CAMERA_SERVICE) as CameraManager
        flashCameraId = cameraManager.cameraIdList.firstOrNull { id ->
            runCatching { cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }.getOrDefault(false)
        }
        cameraManager.registerTorchCallback(mainExecutor, torchCallback)

        proximitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY)
        proximitySensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }

        val linearAcceleration = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        motionSensor = linearAcceleration ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        usesLinearAcceleration = linearAcceleration != null
        gyroscopeSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

        // Without proximity hardware, keep the gesture disabled rather than risk pocket activation.
        if (proximitySensor != null) {
            motionSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
            gyroscopeSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(PREF_ENABLED, true).apply()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onGesture(gestureId: Int): Boolean {
        if (gestureId == GESTURE_3_FINGER_TRIPLE_TAP) {
            return performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
        }
        return super.onGesture(gestureId)
    }

    override fun onSensorChanged(event: SensorEvent) {
        val now = SystemClock.elapsedRealtime()
        when (event.sensor.type) {
            Sensor.TYPE_PROXIMITY -> {
                hasProximityReading = true
                proximityNear = event.values[0] < event.sensor.maximumRange
                if (proximityNear) {
                    resetShakeSequence()
                    // If a pocket covers the sensor while the torch is on, turn it back off.
                    if (torchOn) flashCameraId?.let { id -> runCatching { cameraManager.setTorchMode(id, false) } }
                }
                return
            }
            Sensor.TYPE_GYROSCOPE -> {
                val x = event.values[0]
                val y = event.values[1]
                val z = event.values[2]
                rotationRate = sqrt(x * x + y * y + z * z)
                lastRotationAt = now
                return
            }
        }

        if (event.sensor.type != motionSensor?.type) return
        if (proximitySensor == null || !hasProximityReading || proximityNear) {
            resetShakeSequence()
            return
        }

        val motion = FloatArray(3)
        if (usesLinearAcceleration) {
            for (axis in 0..2) motion[axis] = event.values[axis]
        } else {
            if (!gravityInitialized) {
                for (axis in 0..2) gravity[axis] = event.values[axis]
                gravityInitialized = true
                return
            }
            for (axis in 0..2) {
                gravity[axis] = GRAVITY_FILTER * gravity[axis] + (1f - GRAVITY_FILTER) * event.values[axis]
                motion[axis] = event.values[axis] - gravity[axis]
            }
        }

        val magnitude = sqrt(motion[0] * motion[0] + motion[1] * motion[1] + motion[2] * motion[2])
        if (magnitude < RELEASE_THRESHOLD) peakArmed = true
        if (magnitude < PEAK_THRESHOLD || !peakArmed) return
        peakArmed = false

        // When available, require the quick wrist rotation characteristic of a deliberate chop.
        if (gyroscopeSensor != null && (now - lastRotationAt > ROTATION_FRESHNESS_MS || rotationRate < MIN_ROTATION_RATE)) {
            peakCount = 0
            return
        }

        val sinceLastPeak = now - lastPeakAt
        if (peakCount == 0 || sinceLastPeak > MAX_PEAK_INTERVAL_MS) {
            startPeakSequence(now, motion)
            return
        }
        if (sinceLastPeak < MIN_PEAK_INTERVAL_MS || !pointsBackTowardStart(motion)) return

        peakCount++
        lastPeakAt = now
        if (peakCount >= REQUIRED_PEAKS && now - lastToggleAt >= TOGGLE_COOLDOWN_MS) {
            lastToggleAt = now
            resetShakeSequence()
            flashCameraId?.let { id -> runCatching { cameraManager.setTorchMode(id, !torchOn) } }
        }
    }

    private fun startPeakSequence(now: Long, motion: FloatArray) {
        peakCount = 1
        lastPeakAt = now
        for (axis in 0..2) firstPeakVector[axis] = motion[axis]
    }

    private fun pointsBackTowardStart(motion: FloatArray): Boolean {
        val firstMagnitude = sqrt(firstPeakVector.sumOf { (it * it).toDouble() }).toFloat()
        val currentMagnitude = sqrt(motion.sumOf { (it * it).toDouble() }).toFloat()
        if (firstMagnitude == 0f || currentMagnitude == 0f) return false
        val dot = firstPeakVector.indices.sumOf { (firstPeakVector[it] * motion[it]).toDouble() }.toFloat()
        return dot / (firstMagnitude * currentMagnitude) < MAX_DIRECTION_COSINE
    }

    private fun resetShakeSequence() {
        peakCount = 0
        lastPeakAt = 0L
        peakArmed = true
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        stopListening()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        stopListening()
        super.onDestroy()
    }

    private fun stopListening() {
        if (::sensorManager.isInitialized) sensorManager.unregisterListener(this)
        if (::cameraManager.isInitialized) {
            runCatching { cameraManager.unregisterTorchCallback(torchCallback) }
            if (torchOn) runCatching { flashCameraId?.let { cameraManager.setTorchMode(it, false) } }
        }
        torchOn = false
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(PREF_ENABLED, false).apply()
    }

    companion object {
        private const val GRAVITY_FILTER = 0.8f
        private const val PEAK_THRESHOLD = 13f
        private const val RELEASE_THRESHOLD = 4.5f
        private const val MIN_PEAK_INTERVAL_MS = 140L
        private const val MAX_PEAK_INTERVAL_MS = 480L
        private const val REQUIRED_PEAKS = 2
        private const val MAX_DIRECTION_COSINE = 0.15f
        private const val MIN_ROTATION_RATE = 1.2f
        private const val ROTATION_FRESHNESS_MS = 180L
        private const val TOGGLE_COOLDOWN_MS = 1_200L
    }
}

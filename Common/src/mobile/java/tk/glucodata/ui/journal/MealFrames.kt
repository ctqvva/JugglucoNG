package tk.glucodata.ui.journal

import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.SystemClock
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer
import kotlin.math.acos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal data class MealPose(val x: Float, val y: Float, val z: Float) {
    fun degrees(other: MealPose) = Math.toDegrees(acos((x * other.x + y * other.y + z * other.z).coerceIn(-1f, 1f).toDouble()))
}

internal data class MealView(val pose: MealPose, val spanCm: Int? = null) {
    fun describe(previous: MealView?): String = buildString {
        val tilt = Math.toDegrees(acos(pose.z.toDouble().coerceIn(-1.0, 1.0))).roundToInt()
        append("$tilt degrees from overhead")
        previous?.let { append(", direction changed ${it.pose.degrees(pose).roundToInt()} degrees") }
        spanCm?.let { append(", long edge roughly $it cm at focus, approximate only") }
    }
}

// Approximate field span at the focal plane, never a measured food dimension.
internal fun mealSpanCm(diopters: Float, focalMm: Float, sensorMm: Float, crop: Float): Int? {
    if (diopters !in 1f..12f || focalMm !in 1f..30f || sensorMm !in 1f..30f || crop !in 0.1f..1f) return null
    return (100f * sensorMm * crop / (diopters * focalMm)).roundToInt().takeIf { it in 8..150 }
}

internal class MealFrameGate {
    private var anchor: MealPose? = null
    private var since = 0L
    private var first: MealPose? = null
    private var lastAttempt: Long? = null
    private var count = 0
    private var pending: MealPose? = null

    // CameraX selects frames on its executor. The main thread finishes or drops them.
    @Synchronized
    fun eligible(now: Long, pose: MealPose, focused: Boolean, still: Boolean): Boolean {
        if (pending != null || count >= 2 || !focused || !still ||
            lastAttempt?.let { now - it < 3500 } == true || first?.let { it.degrees(pose) < 23 } == true
        ) {
            anchor = null
            return false
        }
        if (anchor?.let { it.degrees(pose) <= 1.5 } != true) {
            anchor = pose
            since = now
        }
        return now - since >= 350
    }

    @Synchronized
    fun reserve(now: Long, pose: MealPose) {
        pending = pose
        lastAttempt = now
        anchor = null
    }

    @Synchronized
    fun rollback() {
        pending = null
    }

    @Synchronized
    fun commit() {
        val accepted = pending ?: return
        if (count == 0) first = accepted
        count++
        pending = null
    }
}

// Sparse central luma sample, accounting for CameraX row padding.
internal fun sharpness(y: ByteBuffer, stride: Int, w: Int, h: Int): Double {
    var sum = 0.0
    var squares = 0.0
    var n = 0
    fun sample(i: Int) = y.get(i).toInt() and 255
    for (row in max(1, h / 5) until h - max(1, h / 5) step 4) {
        for (col in max(1, w / 5) until w - max(1, w / 5) step 4) {
            val p = row * stride + col
            val v = sample(p - 1) + sample(p + 1) + sample(p - stride) + sample(p + stride) - 4 * sample(p)
            sum += v
            squares += v * v
            n++
        }
    }
    return if (n == 0) 0.0 else squares / n - (sum / n) * (sum / n)
}

internal fun Bitmap.modelSize(): Bitmap {
    val scale = 512f / max(width, height)
    return if (scale >= 1f) this else Bitmap.createScaledBitmap(this, max(1, (width * scale).roundToInt()),
        max(1, (height * scale).roundToInt()), true)
}

internal class MealFrames(
    private val sensors: SensorManager, private val cameras: CameraManager,
    private val emit: (Bitmap, MealView) -> Unit
) : ImageAnalysis.Analyzer, SensorEventListener, CameraCaptureSession.CaptureCallback() {
    private val gate = MealFrameGate()
    @Volatile private var focused = false
    @Volatile private var still = true
    @Volatile private var pose: MealPose? = null
    @Volatile var paused = false
    private var best: Pair<Bitmap, MealView>? = null
    private var optics: CameraCharacteristics? = null
    @Volatile private var span: Pair<Long, Int>? = null
    private var score = 0.0
    private var samples = 0

    fun start() {
        val rotation = sensors.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) ?: return
        sensors.registerListener(this, rotation, SensorManager.SENSOR_DELAY_GAME)
        sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
            sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    fun stop() {
        paused = true
        sensors.unregisterListener(this)
        pose = null
    }

    fun rollback() = gate.rollback()

    fun commit() = gate.commit()

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_GYROSCOPE) {
            val (x, y, z) = event.values
            still = sqrt(x*x + y*y + z*z) < 0.12f
        } else {
            val m = FloatArray(9)
            SensorManager.getRotationMatrixFromVector(m, event.values)
            pose = MealPose(m[2], m[5], m[8])
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
        // Never infer metric scale from an uncalibrated lens or stale focus.
        span = null
        // Continuous AF reports PASSIVE_FOCUSED without an explicit shutter lock.
        focused = when (result.get(CaptureResult.CONTROL_AF_STATE)) {
            CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED, CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED -> true
            else -> false
        }
        if (!focused) return
        val info = optics ?: try {
            cameras.getCameraCharacteristics(session.device.id).also { optics = it }
        } catch (_: Exception) { return }
        if (info.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) return
        if (info.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION) !=
            CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED) return
        val width = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: return
        val active = info.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.width() ?: return
        val crop = result.get(CaptureResult.SCALER_CROP_REGION)?.width() ?: return
        val zoom = if (android.os.Build.VERSION.SDK_INT >= 30) result.get(CaptureResult.CONTROL_ZOOM_RATIO) ?: 1f else 1f
        val size = mealSpanCm(result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: return,
            result.get(CaptureResult.LENS_FOCAL_LENGTH) ?: return, width, crop.toFloat() / active / zoom) ?: return
        span = (result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return) to size
    }

    override fun analyze(image: ImageProxy) {
        try {
            val direction = pose ?: return
            val now = SystemClock.elapsedRealtime()
            if (paused || !gate.eligible(now, direction, focused, still)) {
                best = null
                samples = 0
                score = 0.0
                return
            }
            val plane = image.planes.first()
            val value = sharpness(plane.buffer, plane.rowStride, image.width, image.height)
            if (value > max(score, 35.0)) {
                val bitmap = image.toBitmap()
                val matrix = Matrix().apply { postRotate(image.imageInfo.rotationDegrees.toFloat()) }
                val widthCm = span?.takeIf { kotlin.math.abs(image.imageInfo.timestamp - it.first) <= 100_000_000L }?.second
                val frame = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true).modelSize()
                best = frame to MealView(direction, widthCm)
                score = value
            }
            if (++samples >= 3) {
                best?.let {
                    gate.reserve(now, it.second.pose)
                    emit(it.first, it.second)
                }
                samples = 0
                score = 0.0
                best = null
            }
        } catch (_: RuntimeException) {
            // An unsupported analysis format must not disable manual capture.
            paused = true
        } finally {
            image.close()
        }
    }
}

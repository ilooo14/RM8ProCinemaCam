package com.rm8pro.cinemacam

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Surface
import java.text.SimpleDateFormat
import java.util.*

class Camera2ProController(
    private val context: Context,
    private val glRenderer: CameraGLRenderer,
    private val gyroEngine: GyroStabilizerEngine,
    private val onStatusError: (String) -> Unit
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val cameraThread = HandlerThread("Camera2Thread").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var cameraSurface: Surface? = null

    private var mediaRecorder: MediaRecorder? = null
    private var videoPfd: ParcelFileDescriptor? = null
    var isRecording: Boolean = false
        private set

    var isManualExposure: Boolean = false
    var shutterSpeedNs: Long = 10_000_000L // 1/100s
    var isoValue: Int = 200
    var isManualFocus: Boolean = false
    var focusDistanceDiopters: Float = 0.0f
    var maxFocusDistance: Float = 10.0f
        private set
    var targetFps: Int = 30

    var backCameraId: String = "0"
        private set
    var hardwareLevelLabel: String = "UNKNOWN"
        private set
    var selectedVideoSize: Size = Size(1920, 1080)
        private set

    private var bestFpsRange: Range<Int>? = null
    private var exposureRangeNs: Range<Long> = Range(100_000L, 1_000_000_000L)
    private var isoRange: Range<Int> = Range(100, 3200)

    init {
        try {
            var chosenId: String? = null
            for (id in cameraManager.cameraIdList) {
                val chars = cameraManager.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                    val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
                    val hasManual = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
                    if (chosenId == null || hasManual) {
                        chosenId = id
                        if (hasManual) break
                    }
                }
            }
            if (chosenId != null) {
                backCameraId = chosenId
                val chars = cameraManager.getCameraCharacteristics(backCameraId)
                maxFocusDistance = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 10.0f

                val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                gyroEngine.sensorOrientationDeg = orientation

                val hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                hardwareLevelLabel = when (hwLevel) {
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                    else -> "LEGACY"
                }

                chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let {
                    exposureRangeNs = it
                }
                chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let {
                    isoRange = it
                }

                val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                bestFpsRange = ranges?.firstOrNull { it.lower == 30 && it.upper == 30 }
                    ?: ranges?.firstOrNull { it.upper == 30 }

                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val stSizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
                val mrSizes = map?.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()
                val common1080p = stSizes.firstOrNull {
                    it.width == 1920 && it.height == 1080 && mrSizes.any { m -> m.width == 1920 && m.height == 1080 }
                }
                if (common1080p != null) {
                    selectedVideoSize = common1080p
                } else {
                    val fallback = stSizes.firstOrNull { it.width <= 1920 && it.height <= 1080 }
                    if (fallback != null) selectedVideoSize = fallback
                }
            }
        } catch (t: Throwable) {
            onStatusError("Init Camera Error: ${t.message}")
        }
    }

    @SuppressLint("MissingPermission")
    fun openCamera(surfaceTexture: SurfaceTexture) {
        try {
            cameraSurface?.release()
            cameraSurface = Surface(surfaceTexture)
            cameraManager.openCamera(backCameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    startSession()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                    onStatusError("CameraDevice Error Code: $error")
                }
            }, cameraHandler)
        } catch (t: Throwable) {
            onStatusError("OpenCamera Error: ${t.message}")
        }
    }

    private fun startSession() {
        try {
            val device = cameraDevice ?: return
            val surface = cameraSurface ?: return

            previewRequestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(surface)
                applyProImageSettings(this)
            }

            @Suppress("DEPRECATION")
            device.createCaptureSession(
                listOf(surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        updateRepeatingRequest()
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        onStatusError("CameraCaptureSession gagal dikonfigurasi")
                    }
                },
                cameraHandler
            )
        } catch (t: Throwable) {
            onStatusError("StartSession Error: ${t.message}")
        }
    }

    private fun applyProImageSettings(builder: CaptureRequest.Builder) {
        try {
            builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
            builder.set(
                CaptureRequest.NOISE_REDUCTION_MODE,
                if (isManualExposure && isoValue > 800) CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
                else CaptureRequest.NOISE_REDUCTION_MODE_OFF
            )
            builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )

            bestFpsRange?.let {
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
            }

            if (isManualExposure) {
                val safeShutter = shutterSpeedNs.coerceIn(exposureRangeNs.lower, exposureRangeNs.upper)
                val safeIso = isoValue.coerceIn(isoRange.lower, isoRange.upper)
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, safeShutter)
                builder.set(CaptureRequest.SENSOR_SENSITIVITY, safeIso)
            } else {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }

            if (isManualFocus) {
                val safeFocus = focusDistanceDiopters.coerceIn(0.0f, maxFocusDistance)
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, safeFocus)
            } else {
                builder.set(
                    CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                )
            }
        } catch (t: Throwable) {
            onStatusError("ApplySettings Error: ${t.message}")
        }
    }

    fun updateRepeatingRequest() {
        try {
            val session = captureSession ?: return
            val builder = previewRequestBuilder ?: return
            applyProImageSettings(builder)
            session.setRepeatingRequest(builder.build(), null, cameraHandler)
        } catch (t: Throwable) {
            onStatusError("RepeatingRequest Error: ${t.message}")
        }
    }

    fun startRecording(): Boolean {
        if (isRecording) return false
        return try {
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "RM8PRO_${timestamp}.mp4")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/RM8ProCam")
            }

            val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: return false
            videoPfd = context.contentResolver.openFileDescriptor(uri, "w") ?: return false

            mediaRecorder = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }).apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setOutputFile(videoPfd!!.fileDescriptor)

                setVideoEncodingBitRate(45_000_000)
                setVideoFrameRate(targetFps)
                setVideoSize(selectedVideoSize.width, selectedVideoSize.height)
                setVideoEncoder(MediaRecorder.VideoEncoder.H264)

                setAudioEncodingBitRate(256_000)
                setAudioSamplingRate(48_000)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                prepare()
            }

            glRenderer.attachRecordingSurface(mediaRecorder!!.surface)
            mediaRecorder!!.start()
            isRecording = true
            true
        } catch (t: Throwable) {
            onStatusError("Record Error: ${t.message}")
            false
        }
    }

    fun stopRecording() {
        if (!isRecording) return
        isRecording = false
        glRenderer.detachRecordingSurface()
        try {
            mediaRecorder?.stop()
        } catch (_: Throwable) {
        } finally {
            mediaRecorder?.release()
            mediaRecorder = null
            videoPfd?.close()
            videoPfd = null
        }
    }

    fun close() {
        stopRecording()
        try {
            captureSession?.close()
            cameraDevice?.close()
            cameraSurface?.release()
        } catch (_: Throwable) {
        }
        cameraThread.quitSafely()
    }
}

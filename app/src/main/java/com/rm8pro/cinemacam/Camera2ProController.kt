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
import android.view.Surface
import java.text.SimpleDateFormat
import java.util.*

class Camera2ProController(
    private val context: Context,
    private val glRenderer: CameraGLRenderer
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
    var shutterSpeedNs: Long = 10_000_000L // Default 1/100s
    var isoValue: Int = 200
    var isManualFocus: Boolean = false
    var focusDistanceDiopters: Float = 0.0f
    var maxFocusDistance: Float = 10.0f
        private set
    var targetFps: Int = 30

    private var backCameraId: String = "0"

    init {
        for (id in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                backCameraId = id
                maxFocusDistance = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 10.0f
                break
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun openCamera(surfaceTexture: SurfaceTexture) {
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
            }
        }, cameraHandler)
    }

    private fun startSession() {
        val device = cameraDevice ?: return
        val surface = cameraSurface ?: return

        previewRequestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(surface)
            applyProImageSettings(this)
        }

        device.createCaptureSession(
            listOf(surface),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    updateRepeatingRequest()
                }

                override fun onConfigureFailed(session: CameraCaptureSession) = Unit
            },
            cameraHandler
        )
    }

    private fun applyProImageSettings(builder: CaptureRequest.Builder) {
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

        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(targetFps, targetFps))

        if (isManualExposure) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, shutterSpeedNs)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, isoValue)
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        }

        if (isManualFocus) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDistanceDiopters)
        } else {
            builder.set(
                CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            )
        }
    }

    fun updateRepeatingRequest() {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        applyProImageSettings(builder)
        session.setRepeatingRequest(builder.build(), null, cameraHandler)
    }

    fun startRecording(width: Int = 1920, height: Int = 1080): Boolean {
        if (isRecording) return false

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

            setVideoEncodingBitRate(60_000_000)
            setVideoFrameRate(targetFps)
            setVideoSize(width, height)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)

            setAudioEncodingBitRate(256_000)
            setAudioSamplingRate(48_000)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            prepare()
        }

        glRenderer.attachRecordingSurface(mediaRecorder!!.surface)
        mediaRecorder!!.start()
        isRecording = true
        return true
    }

    fun stopRecording() {
        if (!isRecording) return
        isRecording = false
        glRenderer.detachRecordingSurface()
        try {
            mediaRecorder?.stop()
        } catch (_: Exception) {
        } finally {
            mediaRecorder?.release()
            mediaRecorder = null
            videoPfd?.close()
            videoPfd = null
        }
    }

    fun close() {
        stopRecording()
        captureSession?.close()
        cameraDevice?.close()
        cameraSurface?.release()
        cameraThread.quitSafely()
    }
}

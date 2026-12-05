package com.rm8pro.cinemacam

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.WindowManager
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.rm8pro.cinemacam.databinding.ActivityMainBinding
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var gyroEngine: GyroStabilizerEngine
    private lateinit var glRenderer: CameraGLRenderer
    private lateinit var cameraController: Camera2ProController
    private var isPreviewInitialized = false

    private val shutterLabels = arrayOf("AUTO", "1/30s", "1/50s", "1/100s", "1/200s", "1/400s", "1/800s", "1/1600s")
    private val shutterValuesNs = longArrayOf(0L, 33_333_333L, 20_000_000L, 10_000_000L, 5_000_000L, 2_500_000L, 1_250_000L, 625_000L)
    private val isoValues = intArrayOf(0, 100, 200, 400, 800, 1600, 3200)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { perms ->
        if (perms.values.all { it }) {
            setupSurfaceCallback()
        } else {
            Toast.makeText(this, "Izin Kamera dan Mikrofon wajib diaktifkan", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // WAJIB: super.onCreate dipanggil paling pertama sebelum dialog atau view apa pun
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences("crash_log", Context.MODE_PRIVATE)
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            prefs.edit().putString("last_error", throwable.stackTraceToString().take(1800)).commit()
            defaultHandler?.uncaughtException(thread, throwable)
        }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val previousCrash = prefs.getString("last_error", null)
        if (previousCrash != null) {
            prefs.edit().remove("last_error").apply()
            AlertDialog.Builder(this)
                .setTitle("Log Error Terdeteksi")
                .setMessage(previousCrash)
                .setPositiveButton("Salin Log") { _, _ ->
                    val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cb.setPrimaryClip(ClipData.newPlainText("CrashLog", previousCrash))
                }
                .setNegativeButton("Tutup", null)
                .show()
        }

        gyroEngine = GyroStabilizerEngine(this)
        glRenderer = CameraGLRenderer(gyroEngine)
        cameraController = Camera2ProController(this, glRenderer, gyroEngine) { errorMsg ->
            runOnUiThread {
                Toast.makeText(this, errorMsg, Toast.LENGTH_LONG).show()
            }
        }

        binding.tvSpecBadge.text =
            "ID ${cameraController.backCameraId} (${cameraController.hardwareLevelLabel}) • ${cameraController.selectedVideoSize.height}p • 45Mbps"

        setupControls()

        if (hasPermissions()) {
            setupSurfaceCallback()
        } else {
            permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
        }
    }

    private fun hasPermissions(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    private fun startCameraPipeline(holder: SurfaceHolder) {
        if (!hasPermissions() || isPreviewInitialized) return
        isPreviewInitialized = true
        val size = cameraController.selectedVideoSize
        glRenderer.initPreview(
            holder.surface,
            size.width,
            size.height,
            onError = { err ->
                runOnUiThread { Toast.makeText(this, err, Toast.LENGTH_LONG).show() }
            },
            onReady = { surfaceTexture ->
                runOnUiThread { cameraController.openCamera(surfaceTexture) }
            }
        )
    }

    private fun setupSurfaceCallback() {
        if (!hasPermissions()) return
        val holder = binding.previewSurfaceView.holder
        if (holder.surface != null && holder.surface.isValid) {
            startCameraPipeline(holder)
        }
        holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {
                startCameraPipeline(h)
            }

            override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
            override fun surfaceDestroyed(h: SurfaceHolder) {
                isPreviewInitialized = false
            }
        })
    }

    private fun setupControls() {
        binding.btnToggleEis.setOnClickListener {
            gyroEngine.isEnabled = !gyroEngine.isEnabled
            if (gyroEngine.isEnabled) {
                binding.btnToggleEis.text = "GYRO EIS: ON"
                binding.btnToggleEis.setBackgroundColor(0xFF2E7D32.toInt())
            } else {
                binding.btnToggleEis.text = "GYRO EIS: OFF"
                binding.btnToggleEis.setBackgroundColor(0xFF616161.toInt())
            }
        }

        binding.seekShutter.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                binding.tvShutterLabel.text = "SHUTTER: ${shutterLabels[progress]}"
                if (progress == 0) {
                    cameraController.isManualExposure = false
                    binding.seekIso.progress = 0
                } else {
                    cameraController.isManualExposure = true
                    cameraController.shutterSpeedNs = shutterValuesNs[progress]
                    if (binding.seekIso.progress == 0) binding.seekIso.progress = 2
                }
                cameraController.updateRepeatingRequest()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
        })

        binding.seekIso.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (progress == 0) {
                    binding.tvIsoLabel.text = "ISO: AUTO"
                    cameraController.isManualExposure = false
                    binding.seekShutter.progress = 0
                } else {
                    val iso = isoValues[progress]
                    binding.tvIsoLabel.text = "ISO: $iso"
                    cameraController.isManualExposure = true
                    cameraController.isoValue = iso
                    if (binding.seekShutter.progress == 0) binding.seekShutter.progress = 3
                }
                cameraController.updateRepeatingRequest()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
        })

        binding.seekFocus.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (progress == 0) {
                    binding.tvFocusLabel.text = "FOCUS: AUTO"
                    cameraController.isManualFocus = false
                } else {
                    val diopter = (progress / 100f) * cameraController.maxFocusDistance
                    binding.tvFocusLabel.text = String.format(Locale.US, "FOCUS: %.2f dpt", diopter)
                    cameraController.isManualFocus = true
                    cameraController.focusDistanceDiopters = diopter
                }
                cameraController.updateRepeatingRequest()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
        })

        binding.btnRecord.setOnClickListener {
            if (!cameraController.isRecording) {
                gyroEngine.reset()
                if (cameraController.startRecording()) {
                    binding.btnRecord.text = "BERHENTI & SIMPAN"
                    binding.btnRecord.setBackgroundColor(0xFF424242.toInt())
                }
            } else {
                cameraController.stopRecording()
                binding.btnRecord.text = "MULAI REKAM"
                binding.btnRecord.setBackgroundColor(0xFFD32F2F.toInt())
                Toast.makeText(this, "Video tersimpan di Movies/RM8ProCam", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        gyroEngine.start()
    }

    override fun onPause() {
        super.onPause()
        gyroEngine.stop()
        if (cameraController.isRecording) {
            cameraController.stopRecording()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraController.close()
        glRenderer.release()
    }
}

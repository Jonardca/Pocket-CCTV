
package com.jonard.pocketcctv

import android.Manifest
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var statusText: TextView
    private lateinit var modeText: TextView
    private lateinit var armButton: Button
    private lateinit var cameraExecutor: ExecutorService

    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null

    @Volatile
    private var armed = false

    @Volatile
    private var lastMotionTime = 0L

    private val handler = Handler(Looper.getMainLooper())

    private val stopRecordingRunnable = object : Runnable {
        override fun run() {
            if (!armed || activeRecording == null) return

            val elapsed = System.currentTimeMillis() - lastMotionTime

            if (elapsed >= STOP_DELAY_MS) {
                stopMotionRecording()
            } else {
                handler.postDelayed(this, 500)
            }
        }
    }

    private val recordingsDir: File
        get() = File(
            Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_MOVIES
            ),
            "CCTV"
        )

    companion object {
        private const val CAMERA_PERMISSION_REQUEST = 1001
        private const val STORAGE_PERMISSION_REQUEST = 1002

        private const val STOP_DELAY_MS = 5000L

        // Medium sensitivity
        private const val PIXEL_DIFFERENCE = 30
        private const val MOTION_THRESHOLD = 0.12
        private const val REQUIRED_HITS = 2
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        cameraExecutor = Executors.newSingleThreadExecutor()
        recordingsDir.mkdirs()

        buildInterface()

        checkPermissions()
    }

    private fun checkPermissions() {
        when {
            !hasCameraPermission() -> {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.CAMERA),
                    CAMERA_PERMISSION_REQUEST
                )
            }

            !hasStoragePermission() -> {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    STORAGE_PERMISSION_REQUEST
                )
            }

            else -> startCamera()
        }
    }

    private fun buildInterface() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF101820.toInt())
            setPadding(16, 16, 16, 16)
        }

        val title = TextView(this).apply {
            text = "POCKET CCTV"
            textSize = 22f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
        }

        root.addView(
            title,
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(48)
        )

        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }

        root.addView(
            previewView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        modeText = TextView(this).apply {
            text = "MOTION DETECTION: DISARMED"
            textSize = 16f
            setTextColor(0xFFFFCC66.toInt())
            gravity = Gravity.CENTER
        }

        root.addView(
            modeText,
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(42)
        )

        statusText = TextView(this).apply {
            text = "Camera starting..."
            textSize = 14f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
        }

        root.addView(
            statusText,
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(42)
        )

        armButton = Button(this).apply {
            text = "ARM CCTV"
            isEnabled = false
            setOnClickListener { toggleArmed() }
        }

        root.addView(
            armButton,
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(56)
        )

        val videosButton = Button(this).apply {
            text = "MY CCTV RECORDINGS"
            setOnClickListener { showRecordings() }
        }

        root.addView(
            videosButton,
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(52)
        )

        setContentView(root)
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)

        providerFuture.addListener({
            try {
                val cameraProvider = providerFuture.get()

                val preview = Preview.Builder()
                    .build()
                    .also {
                        it.setSurfaceProvider(previewView.surfaceProvider)
                    }

                val recorder = Recorder.Builder()
                    .setQualitySelector(
                        QualitySelector.from(
                            Quality.HD,
                            FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)
                        )
                    )
                    .build()

                val capture = VideoCapture.withOutput(recorder)

                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(
                        ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST
                    )
                    .build()

                analysis.setAnalyzer(cameraExecutor) { image ->
                    analyzeMotion(image)
                }

                cameraProvider.unbindAll()

                cameraProvider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    capture,
                    analysis
                )

                videoCapture = capture

                statusText.text = "Camera ready • Waiting"
                armButton.isEnabled = true

            } catch (error: Exception) {
                statusText.text =
                    "Camera error: ${error.localizedMessage ?: "unknown"}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun toggleArmed() {
        if (videoCapture == null) return

        armed = !armed

        if (armed) {
            armButton.text = "DISARM CCTV"
            modeText.text = "MOTION DETECTION: ARMED"
            modeText.setTextColor(0xFF66FF99.toInt())
            statusText.text = "Monitoring for movement..."
        } else {
            handler.removeCallbacks(stopRecordingRunnable)

            armButton.text = "ARM CCTV"
            modeText.text = "MOTION DETECTION: DISARMED"
            modeText.setTextColor(0xFFFFCC66.toInt())

            if (activeRecording != null) {
                stopMotionRecording()
            } else {
                statusText.text = "Monitoring stopped"
            }
        }
    }

    private fun analyzeMotion(image: ImageProxy) {
        try {
            if (!armed) {
                previousFrame = null
                motionHits = 0
                return
            }

            val plane = image.planes[0]
            val buffer = plane.buffer

            val width = image.width
            val height = image.height

            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride

            val step = 8

            val currentFrame = ArrayList<Int>()

            var y = 0
            while (y < height) {
                var x = 0

                while (x < width) {
                    val index = y * rowStride + x * pixelStride

                    if (index < buffer.limit()) {
                        currentFrame.add(
                            buffer.get(index).toInt() and 0xFF
                        )
                    }

                    x += step
                }

                y += step
            }

            val previous = previousFrame
            previousFrame = currentFrame

            if (previous == null || previous.size != currentFrame.size) {
                motionHits = 0
                return
            }

            var changedPixels = 0

            for (i in currentFrame.indices) {
                val difference = kotlin.math.abs(
                    currentFrame[i] - previous[i]
                )

                if (difference > PIXEL_DIFFERENCE) {
                    changedPixels++
                }
            }

            val motionRatio =
                changedPixels.toDouble() / currentFrame.size.toDouble()

            if (motionRatio >= MOTION_THRESHOLD) {
                motionHits++

                if (motionHits >= REQUIRED_HITS) {
                    motionHits = 0

                    runOnUiThread {
                        if (armed) {
                            onMotionDetected()
                        }
                    }
                }
            } else {
                motionHits = 0
            }

        } catch (_: Exception) {
            // Ignore an individual analysis frame error.
        } finally {
            image.close()
        }
    }

    private var previousFrame: ArrayList<Int>? = null
    private var motionHits = 0

    private fun onMotionDetected() {
        if (!armed) return

        lastMotionTime = System.currentTimeMillis()

        if (activeRecording == null) {
            startMotionRecording()
        }

        handler.removeCallbacks(stopRecordingRunnable)
        handler.postDelayed(stopRecordingRunnable, STOP_DELAY_MS)
    }

    private fun startMotionRecording() {
        val capture = videoCapture ?: return

        if (!recordingsDir.exists() && !recordingsDir.mkdirs()) {
            statusText.text = "Cannot create CCTV folder"
            return
        }

        val stamp = SimpleDateFormat(
            "yyyyMMdd_HHmmss",
            Locale.US
        ).format(Date())

        val outputFile = File(
            recordingsDir,
            "CCTV_$stamp.mp4"
        )

        val options = FileOutputOptions.Builder(outputFile).build()

        try {
            activeRecording = capture.output
                .prepareRecording(this, options)
                .start(ContextCompat.getMainExecutor(this)) { event ->

                    when (event) {
                        is VideoRecordEvent.Start -> {
                            statusText.text = "● MOTION DETECTED • RECORDING"
                        }

                        is VideoRecordEvent.Finalize -> {
                            activeRecording = null

                            if (event.hasError()) {
                                outputFile.delete()
                                statusText.text =
                                    "Recording error: ${event.error}"
                            } else {
                                MediaScannerConnection.scanFile(
                                    this,
                                    arrayOf(outputFile.absolutePath),
                                    arrayOf("video/mp4"),
                                    null
                                )

                                statusText.text =
                                    "Saved: ${outputFile.name}"
                            }
                        }
                    }
                }

        } catch (error: Exception) {
            activeRecording = null
            statusText.text =
                "Cannot start recording: ${error.localizedMessage}"
        }
    }

    private fun stopMotionRecording() {
        handler.removeCallbacks(stopRecordingRunnable)

        if (activeRecording != null) {
            statusText.text = "Saving motion recording..."
            activeRecording?.stop()
        }
    }

    private fun showRecordings() {
        if (!recordingsDir.exists()) recordingsDir.mkdirs()

        val videos = recordingsDir.listFiles()
            ?.filter {
                it.isFile &&
                    it.extension.equals("mp4", ignoreCase = true) &&
                    it.length() > 0
            }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF101820.toInt())
            setPadding(16, 16, 16, 16)
        }

        val heading = TextView(this).apply {
            text = "CCTV RECORDINGS (${videos.size})"
            textSize = 20f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
        }

        root.addView(
            heading,
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(50)
        )

        val backButton = Button(this).apply {
            text = "BACK TO CAMERA"
            setOnClickListener { buildInterface() }
        }

        root.addView(backButton)

        if (videos.isEmpty()) {
            val empty = TextView(this).apply {
                text = "No recordings yet."
                textSize = 16f
                setTextColor(0xFFFFFFFF.toInt())
                gravity = Gravity.CENTER
            }

            root.addView(
                empty,
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(100)
            )
        }

        videos.forEach { file ->
            val button = Button(this).apply {
                text = "${file.name}\n${formatSize(file.length())}"
                setOnClickListener { playVideo(file) }
            }

            root.addView(
                button,
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(72)
            )
        }

        setContentView(root)
    }

    private fun playVideo(file: File) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF101820.toInt())
            setPadding(12, 12, 12, 12)
        }

        val title = TextView(this).apply {
            text = file.name
            textSize = 16f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
        }

        root.addView(
            title,
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(48)
        )

        val videoView = VideoView(this)

        root.addView(
            videoView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        val backButton = Button(this).apply {
            text = "BACK TO RECORDINGS"
            setOnClickListener {
                videoView.stopPlayback()
                showRecordings()
            }
        }

        root.addView(backButton)

        setContentView(root)

        videoView.setVideoURI(Uri.fromFile(file))

        videoView.setOnPreparedListener {
            videoView.start()
        }

        videoView.setOnErrorListener { _, _, _ ->
            Toast.makeText(
                this,
                "Cannot play this video",
                Toast.LENGTH_LONG
            ).show()
            true
        }
    }

    private fun formatSize(bytes: Long): String {
        return String.format(
            Locale.US,
            "%.1f MB",
            bytes / (1024.0 * 1024.0)
        )
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

    private fun hasStoragePermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(
            requestCode,
            permissions,
            grantResults
        )

        if (
            requestCode == CAMERA_PERMISSION_REQUEST ||
            requestCode == STORAGE_PERMISSION_REQUEST
        ) {
            if (hasCameraPermission() && hasStoragePermission()) {
                startCamera()
            } else {
                statusText.text = "Camera and storage permissions required"
            }
        }
    }

    override fun onDestroy() {
        armed = false
        handler.removeCallbacks(stopRecordingRunnable)
        activeRecording?.stop()
        cameraExecutor.shutdown()
        super.onDestroy()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}

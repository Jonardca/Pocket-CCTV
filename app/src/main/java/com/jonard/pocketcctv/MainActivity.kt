
package com.jonard.pocketcctv

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var statusText: TextView
    private lateinit var recordButton: Button
    private lateinit var cameraExecutor: java.util.concurrent.ExecutorService

    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null

    private val recordingsDir: File
        get() = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
            "CCTV"
        )

    companion object {
        private const val CAMERA_PERMISSION_REQUEST = 1001
        private const val STORAGE_PERMISSION_REQUEST = 1002
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        cameraExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
        recordingsDir.mkdirs()

        buildInterface()

        if (!hasCameraPermission()) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CAMERA),
                CAMERA_PERMISSION_REQUEST
            )
        } else if (!hasStoragePermission()) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                STORAGE_PERMISSION_REQUEST
            )
        } else {
            startCamera()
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
            textSize = 21f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
        }
        root.addView(title, LinearLayout.LayoutParams.MATCH_PARENT, dp(48))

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

        statusText = TextView(this).apply {
            text = "Camera starting..."
            textSize = 14f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
        }
        root.addView(statusText, LinearLayout.LayoutParams.MATCH_PARENT, dp(48))

        recordButton = Button(this).apply {
            text = "START RECORDING"
            isEnabled = false
            setOnClickListener { toggleRecording() }
        }
        root.addView(recordButton, LinearLayout.LayoutParams.MATCH_PARENT, dp(56))

        val videosButton = Button(this).apply {
            text = "MY CCTV RECORDINGS"
            setOnClickListener { showRecordings() }
        }
        root.addView(videosButton, LinearLayout.LayoutParams.MATCH_PARENT, dp(52))

        setContentView(root)
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)

        providerFuture.addListener({
            try {
                val cameraProvider = providerFuture.get()

                val preview = Preview.Builder().build().also {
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

                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    capture
                )

                videoCapture = capture
                statusText.text = "Camera ready • Standby"
                recordButton.isEnabled = true

            } catch (error: Exception) {
                statusText.text =
                    "Camera error: ${error.localizedMessage ?: "unknown"}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun toggleRecording() {
        if (activeRecording != null) {
            activeRecording?.stop()
            recordButton.isEnabled = false
            statusText.text = "Finalizing recording..."
            return
        }

        val capture = videoCapture ?: return

        if (!hasStoragePermission()) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                STORAGE_PERMISSION_REQUEST
            )
            return
        }

        if (!recordingsDir.exists() && !recordingsDir.mkdirs()) {
            Toast.makeText(this, "Cannot create CCTV folder", Toast.LENGTH_LONG).show()
            return
        }

        val stamp = SimpleDateFormat(
            "yyyyMMdd_HHmmss",
            Locale.US
        ).format(Date())

        val outputFile = File(recordingsDir, "CCTV_$stamp.mp4")
        val outputOptions = FileOutputOptions.Builder(outputFile).build()

        activeRecording = capture.output
            .prepareRecording(this, outputOptions)
            .start(ContextCompat.getMainExecutor(this)) { event ->

                when (event) {
                    is VideoRecordEvent.Start -> {
                        statusText.text = "● RECORDING"
                        recordButton.text = "STOP RECORDING"
                        recordButton.isEnabled = true
                    }

                    is VideoRecordEvent.Finalize -> {
                        activeRecording = null
                        recordButton.text = "START RECORDING"
                        recordButton.isEnabled = true

                        if (event.hasError()) {
                            outputFile.delete()
                            statusText.text = "Recording failed (${event.error})"
                            Toast.makeText(
                                this,
                                "Recording failed",
                                Toast.LENGTH_LONG
                            ).show()
                        } else {
                            MediaScannerConnection.scanFile(
                                this,
                                arrayOf(outputFile.absolutePath),
                                arrayOf("video/mp4"),
                                null
                            )

                            statusText.text = "Saved: ${outputFile.name}"

                            Toast.makeText(
                                this,
                                "Video saved in Movies/CCTV",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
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
        root.addView(heading, LinearLayout.LayoutParams.MATCH_PARENT, dp(50))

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
            root.addView(empty, LinearLayout.LayoutParams.MATCH_PARENT, dp(100))
        }

        videos.forEach { file ->
            val button = Button(this).apply {
                text = "${file.name}\n${formatSize(file.length())}"
                setOnClickListener { playVideo(file) }
            }
            root.addView(button, LinearLayout.LayoutParams.MATCH_PARENT, dp(72))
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
        root.addView(title, LinearLayout.LayoutParams.MATCH_PARENT, dp(48))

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
        videoView.setOnPreparedListener { player ->
            player.isLooping = false
            videoView.start()
        }
        videoView.setOnErrorListener { _, _, _ ->
            Toast.makeText(this, "Cannot play this video", Toast.LENGTH_LONG).show()
            true
        }
    }

    private fun formatSize(bytes: Long): String {
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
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
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode == CAMERA_PERMISSION_REQUEST) {
            if (hasCameraPermission()) {
                if (hasStoragePermission()) {
                    startCamera()
                } else {
                    ActivityCompat.requestPermissions(
                        this,
                        arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                        STORAGE_PERMISSION_REQUEST
                    )
                }
            } else {
                statusText.text = "Camera permission is required"
            }
        }

        if (requestCode == STORAGE_PERMISSION_REQUEST) {
            if (hasStoragePermission()) {
                startCamera()
            } else {
                statusText.text = "Storage permission is required"
                Toast.makeText(
                    this,
                    "Allow storage permission in app settings",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    override fun onDestroy() {
        activeRecording?.stop()
        cameraExecutor.shutdown()
        super.onDestroy()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}

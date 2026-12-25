package com.jonard.pocketcctv

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Binder
import android.os.Build
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.MediaScannerConnection
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.camera.core.Camera
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.MeteringPointFactory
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
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject

class CctvService : LifecycleService() {

    inner class LocalBinder : Binder() {
        fun getService(): CctvService = this@CctvService
    }

    private val localBinder = LocalBinder()

    var onServiceStopped: (() -> Unit)? = null
    var onRemoteViewerRequest: (() -> Unit)? = null
    var onRemoteViewerRequestExpired: (() -> Unit)? = null

    // CameraX resources owned by this foreground service.
    private lateinit var cameraExecutor: ExecutorService
    private val handler = Handler(Looper.getMainLooper())

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var cameraPreview: Preview? = null
    private var pendingSurfaceProvider: Preview.SurfaceProvider? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var stopAfterRecordingFinalizes = false
    private var serviceStopFinished = false

    // Local CCTV server and live-view state.
    @Volatile
    private var cctvServer: CctvHttpServer? = null

    @Volatile
    private var lastLiveFrameTime = 0L

    private var serverPin = ""

    // Internet remote-monitoring state.
    @Volatile
    private var remoteWebRtc: RemoteWebRtc? = null

    @Volatile
    private var remoteStatus = "Remote monitoring stopped"

    @Volatile
    private var remoteApprovalPending = false

    @Volatile
    private var remoteApprovalRequestId = 0L

    // Motion detection state.
    @Volatile
    private var lastMotionTime = 0L

    @Volatile
    private var motionHits = 0

    @Volatile
    private var previousFrame: IntArray? = null

    private val recordingsDir: File
        get() = File(
            Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_MOVIES
            ),
            "CCTV"
        )

    private var manualFocusSupported = false
    private var maxFocusDistance = 0f
    private var manualFocusEnabled = false
    private var focusProgress = 0
    private var minZoom = 1f
    private var maxZoom = 1f

    // Night Mode exposure-compensation capability.
    @Volatile
    private var nightModeSupported = false
    @Volatile
    private var minExposureCompensationIndex = 0
    @Volatile
    private var maxExposureCompensationIndex = 0
    @Volatile
    private var exposureCompensationStep = 0.0
    @Volatile
    private var currentExposureCompensationIndex = 0
    @Volatile
    private var nightModeEnabled = false
    private val nightModeRequestId = java.util.concurrent.atomic.AtomicLong(0L)


    @Volatile
    var isArmed = false
        private set

    @Volatile
    var isRecording = false
        private set

    @Volatile
    var statusMessage = "Camera service ready"
        private set

    private val stopRecordingRunnable = object : Runnable {
        override fun run() {
            if (!isArmed || activeRecording == null) return

            val elapsed = System.currentTimeMillis() - lastMotionTime

            if (elapsed >= STOP_DELAY_MS) {
                stopMotionRecording()
            } else {
                handler.postDelayed(this, 500L)
            }
        }
    }

    override fun onBind(intent: Intent): android.os.IBinder {
        super.onBind(intent)
        return localBinder
    }

    companion object {
        const val CHANNEL_ID = "pocket_cctv_service"
        const val APPROVAL_CHANNEL_ID = "pocket_cctv_remote_approval"
        const val APPROVAL_NOTIFICATION_ID = 1002
        const val ACTION_STOP = "com.jonard.pocketcctv.STOP"
        const val ACTION_APPROVE_VIEWER = "com.jonard.pocketcctv.APPROVE_VIEWER"
        const val ACTION_DENY_VIEWER = "com.jonard.pocketcctv.DENY_VIEWER"
        const val EXTRA_APPROVAL_REQUEST_ID = "approval_request_id"
        const val NOTIFICATION_ID = 1001

        private const val STOP_DELAY_MS = 5000L
        private const val PIXEL_DIFFERENCE = 30
        private const val MOTION_THRESHOLD = 0.12
        private const val REQUIRED_HITS = 2
    }

    override fun onCreate() {
        super.onCreate()

        cameraExecutor = Executors.newSingleThreadExecutor()
        recordingsDir.mkdirs()

        createNotificationChannel()
    }

    fun attachPreview(surfaceProvider: Preview.SurfaceProvider?) {
        pendingSurfaceProvider = surfaceProvider
        cameraPreview?.setSurfaceProvider(surfaceProvider)
    }

    fun startServiceCamera(
        onResult: (Camera?, VideoCapture<Recorder>?, String?) -> Unit
    ) {
        if (camera != null && videoCapture != null) {
            onResult(camera, videoCapture, null)
            return
        }

        val providerFuture = ProcessCameraProvider.getInstance(this)

        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                cameraProvider = provider

                val preview = Preview.Builder().build()
                cameraPreview = preview
                preview.setSurfaceProvider(pendingSurfaceProvider)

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

                // Temporary analyzer: motion detection will be migrated next.
                analysis.setAnalyzer(cameraExecutor) { image ->
                    analyzeMotion(image)
                }

                provider.unbindAll()

                val boundCamera = provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    capture,
                    analysis
                )

                camera = boundCamera
                videoCapture = capture
                configureServiceCameraControls(boundCamera)

                onResult(boundCamera, capture, null)
            } catch (error: Exception) {
                onResult(
                    null,
                    null,
                    error.localizedMessage ?: "Unknown camera error"
                )
            }
        }, ContextCompat.getMainExecutor(this))
    }


    private fun configureServiceCameraControls(boundCamera: Camera) {
        nightModeRequestId.incrementAndGet()
        try {
            val exposureState = boundCamera.cameraInfo.exposureState
            val exposureRange = exposureState.exposureCompensationRange
            val exposureStep = exposureState.exposureCompensationStep

            minExposureCompensationIndex = exposureRange.lower
            maxExposureCompensationIndex = exposureRange.upper

            exposureCompensationStep =
                if (exposureStep.denominator > 0) {
                    exposureStep.numerator.toDouble() /
                        exposureStep.denominator.toDouble()
                } else {
                    0.0
                }

            currentExposureCompensationIndex =
                exposureState.exposureCompensationIndex

            nightModeSupported =
                maxExposureCompensationIndex > 0 &&
                exposureCompensationStep > 0.0
        } catch (_: Exception) {
            nightModeSupported = false
            minExposureCompensationIndex = 0
            maxExposureCompensationIndex = 0
            exposureCompensationStep = 0.0
            currentExposureCompensationIndex = 0
        }

        nightModeEnabled = currentExposureCompensationIndex > 0

        val zoom = boundCamera.cameraInfo.zoomState.value
        minZoom = zoom?.minZoomRatio ?: 1f
        maxZoom = zoom?.maxZoomRatio ?: 1f

        manualFocusEnabled = false
        focusProgress = 0
        manualFocusSupported = false
        maxFocusDistance = 0f

        try {
            val info = Camera2CameraInfo.from(boundCamera.cameraInfo)
            maxFocusDistance = info.getCameraCharacteristic(
                CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE
            ) ?: 0f
            manualFocusSupported = maxFocusDistance > 0f
        } catch (_: Exception) {
            manualFocusSupported = false
            maxFocusDistance = 0f
        }

        boundCamera.cameraControl.setZoomRatio(minZoom)
    }

    fun cameraControlInfo(): JSONObject {
        val currentCamera = camera
        val currentZoom = currentCamera?.cameraInfo?.zoomState?.value?.zoomRatio
            ?: minZoom

        return JSONObject()
            .put("available", currentCamera != null)
            .put("minZoom", minZoom.toDouble())
            .put("maxZoom", maxZoom.toDouble())
            .put("zoom", currentZoom.toDouble())
            .put("manualFocusSupported", manualFocusSupported)
            .put("manualFocusEnabled", manualFocusEnabled)
            .put("focusProgress", focusProgress)
            .put("nightModeSupported", nightModeSupported)
            .put("nightModeEnabled", nightModeEnabled)
            .put("minExposureCompensationIndex", minExposureCompensationIndex)
            .put("maxExposureCompensationIndex", maxExposureCompensationIndex)
            .put("exposureCompensationStep", exposureCompensationStep)
            .put("currentExposureCompensationIndex", currentExposureCompensationIndex)
            .put(
                "currentExposureCompensationEV",
                currentExposureCompensationIndex * exposureCompensationStep
            )
    }

    fun setNightMode(enabled: Boolean): Boolean {
        val requestId = nightModeRequestId.incrementAndGet()
        val currentCamera = camera ?: return false
        if (enabled && !nightModeSupported) return false

        val targetIndex = if (enabled) {
            if (exposureCompensationStep <= 0.0) return false

            kotlin.math.ceil(1.0 / exposureCompensationStep)
                .toInt()
                .coerceAtLeast(1)
                .coerceAtMost(maxExposureCompensationIndex)
        } else {
            0
        }

        return try {
            val future = currentCamera.cameraControl
                .setExposureCompensationIndex(targetIndex)

            future.addListener({
                if (requestId == nightModeRequestId.get()) {
                    try {
                        val appliedIndex = future.get()
                        currentExposureCompensationIndex = appliedIndex
                        nightModeEnabled = appliedIndex > 0
                    } catch (_: Exception) {
                        try {
                            val actualIndex = currentCamera.cameraInfo
                                .exposureState.exposureCompensationIndex

                            currentExposureCompensationIndex = actualIndex
                            nightModeEnabled = actualIndex > 0
                        } catch (_: Exception) {
                            nightModeEnabled =
                                currentExposureCompensationIndex > 0
                        }
                    }
                }
            }, ContextCompat.getMainExecutor(this))

            true
        } catch (_: Exception) {
            if (requestId == nightModeRequestId.get()) {
                try {
                    val actualIndex = currentCamera.cameraInfo
                        .exposureState.exposureCompensationIndex

                    currentExposureCompensationIndex = actualIndex
                    nightModeEnabled = actualIndex > 0
                } catch (_: Exception) {
                    nightModeEnabled =
                        currentExposureCompensationIndex > 0
                }
            }
            false
        }
    }

    fun setZoomRatio(ratio: Float): Boolean {
        val currentCamera = camera ?: return false
        if (!ratio.isFinite()) return false

        val safeRatio = ratio.coerceIn(minZoom, maxZoom)

        return try {
            currentCamera.cameraControl.setZoomRatio(safeRatio)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun setManualFocusEnabled(enabled: Boolean): Boolean {
        val currentCamera = camera ?: return false
        if (!manualFocusSupported) return false

        return try {
            val builder = CaptureRequestOptions.Builder()

            if (enabled) {
                val distance = maxFocusDistance * (focusProgress / 100f)
                builder
                    .setCaptureRequestOption(
                        CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_OFF
                    )
                    .setCaptureRequestOption(
                        CaptureRequest.LENS_FOCUS_DISTANCE,
                        distance
                    )
            } else {
                builder.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                )
            }

            Camera2CameraControl.from(
                currentCamera.cameraControl
            ).setCaptureRequestOptions(builder.build())

            manualFocusEnabled = enabled
            true
        } catch (_: Exception) {
            false
        }
    }

    fun setManualFocusProgress(progress: Int): Boolean {
        val currentCamera = camera ?: return false
        if (!manualFocusSupported || !manualFocusEnabled) return false

        val safeProgress = progress.coerceIn(0, 100)
        val distance = maxFocusDistance * (safeProgress / 100f)

        return try {
            val options = CaptureRequestOptions.Builder()
                .setCaptureRequestOption(
                    CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_OFF
                )
                .setCaptureRequestOption(
                    CaptureRequest.LENS_FOCUS_DISTANCE,
                    distance
                )
                .build()

            Camera2CameraControl.from(
                currentCamera.cameraControl
            ).setCaptureRequestOptions(options)

            focusProgress = safeProgress
            true
        } catch (_: Exception) {
            false
        }
    }

    fun setArmed(enabled: Boolean) {
        isArmed = enabled
        previousFrame = null
        motionHits = 0

        if (enabled) {
            statusMessage = "Monitoring armed"
        } else {
            handler.removeCallbacks(stopRecordingRunnable)

            if (activeRecording != null) {
                stopMotionRecording()
            } else {
                statusMessage = "Monitoring stopped"
            }
        }

        updateServerState()
    }

    private fun publishLiveFrame(image: ImageProxy) {
        val server = cctvServer ?: return
        if (!server.hasActiveViewer()) return

        val now = SystemClock.elapsedRealtime()
        if (now - lastLiveFrameTime < 200L) return
        lastLiveFrameTime = now

        try {
            if (image.format != ImageFormat.YUV_420_888) return

            val width = image.width
            val height = image.height
            val planes = image.planes

            if (
                planes.size < 3 ||
                width <= 0 ||
                height <= 0 ||
                width % 2 != 0 ||
                height % 2 != 0
            ) return

            val yPlane = planes[0]
            val uPlane = planes[1]
            val vPlane = planes[2]

            val yBuffer = yPlane.buffer
            val uBuffer = uPlane.buffer
            val vBuffer = vPlane.buffer

            val ySize = width * height
            val nv21 = ByteArray(ySize + ySize / 2)

            var outputIndex = 0

            for (row in 0 until height) {
                for (col in 0 until width) {
                    val index =
                        row * yPlane.rowStride + col * yPlane.pixelStride
                    nv21[outputIndex++] = yBuffer.get(index)
                }
            }

            val chromaHeight = height / 2
            val chromaWidth = width / 2

            for (row in 0 until chromaHeight) {
                for (col in 0 until chromaWidth) {
                    val uIndex =
                        row * uPlane.rowStride + col * uPlane.pixelStride
                    val vIndex =
                        row * vPlane.rowStride + col * vPlane.pixelStride

                    nv21[outputIndex++] = vBuffer.get(vIndex)
                    nv21[outputIndex++] = uBuffer.get(uIndex)
                }
            }

            val jpegStream = java.io.ByteArrayOutputStream()
            val yuvImage = YuvImage(
                nv21,
                ImageFormat.NV21,
                width,
                height,
                null
            )

            if (!yuvImage.compressToJpeg(
                    Rect(0, 0, width, height),
                    70,
                    jpegStream
                )
            ) return

            val rawBitmap = BitmapFactory.decodeByteArray(
                jpegStream.toByteArray(),
                0,
                jpegStream.size()
            ) ?: return

            val rotation = image.imageInfo.rotationDegrees

            val finalBitmap = if (rotation != 0) {
                Bitmap.createBitmap(
                    rawBitmap,
                    0,
                    0,
                    rawBitmap.width,
                    rawBitmap.height,
                    Matrix().apply {
                        postRotate(rotation.toFloat())
                    },
                    true
                )
            } else {
                rawBitmap
            }

            val finalStream = java.io.ByteArrayOutputStream()
            finalBitmap.compress(Bitmap.CompressFormat.JPEG, 75, finalStream)

            if (finalBitmap !== rawBitmap) {
                rawBitmap.recycle()
            }
            finalBitmap.recycle()

            server.updateLiveFrame(finalStream.toByteArray())

        } catch (_: Exception) {
            // Ignore individual live-frame conversion errors.
        }
    }

    private fun analyzeMotion(image: ImageProxy) {
        try {
            publishLiveFrame(image)
            remoteWebRtc?.pushFrame(image)

            if (!isArmed) {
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

            val samplesX = (width + step - 1) / step
            val samplesY = (height + step - 1) / step
            val currentFrame = IntArray(samplesX * samplesY)

            var indexOut = 0
            var y = 0

            while (y < height) {
                var x = 0

                while (x < width) {
                    val index = y * rowStride + x * pixelStride

                    if (index < buffer.limit()) {
                        currentFrame[indexOut++] =
                            buffer.get(index).toInt() and 0xFF
                    }

                    x += step
                }

                y += step
            }

            val previous = previousFrame
            previousFrame = currentFrame.copyOf(indexOut)

            if (previous == null || previous.size != indexOut) {
                motionHits = 0
                return
            }

            var changedPixels = 0

            for (i in 0 until indexOut) {
                if (
                    kotlin.math.abs(currentFrame[i] - previous[i]) >
                    PIXEL_DIFFERENCE
                ) {
                    changedPixels++
                }
            }

            val ratio = changedPixels.toDouble() / indexOut.toDouble()

            if (ratio >= MOTION_THRESHOLD) {
                motionHits++

                if (motionHits >= REQUIRED_HITS) {
                    motionHits = 0

                    handler.post {
                        if (isArmed) onMotionDetected()
                    }
                }
            } else {
                motionHits = 0
            }

        } catch (_: Exception) {
            // Ignore individual frame errors.
        } finally {
            image.close()
        }
    }

    private fun onMotionDetected() {
        if (!isArmed) return

        lastMotionTime = System.currentTimeMillis()
        updateServerState()

        if (activeRecording == null) {
            startMotionRecording()
        }

        handler.removeCallbacks(stopRecordingRunnable)
        handler.postDelayed(stopRecordingRunnable, STOP_DELAY_MS)
    }


    private fun startMotionRecording() {
        val capture = videoCapture ?: return

        if (!recordingsDir.exists() && !recordingsDir.mkdirs()) {
            statusMessage = "Cannot create CCTV folder"
            return
        }

        val stamp = SimpleDateFormat(
            "yyyyMMdd_HHmmss",
            Locale.US
        ).format(Date())

        val outputFile = File(recordingsDir, "CCTV_$stamp.mp4")
        val options = FileOutputOptions.Builder(outputFile).build()

        try {
            activeRecording = capture.output
                .prepareRecording(this, options)
                .start(ContextCompat.getMainExecutor(this)) { event ->

                    when (event) {
                        is VideoRecordEvent.Start -> {
                            isRecording = true
                            statusMessage = "MOTION DETECTED • RECORDING"
                            updateServerState()
                        }

                        is VideoRecordEvent.Finalize -> {
                            activeRecording = null
                            isRecording = false
                            updateServerState()

                            if (event.hasError()) {
                                outputFile.delete()
                                statusMessage =
                                    "Recording error: ${event.error}"
                            } else {
                                MediaScannerConnection.scanFile(
                                    this,
                                    arrayOf(outputFile.absolutePath),
                                    arrayOf("video/mp4"),
                                    null
                                )

                                statusMessage = "Saved: ${outputFile.name}"
                            }

                            if (stopAfterRecordingFinalizes) {
                                finishServiceStop()
                            }
                        }
                    }
                }

        } catch (error: Exception) {
            activeRecording = null
            isRecording = false
            statusMessage =
                "Cannot start recording: ${error.localizedMessage}"
            updateServerState()

            if (stopAfterRecordingFinalizes) {
                finishServiceStop()
            }
        }
    }

    private fun stopMotionRecording() {
        handler.removeCallbacks(stopRecordingRunnable)

        if (activeRecording != null) {
            statusMessage = "Saving motion recording..."
            activeRecording?.stop()
        }
    }

    @Synchronized
    private fun generateNewServerPin(): String {
        val prefs = getSharedPreferences(
            "pocket_cctv_remote",
            Context.MODE_PRIVATE
        )

        val generated = String.format(
            Locale.US,
            "%06d",
            java.security.SecureRandom().nextInt(1_000_000)
        )

        if (!prefs.edit().putString("access_pin", generated).commit()) {
            throw IllegalStateException("Unable to save CCTV access PIN")
        }

        serverPin = generated
        return generated
    }

    fun startHttpServer(): String {
        cctvServer?.let {
            try {
                startRemoteMonitoring()
            } catch (error: Exception) {
                remoteStatus = "Remote startup failed: ${error.localizedMessage ?: "unknown error"}"
            }

            return "http://${it.localIpAddress()}:${CctvHttpServer.PORT}"
        }

        val pin = generateNewServerPin()

        val newServer = CctvHttpServer(
            applicationContext,
            recordingsDir,
            pin,
            cameraInfoProvider = { cameraControlInfo() },
            onSetZoom = { ratio -> setZoomRatio(ratio) },
            onSetFocusMode = { enabled -> setManualFocusEnabled(enabled) },
            onSetFocusProgress = { progress -> setManualFocusProgress(progress) },
            onSetNightMode = { enabled -> setNightMode(enabled) }
        )

        try {
            newServer.start(5000, false)
            cctvServer = newServer
            serverPin = pin
            updateServerState()

            try {
                startRemoteMonitoring()
            } catch (error: Exception) {
                remoteStatus = "Remote startup failed: ${error.localizedMessage ?: "unknown error"}"
            }

            return "http://${newServer.localIpAddress()}:${CctvHttpServer.PORT}"
        } catch (error: Exception) {
            try {
                newServer.stop()
            } catch (_: Exception) {
            }
            throw error
        }
    }

    fun stopHttpServer() {
        stopRemoteMonitoring()

        val server = cctvServer ?: return
        cctvServer = null

        try {
            server.clearLiveFrame()
            server.clearSessions()
            server.stop()
        } catch (_: Exception) {
        }
    }

    fun getServerPin(): String = serverPin

    fun getServerUrl(): String? {
        val server = cctvServer ?: return null
        return "http://${server.localIpAddress()}:${CctvHttpServer.PORT}"
    }

    @Synchronized
    fun startRemoteMonitoring(): String {
        val existing = remoteWebRtc

        if (existing != null && existing.isRunning()) {
            return existing.roomId
        }

        if (existing != null) {
            remoteWebRtc = null
            existing.stop()
        }

        val activeServer = cctvServer
            ?: throw IllegalStateException("Start the CCTV server before remote monitoring")

        lateinit var remote: RemoteWebRtc

        remote = RemoteWebRtc(
            applicationContext,
            activeServer,
            onStatus = { status ->
                handler.post {
                    if (remoteWebRtc === remote) {
                        remoteStatus = status

                        val requestEnded =
                            status == "Signaling disconnected" ||
                            status == "Viewer disconnected" ||
                            status.startsWith("Connection error:")

                        if (remoteApprovalPending && requestEnded) {
                            remoteApprovalPending = false
                            handler.removeCallbacks(remoteApprovalTimeout)

                            val manager =
                                getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                            manager.cancel(APPROVAL_NOTIFICATION_ID)

                            showRunningNotification()
                            onRemoteViewerRequestExpired?.invoke()
                        }
                    }
                }
            },
            onViewerRequest = {
                handler.post {
                    if (remoteWebRtc === remote) {
                        remoteApprovalPending = true
                        remoteApprovalRequestId = SystemClock.elapsedRealtime()
                        handler.removeCallbacks(remoteApprovalTimeout)
                        handler.postDelayed(remoteApprovalTimeout, 30_000L)

                        val callback = onRemoteViewerRequest
                        if (callback != null) {
                            callback.invoke()
                        } else {
                            showRemoteViewerApprovalNotification()
                        }
                    }
                }
            }
        )

        remoteWebRtc = remote
        remoteStatus = "Starting remote monitoring"
        remote.start()

        return remote.roomId
    }

    @Synchronized
    fun stopRemoteMonitoring() {
        handler.removeCallbacks(remoteApprovalTimeout)

        val hadPendingApproval = remoteApprovalPending
        remoteApprovalPending = false

        val manager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(APPROVAL_NOTIFICATION_ID)

        if (hadPendingApproval) {
            onRemoteViewerRequestExpired?.invoke()
        }

        val remote = remoteWebRtc
        remoteWebRtc = null
        remote?.stop()
        remoteStatus = "Remote monitoring stopped"
    }

    fun respondToRemoteViewer(approved: Boolean) {
        if (!remoteApprovalPending) return

        remoteApprovalPending = false
        handler.removeCallbacks(remoteApprovalTimeout)
        remoteWebRtc?.respondToViewerRequest(approved)
        showRunningNotification()
    }

    fun showRemoteViewerApprovalNotification() {
        if (!remoteApprovalPending) return

        val requestId = remoteApprovalRequestId

        fun approvalPendingIntent(action: String, requestCode: Int): PendingIntent {
            val intent = Intent(this, CctvService::class.java).apply {
                this.action = action
                putExtra(EXTRA_APPROVAL_REQUEST_ID, requestId)
            }

            intent.data = android.net.Uri.parse(
                "pocketcctv://remote-approval/$requestId/$action"
            )

            return PendingIntent.getService(
                this,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        val notification = NotificationCompat.Builder(this, APPROVAL_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("Remote viewer request")
            .setContentText("A browser is requesting access to your camera.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(true)
            .setTimeoutAfter(30_000L)
            .addAction(
                android.R.drawable.ic_menu_view,
                "Allow",
                approvalPendingIntent(ACTION_APPROVE_VIEWER, 1101)
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Deny",
                approvalPendingIntent(ACTION_DENY_VIEWER, 1102)
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Stop CCTV",
                stopServicePendingIntent()
            )
            .build()

        val manager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(APPROVAL_NOTIFICATION_ID, notification)
    }

    private val remoteApprovalTimeout = Runnable {
        if (remoteApprovalPending) {
            remoteApprovalPending = false
            remoteWebRtc?.respondToViewerRequest(false)
            showRunningNotification()
            onRemoteViewerRequestExpired?.invoke()
        }
    }

    private fun stopServicePendingIntent(): PendingIntent {
        val intent = Intent(this, CctvService::class.java).apply {
            action = ACTION_STOP
        }

        return PendingIntent.getService(
            this,
            1002,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildRunningNotification() =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("Pocket CCTV is running")
            .setContentText("Camera monitoring service is active")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Stop CCTV",
                stopServicePendingIntent()
            )
            .build()

    private fun showRunningNotification() {
        val manager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(APPROVAL_NOTIFICATION_ID)
        manager.notify(NOTIFICATION_ID, buildRunningNotification())
    }

    fun getRemoteStatus(): String = remoteStatus

    fun getRemoteRoomId(): String? = remoteWebRtc?.roomId

    private fun updateServerState() {
        cctvServer?.updateStatus(isRecording, isArmed)
    }

    private fun finishServiceStop() {
        if (serviceStopFinished) return
        serviceStopFinished = true

        stopRemoteMonitoring()

        try {
            cameraProvider?.unbindAll()
        } catch (_: Exception) {
        }

        val callback = onServiceStopped
        onServiceStopped = null
        callback?.invoke()

        stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() {
        isArmed = false
        stopRemoteMonitoring()
        handler.removeCallbacksAndMessages(null)

        try {
            activeRecording?.stop()
            stopHttpServer()
            cameraProvider?.unbindAll()
        } catch (_: Exception) {
        }

        cameraExecutor.shutdown()

        super.onDestroy()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        super.onStartCommand(intent, flags, startId)

        if (
            intent?.action == ACTION_APPROVE_VIEWER ||
            intent?.action == ACTION_DENY_VIEWER
        ) {
            val requestId = intent.getLongExtra(EXTRA_APPROVAL_REQUEST_ID, -1L)

            if (
                remoteApprovalPending &&
                requestId == remoteApprovalRequestId
            ) {
                respondToRemoteViewer(intent.action == ACTION_APPROVE_VIEWER)
            }

            return START_STICKY
        }

        if (intent?.action == ACTION_STOP) {
            isArmed = false
            stopRemoteMonitoring()
            stopAfterRecordingFinalizes = true
            handler.removeCallbacksAndMessages(null)
            previousFrame = null
            motionHits = 0

            stopHttpServer()

            val recording = activeRecording

            if (recording != null) {
                try {
                    recording.stop()
                } catch (_: Exception) {
                    activeRecording = null
                    isRecording = false
                    updateServerState()
                    finishServiceStop()
                }
            } else {
                finishServiceStop()
            }

            return START_NOT_STICKY
        }

        startForeground(NOTIFICATION_ID, buildRunningNotification())

        return START_STICKY
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Pocket CCTV Monitoring",
                NotificationManager.IMPORTANCE_LOW
            )

            val approvalChannel = NotificationChannel(
                APPROVAL_CHANNEL_ID,
                "Remote viewer approval",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Allow or deny remote camera viewing requests"
            }

            val manager =
                getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            manager.createNotificationChannel(channel)
            manager.createNotificationChannel(approvalChannel)
        }
    }
}

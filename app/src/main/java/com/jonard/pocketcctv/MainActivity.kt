
package com.jonard.pocketcctv

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.drawable.GradientDrawable
import android.graphics.Rect
import android.graphics.ImageFormat
import android.graphics.YuvImage
import android.os.SystemClock
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.core.Camera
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
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var statusText: TextView
    private lateinit var modeText: TextView
    private lateinit var armButton: Button
    private lateinit var zoomText: TextView
    private lateinit var focusText: TextView
    private lateinit var focusModeButton: Button
    private lateinit var nightModeButton: Button
    private lateinit var nightModeText: TextView
    private lateinit var cameraControlsPanel: LinearLayout
    private lateinit var cameraControlsToggleButton: Button
    private lateinit var zoomSeekBar: SeekBar
    private lateinit var focusSeekBar: SeekBar

    private lateinit var cameraExecutor: java.util.concurrent.ExecutorService

    private var cctvService: CctvService? = null
    private var serviceBound = false
    private var serviceStartRequested = false
    @Volatile private var activityResumed = false
    private var viewerApprovalDialog: AlertDialog? = null

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val localBinder = binder as? CctvService.LocalBinder ?: return
            val service = localBinder.getService()
            cctvService = service
            service.onRemoteViewerRequestExpired = {
                runOnUiThread {
                    viewerApprovalDialog?.dismiss()
                    viewerApprovalDialog = null
                }
            }
            service.onRemoteViewerRequest = {
                if (
                    activityResumed &&
                    !isFinishing &&
                    !isDestroyed
                ) {
                    viewerApprovalDialog?.dismiss()
                    viewerApprovalDialog = AlertDialog.Builder(this@MainActivity)
                        .setTitle("Remote viewer request")
                        .setMessage("A browser is requesting access to your Pocket-CCTV camera. Allow this connection?")
                        .setCancelable(false)
                        .setPositiveButton("Allow") { _, _ ->
                            viewerApprovalDialog = null
                            service.respondToRemoteViewer(true)
                        }
                        .setNegativeButton("Deny") { _, _ ->
                            viewerApprovalDialog = null
                            service.respondToRemoteViewer(false)
                        }
                        .create()
                        .also { it.show() }
                } else {
                    service.showRemoteViewerApprovalNotification()
                }
            }
            service.onServiceStopped = {
                runOnUiThread {
                    camera = null
                    videoCapture = null
                    refreshNightModeUi()
                    armButton.isEnabled = false
                    armButton.text = "STOPPED"
                    modeText.text = "MOTION DETECTION: DISARMED"
                    modeText.setTextColor(0xFFFFCC66.toInt())
                    statusText.text = "CCTV stopped • Close and reopen app to restart"
                    refreshServerUi()
                }
            }
            service.attachPreview(previewView.surfaceProvider)
            refreshServerUi()
            armButton.text = if (service.isArmed) "DISARM" else "ARM"
            modeText.text = if (service.isArmed) {
                "MOTION DETECTION: ARMED"
            } else {
                "MOTION DETECTION: DISARMED"
            }
            statusText.text = "Initializing camera service..."

            service.startServiceCamera { boundCamera, capture, error ->
                if (error != null || boundCamera == null || capture == null) {
                    camera = null
                    videoCapture = null
                    refreshNightModeUi()
                    statusText.text = "Camera error: ${error ?: "unknown"}"
                    armButton.isEnabled = false
                    return@startServiceCamera
                }

                camera = boundCamera
                videoCapture = capture
                configureZoom(boundCamera)
                configureManualFocus(boundCamera)
                refreshNightModeUi()
                statusText.text = "Camera ready • Standby"
                armButton.isEnabled = true
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            viewerApprovalDialog?.dismiss()
            viewerApprovalDialog = null
            cctvService?.onRemoteViewerRequest = null
            cctvService?.onRemoteViewerRequestExpired = null
            cctvService?.onServiceStopped = null
            cctvService = null
            camera = null
            videoCapture = null
            refreshNightModeUi()
            armButton.isEnabled = false
            statusText.text = "Camera service disconnected"
        }
    }

    private lateinit var serverStatusText: TextView
    private lateinit var serverPinText: TextView
    private lateinit var serverButton: Button
    private lateinit var monitorButton: Button

    @Volatile
    private var cctvServer: CctvHttpServer? = null

    @Volatile
    private var lastLiveFrameTime = 0L
    private var serverPin = ""

    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var camera: Camera? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var cameraPreview: Preview? = null

    @Volatile
    private var armed = false

    @Volatile
    private var lastMotionTime = 0L

    @Volatile
    private var motionHits = 0

    @Volatile
    private var previousFrame: IntArray? = null

    private var manualFocusSupported = false
    private var maxFocusDistance = 0f
    private var manualFocusEnabled = false
    private var nightModeEnabled = false
    private var nightModeSupported = false
    private var maxZoom = 1f

    private val handler = Handler(Looper.getMainLooper())

    private val nightModeUiRefreshRunnable = object : Runnable {
        override fun run() {
            refreshNightModeUi()
            handler.postDelayed(this, 1000L)
        }
    }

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
        private const val PIXEL_DIFFERENCE = 30
        private const val MOTION_THRESHOLD = 0.12
        private const val REQUIRED_HITS = 2
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        cameraExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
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

            else -> startAndBindService()
        }
    }

    private fun startAndBindService() {
        val serviceIntent = Intent(this, CctvService::class.java)

        try {
            if (!serviceStartRequested) {
                ContextCompat.startForegroundService(this, serviceIntent)
                serviceStartRequested = true
            }

            if (!serviceBound) {
                serviceBound = bindService(
                    serviceIntent,
                    serviceConnection,
                    BIND_AUTO_CREATE
                )
            }

            if (!serviceBound) {
                statusText.text = "Unable to bind camera service"
            }
        } catch (error: Exception) {
            statusText.text =
                "Service error: ${error.localizedMessage ?: "unknown"}"
            armButton.isEnabled = false
        }
    }

    override fun onStart() {
        super.onStart()
        cctvService?.attachPreview(
            if (previewView.visibility == View.VISIBLE) {
                previewView.surfaceProvider
            } else {
                null
            }
        )
        handler.removeCallbacks(nightModeUiRefreshRunnable)
        handler.post(nightModeUiRefreshRunnable)
    }

    override fun onStop() {
        handler.removeCallbacks(nightModeUiRefreshRunnable)
        cctvService?.attachPreview(null)
        super.onStop()
    }

    private fun roundedBackground(
        fillColor: Int,
        strokeColor: Int = Color.TRANSPARENT,
        radiusDp: Int = 16
    ): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != Color.TRANSPARENT) {
                setStroke(dp(1), strokeColor)
            }
        }
    }

    private fun styleCctvButton(button: Button, primary: Boolean = false) {
        button.background = roundedBackground(
            if (primary) Color.rgb(0, 191, 165)
            else Color.rgb(38, 50, 61),
            if (primary) Color.rgb(0, 191, 165)
            else Color.rgb(55, 70, 82),
            12
        )
        button.setTextColor(
            if (primary) Color.rgb(8, 25, 28)
            else Color.rgb(242, 245, 247)
        )
        button.isAllCaps = false
        button.textSize = 13f
        button.minHeight = dp(42)
        button.setPadding(dp(8), dp(6), dp(8), dp(6))
        button.stateListAnimator = null
    }

    private fun setCctvButtonIcon(
        button: Button,
        drawableId: Int,
        primary: Boolean = false
    ) {
        val icon = getDrawable(drawableId)?.mutate() ?: return
        icon.setTint(
            if (primary) Color.rgb(8, 25, 28)
            else Color.rgb(0, 191, 165)
        )
        button.setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null)
        button.compoundDrawablePadding = dp(7)
    }

    private fun styleCctvSeekBar(seekBar: SeekBar) {
        val teal = Color.rgb(0, 191, 165)
        seekBar.progressTintList = ColorStateList.valueOf(teal)
        seekBar.thumbTintList = ColorStateList.valueOf(teal)
        seekBar.progressBackgroundTintList =
            ColorStateList.valueOf(Color.rgb(65, 78, 88))
    }

    private fun styleCctvCard(view: View) {
        view.background = roundedBackground(
            Color.rgb(25, 35, 44),
            Color.rgb(48, 62, 73),
            18
        )
        view.setPadding(dp(10), dp(8), dp(10), dp(8))
    }

    private fun buildInterface() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF101820.toInt())
            setPadding(12, 8, 12, 8)
        }

        val title = TextView(this).apply {
            text = "POCKET CCTV"
            textSize = 22f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
        }

        root.addView(title, LinearLayout.LayoutParams.MATCH_PARENT, dp(42))

        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }

        cameraPreview?.setSurfaceProvider(previewView.surfaceProvider)

        root.addView(
            previewView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        previewView.setOnTouchListener { view, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                focusOnPoint(event.x, event.y)
                view.performClick()
            }
            true
        }

        cameraControlsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            styleCctvCard(this)
        }

        zoomText = createLabel("ZOOM: 1.0x")
        cameraControlsPanel.addView(zoomText)

        zoomSeekBar = SeekBar(this).apply {
            max = 10
            progress = 10
            isEnabled = false
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar?,
                    progress: Int,
                    fromUser: Boolean
                ) {
                    if (fromUser) {
                        val zoom = (progress.coerceAtLeast(10) / 10f)
                            .coerceAtMost(maxZoom)

                        camera?.cameraControl?.setZoomRatio(zoom)
                        zoomText.text = "ZOOM: %.1fx".format(zoom)
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        styleCctvSeekBar(zoomSeekBar)
        cameraControlsPanel.addView(zoomSeekBar)

        focusText = createLabel("FOCUS: AUTO")
        cameraControlsPanel.addView(focusText)

        focusModeButton = Button(this).apply {
            text = "SWITCH TO MANUAL FOCUS"
            isEnabled = false
            setOnClickListener { toggleFocusMode() }
            styleCctvButton(this)
        }
        cameraControlsPanel.addView(focusModeButton, LinearLayout.LayoutParams.MATCH_PARENT, dp(40))

        focusSeekBar = SeekBar(this).apply {
            max = 100
            progress = 0
            isEnabled = false

            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar?,
                    progress: Int,
                    fromUser: Boolean
                ) {
                    if (fromUser && manualFocusEnabled) {
                        applyManualFocus(progress)
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        styleCctvSeekBar(focusSeekBar)
        cameraControlsPanel.addView(focusSeekBar)

        nightModeText = createLabel("NIGHT MODE: OFF")

        nightModeButton = Button(this).apply {
            text = "NIGHT: OFF"
            textSize = 12f
            isAllCaps = false
            isEnabled = false
            setOnClickListener { toggleNightMode() }
            styleCctvButton(this, primary = true)
            setCctvButtonIcon(this, R.drawable.ic_night_mode, primary = true)
        }

        cameraControlsToggleButton = Button(this).apply {
            text = "HIDE CONTROLS"
            textSize = 12f
            isAllCaps = false
            setOnClickListener {
                val visible = cameraControlsPanel.visibility == View.VISIBLE
                cameraControlsPanel.visibility =
                    if (visible) View.GONE else View.VISIBLE
                text = if (visible) {
                    "SHOW CONTROLS"
                } else {
                    "HIDE CONTROLS"
                }
            }
            styleCctvButton(this)
            setCctvButtonIcon(this, R.drawable.ic_controls)
        }

        val topButtonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(3), 0, dp(5))
        }

        topButtonRow.addView(
            nightModeButton,
            LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                setMargins(2, 0, 2, 0)
            }
        )
        topButtonRow.addView(
            cameraControlsToggleButton,
            LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                setMargins(2, 0, 2, 0)
            }
        )
        root.addView(topButtonRow)
        root.addView(cameraControlsPanel)

        val motionStatusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            styleCctvCard(this)
        }

        modeText = createLabel("MOTION DETECTION: DISARMED")
        motionStatusCard.addView(modeText, LinearLayout.LayoutParams.MATCH_PARENT, dp(32))

        statusText = createLabel("Camera starting...")
        motionStatusCard.addView(statusText, LinearLayout.LayoutParams.MATCH_PARENT, dp(32))

        root.addView(
            motionStatusCard,
            LinearLayout.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )

        armButton = Button(this).apply {
            text = "ARM CCTV"
            textSize = 11f
            isAllCaps = false
            isEnabled = false
            setOnClickListener { toggleArmed() }
            styleCctvButton(this, primary = true)
            setCctvButtonIcon(this, R.drawable.ic_shield_check, primary = true)
        }

        val videosButton = Button(this).apply {
            text = "VIDEOS"
            textSize = 11f
            isAllCaps = false
            setOnClickListener { showRecordings() }
            styleCctvButton(this)
            setCctvButtonIcon(this, R.drawable.ic_recordings)
        }

        monitorButton = Button(this).apply {
            text = "HIDE"
            textSize = 11f
            isAllCaps = false
            setOnClickListener {
                val hidden = previewView.visibility == View.VISIBLE

                if (hidden) {
                    previewView.visibility = View.GONE
                    cctvService?.attachPreview(null)
                    text = "SHOW"
                } else {
                    previewView.visibility = View.VISIBLE
                    cctvService?.attachPreview(previewView.surfaceProvider)
                    text = "HIDE"
                }
            }
            styleCctvButton(this)
            setCctvButtonIcon(this, R.drawable.ic_monitor)
        }

        val actionButtonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        actionButtonRow.addView(
            armButton,
            LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                setMargins(2, 0, 2, 0)
            }
        )
        actionButtonRow.addView(
            videosButton,
            LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                setMargins(2, 0, 2, 0)
            }
        )
        actionButtonRow.addView(
            monitorButton,
            LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                setMargins(2, 0, 2, 0)
            }
        )
        root.addView(actionButtonRow)

        val currentServer = cctvServer
        val currentIp = currentServer?.localIpAddress()

        val serverCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            styleCctvCard(this)
        }

        serverStatusText = createLabel(
            if (currentServer != null) {
                "SERVER: RUNNING • $currentIp:${CctvHttpServer.PORT}"
            } else {
                "SERVER: STOPPED"
            }
        )
        serverCard.addView(serverStatusText, LinearLayout.LayoutParams.MATCH_PARENT, dp(34))

        serverPinText = createLabel(
            if (currentServer != null) "Viewer PIN: $serverPin"
            else "Server PIN: Not generated"
        )
        serverCard.addView(serverPinText, LinearLayout.LayoutParams.MATCH_PARENT, dp(30))

        serverButton = Button(this).apply {
            text = if (currentServer != null) "STOP SERVER" else "START SERVER"
            setOnClickListener { toggleServer() }
            styleCctvButton(this, primary = currentServer == null)
        }
        serverCard.addView(serverButton, LinearLayout.LayoutParams.MATCH_PARENT, dp(44))

        root.addView(
            serverCard,
            LinearLayout.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )

        setContentView(root)
    }

    private fun toggleServer() {
        val service = cctvService ?: run {
            Toast.makeText(this, "Camera service is not ready", Toast.LENGTH_SHORT).show()
            return
        }

        try {
            if (service.getServerUrl() != null) {
                service.stopHttpServer()
                refreshServerUi()
                return
            }

            val url = service.startHttpServer()
            val pin = service.getServerPin()

            refreshServerUi()

            Toast.makeText(
                this,
                "Server started: $url",
                Toast.LENGTH_LONG
            ).show()

        } catch (error: Exception) {
            serverStatusText.text =
                "SERVER ERROR: ${error.localizedMessage ?: "unknown"}"
            serverButton.text = "START SERVER"
        }
    }

    private fun stopCctvServer() {
        cctvService?.stopHttpServer()
        refreshServerUi()
    }

    private fun refreshServerUi() {
        val service = cctvService
        val url = service?.getServerUrl()

        if (url != null) {
            serverStatusText.text = "SERVER: RUNNING • ${url.removePrefix("http://")}"
            serverPinText.text = "Viewer PIN: ${service.getServerPin()}"
            serverButton.text = "STOP SERVER"
        } else {
            serverStatusText.text = "SERVER: STOPPED"
            serverPinText.text = "Server PIN: Not active"
            serverButton.text = "START SERVER"
        }
    }

    private fun updateServerState() {
        refreshServerUi()
    }

    private fun createLabel(value: String): TextView {
        return TextView(this).apply {
            text = value
            textSize = 13f
            setTextColor(Color.rgb(220, 232, 236))
            gravity = Gravity.CENTER
        }
    }

    private fun startCamera() {
        statusText.text = "Initializing camera..."

        armButton.isEnabled = false
        zoomSeekBar.isEnabled = false
        focusModeButton.isEnabled = false

        val providerFuture = ProcessCameraProvider.getInstance(this)

        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                cameraProvider = provider

                val preview = Preview.Builder()
                    .build()
                    .also {
                        it.setSurfaceProvider(previewView.surfaceProvider)
                    }

                cameraPreview = preview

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

                configureZoom(boundCamera)
                configureManualFocus(boundCamera)

                statusText.text = "Camera ready • Standby"
                armButton.isEnabled = true

            } catch (error: Exception) {
                statusText.text =
                    "Camera error: ${error.localizedMessage ?: "unknown"}"
                armButton.isEnabled = false
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun configureZoom(boundCamera: Camera) {
        val state = boundCamera.cameraInfo.zoomState.value

        maxZoom = state?.maxZoomRatio ?: 1f
        val minZoom = state?.minZoomRatio ?: 1f

        zoomSeekBar.max = (maxZoom * 10).toInt().coerceAtLeast(10)
        zoomSeekBar.progress = (minZoom * 10).toInt().coerceAtLeast(10)
        zoomSeekBar.isEnabled = maxZoom > minZoom

        zoomText.text = "ZOOM: %.1fx / %.1fx".format(minZoom, maxZoom)

        boundCamera.cameraControl.setZoomRatio(minZoom)
    }

    private fun refreshNightModeUi() {
        val info = cctvService?.cameraControlInfo()

        if (info == null) {
            nightModeSupported = false
            nightModeEnabled = false
            nightModeText.text = "NIGHT MODE: WAITING FOR CAMERA"
            nightModeButton.text = "NIGHT: WAIT"
            nightModeButton.isEnabled = false
            return
        }

        val available = info.optBoolean("available", false)
        nightModeSupported = info.optBoolean("nightModeSupported", false)
        nightModeEnabled = info.optBoolean("nightModeEnabled", false)

        nightModeText.text = when {
            !available -> "NIGHT MODE: WAITING FOR CAMERA"
            !nightModeSupported -> "NIGHT MODE: NOT SUPPORTED"
            nightModeEnabled -> "NIGHT MODE: ON"
            else -> "NIGHT MODE: OFF"
        }

        nightModeButton.text = when {
            !available -> "NIGHT: WAIT"
            !nightModeSupported -> "NIGHT: N/A"
            nightModeEnabled -> "NIGHT: ON"
            else -> "NIGHT: OFF"
        }

        nightModeButton.isEnabled = available && nightModeSupported
    }

    private fun toggleNightMode() {
        val service = cctvService

        if (service == null) {
            statusText.text = "Camera service is not connected"
            refreshNightModeUi()
            return
        }

        val info = service.cameraControlInfo()
        if (!info.optBoolean("available", false)) {
            statusText.text = "Camera is not ready"
            refreshNightModeUi()
            return
        }

        if (!info.optBoolean("nightModeSupported", false)) {
            statusText.text = "Night Mode is not supported by this camera"
            refreshNightModeUi()
            return
        }

        val enabled = !info.optBoolean("nightModeEnabled", false)
        nightModeButton.isEnabled = false

        if (!service.setNightMode(enabled)) {
            statusText.text = "Unable to change Night Mode"
            refreshNightModeUi()
            return
        }

        refreshNightModeUi()
        statusText.text = if (enabled) {
            "Night Mode enabled"
        } else {
            "Night Mode disabled • Normal exposure"
        }
    }

    private fun configureManualFocus(boundCamera: Camera) {
        try {
            val cameraInfo = Camera2CameraInfo.from(boundCamera.cameraInfo)

            val distance = cameraInfo.getCameraCharacteristic(
                CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE
            )

            maxFocusDistance = distance ?: 0f
            manualFocusSupported = maxFocusDistance > 0f

            focusModeButton.isEnabled = manualFocusSupported
            focusSeekBar.isEnabled = false

            if (manualFocusSupported) {
                focusText.text = "FOCUS: AUTO • MANUAL AVAILABLE"
                focusModeButton.text = "SWITCH TO MANUAL FOCUS"
            } else {
                focusText.text = "FOCUS: AUTO • MANUAL NOT SUPPORTED"
                focusModeButton.text = "MANUAL FOCUS UNAVAILABLE"
            }
        } catch (_: Exception) {
            manualFocusSupported = false
            focusModeButton.isEnabled = false
            focusSeekBar.isEnabled = false
            focusText.text = "FOCUS: AUTO"
        }
    }

    private fun toggleFocusMode() {
        if (!manualFocusSupported || camera == null) return

        manualFocusEnabled = !manualFocusEnabled

        if (manualFocusEnabled) {
            focusModeButton.text = "SWITCH TO AUTOFOCUS"
            focusSeekBar.isEnabled = true
            focusText.text = "FOCUS: MANUAL"
            applyManualFocus(focusSeekBar.progress)
        } else {
            focusModeButton.text = "SWITCH TO MANUAL FOCUS"
            focusSeekBar.isEnabled = false
            focusText.text = "FOCUS: AUTO"

            try {
                val options = CaptureRequestOptions.Builder()
                    .setCaptureRequestOption(
                        CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                    )
                    .build()

                Camera2CameraControl.from(
                    camera!!.cameraControl
                ).setCaptureRequestOptions(options)
            } catch (_: Exception) {
                statusText.text = "Autofocus request failed"
            }
        }
    }

    private fun applyManualFocus(progress: Int) {
        val boundCamera = camera ?: return
        if (!manualFocusSupported) return

        // 0 = infinity, 100 = nearest supported focus distance
        val distance = maxFocusDistance * (progress / 100f)

        try {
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
                boundCamera.cameraControl
            ).setCaptureRequestOptions(options)

            focusText.text = "MANUAL FOCUS: $progress%"

        } catch (_: Exception) {
            statusText.text = "Manual focus request failed"
        }
    }

    private fun focusOnPoint(x: Float, y: Float) {
        val boundCamera = camera ?: return

        if (manualFocusEnabled) {
            Toast.makeText(
                this,
                "Switch to autofocus to use tap-to-focus",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        try {
            val factory: MeteringPointFactory =
                previewView.meteringPointFactory

            val point = factory.createPoint(x, y)

            val action = FocusMeteringAction.Builder(
                point,
                FocusMeteringAction.FLAG_AF or
                    FocusMeteringAction.FLAG_AE
            )
                .setAutoCancelDuration(3, TimeUnit.SECONDS)
                .build()

            boundCamera.cameraControl.startFocusAndMetering(action)

            statusText.text = "Tap-to-focus requested"

        } catch (_: Exception) {
            statusText.text = "Tap-to-focus unavailable"
        }
    }

    private fun toggleArmed() {
        val service = cctvService ?: return

        if (camera == null || videoCapture == null) return

        val enable = !service.isArmed
        service.setArmed(enable)

        if (enable) {
            armButton.text = "DISARM"
            modeText.text = "MOTION DETECTION: ARMED"
            modeText.setTextColor(0xFF66FF99.toInt())
            statusText.text = service.statusMessage
        } else {
            armButton.text = "ARM"
            modeText.text = "MOTION DETECTION: DISARMED"
            modeText.setTextColor(0xFFFFCC66.toInt())
            statusText.text = service.statusMessage
        }

        refreshServerUi()
    }

    private fun publishLiveFrame(image: ImageProxy) {
        val server = cctvServer ?: return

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
            ) {
                return
            }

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
                    kotlin.math.abs(
                        currentFrame[i] - previous[i]
                    ) > PIXEL_DIFFERENCE
                ) {
                    changedPixels++
                }
            }

            val ratio = changedPixels.toDouble() / indexOut.toDouble()

            if (ratio >= MOTION_THRESHOLD) {
                motionHits++

                if (motionHits >= REQUIRED_HITS) {
                    motionHits = 0

                    runOnUiThread {
                        if (armed) onMotionDetected()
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
        if (!armed) return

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
            statusText.text = "Cannot create CCTV folder"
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
                            statusText.text =
                                "● MOTION DETECTED • RECORDING"
                            updateServerState()
                        }

                        is VideoRecordEvent.Finalize -> {
                            activeRecording = null
                            updateServerState()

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

        val heading = createLabel("CCTV RECORDINGS (${videos.size})")
        heading.textSize = 20f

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
            val empty = createLabel("No recordings yet.")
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

        val title = createLabel(file.name)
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
                startAndBindService()
            } else {
                statusText.text = "Camera and storage permissions required"
                armButton.isEnabled = false
            }
        }
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
    }

    override fun onPause() {
        activityResumed = false
        viewerApprovalDialog?.let { dialog ->
            viewerApprovalDialog = null
            dialog.dismiss()
            cctvService?.showRemoteViewerApprovalNotification()
        }
        super.onPause()
    }

    override fun onDestroy() {
        if (serviceBound) {
            cctvService?.attachPreview(null)
            unbindService(serviceConnection)
            serviceBound = false
        }

        viewerApprovalDialog?.dismiss()
        viewerApprovalDialog = null
        cctvService?.onRemoteViewerRequest = null
        cctvService?.onRemoteViewerRequestExpired = null
        cctvService?.onServiceStopped = null
        cctvService = null
        cameraExecutor.shutdown()
        super.onDestroy()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}

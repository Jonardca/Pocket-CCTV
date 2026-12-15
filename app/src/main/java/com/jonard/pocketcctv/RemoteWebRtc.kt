package com.jonard.pocketcctv

import android.content.Context
import android.graphics.ImageFormat
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.JavaI420Buffer
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class RemoteWebRtc(
    context: Context,
    private val onStatus: (String) -> Unit,
    private val onViewerRequest: () -> Unit
) {
    companion object {
        private const val WORKER =
            "wss://pocketcctv-signaling.jonardresurreccion5.workers.dev"

        private const val PREFS = "pocket_cctv_remote"
        private const val ROOM_KEY = "room_id"

        private val initialized = AtomicBoolean(false)

        private fun getRoomId(context: Context): String {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val existing = prefs.getString(ROOM_KEY, null)

            if (!existing.isNullOrBlank()) return existing

            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)

            val id = android.util.Base64.encodeToString(
                bytes,
                android.util.Base64.URL_SAFE or
                    android.util.Base64.NO_WRAP or
                    android.util.Base64.NO_PADDING
            )

            prefs.edit().putString(ROOM_KEY, id).apply()
            return id
        }
    }

    private val appContext = context.applicationContext
    val roomId: String = getRoomId(appContext)

    private val lock = Any()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private var socket: WebSocket? = null
    private var factory: PeerConnectionFactory? = null
    private var egl: EglBase? = null
    private var source: VideoSource? = null
    private var track: VideoTrack? = null
    private var peer: PeerConnection? = null
    private var capturerStarted = false
    private var remoteDescriptionSet = false

    private val pendingIce = mutableListOf<IceCandidate>()

    @Volatile
    private var approvalPending = false

    @Volatile
    private var running = false

    @Volatile
    private var viewerConnected = false

    @Volatile
    private var lastFrameTime = 0L

    fun isRunning(): Boolean = running

    fun hasViewer(): Boolean = viewerConnected

    fun start() {
        synchronized(lock) {
            if (running) return
            running = true
        }

        try {
            initializeWebRtc()

            val request = Request.Builder()
                .url("$WORKER/signal/$roomId?role=device")
                .build()

            socket = httpClient.newWebSocket(
                request,
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        if (!running) {
                            webSocket.close(1000, "Stopped")
                            return
                        }
                        onStatus("Waiting for remote viewer")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        handleSignal(text)
                    }

                    override fun onClosed(
                        webSocket: WebSocket,
                        code: Int,
                        reason: String
                    ) {
                        approvalPending = false
                        viewerConnected = false
                        closePeer()
                        if (running) onStatus("Signaling disconnected")
                    }

                    override fun onFailure(
                        webSocket: WebSocket,
                        error: Throwable,
                        response: Response?
                    ) {
                        approvalPending = false
                        viewerConnected = false
                        closePeer()
                        if (running) {
                            onStatus("Connection error: ${error.message ?: "network"}")
                        }
                    }
                }
            )
        } catch (error: Exception) {
            stop()
            onStatus("WebRTC start failed: ${error.message}")
        }
    }

    private fun initializeWebRtc() {
        if (initialized.compareAndSet(false, true)) {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions
                    .builder(appContext)
                    .createInitializationOptions()
            )
        }

        egl = EglBase.create()

        val encoder = DefaultVideoEncoderFactory(
            egl!!.eglBaseContext,
            true,
            true
        )

        val decoder = DefaultVideoDecoderFactory(egl!!.eglBaseContext)

        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoder)
            .setVideoDecoderFactory(decoder)
            .createPeerConnectionFactory()

        source = factory!!.createVideoSource(false)
        source!!.capturerObserver.onCapturerStarted(true)
        capturerStarted = true
        track = factory!!.createVideoTrack("pocket-cctv-video", source)
        track!!.setEnabled(true)
    }

    private fun handleSignal(message: String) {
        try {
            val json = JSONObject(message)

            when (json.optString("type")) {
                "viewer-request" -> {
                    approvalPending = true
                    viewerConnected = false
                    onStatus("Remote viewer requesting access")
                    onViewerRequest()
                }
                "peer-left" -> {
                    approvalPending = false
                    viewerConnected = false
                    closePeer()
                    onStatus("Viewer disconnected")
                }

                "offer" -> {
                    if (!viewerConnected) return
                    val sdp = json.optString("sdp")
                    if (sdp.isNotBlank()) handleOffer(sdp)
                }

                "ice" -> {
                    if (!viewerConnected) return
                    val candidateJson = json.optJSONObject("candidate")
                        ?: return

                    val candidate = IceCandidate(
                        candidateJson.optString("sdpMid"),
                        candidateJson.optInt("sdpMLineIndex"),
                        candidateJson.optString("candidate")
                    )

                    synchronized(lock) {
                        val currentPeer = peer
                        if (currentPeer == null || !remoteDescriptionSet) {
                            pendingIce.add(candidate)
                        } else {
                            currentPeer.addIceCandidate(candidate)
                        }
                    }
                }
            }
        } catch (error: Exception) {
            onStatus("Signaling message error: ${error.message}")
        }
    }

    private fun handleOffer(sdp: String) {
        closePeer()

        val iceServers = listOf(
            PeerConnection.IceServer.builder(
                "stun:stun.l.google.com:19302"
            ).createIceServer()
        )

        val configuration = PeerConnection.RTCConfiguration(iceServers)

        val observer = object : PeerConnection.Observer {
            override fun onSignalingChange(
                state: PeerConnection.SignalingState
            ) {}

            override fun onIceConnectionChange(
                state: PeerConnection.IceConnectionState
            ) {
                when (state) {
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED ->
                        onStatus("Remote video connected")

                    PeerConnection.IceConnectionState.FAILED ->
                        onStatus("WebRTC failed; TURN may be required")

                    PeerConnection.IceConnectionState.DISCONNECTED ->
                        onStatus("Remote video disconnected")

                    PeerConnection.IceConnectionState.CHECKING ->
                        onStatus("Connecting remote video")

                    else -> {}
                }
            }

            override fun onIceConnectionReceivingChange(receiving: Boolean) {}

            override fun onIceGatheringChange(
                state: PeerConnection.IceGatheringState
            ) {}

            override fun onIceCandidate(candidate: IceCandidate) {
                sendSignal(
                    JSONObject()
                        .put("type", "ice")
                        .put(
                            "candidate",
                            JSONObject()
                                .put("sdpMid", candidate.sdpMid)
                                .put("sdpMLineIndex", candidate.sdpMLineIndex)
                                .put("candidate", candidate.sdp)
                        )
                )
            }

            override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) {}

            override fun onAddStream(stream: org.webrtc.MediaStream) {}

            override fun onRemoveStream(stream: org.webrtc.MediaStream) {}

            override fun onDataChannel(channel: org.webrtc.DataChannel) {}

            override fun onRenegotiationNeeded() {}
        }

        val newPeer = factory?.createPeerConnection(configuration, observer)
            ?: run {
                onStatus("Cannot create peer connection")
                return
            }

        synchronized(lock) {
            peer = newPeer
            remoteDescriptionSet = false
            pendingIce.clear()
        }

        val videoTrack = track
        if (videoTrack != null) {
            newPeer.addTrack(videoTrack, listOf("cctv-stream"))
        }

        val offer = SessionDescription(
            SessionDescription.Type.OFFER,
            sdp
        )

        newPeer.setRemoteDescription(
            object : SdpObserver {
                override fun onCreateSuccess(description: SessionDescription) {}

                override fun onSetSuccess() {
                    val queuedCandidates = synchronized(lock) {
                        if (peer === newPeer) {
                            remoteDescriptionSet = true
                            pendingIce.toList().also { pendingIce.clear() }
                        } else {
                            emptyList()
                        }
                    }

                    queuedCandidates.forEach { newPeer.addIceCandidate(it) }

                    newPeer.createAnswer(
                        object : SdpObserver {
                            override fun onCreateSuccess(
                                answer: SessionDescription
                            ) {
                                newPeer.setLocalDescription(
                                    object : SdpObserver {
                                        override fun onCreateSuccess(
                                            description: SessionDescription
                                        ) {}

                                        override fun onSetSuccess() {
                                            sendSignal(
                                                JSONObject()
                                                    .put("type", "answer")
                                                    .put("sdp", answer.description)
                                            )
                                        }

                                        override fun onCreateFailure(error: String) {}
                                        override fun onSetFailure(error: String) {
                                            onStatus("Answer setup failed: $error")
                                        }
                                    },
                                    answer
                                )
                            }

                            override fun onSetSuccess() {}

                            override fun onCreateFailure(error: String) {
                                onStatus("Answer creation failed: $error")
                            }

                            override fun onSetFailure(error: String) {}
                        },
                        org.webrtc.MediaConstraints()
                    )
                }

                override fun onCreateFailure(error: String) {}

                override fun onSetFailure(error: String) {
                    onStatus("Offer setup failed: $error")
                }
            },
            offer
        )
    }

    fun respondToViewerRequest(approved: Boolean) {
        if (!running || !approvalPending) return

        approvalPending = false

        sendSignal(
            JSONObject()
                .put("type", "approval")
                .put("approved", approved)
        )

        viewerConnected = approved

        if (approved) {
            onStatus("Viewer approved; waiting for video")
        } else {
            closePeer()
            onStatus("Remote viewer denied")
        }
    }

    private fun sendSignal(json: JSONObject) {
        val currentSocket = socket
        if (running && currentSocket != null) {
            currentSocket.send(json.toString())
        }
    }

    fun pushFrame(image: ImageProxy) {
        if (!running || !viewerConnected || peer == null || source == null) return
        if (image.format != ImageFormat.YUV_420_888) return

        val now = SystemClock.elapsedRealtime()
        if (now - lastFrameTime < 100L) return
        lastFrameTime = now

        val width = image.width
        val height = image.height

        if (width <= 0 || height <= 0 || width % 2 != 0 || height % 2 != 0) {
            return
        }

        val planes = image.planes
        if (planes.size < 3) return

        val buffer = JavaI420Buffer.allocate(width, height)
        var frame: VideoFrame? = null

        try {
            val yPlane = planes[0]
            val uPlane = planes[1]
            val vPlane = planes[2]

            val yData = buffer.dataY
            val uData = buffer.dataU
            val vData = buffer.dataV

            for (row in 0 until height) {
                for (col in 0 until width) {
                    val index = row * yPlane.rowStride + col * yPlane.pixelStride
                    yData.put(row * buffer.strideY + col, yPlane.buffer.get(index))
                }
            }

            for (row in 0 until height / 2) {
                for (col in 0 until width / 2) {
                    val uIndex = row * uPlane.rowStride + col * uPlane.pixelStride
                    val vIndex = row * vPlane.rowStride + col * vPlane.pixelStride

                    uData.put(row * buffer.strideU + col, uPlane.buffer.get(uIndex))
                    vData.put(row * buffer.strideV + col, vPlane.buffer.get(vIndex))
                }
            }

            val capturedFrame = VideoFrame(
                buffer,
                image.imageInfo.rotationDegrees,
                System.nanoTime()
            )
            frame = capturedFrame

            source?.capturerObserver?.onFrameCaptured(capturedFrame)
        } catch (error: Exception) {
            onStatus("Video frame error: ${error.message}")
        } finally {
            if (frame != null) {
                frame.release()
            } else {
                buffer.release()
            }
        }
    }

    private fun closePeer() {
        synchronized(lock) {
            try {
                peer?.close()
                peer?.dispose()
            } catch (_: Exception) {
            }
            peer = null
            remoteDescriptionSet = false
            pendingIce.clear()
        }
    }

    fun stop() {
        running = false
        viewerConnected = false
        approvalPending = false

        try {
            socket?.close(1000, "Device stopped")
        } catch (_: Exception) {
        }
        socket = null

        closePeer()

        try {
            if (capturerStarted) {
                source?.capturerObserver?.onCapturerStopped()
            }
        } catch (_: Exception) {
        }
        capturerStarted = false

        try {
            track?.dispose()
        } catch (_: Exception) {
        }

        try {
            source?.dispose()
        } catch (_: Exception) {
        }

        try {
            factory?.dispose()
        } catch (_: Exception) {
        }

        try {
            egl?.release()
        } catch (_: Exception) {
        }

        track = null
        source = null
        factory = null
        egl = null

        onStatus("Remote monitoring stopped")
    }
}

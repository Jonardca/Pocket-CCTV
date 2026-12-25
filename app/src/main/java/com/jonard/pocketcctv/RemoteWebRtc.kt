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
import org.webrtc.DataChannel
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
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class RemoteWebRtc(
    context: Context,
    private val cctvHttpServer: CctvHttpServer,
    private val onStatus: (String) -> Unit,
    private val onViewerRequest: () -> Unit
) {
    companion object {
        private const val WORKER =
            "wss://pocketcctv-signaling.jonardresurreccion5.workers.dev"

        private const val PREFS = "pocket_cctv_remote"
        private const val ROOM_KEY = "room_id"

        private val initialized = AtomicBoolean(false)

        private val httpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()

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

    private var socket: WebSocket? = null
    private var connectionToken: Any? = null
    private var factory: PeerConnectionFactory? = null
    private var egl: EglBase? = null
    private var source: VideoSource? = null
    private var track: VideoTrack? = null
    private var peer: PeerConnection? = null

    @Volatile
    private var dataChannel: DataChannel? = null

    private val rpcExecutor = Executors.newSingleThreadExecutor()
    private val recordingExecutor = Executors.newSingleThreadExecutor()
    private val reconnectExecutor = Executors.newSingleThreadScheduledExecutor()
    private var reconnectFuture: ScheduledFuture<*>? = null
    private var reconnectAttempt = 0
    private var approvalAckFuture: ScheduledFuture<*>? = null
    private var approvalAckToken: Any? = null

    @Volatile
    private var awaitingApprovalResult = false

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
            connectSignaling()
        } catch (error: Exception) {
            stop()
            onStatus("WebRTC start failed: ${error.message}")
        }
    }

    private fun connectSignaling() {
        val token = Any()
        synchronized(lock) {
            if (!running || socket != null || connectionToken != null) return
            connectionToken = token
        }

        try {
            val request = Request.Builder()
                .url("$WORKER/signal/$roomId?role=device")
                .build()

            val newSocket = httpClient.newWebSocket(
                request,
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        val accepted = synchronized(lock) {
                            if (!running || connectionToken !== token ||
                                (socket != null && socket !== webSocket)
                            ) {
                                false
                            } else {
                                socket = webSocket
                                connectionToken = null
                                reconnectAttempt = 0
                                reconnectFuture?.cancel(false)
                                reconnectFuture = null
                                true
                            }
                        }

                        if (!accepted) {
                            webSocket.close(1000, "Stopped or replaced")
                            return
                        }
                        onStatus("Waiting for remote viewer")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val current = synchronized(lock) {
                            running && socket === webSocket
                        }
                        if (current) handleSignal(text)
                    }

                    override fun onClosed(
                        webSocket: WebSocket,
                        code: Int,
                        reason: String
                    ) {
                        handleSignalingDisconnect(
                            webSocket, token, "Signaling disconnected"
                        )
                    }

                    override fun onFailure(
                        webSocket: WebSocket,
                        error: Throwable,
                        response: Response?
                    ) {
                        handleSignalingDisconnect(
                            webSocket,
                            token,
                            "Connection error: ${error.message ?: "network"}"
                        )
                    }
                }
            )

            synchronized(lock) {
                if (running && connectionToken === token && socket == null) {
                    socket = newSocket
                } else if (socket !== newSocket) {
                    newSocket.cancel()
                }
            }
        } catch (error: Exception) {
            handleSignalingSetupFailure(error, token)
        }
    }

    private fun handleSignalingDisconnect(
        failedSocket: WebSocket,
        token: Any,
        message: String
    ) {
        val delays = longArrayOf(1, 2, 4, 8, 16, 30)
        var retryDelay = 0L

        synchronized(lock) {
            if (!running ||
                (socket !== failedSocket && connectionToken !== token)
            ) return

            if (socket === failedSocket) socket = null
            if (connectionToken === token) connectionToken = null

            approvalPending = false
            clearApprovalAckTimeout()
            viewerConnected = false
            closePeer()

            retryDelay = delays[
                reconnectAttempt.coerceAtMost(delays.lastIndex)
            ]
            reconnectAttempt = (reconnectAttempt + 1)
                .coerceAtMost(delays.lastIndex)

            reconnectFuture?.cancel(false)
            reconnectFuture = reconnectExecutor.schedule({
                val shouldReconnect = synchronized(lock) {
                    reconnectFuture = null
                    running && socket == null && connectionToken == null
                }
                if (shouldReconnect) connectSignaling()
            }, retryDelay, TimeUnit.SECONDS)
        }

        onStatus("$message; retrying in ${retryDelay}s")
    }

    private fun handleSignalingSetupFailure(error: Exception, token: Any) {
        val delays = longArrayOf(1, 2, 4, 8, 16, 30)
        var retryDelay = 0L

        synchronized(lock) {
            if (!running || connectionToken !== token) return
            connectionToken = null
            if (socket != null) return

            retryDelay = delays[
                reconnectAttempt.coerceAtMost(delays.lastIndex)
            ]
            reconnectAttempt = (reconnectAttempt + 1)
                .coerceAtMost(delays.lastIndex)

            reconnectFuture?.cancel(false)
            reconnectFuture = reconnectExecutor.schedule({
                val shouldReconnect = synchronized(lock) {
                    reconnectFuture = null
                    running && socket == null && connectionToken == null
                }
                if (shouldReconnect) connectSignaling()
            }, retryDelay, TimeUnit.SECONDS)
        }

        onStatus(
            "Signaling reconnect error: ${error.message ?: "network"}; " +
                "retrying in ${retryDelay}s"
        )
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
                    synchronized(lock) {
                        if (!running) return
                        clearApprovalAckTimeout()
                        approvalPending = true
                        viewerConnected = false
                    }
                    onStatus("Remote viewer requesting access")
                    onViewerRequest()
                }
                "approval-result" -> {
                    val approved = json.optBoolean("approved", false)
                    val accepted = synchronized(lock) {
                        if (!running || !awaitingApprovalResult ||
                            approvalAckToken == null
                        ) {
                            false
                        } else {
                            clearApprovalAckTimeout()
                            viewerConnected = approved
                            if (!approved) closePeer()
                            true
                        }
                    }
                    if (!accepted) return

                    if (approved) {
                        onStatus("Viewer approved; waiting for video")
                    } else {
                        onStatus("Remote viewer denied")
                    }
                }
                "peer-left" -> {
                    synchronized(lock) {
                        if (!running) return
                        approvalPending = false
                        clearApprovalAckTimeout()
                        viewerConnected = false
                        closePeer()
                    }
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

    private fun isCurrentPeer(expectedPeer: PeerConnection): Boolean {
        return synchronized(lock) {
            running && peer === expectedPeer
        }
    }

    private fun sendPeerSignal(
        expectedPeer: PeerConnection,
        json: JSONObject
    ): Boolean {
        return synchronized(lock) {
            if (!running || peer !== expectedPeer) {
                false
            } else {
                try {
                    socket?.send(json.toString()) ?: false
                } catch (_: Exception) {
                    false
                }
            }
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

        val peerReference = AtomicReference<PeerConnection?>()

        val observer = object : PeerConnection.Observer {
            override fun onSignalingChange(
                state: PeerConnection.SignalingState
            ) {}

            override fun onIceConnectionChange(
                state: PeerConnection.IceConnectionState
            ) {
                val expectedPeer = peerReference.get() ?: return
                if (!isCurrentPeer(expectedPeer)) return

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
                val expectedPeer = peerReference.get() ?: return
                sendPeerSignal(
                    expectedPeer,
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

            override fun onDataChannel(channel: DataChannel) {
                val expectedPeer = peerReference.get() ?: return
                attachDataChannel(channel, expectedPeer)
            }

            override fun onRenegotiationNeeded() {}
        }

        val newPeer = synchronized(lock) {
            if (!running) {
                return
            }

            val created = factory?.createPeerConnection(configuration, observer)

            if (created != null) {
                peer = created
                peerReference.set(created)
                remoteDescriptionSet = false
                pendingIce.clear()
            }

            created
        }

        if (newPeer == null) {
            onStatus("Cannot create peer connection")
            return
        }

        val setupStarted = synchronized(lock) {
            if (!running || peer !== newPeer) {
                false
            } else {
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
                            synchronized(lock) {
                                if (!running || peer !== newPeer) return

                                remoteDescriptionSet = true
                                val queuedCandidates = pendingIce.toList()
                                pendingIce.clear()

                                queuedCandidates.forEach {
                                    newPeer.addIceCandidate(it)
                                }

                                newPeer.createAnswer(
                                    object : SdpObserver {
                                        override fun onCreateSuccess(
                                            answer: SessionDescription
                                        ) {
                                            synchronized(lock) {
                                                if (!running || peer !== newPeer) return

                                                newPeer.setLocalDescription(
                                                    object : SdpObserver {
                                                        override fun onCreateSuccess(
                                                            description: SessionDescription
                                                        ) {}

                                                        override fun onSetSuccess() {
                                                            sendPeerSignal(
                                                                newPeer,
                                                                JSONObject()
                                                                    .put("type", "answer")
                                                                    .put("sdp", answer.description)
                                                            )
                                                        }

                                                        override fun onCreateFailure(error: String) {}

                                                        override fun onSetFailure(error: String) {
                                                            if (isCurrentPeer(newPeer)) {
                                                                onStatus("Answer setup failed: $error")
                                                            }
                                                        }
                                                    },
                                                    answer
                                                )
                                            }
                                        }

                                        override fun onSetSuccess() {}

                                        override fun onCreateFailure(error: String) {
                                            if (isCurrentPeer(newPeer)) {
                                                onStatus("Answer creation failed: $error")
                                            }
                                        }

                                        override fun onSetFailure(error: String) {}
                                    },
                                    org.webrtc.MediaConstraints()
                                )
                            }
                        }

                        override fun onCreateFailure(error: String) {}

                        override fun onSetFailure(error: String) {
                            if (isCurrentPeer(newPeer)) {
                                onStatus("Offer setup failed: $error")
                            }
                        }
                    },
                    offer
                )
                true
            }
        }

        if (!setupStarted) return
    }

    fun respondToViewerRequest(approved: Boolean) {
        var requestToken: Any? = null

        val scheduled = synchronized(lock) {
            if (!running || !approvalPending) return

            approvalPending = false
            viewerConnected = false
            awaitingApprovalResult = true

            approvalAckFuture?.cancel(false)
            val token = Any()
            requestToken = token
            approvalAckToken = token

            try {
                approvalAckFuture = reconnectExecutor.schedule({
                    val timedOut = synchronized(lock) {
                        if (!running || !awaitingApprovalResult ||
                            approvalAckToken !== token
                        ) {
                            false
                        } else {
                            clearApprovalAckTimeout()
                            viewerConnected = false
                            closePeer()
                            true
                        }
                    }

                    if (timedOut) {
                        onStatus("Approval confirmation timed out")
                    }
                }, 8, TimeUnit.SECONDS)
                true
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                clearApprovalAckTimeout()
                false
            }
        }

        if (!scheduled) {
            onStatus("Approval timeout could not be scheduled; please retry")
            return
        }

        val sent = sendSignal(
            JSONObject()
                .put("type", "approval")
                .put("approved", approved)
        )

        if (!sent) {
            val cleaned = synchronized(lock) {
                if (running && approvalAckToken === requestToken) {
                    clearApprovalAckTimeout()
                    viewerConnected = false
                    closePeer()
                    true
                } else {
                    false
                }
            }

            if (cleaned) {
                onStatus("Approval could not be sent; signaling disconnected")
            }
        }
    }

    private fun clearApprovalAckTimeout() {
        synchronized(lock) {
            awaitingApprovalResult = false
            approvalAckToken = null
            approvalAckFuture?.cancel(false)
            approvalAckFuture = null
        }
    }

    private fun sendSignal(json: JSONObject): Boolean {
        return synchronized(lock) {
            val currentSocket = socket
            if (!running || currentSocket == null) {
                false
            } else {
                try {
                    currentSocket.send(json.toString())
                } catch (_: Exception) {
                    false
                }
            }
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

    private fun attachDataChannel(
        channel: DataChannel,
        expectedPeer: PeerConnection
    ) {
        var previous: DataChannel? = null

        val observer = object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}

            override fun onStateChange() {
                if (
                    dataChannel === channel &&
                    channel.state() == DataChannel.State.OPEN
                ) {
                    onStatus("Remote data channel connected")
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                if (buffer.binary || dataChannel !== channel) return

                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                val message = String(bytes, StandardCharsets.UTF_8)

                try {
                    rpcExecutor.execute {
                        if (dataChannel === channel) {
                            handleRpcMessage(channel, message)
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }

        val attached = synchronized(lock) {
            if (!running || peer !== expectedPeer) {
                false
            } else {
                previous = dataChannel
                dataChannel = channel

                try {
                    channel.registerObserver(observer)
                    true
                } catch (_: Exception) {
                    dataChannel = previous
                    false
                }
            }
        }

        if (!attached) {
            try {
                channel.close()
                channel.dispose()
            } catch (_: Exception) {
            }
            return
        }

        try {
            previous?.unregisterObserver()
            previous?.close()
            previous?.dispose()
        } catch (_: Exception) {
        }
    }

    private fun handleRpcMessage(
        channel: DataChannel,
        message: String
    ) {
        try {
            val request = JSONObject(message)

            when (request.optString("type")) {
                "rpc" -> {
                    val requestId = request.optString("id")
                    if (requestId.isBlank()) return

                    val method = request.optString("method", "GET")
                    val path = request.optString("path")
                    val token = request.optString("token")
                        .takeIf { it.isNotBlank() }
                    val body = request.optJSONObject("body") ?: JSONObject()

                    val result = cctvHttpServer.handleRemoteApiRequest(
                        method,
                        path,
                        token,
                        body
                    )

                    val response = JSONObject()
                        .put("type", "rpc-result")
                        .put("id", requestId)
                        .put("status", result.optInt("status", 500))
                        .put(
                            "body",
                            result.optJSONObject("body") ?: JSONObject()
                        )

                    sendDataChannelJson(channel, response)
                }

                "recording-download" -> {
                    recordingExecutor.execute {
                        sendRemoteRecording(channel, request)
                    }
                }
            }
        } catch (error: Exception) {
            onStatus(
                "Remote API request failed: ${error.message ?: "invalid request"}"
            )
        }
    }

    private fun sendRemoteRecording(
        channel: DataChannel,
        request: JSONObject
    ) {
        val transferId = request.optInt("transferId", -1)
        val requestedName = request.optString("name")
        val token = request.optString("token").takeIf { it.isNotBlank() }

        fun sendError(reason: String) {
            sendDataChannelJson(
                channel,
                JSONObject()
                    .put("type", "recording-error")
                    .put("transferId", transferId)
                    .put("message", reason)
            )
        }

        if (transferId <= 0 || requestedName.isBlank()) {
            sendError("Invalid recording request")
            return
        }

        val file = cctvHttpServer.getRemoteRecording(requestedName, token)
        if (file == null) {
            sendError("Recording unavailable or session expired")
            return
        }

        val start = JSONObject()
            .put("type", "recording-start")
            .put("transferId", transferId)
            .put("name", file.name)
            .put("size", file.length())
            .put("mime", "video/mp4")

        if (!sendDataChannelJson(channel, start)) return

        val chunkSize = 16 * 1024
        val maxBufferedBytes = 256L * 1024L
        val buffer = ByteArray(chunkSize)

        try {
            FileInputStream(file).use { input ->
                while (true) {
                    if (
                        !running ||
                        dataChannel !== channel ||
                        channel.state() != DataChannel.State.OPEN
                    ) {
                        return
                    }

                    val count = input.read(buffer)
                    if (count < 0) break

                    while (channel.bufferedAmount() > maxBufferedBytes) {
                        if (
                            !running ||
                            dataChannel !== channel ||
                            channel.state() != DataChannel.State.OPEN
                        ) {
                            return
                        }
                        Thread.sleep(20)
                    }

                    val packet = ByteBuffer.allocate(4 + count)
                    packet.putInt(transferId)
                    packet.put(buffer, 0, count)
                    packet.flip()

                    val sent = sendDataChannelBinary(channel, packet)

                    if (!sent) {
                        sendError("Recording transfer could not continue")
                        return
                    }
                }
            }

            if (
                running &&
                dataChannel === channel &&
                channel.state() == DataChannel.State.OPEN
            ) {
                sendDataChannelJson(
                    channel,
                    JSONObject()
                        .put("type", "recording-end")
                        .put("transferId", transferId)
                        .put("name", file.name)
                )
            }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: Exception) {
            sendError("Recording transfer failed")
            onStatus("Recording transfer error: ${error.message}")
        }
    }

    private fun sendDataChannelBinary(
        channel: DataChannel,
        buffer: ByteBuffer
    ): Boolean {
        return synchronized(lock) {
            try {
                dataChannel === channel &&
                    channel.state() == DataChannel.State.OPEN &&
                    channel.send(DataChannel.Buffer(buffer, true))
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun sendDataChannelJson(
        channel: DataChannel,
        json: JSONObject
    ): Boolean {
        return synchronized(lock) {
            try {
                if (
                    dataChannel !== channel ||
                    channel.state() != DataChannel.State.OPEN
                ) {
                    false
                } else {
                    val bytes = json.toString()
                        .toByteArray(StandardCharsets.UTF_8)
                    channel.send(
                        DataChannel.Buffer(ByteBuffer.wrap(bytes), false)
                    )
                }
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun closePeer() {
        val detached = synchronized(lock) {
            val currentChannel = dataChannel
            val currentPeer = peer

            dataChannel = null
            peer = null
            remoteDescriptionSet = false
            pendingIce.clear()

            currentChannel to currentPeer
        }

        try {
            detached.first?.unregisterObserver()
            detached.first?.close()
            detached.first?.dispose()
        } catch (_: Exception) {
        }

        try {
            detached.second?.close()
            detached.second?.dispose()
        } catch (_: Exception) {
        }
    }

    fun stop() {
        val socketToClose = synchronized(lock) {
            running = false
            reconnectFuture?.cancel(true)
            reconnectFuture = null
            approvalAckFuture?.cancel(true)
            approvalAckFuture = null
            approvalAckToken = null
            awaitingApprovalResult = false
            reconnectAttempt = 0
            connectionToken = null

            socket.also { socket = null }
        }

        viewerConnected = false
        approvalPending = false

        try {
            socketToClose?.close(1000, "Device stopped")
        } catch (_: Exception) {
        }

        reconnectExecutor.shutdownNow()
        closePeer()
        rpcExecutor.shutdownNow()
        recordingExecutor.shutdownNow()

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

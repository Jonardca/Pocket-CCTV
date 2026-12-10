package com.jonard.pocketcctv

import android.content.Context
import android.net.wifi.WifiManager
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

class CctvHttpServer(
    private val context: Context,
    private val recordingsDir: File,
    private val accessPin: String
) : NanoHTTPD(PORT) {

    companion object {
        const val PORT = 8080
    }

    private val secureRandom = SecureRandom()
    private val sessions = ConcurrentHashMap<String, Long>()

    private val sessionLifetimeMs = 30 * 60 * 1000L

    private var failedLoginAttempts = 0
    private var loginLockoutUntil = 0L

    @Synchronized
    private fun verifyPin(suppliedPin: String): Boolean {
        val now = System.currentTimeMillis()

        if (now < loginLockoutUntil) {
            return false
        }

        if (suppliedPin == accessPin) {
            failedLoginAttempts = 0
            loginLockoutUntil = 0L
            return true
        }

        failedLoginAttempts++

        if (failedLoginAttempts >= 5) {
            failedLoginAttempts = 0
            loginLockoutUntil = now + 60_000L
        }

        return false
    }

    fun clearSessions() {
        sessions.clear()
    }

    @Volatile
    private var recordingActive = false

    @Volatile
    private var motionArmed = false

    @Volatile
    private var latestLiveFrame: ByteArray? = null

    fun updateLiveFrame(frame: ByteArray) {
        latestLiveFrame = frame
    }

    fun clearLiveFrame() {
        latestLiveFrame = null
    }

    fun updateStatus(recording: Boolean, armed: Boolean) {
        recordingActive = recording
        motionArmed = armed
    }

    fun localIpAddress(): String {
        try {
            val interfaces = Collections.list(
                NetworkInterface.getNetworkInterfaces()
            )

            for (networkInterface in interfaces) {
                if (!networkInterface.isUp || networkInterface.isLoopback) {
                    continue
                }

                val addresses = Collections.list(
                    networkInterface.inetAddresses
                )

                for (address in addresses) {
                    if (address is Inet4Address &&
                        !address.isLoopbackAddress
                    ) {
                        return address.hostAddress ?: continue
                    }
                }
            }
        } catch (_: Exception) {
        }

        return try {
            val wifi = context.applicationContext.getSystemService(
                Context.WIFI_SERVICE
            ) as WifiManager

            val ip = wifi.connectionInfo.ipAddress

            if (ip == 0) "0.0.0.0"
            else String.format(
                "%d.%d.%d.%d",
                ip and 0xff,
                ip shr 8 and 0xff,
                ip shr 16 and 0xff,
                ip shr 24 and 0xff
            )
        } catch (_: Exception) {
            "0.0.0.0"
        }
    }

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri
        val params = session.parameters

        if (uri == "/") {
            return newFixedLengthResponse(
                Response.Status.OK,
                "text/html; charset=utf-8",
                viewerPage()
            )
        }

        if (uri == "/api/login" && session.method == Method.POST) {
            return try {
                val body = HashMap<String, String>()
                session.parseBody(body)

                val suppliedPin = JSONObject(
                    body["postData"] ?: "{}"
                ).optString("pin")

                if (verifyPin(suppliedPin)) {
                    jsonResponse(
                        JSONObject()
                            .put("success", true)
                            .put("token", createSessionToken())
                    )
                } else {
                    jsonResponse(
                        JSONObject()
                            .put("success", false)
                            .put("message", "Invalid PIN"),
                        Response.Status.UNAUTHORIZED
                    )
                }
            } catch (_: Exception) {
                jsonResponse(
                    JSONObject().put("success", false),
                    Response.Status.BAD_REQUEST
                )
            }
        }

        val authorization = session.headers["authorization"].orEmpty()
        val suppliedToken = authorization
            .takeIf { it.startsWith("Bearer ", ignoreCase = true) }
            ?.substringAfter(" ")
            ?.trim()

        val expiresAt = suppliedToken?.let { sessions[it] }

        if (
            suppliedToken.isNullOrBlank() ||
            expiresAt == null ||
            System.currentTimeMillis() >= expiresAt
        ) {
            if (!suppliedToken.isNullOrBlank()) {
                sessions.remove(suppliedToken)
            }

            return jsonResponse(
                JSONObject().put("error", "Unauthorized"),
                Response.Status.UNAUTHORIZED
            )
        }

        return when (uri) {
            "/api/live-frame" -> {
                val frame = latestLiveFrame

                if (frame == null || frame.isEmpty()) {
                    jsonResponse(
                        JSONObject().put("error", "Live frame not available"),
                        Response.Status.SERVICE_UNAVAILABLE
                    )
                } else {
                    newFixedLengthResponse(
                        Response.Status.OK,
                        "image/jpeg",
                        java.io.ByteArrayInputStream(frame),
                        frame.size.toLong()
                    )
                }
            }

            "/api/status" -> {
                val json = JSONObject()
                    .put("server", "running")
                    .put("ip", localIpAddress())
                    .put("port", PORT)
                    .put("armed", motionArmed)
                    .put("recording", recordingActive)

                jsonResponse(json)
            }

            "/api/recordings" -> {
                val files = recordingsDir.listFiles()
                    ?.filter {
                        it.isFile &&
                            it.extension.equals("mp4", true) &&
                            it.length() > 0
                    }
                    ?.sortedByDescending { it.lastModified() }
                    ?: emptyList()

                val array = JSONArray()

                files.forEach { file ->
                    array.put(
                        JSONObject()
                            .put("name", file.name)
                            .put("size", file.length())
                            .put("modified", file.lastModified())
                    )
                }

                jsonResponse(
                    JSONObject().put("recordings", array)
                )
            }

            "/api/recording" -> {
                val requestedName = session.parameters["name"]?.firstOrNull()

                val file = recordingsDir.listFiles()?.firstOrNull {
                    requestedName != null &&
                        it.isFile &&
                        it.name == requestedName &&
                        it.extension.equals("mp4", true) &&
                        it.length() > 0
                }

                if (file == null) {
                    jsonResponse(
                        JSONObject().put("error", "Recording not found"),
                        Response.Status.NOT_FOUND
                    )
                } else {
                    try {
                        newFixedLengthResponse(
                            Response.Status.OK,
                            "video/mp4",
                            file.inputStream(),
                            file.length()
                        )
                    } catch (_: Exception) {
                        jsonResponse(
                            JSONObject().put("error", "Unable to open recording"),
                            Response.Status.INTERNAL_ERROR
                        )
                    }
                }
            }

            else -> newFixedLengthResponse(
                Response.Status.NOT_FOUND,
                "text/plain",
                "Not found"
            )
        }
    }

    private fun createSessionToken(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)

        val token = Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(bytes)

        sessions[token] = System.currentTimeMillis() + sessionLifetimeMs
        return token
    }

    private fun jsonResponse(
        json: JSONObject,
        status: Response.Status = Response.Status.OK
    ): Response {
        return newFixedLengthResponse(
            status,
            "application/json; charset=utf-8",
            json.toString()
        )
    }

    private fun viewerPage(): String {
        return """
            <!DOCTYPE html>
            <html>
            <head>
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <title>Pocket CCTV Viewer</title>
                <style>
                    body {
                        background: #101820;
                        color: white;
                        font-family: Arial, sans-serif;
                        margin: 0;
                        padding: 20px;
                    }
                    .panel {
                        max-width: 650px;
                        margin: auto;
                        background: #1c2935;
                        padding: 20px;
                        border-radius: 12px;
                    }
                    input, button {
                        width: 100%;
                        box-sizing: border-box;
                        padding: 13px;
                        margin-top: 10px;
                        border-radius: 7px;
                        border: none;
                    }
                    button {
                        background: #168b60;
                        color: white;
                        font-weight: bold;
                    }
                    .item {
                        background: #263746;
                        padding: 12px;
                        margin-top: 8px;
                        border-radius: 7px;
                    }
                    .muted { color: #aab8c4; }
                </style>
            </head>
            <body>
                <div class="panel">
                    <h2>POCKET CCTV</h2>
                    <p class="muted">Local Network Viewer</p>

                    <div id="login">
                        <input id="pin" type="password"
                            placeholder="Enter CCTV access PIN">
                        <button onclick="login()">CONNECT</button>
                        <p id="message"></p>
                    </div>

                    <div id="dashboard" hidden>
                        <h3>SERVER STATUS</h3>
                        <p id="status">Connected</p>

                        <h3>LIVE MONITOR</h3>
                        <div style="background:#000;border-radius:8px;overflow:hidden;">
                            <img id="liveImage" alt="Live camera feed"
                                style="display:block;width:100%;min-height:180px;object-fit:contain;">
                        </div>
                        <p id="liveMessage" class="muted">Connecting to camera...</p>

                        <h3>RECORDINGS</h3>
                        <button onclick="loadRecordings()">REFRESH</button>
                        <div id="recordings"></div>

                        <div id="playerSection" hidden>
                            <h3 id="playingName">RECORDING PLAYER</h3>
                            <video id="videoPlayer" controls playsinline
                                style="width:100%;max-height:55vh;background:#000;">
                            </video>
                            <p id="mediaMessage" class="muted"></p>
                            <button onclick="downloadCurrentRecording()">DOWNLOAD</button>
                            <button onclick="closePlayer()">CLOSE PLAYER</button>
                        </div>
                    </div>
                </div>

                <script>
                    let token = "";

                    async function login() {
                        const pin = document.getElementById("pin").value;

                        try {
                            const response = await fetch("/api/login", {
                                method: "POST",
                                headers: {
                                    "Content-Type": "application/json"
                                },
                                body: JSON.stringify({pin})
                            });

                            const data = await response.json();

                            if (!response.ok || !data.success) {
                                document.getElementById("message").textContent =
                                    "Incorrect PIN";
                                return;
                            }

                            token = data.token;
                            document.getElementById("login").hidden = true;
                            document.getElementById("dashboard").hidden = false;

                            await loadStatus();
                            await loadRecordings();
                            startLiveMonitor();
                        } catch (error) {
                            document.getElementById("message").textContent =
                                "Connection failed";
                        }
                    }

                    async function authorizedFetch(path) {
                        const response = await fetch(path, {
                            headers: {
                                "Authorization": "Bearer " + token
                            }
                        });

                        if (response.status === 401) {
                            token = "";
                            document.getElementById("dashboard").hidden = true;
                            document.getElementById("login").hidden = false;
                            document.getElementById("message").textContent =
                                "Session expired. Please log in again.";
                            return null;
                        }

                        return response;
                    }

                    let currentLiveUrl = "";

                    function startLiveMonitor() {
                        liveMonitorLoop();
                    }

                    async function liveMonitorLoop() {
                        if (!token || document.getElementById("dashboard").hidden) {
                            return;
                        }

                        try {
                            const response = await authorizedFetch("/api/live-frame?t=" + Date.now());

                            if (!response) return;

                            if (response.status === 503) {
                                document.getElementById("liveMessage").textContent =
                                    "Waiting for camera frame...";
                            } else if (!response.ok) {
                                document.getElementById("liveMessage").textContent =
                                    "Live monitor unavailable.";
                            } else {
                                const blob = await response.blob();

                                if (!token) return;

                                const nextUrl = URL.createObjectURL(blob);
                                const image = document.getElementById("liveImage");
                                const previousUrl = currentLiveUrl;

                                currentLiveUrl = nextUrl;

                                image.onload = () => {
                                    if (previousUrl) {
                                        URL.revokeObjectURL(previousUrl);
                                    }
                                };

                                image.onerror = () => {
                                    URL.revokeObjectURL(nextUrl);

                                    if (currentLiveUrl === nextUrl) {
                                        currentLiveUrl = "";
                                    }
                                };

                                image.src = nextUrl;

                                document.getElementById("liveMessage").textContent =
                                    "LIVE • Updating camera feed";
                            }
                        } catch (error) {
                            document.getElementById("liveMessage").textContent =
                                "Connection interrupted. Reconnecting...";
                        }

                        if (token && !document.getElementById("dashboard").hidden) {
                            setTimeout(liveMonitorLoop, 200);
                        }
                    }

                    async function loadStatus() {
                        const response = await authorizedFetch("/api/status");
                        if (!response) return;

                        const data = await response.json();

                        document.getElementById("status").textContent =
                            "Server: " + data.server +
                            " | Motion: " + (data.armed ? "ARMED" : "OFF") +
                            " | Recording: " + (data.recording ? "YES" : "NO");
                    }

                    async function loadRecordings() {
                        const response = await authorizedFetch("/api/recordings");
                        if (!response) return;

                        const data = await response.json();
                        const container =
                            document.getElementById("recordings");

                        container.innerHTML = "";

                        if (!data.recordings.length) {
                            container.textContent = "No recordings yet.";
                            return;
                        }

                        data.recordings.forEach(file => {
                            const item = document.createElement("div");
                            item.className = "item";

                            const name = document.createElement("div");
                            name.textContent =
                                file.name + " • " +
                                (file.size / 1048576).toFixed(1) + " MB";

                            const playButton = document.createElement("button");
                            playButton.textContent = "PLAY";
                            playButton.addEventListener("click", () => {
                                openRecording(file);
                            });

                            const downloadButton = document.createElement("button");
                            downloadButton.textContent = "DOWNLOAD";
                            downloadButton.addEventListener("click", async () => {
                                await openRecording(file);
                                if (currentVideoUrl) {
                                    downloadCurrentRecording();
                                }
                            });

                            item.appendChild(name);
                            item.appendChild(playButton);
                            item.appendChild(downloadButton);
                            container.appendChild(item);
                        });

                        await loadStatus();
                    }
                    let currentVideoUrl = "";
                    let currentFileName = "";

                    async function openRecording(file) {
                        const section = document.getElementById("playerSection");
                        const message = document.getElementById("mediaMessage");
                        const player = document.getElementById("videoPlayer");

                        if (currentVideoUrl) {
                            URL.revokeObjectURL(currentVideoUrl);
                        }

                        currentVideoUrl = "";
                        currentFileName = "";
                        player.pause();
                        player.removeAttribute("src");
                        player.load();

                        section.hidden = false;
                        message.textContent = "Loading recording...";

                        try {
                            const response = await authorizedFetch(
                                "/api/recording?name=" +
                                encodeURIComponent(file.name)
                            );

                            if (!response) return;

                            if (!response.ok) {
                                message.textContent = "Unable to load recording.";
                                return;
                            }

                            const blob = await response.blob();

                            if (currentVideoUrl) {
                                URL.revokeObjectURL(currentVideoUrl);
                            }

                            currentVideoUrl = URL.createObjectURL(blob);
                            currentFileName = file.name;

                            const player = document.getElementById("videoPlayer");
                            player.src = currentVideoUrl;
                            player.load();

                            document.getElementById("playingName").textContent =
                                file.name;

                            message.textContent = "Ready to play.";
                        } catch (error) {
                            message.textContent = "Playback failed.";
                        }
                    }

                    function downloadCurrentRecording() {
                        if (!currentVideoUrl) return;

                        const link = document.createElement("a");
                        link.href = currentVideoUrl;
                        link.download = currentFileName || "recording.mp4";

                        document.body.appendChild(link);
                        link.click();
                        link.remove();
                    }

                    function closePlayer() {
                        const player = document.getElementById("videoPlayer");

                        player.pause();
                        player.removeAttribute("src");
                        player.load();

                        if (currentVideoUrl) {
                            URL.revokeObjectURL(currentVideoUrl);
                        }

                        currentVideoUrl = "";
                        currentFileName = "";

                        document.getElementById("playerSection").hidden = true;
                    }

                </script>
            </body>
            </html>
        """.trimIndent()
    }
}

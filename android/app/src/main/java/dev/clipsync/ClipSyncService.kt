package dev.clipsync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import javax.net.ssl.SSLSocket

/**
 * One service, two transports, one clipboard.
 *
 * LAN first: a TLS connection to the Mac daemon on the same network, with the
 * daemon's certificate pinned by the pairing code. Cloud second: an encrypted
 * room on a relay, for when the two devices are not on the same network. If
 * neither is reachable a clip is queued and sent when one comes back.
 *
 * Phone to Mac in the background: see the comment on the logcat watcher.
 */
class ClipSyncService : Service() {

    companion object {
        const val CHANNEL_ID = "clipsync"
        const val NOTIFICATION_ID = 1
        const val ATTENTION_ID = 2
        const val ATTENTION_CHANNEL = "clipsync-attention"
        const val ACTION_START = "dev.clipsync.START"
        const val ACTION_FLUSH = "dev.clipsync.FLUSH"
        const val EXTRA_HOST = "host"
        const val EXTRA_CODE = "code"
        const val EXTRA_RELAY = "relay"
        const val DEFAULT_RELAY = "https://clip.dmpilot.org"

        private const val READ_LOGS = "android.permission.READ_LOGS"
        const val MAX_CLIP_BYTES = 1_000_000
        const val HISTORY_KEEP = 10

        @Volatile var status: String = "Idle"
        @Volatile var isConnected: Boolean = false
        /** When the relay last answered. The screen reads this, not a memory of it. */
        @Volatile var lastCloudOkAt: Long = 0
        @Volatile var isLan: Boolean = false
        @Volatile var isCloud: Boolean = false
        @Volatile var queued: Int = 0
        @Volatile var canReadLogs: Boolean = false
        @Volatile var canDrawOverlays: Boolean = false
        @Volatile var lastEvent: String = "nothing yet"

        fun refreshPermissions(context: Context) {
            canReadLogs = context.checkSelfPermission(READ_LOGS) == PackageManager.PERMISSION_GRANTED
            canDrawOverlays = Settings.canDrawOverlays(context)
        }

        /** True while the service object exists, so the watcher can tell a kill from a quiet spell. */
        @Volatile var alive: Boolean = false

        /**
         * Bring the service up from stored state, with no activity involved.
         * The accessibility watcher calls this when it is bound and whenever
         * it finds the service gone, which is the only way back after the app
         * is swiped out of recents.
         */
        fun ensureRunning(context: Context) {
            if (!hasKey(context)) return
            val relay = context.getSharedPreferences("clipsync", Context.MODE_PRIVATE)
                .getString("relay", DEFAULT_RELAY) ?: DEFAULT_RELAY
            try {
                start(context, "", "", relay)
            } catch (e: Exception) {
                lastEvent = "could not start the sync service: " + (e.message ?: "error")
            }
        }

        fun start(context: Context, host: String, code: String, relay: String) {
            val intent = Intent(context, ClipSyncService::class.java)
            intent.action = ACTION_START
            intent.putExtra(EXTRA_HOST, host)
            intent.putExtra(EXTRA_CODE, code)
            intent.putExtra(EXTRA_RELAY, relay)
            context.startForegroundService(intent)
        }

        /** Store the room key the relay pairing produced, where startCloud looks for it. */
        fun saveKey(context: Context, key: ByteArray) {
            try {
                File(context.filesDir, "cloud.key")
                    .writeText(Base64.encodeToString(key, Base64.NO_WRAP))
            } catch (e: Exception) {
                lastEvent = "could not store the cloud key: " + (e.message ?: "error")
            }
        }

        fun hasKey(context: Context): Boolean = File(context.filesDir, "cloud.key").exists()

        @Volatile private var live: ClipSyncService? = null

        /** Remember the last accessibility event, so a copy that is missed can be explained. */
        fun noteEvent(signature: String) {
            val service = live ?: return
            service.getSharedPreferences("clipsync", MODE_PRIVATE)
                .edit().putString("lastA11y", signature).apply()
        }

        /** Record something the user can see in the app and in the notification. */
        fun note(message: String) {
            lastEvent = message
            live?.pushStatus()
        }

        /**
         * A copy was seen by the accessibility watcher. If the watcher could
         * read the clipboard itself, send that; otherwise raise the focus
         * window and read it the way the READ_LOGS path does.
         */
        fun onCopySeen(context: Context, text: String?) {
            val service = live
            if (service == null) {
                val relay = context.getSharedPreferences("clipsync", Context.MODE_PRIVATE)
                    .getString("relay", DEFAULT_RELAY) ?: DEFAULT_RELAY
                if (hasKey(context)) start(context, "", "", relay)
                return
            }
            service.main.post { service.handleCopy(text) }
        }

        /**
         * What the screen should say, worked out from what is true now: the
         * relay answered within the last few seconds, or a LAN socket is up.
         * Nothing here is remembered from an earlier process.
         */
        fun liveState(context: Context): String {
            if (!hasKey(context)) return "unpaired"
            if (!alive) return "stopped"
            if (isLan) return "connected"
            if (isCloud && SystemClock.elapsedRealtime() - lastCloudOkAt < 25_000) return "connected"
            return "reconnecting"
        }

        fun flush(context: Context) {
            val intent = Intent(context, ClipSyncService::class.java)
            intent.action = ACTION_FLUSH
            context.startForegroundService(intent)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val writeLock = Any()

    @Volatile private var running = false
    @Volatile private var lastSentText: String? = null
    @Volatile private var lastAppliedText: String? = null
    @Volatile private var lastSentImage: String? = null
    @Volatile private var output: DataOutputStream? = null
    @Volatile private var lastFocusAt: Long = 0

    private lateinit var clipboard: ClipboardManager
    private var worker: Thread? = null
    private var logcatThread: Thread? = null
    private var focusView: View? = null
    private var cloud: CloudLink? = null
    private val queue = ArrayDeque<String>()

    private val clipListener = object : ClipboardManager.OnPrimaryClipChangedListener {
        override fun onPrimaryClipChanged() {
            flushCurrentClipboard()
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            main.post {
                if (cloud == null) {
                    val prefs = getSharedPreferences("clipsync", MODE_PRIVATE)
                    startCloud(prefs.getString("relay", DEFAULT_RELAY) ?: DEFAULT_RELAY)
                }
                note("network back")
            }
        }
    }

    private fun watchNetwork() {
        try {
            val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            manager.registerDefaultNetworkCallback(networkCallback)
        } catch (e: Exception) {
            note("could not watch the network: " + (e.message ?: "error"))
        }
    }

    override fun onCreate() {
        super.onCreate()
        alive = true
        watchNetwork()
        ClipSyncJobService.schedule(this)
        main.postDelayed({ checkWatcher() }, 12_000)
        clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.addPrimaryClipChangedListener(clipListener)
        createChannel()
        refreshPermissions(this)
        loadQueue()
        live = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        flushPendingCopy()
        if (intent?.action == ACTION_FLUSH) {
            flushCurrentClipboard()
            return START_STICKY
        }
        val host = intent?.getStringExtra(EXTRA_HOST).orEmpty()
        val code = intent?.getStringExtra(EXTRA_CODE).orEmpty()
        val relay = intent?.getStringExtra(EXTRA_RELAY) ?: DEFAULT_RELAY
        if (host.isEmpty() && readCloudKey() == null) {
            updateStatus("No pairing yet")
            stopSelf()
            return START_STICKY
        }
        if (worker == null || worker?.isAlive != true) {
            running = true
            refreshPermissions(this)
            // A key that arrived after the last start (relay pairing) is picked up here.
            restartCloud(relay)
            if (host.isNotEmpty()) {
                worker = Thread({ loop(host, code) }, "clipsync-worker").also { it.start() }
            }
            startLogcatWatcher()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        alive = false
        try {
            val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            manager.unregisterNetworkCallback(networkCallback)
        } catch (e: Exception) {
        }
        running = false
        isConnected = false
        isLan = false
        isCloud = false
        if (::clipboard.isInitialized) clipboard.removePrimaryClipChangedListener(clipListener)
        closeSocket()
        cloud?.stop()
        cloud = null
        worker?.interrupt()
        worker = null
        logcatThread?.interrupt()
        logcatThread = null
        hideFocusWindow()
        updateStatus("Stopped")
        live = null
        super.onDestroy()
    }

    /**
     * A swipe out of recents takes the task away; the process may follow. Ask
     * to start again at once, and let the accessibility watcher pick it up if
     * this process is gone before that lands.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        note("task removed, restarting")
        try {
            ensureRunning(this)
        } catch (e: Exception) {
        }
        main.postDelayed({
            try {
                ensureRunning(this)
            } catch (e: Exception) {
            }
        }, 1500)
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // --- cloud ------------------------------------------------------------

    private fun cloudKeyFile() = File(filesDir, "cloud.key")

    private fun readCloudKey(): ByteArray? {
        return try {
            val file = cloudKeyFile()
            if (!file.exists()) return null
            val decoded = Base64.decode(file.readText().trim(), Base64.NO_WRAP)
            if (decoded.size == 32) decoded else null
        } catch (e: Exception) {
            null
        }
    }

    private fun saveCloudKey(encoded: String) {
        try {
            cloudKeyFile().writeText(encoded.trim())
        } catch (e: Exception) {
            lastEvent = "could not store the cloud key: " + (e.message ?: "error")
        }
    }

    private fun restartCloud(relay: String) {
        val link = cloud
        if (link != null) {
            link.stop()
            cloud = null
            isCloud = false
        }
        startCloud(relay)
    }

    private fun startCloud(relay: String) {
        val key = readCloudKey() ?: return
        if (relay.isBlank()) return
        if (cloud != null) return
        val prefs = getSharedPreferences("clipsync", MODE_PRIVATE)
        cloud = CloudLink(
            relay.trim().trimEnd('/'),
            key,
            startSince = prefs.getInt("cloudSince", 0),
            onClip = { text -> applyRemote(text) },
            onOnline = { online ->
                isCloud = online
                isConnected = online || isLan
                if (online) lastCloudOkAt = SystemClock.elapsedRealtime()
                refreshConnectionState()
                if (online) flushQueue()
            },
            onLog = { message ->
                lastEvent = message
                pushStatus()
            },
            onSeq = { seq -> prefs.edit().putInt("cloudSince", seq).apply() }
        ).also { it.start() }
    }

    // --- background copy detection ---------------------------------------

    /**
     * Since Android 10 the system does not even deliver clipboard-changed
     * callbacks to an app without focus; what it does do is log a denial line
     * every time a copy happens. With READ_LOGS (granted once over adb) this
     * watches for that line, raises a one-pixel focusable window for a moment
     * to become the focused app, reads the clipboard, sends it, and takes the
     * window away. Same family of trick as KDE Connect and ClipCascade, without
     * their floating activity and without asking for consent on every start.
     */
    private fun startLogcatWatcher() {
        refreshPermissions(this)
        if (!canReadLogs) {
            lastEvent = "READ_LOGS not granted: background copy detection is off"
            return
        }
        if (logcatThread?.isAlive == true) return
        logcatThread = Thread({
            var process: Process? = null
            try {
                process = ProcessBuilder("logcat", "-T", "1", "-s", "ClipboardService:E")
                    .redirectErrorStream(true)
                    .start()
                val reader = process.inputStream.bufferedReader()
                while (running) {
                    val line = reader.readLine() ?: break
                    if (line.contains("Denying clipboard access to") && line.contains(packageName)) {
                        onBackgroundCopy()
                    }
                }
            } catch (e: InterruptedException) {
                // shutting down
            } catch (e: Exception) {
                lastEvent = "logcat watcher failed: " + (e.message ?: e.javaClass.simpleName)
                pushStatus()
            } finally {
                try {
                    process?.destroy()
                } catch (e: Exception) {
                    // already gone
                }
            }
        }, "clipsync-logcat").also { it.start() }
        lastEvent = "watching for background copies"
    }

    private fun onBackgroundCopy() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastFocusAt < 700) return
        lastFocusAt = now
        if (!Settings.canDrawOverlays(this)) {
            lastEvent = "copy seen, but \"Display over other apps\" is off"
            pushStatus()
            return
        }
        main.post { grabFocusAndRead() }
    }

    private fun grabFocusAndRead() {
        if (focusView != null) return
        try {
            val manager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val view = View(this)
            val type = if (Build.VERSION.SDK_INT >= 26) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            val params = WindowManager.LayoutParams(
                1, 1, type,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )
            params.gravity = Gravity.TOP or Gravity.START
            manager.addView(view, params)
            focusView = view
            lastEvent = "reading after a background copy"
            pushStatus()
        } catch (e: Exception) {
            lastEvent = "could not raise the focus window: " + (e.message ?: "unknown")
            pushStatus()
            hideFocusWindow()
            return
        }

        for (delay in longArrayOf(120, 260, 420)) {
            main.postDelayed({
                if (focusView == null) return@postDelayed
                val before = lastSentText
                flushCurrentClipboard()
                if (lastSentText != before) hideFocusWindow()
            }, delay)
        }
        main.postDelayed({ hideFocusWindow() }, 620)
    }

    private fun hideFocusWindow() {
        val view = focusView ?: return
        focusView = null
        try {
            val manager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            manager.removeView(view)
        } catch (e: Exception) {
            // already removed
        }
    }

    // --- LAN --------------------------------------------------------------

    private fun loop(host: String, code: String) {
        while (running) {
            var socket: SSLSocket? = null
            try {
                updateStatus("Connecting to $host")
                socket = Proto.connect(host, Proto.PORT, code)
                val out = DataOutputStream(socket.outputStream)
                val input = DataInputStream(socket.inputStream)
                synchronized(writeLock) { output = out }
                val hello = JSONObject()
                    .put("type", "hello")
                    .put("proto", 1)
                    .put("code", code)
                    .put("device", Build.MODEL)
                synchronized(writeLock) { Proto.write(out, hello) }

                val reply = Proto.read(input)
                if (reply == null || reply.optString("type") != "hello_ok") {
                    throw IllegalStateException(reply?.optString("reason") ?: "no reply")
                }
                val cloudKey = reply.optString("cloud_key")
                if (cloudKey.isNotEmpty() && readCloudKey() == null) saveCloudKey(cloudKey)

                isConnected = true
                isLan = true
                refreshConnectionState()
                main.post { flushCurrentClipboard() }
                flushQueue()

                while (running) {
                    val message = Proto.read(input) ?: throw IllegalStateException("Mac closed the connection")
                    if (message.optString("type") == "clip") {
                        val payload = message.optJSONObject("payload")
                            ?: message.optString("text").takeIf { it.isNotEmpty() }?.let {
                                JSONObject().put("kind", "text").put("text", it)
                            }
                        if (payload != null) applyRemote(payload)
                    }
                }
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                isConnected = false
                isLan = false
                if (running) updateStatus("Disconnected: " + (e.message ?: e.javaClass.simpleName))
            } finally {
                synchronized(writeLock) { output = null }
                try {
                    socket?.close()
                } catch (e: Exception) {
                    // already gone
                }
            }
            if (!running) break
            try {
                Thread.sleep(2000)
            } catch (e: InterruptedException) {
                break
            }
        }
    }

    private fun sendClip(payload: JSONObject): Boolean {
        val out = synchronized(writeLock) { output } ?: return false
        return try {
            val message = JSONObject()
                .put("type", "clip")
                .put("payload", payload)
                .put("ts", System.currentTimeMillis() / 1000.0)
            synchronized(writeLock) { Proto.write(out, message) }
            true
        } catch (e: Exception) {
            updateStatus("Send failed: " + (e.message ?: "unknown"))
            false
        }
    }

    // --- delivery ---------------------------------------------------------

    private fun deliver(payload: JSONObject) {
        val label = describe(payload)
        if (isLan && sendClip(payload)) {
            remember(payload, "phone")
            updateStatus("Sent $label over LAN")
            return
        }
        val link = cloud
        if (link != null && link.send(payload)) {
            remember(payload, "phone")
            updateStatus("Sent $label over cloud")
            return
        }
        queue.addLast(payload.toString())
        while (queue.size > 20) queue.removeFirst()
        queued = queue.size
        saveQueue()
        updateStatus("Offline, ${queue.size} queued")
    }

    private fun describe(payload: JSONObject): String {
        return if (payload.optString("kind") == "image") {
            "an image of " + (payload.optString("data").length * 3 / 4 / 1024) + " KB"
        } else {
            "text of " + payload.optString("text").length + " characters"
        }
    }

    private fun flushQueue() {
        if (queue.isEmpty()) return
        while (queue.isNotEmpty()) {
            val payload = try {
                JSONObject(queue.first())
            } catch (e: Exception) {
                queue.removeFirst()
                continue
            }
            val sent = (isLan && sendClip(payload)) || (cloud?.send(payload) == true)
            if (!sent) break
            queue.removeFirst()
            remember(payload, "phone")
        }
        queued = queue.size
        saveQueue()
        if (queue.isEmpty()) refreshConnectionState() else updateStatus("Offline, ${queue.size} queued")
    }

    private fun loadQueue() {
        try {
            val raw = getSharedPreferences("clipsync", MODE_PRIVATE).getString("queue", null) ?: return
            val array = JSONArray(raw)
            queue.clear()
            for (i in 0 until array.length()) queue.addLast(array.getString(i))
            queued = queue.size
        } catch (e: Exception) {
            // a broken queue is not worth crashing over
        }
    }

    private fun saveQueue() {
        try {
            val array = JSONArray()
            for (text in queue) array.put(text)
            getSharedPreferences("clipsync", MODE_PRIVATE).edit().putString("queue", array.toString()).apply()
        } catch (e: Exception) {
            // ignore
        }
    }

    private fun remember(payload: JSONObject, direction: String) {
        try {
            val prefs = getSharedPreferences("clipsync", MODE_PRIVATE)
            val array = JSONArray(prefs.getString("history", "[]"))
            val entry = JSONObject()
                .put("ts", System.currentTimeMillis())
                .put("dir", direction)
                .put("kind", payload.optString("kind", "text"))
            if (payload.optString("kind") == "image") {
                entry.put("text", "image " + (payload.optString("data").length * 3 / 4 / 1024) + " KB")
            } else {
                entry.put("text", payload.optString("text").take(4000))
            }
            val fresh = JSONArray()
            fresh.put(entry)
            val keep = minOf(array.length(), HISTORY_KEEP - 1)
            for (i in 0 until keep) fresh.put(array.getJSONObject(i))
            prefs.edit().putString("history", fresh.toString()).apply()
        } catch (e: Exception) {
            // history is a convenience
        }
    }

    private fun refreshConnectionState() {
        val where = when {
            isLan -> "LAN"
            isCloud -> "cloud"
            else -> "offline"
        }
        updateStatus(if (queue.isEmpty()) "Connected over $where" else "Connected over $where, ${queue.size} queued")
    }

    /**
     * The watcher saw a copy while this service was down and left a mark. Read
     * the clipboard once now that we are up, so that copy is not lost.
     */
    private fun flushPendingCopy() {
        val prefs = getSharedPreferences("clipsync", MODE_PRIVATE)
        if (!prefs.getBoolean("pendingRead", false)) return
        prefs.edit().putBoolean("pendingRead", false).apply()
        main.postDelayed({
            try {
                flushCurrentClipboard()
            } catch (e: Exception) {
            }
        }, 800)
    }

    private fun flushCurrentClipboard() {
        if (!::clipboard.isInitialized) return
        val clip = try {
            clipboard.primaryClip
        } catch (e: Exception) {
            null
        } ?: return
        if (clip.itemCount == 0) return
        if (Build.VERSION.SDK_INT >= 33 && clip.description.extras != null &&
            clip.description.extras.getBoolean("android.content.extra.IS_SENSITIVE", false)
        ) {
            lastEvent = "skipped an item the system marked sensitive"
            pushStatus()
            return
        }
        val item = clip.getItemAt(0)
        val mime = clip.description.getMimeType(0) ?: ""
        val uri = item.uri
        if (uri != null && mime.startsWith("image/")) {
            sendImage(uri)
            return
        }
        val text = item.coerceToText(this).toString()
        if (text.isEmpty()) return
        if (text == lastAppliedText) return
        if (text == lastSentText) return
        lastSentText = text
        lastEvent = "sending " + text.length + " characters"
        deliver(JSONObject().put("kind", "text").put("text", text))
    }

    private fun sendImage(uri: android.net.Uri) {
        val bytes = try {
            contentResolver.openInputStream(uri)?.use { it.readBytes() }
        } catch (e: Exception) {
            lastEvent = "could not read the image: " + (e.message ?: "unknown")
            pushStatus()
            null
        } ?: return
        if (bytes.size > MAX_CLIP_BYTES) {
            lastEvent = "image is " + (bytes.size / 1024) + " KB, over the 1 MB limit, not sent"
            pushStatus()
            return
        }
        val digest = Pair.hex(Cloud.sha256(bytes)).substring(0, 16)
        if (digest == lastSentImage) return
        lastSentImage = digest
        lastEvent = "sending an image of " + (bytes.size / 1024) + " KB"
        pushStatus()
        deliver(
            JSONObject()
                .put("kind", "image")
                .put("mime", "image/png")
                .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
        )
    }

    private fun handleCopy(text: String?) {
        if (text != null && text.isNotEmpty() && text != lastSentText && text != lastAppliedText) {
            lastSentText = text
            lastEvent = "sending " + text.length + " characters"
            deliver(JSONObject().put("kind", "text").put("text", text))
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            note("copy seen, but \"Display over other apps\" is off")
            return
        }
        grabFocusAndRead()
    }

    private fun applyRemote(payload: JSONObject) {
        if (payload.optString("kind") == "image") {
            applyRemoteImage(payload)
            return
        }
        val text = payload.optString("text")
        if (text.isEmpty()) return
        lastAppliedText = text
        main.post {
            try {
                clipboard.setPrimaryClip(ClipData.newPlainText("clipsync", text))
                remember(payload, "mac")
                updateStatus("Received ${text.length} characters")
            } catch (e: Exception) {
                updateStatus("Could not set the clipboard: " + (e.message ?: "unknown"))
            }
        }
    }

    private fun applyRemoteImage(payload: JSONObject) {
        val bytes = try {
            Base64.decode(payload.optString("data"), Base64.NO_WRAP)
        } catch (e: Exception) {
            null
        }
        if (bytes == null || bytes.isEmpty()) return
        lastSentImage = Pair.hex(Cloud.sha256(bytes)).substring(0, 16)
        main.post {
            try {
                val dir = ClipStore.dir(this)
                val file = File(dir, "clip-" + System.currentTimeMillis() + ".png")
                file.writeBytes(bytes)
                val uri = ClipStore.uriFor(this, file)
                clipboard.setPrimaryClip(ClipData.newUri(contentResolver, "clipsync", uri))
                remember(payload, "mac")
                updateStatus("Received an image of " + (bytes.size / 1024) + " KB")
            } catch (e: Exception) {
                updateStatus("Could not set the image: " + (e.message ?: "unknown"))
            }
        }
    }

    private fun closeSocket() {
        synchronized(writeLock) {
            try {
                output?.close()
            } catch (e: Exception) {
                // already gone
            }
            output = null
        }
    }

    // --- notification -----------------------------------------------------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "ClipSync", NotificationManager.IMPORTANCE_LOW)
            channel.description = "Clipboard sync with the Mac"
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    /**
     * Android stops rebinding an accessibility service it has recorded as
     * crashed, and nothing in the app can clear that. What the app can do is
     * say so, once, with a tap that goes straight to the switch, instead of
     * looking healthy while every copy goes nowhere.
     */
    private fun checkWatcher() {
        if (!ClipWatch.isEnabled(this) || ClipWatch.connected) {
            return
        }
        try {
            val open = PendingIntent.getActivity(
                this, 1, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                PendingIntent.FLAG_IMMUTABLE
            )
            val builder = if (Build.VERSION.SDK_INT >= 26) {
                Notification.Builder(this, ATTENTION_CHANNEL)
            } else {
                Notification.Builder(this)
            }
            val notification = builder
                .setContentTitle("Copy watching is off")
                .setContentText("Tap to switch it back on, then copies send again.")
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26) {
                val channel = NotificationChannel(
                    ATTENTION_CHANNEL, "Needs attention", NotificationManager.IMPORTANCE_DEFAULT
                )
                manager.createNotificationChannel(channel)
            }
            manager.notify(ATTENTION_ID, notification)
        } catch (e: Exception) {
        }
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("ClipSync")
            .setContentText(status)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun updateStatus(text: String) {
        status = text
        pushStatus()
    }

    private fun pushStatus() {
        main.post {
            try {
                getSystemService(NotificationManager::class.java)
                    .notify(NOTIFICATION_ID, buildNotification())
            } catch (e: Exception) {
                // notification is cosmetic
            }
        }
    }
}

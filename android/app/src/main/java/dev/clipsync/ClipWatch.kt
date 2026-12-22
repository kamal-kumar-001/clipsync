package dev.clipsync

import android.accessibilityservice.AccessibilityService
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent

/**
 * The way this phone tells the app that a copy happened.
 *
 * Android gives no clipboard callback to an app that is not in front, and this
 * MIUI build refuses to grant READ_LOGS over adb, so the logcat trick the app
 * shipped with cannot work here. An accessibility service is the one route
 * that is allowed without root: the user switches it on once, and from then on
 * it sees a copy click or the system's own clipboard window and hands the
 * moment to the service, which reads the clipboard and sends it.
 */
class ClipWatch : AccessibilityService() {

    companion object {
        private const val WATCHDOG_MS = 30_000L

        /** True while the system has us bound. False after a kill Android counts as a crash. */
        @Volatile var connected: Boolean = false

        private val COPY_WORDS = listOf(
            "copy", "copied", "clipboard", "复制", "复制到剪贴板", "copiar", "copier", "kopieren"
        )

        fun isEnabled(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return enabled.split(':').any {
                it.equals(context.packageName + "/" + ClipWatch::class.java.name, true)
            }
        }
    }

    /**
     * The watcher is the anchor. The system binds it and rebinds it after a
     * kill, where nothing else in the app survives, so it starts the sync
     * service on every bind and keeps checking that it is still there.
     */
    private val handler = Handler(Looper.getMainLooper())

    private val watchdog = object : Runnable {
        override fun run() {
            try {
                if (!ClipSyncService.alive) {
                    ClipSyncService.note("sync service was gone, starting it")
                    ClipSyncService.ensureRunning(this@ClipWatch)
                }
            } catch (e: Exception) {
            }
            handler.postDelayed(this, WATCHDOG_MS)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        // Nothing in here may throw: an exception that escapes this callback
        // kills the process and Android records the watcher as crashed, after
        // which it is not rebound until the app is opened again.
        connected = true
        try {
            ClipSyncService.note("copy watcher on")
            ClipSyncService.ensureRunning(this)
            ClipSyncJobService.schedule(this)
        } catch (e: Exception) {
        }
        handler.removeCallbacks(watchdog)
        handler.postDelayed(watchdog, WATCHDOG_MS)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        connected = false
        handler.removeCallbacks(watchdog)
        ClipSyncService.note("copy watcher off")
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        connected = false
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: ""
        val cls = event.className?.toString() ?: ""
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED
        ) {
            ClipSyncService.noteEvent(pkg + "/" + cls + "#" + event.eventType)
        }
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                if (looksLikeCopyClick(event)) copied()
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (looksLikeClipboardWindow(event)) copied()
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> {
                // a selection alone is not a copy; it only arms the next click
                selectedAt = System.currentTimeMillis()
            }
        }
    }

    @Volatile private var selectedAt: Long = 0

    private fun looksLikeCopyClick(event: AccessibilityEvent): Boolean {
        if (isSystemSurface(event)) return false
        val node = event.source ?: return false
        val label = listOfNotNull(
            node.text?.toString(),
            node.contentDescription?.toString()
        ).joinToString(" ").lowercase()
        if (label.isEmpty()) return false
        val nearSelection = System.currentTimeMillis() - selectedAt < 20000
        return COPY_WORDS.any { label.contains(it) } || nearSelection
    }

    /**
     * The one place that decides whether a window change could be a copy.
     *
     * It used to answer yes for anything from "android" or SystemUI, which is
     * how it answered yes to the app-lock fingerprint prompt and locked the
     * phone out of every locked app. A system window is now only ever a copy
     * when its own class name says clipboard; the lock, keyguard, biometric
     * and security surfaces are excluded outright, and anything unknown in a
     * system package means do nothing.
     */
    private fun looksLikeClipboardWindow(event: AccessibilityEvent): Boolean {
        val pkg = event.packageName?.toString() ?: return false
        val cls = event.className?.toString() ?: ""
        if (isSystemSurface(event)) return false
        if (pkg == "com.android.systemui" || pkg == "android") {
            // The system's clipboard preview is the only system window we act on.
            return cls.contains("clipboard", true)
        }
        return cls.contains("clipboard", true)
    }

    /**
     * Lock screen, keyguard, biometric prompts, the security centre and the
     * power menu are things the user is in the middle of. We never read the
     * clipboard there and never touch them.
     */
    /**
     * A line per ignored system window, so that "we ignored the lock screen"
     * can be shown from logcat next time instead of inferred from a missing
     * overlay. Deduplicated per window so a stuck dialog cannot flood the log.
     */
    private var lastIgnoredSignature: String = ""
    private var lastIgnoredAt: Long = 0L

    private fun noteIgnored(pkg: String, cls: String, type: Int) {
        val signature = pkg + "/" + cls + "#" + type
        val now = System.currentTimeMillis()
        if (signature == lastIgnoredSignature && now - lastIgnoredAt < 5_000) return
        lastIgnoredSignature = signature
        lastIgnoredAt = now
        Log.i("clipsync", "ignored system window " + signature)
    }

    private fun isSystemSurface(event: AccessibilityEvent): Boolean {
        val pkg = event.packageName?.toString() ?: return true
        val cls = event.className?.toString() ?: ""
        val blockedPackages = setOf(
            "android",
            "com.android.systemui",
            "com.android.keyguard",
            "com.miui.securitycenter",
            "com.miui.aod",
            "com.miui.systemui",
            "com.android.settings",
            "com.google.android.permissioncontroller"
        )
        if (pkg in blockedPackages) {
            // A clipboard preview is the single exception, and it names itself.
            val blocked = !cls.contains("clipboard", true)
            if (blocked) noteIgnored(pkg, cls, event.eventType)
            return blocked
        }
        val blockedWords = listOf(
            "keyguard", "biometric", "fingerprint", "confirmdevicecredential",
            "lockscreen", "password", "pincode", "simlock", "usbdebugging"
        )
        val blocked = blockedWords.any { cls.contains(it, true) }
        if (blocked) noteIgnored(pkg, cls, event.eventType)
        return blocked
    }

    private fun copied() {
        try {
            copySeen()
        } catch (e: Exception) {
        }
    }

    private fun copySeen() {
        val text = readClipboard()
        if (!ClipSyncService.alive) {
            // The service is not up, so this copy would be dropped while it
            // starts. Leave a mark and let the service read the clipboard once
            // it is running, so a swipe costs nothing.
            getSharedPreferences("clipsync", Context.MODE_PRIVATE).edit()
                .putBoolean("pendingRead", true).apply()
        }
        ClipSyncService.onCopySeen(this, text)
    }

    /** Null when the system will not show the clipboard to a background app. */
    private fun readClipboard(): String? = try {
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
    } catch (e: Exception) {
        null
    }
}

package dev.clipsync

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var codeField: EditText
    private lateinit var relayField: EditText
    private lateinit var statusView: TextView
    private lateinit var backgroundView: TextView
    private lateinit var overlayView: TextView
    private lateinit var accessView: TextView
    private lateinit var eventView: TextView
    private lateinit var historyBox: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("clipsync", MODE_PRIVATE)

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(48, 72, 48, 48)

        val scroll = ScrollView(this)
        scroll.addView(root)
        setContentView(scroll)

        val title = TextView(this)
        title.text = "ClipSync"
        title.textSize = 26f
        title.setTypeface(null, Typeface.BOLD)
        root.addView(title)

        statusView = TextView(this)
        statusView.text = ClipSyncService.status
        statusView.textSize = 15f
        statusView.setPadding(0, 12, 0, 12)
        root.addView(statusView)

        root.addView(label("Pairing code"))
        codeField = EditText(this)
        codeField.hint = "the code shown on the Mac"
        codeField.setText(prefs.getString("code", ""))
        root.addView(codeField)

        root.addView(label("Relay"))
        relayField = EditText(this)
        relayField.hint = ClipSyncService.DEFAULT_RELAY
        relayField.setText(prefs.getString("relay", ClipSyncService.DEFAULT_RELAY))
        root.addView(relayField)

        val connect = Button(this)
        connect.text = "Connect"
        connect.setOnClickListener { connectNow() }
        root.addView(connect)

        val disconnect = Button(this)
        disconnect.text = "Disconnect"
        disconnect.setOnClickListener {
            stopService(Intent(this, ClipSyncService::class.java))
            statusView.text = "Disconnected"
        }
        root.addView(disconnect)

        val heading = TextView(this)
        heading.text = "Background sending"
        heading.textSize = 18f
        heading.setTypeface(null, Typeface.BOLD)
        heading.setPadding(0, 36, 0, 8)
        root.addView(heading)

        backgroundView = TextView(this)
        backgroundView.textSize = 14f
        root.addView(backgroundView)

        accessView = TextView(this)
        accessView.textSize = 14f
        root.addView(accessView)

        val accessButton = Button(this)
        accessButton.text = "Allow copy watching"
        accessButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        root.addView(accessButton)

        overlayView = TextView(this)
        overlayView.textSize = 14f
        overlayView.setPadding(0, 8, 0, 8)
        root.addView(overlayView)

        val overlayButton = Button(this)
        overlayButton.text = "Allow display over other apps"
        overlayButton.setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        }
        root.addView(overlayButton)

        eventView = TextView(this)
        eventView.textSize = 13f
        eventView.setPadding(0, 16, 0, 0)
        root.addView(eventView)

        val historyHeading = TextView(this)
        historyHeading.text = "Recent clips"
        historyHeading.textSize = 18f
        historyHeading.setTypeface(null, Typeface.BOLD)
        historyHeading.setPadding(0, 36, 0, 8)
        root.addView(historyHeading)

        historyBox = LinearLayout(this)
        historyBox.orientation = LinearLayout.VERTICAL
        root.addView(
            historyBox,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        askForNotifications()

        // adb can launch this activity with a code, which is how the pairing
        // proof is driven from the Mac without typing on the phone:
        //   am start -n dev.clipsync/.MainActivity -e pair_code ABCD2345
        val pushed = intent?.getStringExtra("pair_code").orEmpty()
        if (pushed.isNotEmpty()) {
            codeField.setText(Pair.normalize(pushed))
            connectNow()
        }
    }

    private fun label(text: String): TextView {
        val view = TextView(this)
        view.text = text
        view.textSize = 14f
        view.setPadding(0, 20, 0, 4)
        return view
    }

    override fun onResume() {
        super.onResume()
        ClipSyncService.refreshPermissions(this)
        val prefs = getSharedPreferences("clipsync", MODE_PRIVATE)
        val relay = prefs.getString("relay", ClipSyncService.DEFAULT_RELAY) ?: ClipSyncService.DEFAULT_RELAY
        if (ClipSyncService.hasKey(this) && !ClipSyncService.isConnected) {
            ClipSyncService.start(this, "", "", relay)
        }
        statusView.text = ClipSyncService.status
        showPermissions()
        showHistory()
        if (ClipSyncService.isConnected) ClipSyncService.flush(this)
    }

    private fun showPermissions() {
        backgroundView.text = if (ClipSyncService.canReadLogs) {
            "Background reading: granted. Copies made in other apps are sent without opening this app."
        } else {
            "Background reading: not granted. Copies only send while this app is open. The one-time setup in the README turns this on."
        }
        accessView.text = if (ClipWatch.isEnabled(this)) {
            "Copy watching: on. Copies made in other apps are sent without opening ClipSync."
        } else {
            "Copy watching: off. Turn on ClipSync copy watcher in Settings, Accessibility, and copies made in other apps are sent without opening ClipSync."
        }
        overlayView.text = if (ClipSyncService.canDrawOverlays) {
            "Display over other apps: on."
        } else {
            "Display over other apps: off. Needed to read the clipboard right after a copy made in another app."
        }
        eventView.text = "Last event: " + ClipSyncService.lastEvent
    }

    private fun showHistory() {
        historyBox.removeAllViews()
        val prefs = getSharedPreferences("clipsync", MODE_PRIVATE)
        val array = try {
            JSONArray(prefs.getString("history", "[]"))
        } catch (e: Exception) {
            JSONArray()
        }
        if (array.length() == 0) {
            val empty = TextView(this)
            empty.text = "Nothing yet."
            empty.textSize = 14f
            historyBox.addView(empty)
            return
        }
        val stamp = SimpleDateFormat("HH:mm", Locale.getDefault())
        for (i in 0 until array.length()) {
            val entry = array.getJSONObject(i)
            val text = entry.optString("text")
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            val label = TextView(this)
            label.text = "%s  %s  %s".format(
                stamp.format(Date(entry.optLong("ts"))),
                if (entry.optString("dir") == "mac") "from Mac" else "to Mac",
                text.replace("\n", " ").take(80)
            )
            label.textSize = 14f
            label.setPadding(0, 12, 0, 12)
            label.layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
            label.setOnClickListener { copyToClipboard(text) }
            row.addView(label)
            val remove = TextView(this)
            remove.text = "x"
            remove.textSize = 18f
            remove.setPadding(28, 12, 4, 12)
            remove.setOnClickListener {
                removeHistory(i)
                showHistory()
            }
            row.addView(remove)
            historyBox.addView(row)
        }
    }

    private fun removeHistory(index: Int) {
        val prefs = getSharedPreferences("clipsync", MODE_PRIVATE)
        val array = try {
            JSONArray(prefs.getString("history", "[]"))
        } catch (e: Exception) {
            JSONArray()
        }
        val fresh = JSONArray()
        for (i in 0 until array.length()) {
            if (i != index) fresh.put(array.getJSONObject(i))
        }
        prefs.edit().putString("history", fresh.toString()).apply()
    }

    private fun copyToClipboard(text: String) {
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText("clipsync", text))
        statusView.text = "Copied to the clipboard"
    }

    private fun connectNow() {
        val code = Pair.normalize(codeField.text.toString())
        val relay = relayField.text.toString().trim().ifEmpty { ClipSyncService.DEFAULT_RELAY }
        if (code.length < 6) {
            statusView.text = "Enter the code shown on the Mac"
            return
        }
        getSharedPreferences("clipsync", MODE_PRIVATE)
            .edit()
            .putString("code", code)
            .putString("relay", relay)
            .apply()
        statusView.text = "Looking for the code on the relay..."
        Thread({
            val key = Pair.claim(relay, code) { note ->
                runOnUiThread { statusView.text = note }
            }
            runOnUiThread {
                if (key == null) {
                    statusView.text = "That code was not found. Check the Mac and try again."
                } else {
                    ClipSyncService.saveKey(this, key)
                    ClipSyncService.start(this, "", "", relay)
                    statusView.text = "Paired. Connecting..."
                }
            }
        }, "clipsync-pair").start()
    }

    private fun askForNotifications() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }
}

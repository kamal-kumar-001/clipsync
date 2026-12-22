package dev.clipsync

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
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

/**
 * One screen, and it answers one question: is this working right now.
 *
 * Nothing technical is on it. The relay address, the last internal event and
 * the disconnect action live behind Advanced, for whoever needs them, and are
 * out of the way for everyone else.
 */
class MainActivity : Activity() {

    private lateinit var statusDot: TextView
    private lateinit var statusTitle: TextView
    private lateinit var statusLine: TextView
    private lateinit var pairBox: LinearLayout
    private lateinit var codeField: EditText
    private lateinit var pairedBox: LinearLayout
    private lateinit var watchChip: TextView
    private lateinit var overlayChip: TextView
    private lateinit var watchRow: LinearLayout
    private lateinit var overlayRow: LinearLayout
    private lateinit var historyBox: LinearLayout
    private lateinit var advancedBox: LinearLayout
    private lateinit var relayField: EditText
    private lateinit var eventView: TextView

    private val ink = Color.parseColor("#111318")
    private val muted = Color.parseColor("#6B7280")
    private val line = Color.parseColor("#E5E7EB")
    private val good = Color.parseColor("#137333")
    private val warn = Color.parseColor("#B45309")
    private val card = Color.parseColor("#F6F7F9")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("clipsync", MODE_PRIVATE)

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Color.WHITE)
        root.setPadding(dp(24), dp(40), dp(24), dp(32))

        val scroll = ScrollView(this)
        scroll.setBackgroundColor(Color.WHITE)
        scroll.addView(root)
        setContentView(scroll)

        val wordmark = TextView(this)
        wordmark.text = "ClipSync"
        wordmark.textSize = 15f
        wordmark.setTextColor(muted)
        wordmark.letterSpacing = 0.08f
        root.addView(wordmark)

        val statusRow = LinearLayout(this)
        statusRow.orientation = LinearLayout.HORIZONTAL
        statusRow.gravity = Gravity.CENTER_VERTICAL
        statusRow.setPadding(0, dp(18), 0, 0)
        statusDot = TextView(this)
        statusDot.text = "●"
        statusDot.textSize = 18f
        statusDot.setPadding(0, 0, dp(10), 0)
        statusRow.addView(statusDot)
        statusTitle = TextView(this)
        statusTitle.textSize = 28f
        statusTitle.setTypeface(null, Typeface.BOLD)
        statusTitle.setTextColor(ink)
        statusRow.addView(statusTitle)
        root.addView(statusRow)

        statusLine = TextView(this)
        statusLine.textSize = 15f
        statusLine.setTextColor(muted)
        statusLine.setPadding(0, dp(6), 0, dp(4))
        root.addView(statusLine)

        pairBox = LinearLayout(this)
        pairBox.orientation = LinearLayout.VERTICAL
        pairBox.setPadding(0, dp(22), 0, 0)
        val pairLabel = TextView(this)
        pairLabel.text = "Code from your Mac"
        pairLabel.textSize = 13f
        pairLabel.setTextColor(muted)
        pairBox.addView(pairLabel)
        codeField = EditText(this)
        codeField.hint = "8 characters"
        codeField.textSize = 22f
        codeField.setTypeface(Typeface.MONOSPACE)
        codeField.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        codeField.setText(prefs.getString("code", ""))
        codeField.setPadding(0, dp(10), 0, dp(10))
        pairBox.addView(codeField)
        val pairButton = Button(this)
        pairButton.text = "Pair with Mac"
        pairButton.setBackgroundColor(ink)
        pairButton.setTextColor(Color.WHITE)
        pairButton.setOnClickListener { connectNow() }
        pairBox.addView(pairButton)
        root.addView(pairBox)

        pairedBox = LinearLayout(this)
        pairedBox.orientation = LinearLayout.VERTICAL
        root.addView(pairedBox)

        val setupHeading = TextView(this)
        setupHeading.text = "In the background"
        setupHeading.textSize = 13f
        setupHeading.setTextColor(muted)
        setupHeading.letterSpacing = 0.06f
        setupHeading.setPadding(0, dp(30), 0, dp(10))
        root.addView(setupHeading)

        watchRow = row("Copy watching", "Sees a copy made in any app")
        watchChip = watchRow.getChildAt(1) as TextView
        watchRow.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        root.addView(watchRow)

        overlayRow = row("Display over other apps", "Reads the clipboard the moment you copy")
        overlayChip = overlayRow.getChildAt(1) as TextView
        overlayRow.setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        }
        root.addView(overlayRow)

        val historyHeading = TextView(this)
        historyHeading.text = "Recent clips"
        historyHeading.textSize = 13f
        historyHeading.setTextColor(muted)
        historyHeading.letterSpacing = 0.06f
        historyHeading.setPadding(0, dp(32), 0, dp(10))
        root.addView(historyHeading)

        historyBox = LinearLayout(this)
        historyBox.orientation = LinearLayout.VERTICAL
        root.addView(historyBox)

        val advancedToggle = TextView(this)
        advancedToggle.text = "Advanced"
        advancedToggle.textSize = 13f
        advancedToggle.setTextColor(muted)
        advancedToggle.setPadding(0, dp(36), 0, 0)
        root.addView(advancedToggle)

        advancedBox = LinearLayout(this)
        advancedBox.orientation = LinearLayout.VERTICAL
        advancedBox.visibility = LinearLayout.GONE
        advancedToggle.setOnClickListener {
            advancedBox.visibility =
                if (advancedBox.visibility == LinearLayout.VISIBLE) LinearLayout.GONE
                else LinearLayout.VISIBLE
        }

        val relayLabel = TextView(this)
        relayLabel.text = "Relay"
        relayLabel.textSize = 13f
        relayLabel.setTextColor(muted)
        relayLabel.setPadding(0, dp(14), 0, 0)
        advancedBox.addView(relayLabel)
        relayField = EditText(this)
        relayField.setText(prefs.getString("relay", ClipSyncService.DEFAULT_RELAY))
        relayField.textSize = 14f
        advancedBox.addView(relayField)

        val disconnect = TextView(this)
        disconnect.text = "Stop syncing"
        disconnect.textSize = 14f
        disconnect.setTextColor(warn)
        disconnect.setPadding(0, dp(18), 0, 0)
        disconnect.setOnClickListener {
            stopService(Intent(this, ClipSyncService::class.java))
            refresh()
        }
        advancedBox.addView(disconnect)

        eventView = TextView(this)
        eventView.textSize = 12f
        eventView.setTextColor(muted)
        eventView.setPadding(0, dp(14), 0, 0)
        advancedBox.addView(eventView)
        root.addView(advancedBox)

        askForNotifications()

        // adb can launch this activity with a code, which is how pairing is
        // driven from the Mac without typing on the phone:
        //   am start -n dev.clipsync/.MainActivity -e pair_code ABCD2345
        val pushed = intent?.getStringExtra("pair_code").orEmpty()
        if (pushed.isNotEmpty()) {
            codeField.setText(Pair.normalize(pushed))
            connectNow()
        }
    }

    // --- layout helpers ---------------------------------------------------

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun rounded(fill: Int, radius: Int): GradientDrawable {
        val shape = GradientDrawable()
        shape.setColor(fill)
        shape.cornerRadius = dp(radius).toFloat()
        return shape
    }

    private fun chip(): TextView {
        val view = TextView(this)
        view.textSize = 13f
        view.setPadding(dp(12), dp(6), dp(12), dp(6))
        return view
    }

    private fun row(title: String, subtitle: String): LinearLayout {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(0, dp(14), 0, dp(14))

        val texts = LinearLayout(this)
        texts.orientation = LinearLayout.VERTICAL
        val name = TextView(this)
        name.text = title
        name.textSize = 16f
        name.setTextColor(ink)
        texts.addView(name)
        val under = TextView(this)
        under.text = subtitle
        under.textSize = 13f
        under.setTextColor(muted)
        under.setPadding(0, dp(2), 0, 0)
        texts.addView(under)
        row.addView(
            texts,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        row.addView(chip())
        return row
    }

    // --- state ------------------------------------------------------------

    override fun onResume() {
        super.onResume()
        ClipSyncService.refreshPermissions(this)
        val prefs = getSharedPreferences("clipsync", MODE_PRIVATE)
        val relay = prefs.getString("relay", ClipSyncService.DEFAULT_RELAY) ?: ClipSyncService.DEFAULT_RELAY
        if (ClipSyncService.hasKey(this) && !ClipSyncService.isConnected) {
            ClipSyncService.start(this, "", "", relay)
        }
        refresh()
        handler.removeCallbacks(ticker)
        handler.postDelayed(ticker, 2000)
        if (ClipSyncService.isConnected) ClipSyncService.flush(this)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 2000)
        }
    }
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    private fun refresh() {
        val paired = ClipSyncService.hasKey(this)

        pairBox.visibility = if (paired) LinearLayout.GONE else LinearLayout.VISIBLE
        pairedBox.visibility = LinearLayout.GONE

        when (ClipSyncService.liveState(this)) {
            "unpaired" -> {
                statusDot.setTextColor(Color.parseColor("#9CA3AF"))
                statusTitle.text = "Not paired yet"
                statusLine.text = "Open ClipSync on your Mac, run the pair command it prints, and type the code below."
            }
            "connected" -> {
                statusDot.setTextColor(good)
                statusTitle.text = "Connected"
                statusLine.text = "Copy on either device. It arrives on the other one."
            }
            "reconnecting" -> {
                statusDot.setTextColor(warn)
                statusTitle.text = "Reconnecting"
                statusLine.text = "The Mac is not answering yet. This keeps trying on its own."
            }
            else -> {
                statusDot.setTextColor(Color.parseColor("#9CA3AF"))
                statusTitle.text = "Not running"
                statusLine.text = "The background service is starting again."
            }
        }

        val watching = ClipWatch.isEnabled(this)
        watchChip.text = if (watching) "On" else "Turn on"
        watchChip.setTextColor(if (watching) good else Color.WHITE)
        watchChip.background = rounded(if (watching) Color.parseColor("#E8F3EC") else ink, 20)

        val overlaying = ClipSyncService.canDrawOverlays
        overlayChip.text = if (overlaying) "On" else "Turn on"
        overlayChip.setTextColor(if (overlaying) good else Color.WHITE)
        overlayChip.background = rounded(if (overlaying) Color.parseColor("#E8F3EC") else ink, 20)

        eventView.text = ClipSyncService.lastEvent
        showHistory()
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
            empty.text = "Nothing yet. Copy something on either device."
            empty.textSize = 14f
            empty.setTextColor(muted)
            empty.setPadding(0, dp(4), 0, dp(4))
            historyBox.addView(empty)
            return
        }
        val stamp = SimpleDateFormat("HH:mm", Locale.getDefault())
        for (i in 0 until array.length()) {
            val entry = array.getJSONObject(i)
            val text = entry.optString("text")
            val cardRow = LinearLayout(this)
            cardRow.orientation = LinearLayout.HORIZONTAL
            cardRow.gravity = Gravity.CENTER_VERTICAL
            cardRow.background = rounded(card, 14)
            cardRow.setPadding(dp(14), dp(12), dp(8), dp(12))

            val texts = LinearLayout(this)
            texts.orientation = LinearLayout.VERTICAL
            val preview = TextView(this)
            preview.text = text.replace("\n", " ").take(90)
            preview.textSize = 15f
            preview.setTextColor(ink)
            texts.addView(preview)
            val meta = TextView(this)
            meta.text = "%s  ·  %s".format(
                if (entry.optString("dir") == "mac") "From your Mac" else "Sent to your Mac",
                stamp.format(Date(entry.optLong("ts")))
            )
            meta.textSize = 12f
            meta.setTextColor(muted)
            meta.setPadding(0, dp(3), 0, 0)
            texts.addView(meta)
            cardRow.addView(
                texts,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )

            val remove = TextView(this)
            remove.text = "✕"
            remove.textSize = 15f
            remove.setTextColor(muted)
            remove.setPadding(dp(14), dp(8), dp(10), dp(8))
            remove.setOnClickListener {
                removeHistory(i)
                showHistory()
            }
            cardRow.addView(remove)

            cardRow.setOnClickListener { copyToClipboard(text) }
            val wrapper = LinearLayout(this)
            wrapper.orientation = LinearLayout.VERTICAL
            wrapper.setPadding(0, 0, 0, dp(8))
            wrapper.addView(cardRow)
            historyBox.addView(wrapper)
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
        statusLine.text = "Copied to your clipboard."
    }

    private fun connectNow() {
        val code = Pair.normalize(codeField.text.toString())
        val relay = relayField.text.toString().trim().ifEmpty { ClipSyncService.DEFAULT_RELAY }
        if (code.length < 6) {
            statusLine.text = "Type the eight characters your Mac is showing."
            return
        }
        getSharedPreferences("clipsync", MODE_PRIVATE)
            .edit()
            .putString("code", code)
            .putString("relay", relay)
            .apply()
        statusLine.text = "Looking for your Mac..."
        Thread({
            val key = Pair.claim(relay, code) { note ->
                runOnUiThread { statusLine.text = note }
            }
            runOnUiThread {
                if (key == null) {
                    statusLine.text = "That code has expired. Run the pair command on your Mac again."
                } else {
                    ClipSyncService.saveKey(this, key)
                    ClipSyncService.start(this, "", "", relay)
                    refresh()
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

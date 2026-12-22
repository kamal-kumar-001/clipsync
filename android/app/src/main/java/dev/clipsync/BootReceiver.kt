package dev.clipsync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** A paired phone comes back on its own after a restart. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!ClipSyncService.hasKey(context)) return
        ClipSyncJobService.schedule(context)
        val relay = context.getSharedPreferences("clipsync", Context.MODE_PRIVATE)
            .getString("relay", ClipSyncService.DEFAULT_RELAY) ?: ClipSyncService.DEFAULT_RELAY
        ClipSyncService.start(context, "", "", relay)
    }
}

package dev.clipsync

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/**
 * A second anchor, for the case the watcher cannot cover: if the app's process
 * is killed and Android refuses to rebind the accessibility service, the system
 * still runs this job on its own schedule and this starts the sync service
 * again. It is the slow path (fifteen minutes), and it is the only one that
 * survives a watcher Android has marked as crashed.
 */
class ClipSyncJobService : JobService() {

    companion object {
        private const val JOB_ID = 4201
        private const val INTERVAL_MS = 15 * 60 * 1000L

        fun schedule(context: Context) {
            val scheduler = try {
                context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            } catch (e: Exception) {
                return
            }
            try {
                if (scheduler.getPendingJob(JOB_ID) != null) return
            } catch (e: Exception) {
            }
            // A persisted job survives a reboot, and some builds refuse to
            // register one for an app they have not allowed to autostart. The
            // boot receiver covers the reboot case, so a plain job is still
            // worth having when persistence is refused.
            for (persisted in booleanArrayOf(true, false)) {
                val info = JobInfo.Builder(
                    JOB_ID,
                    ComponentName(context, ClipSyncJobService::class.java)
                )
                    .setPersisted(persisted)
                    .setPeriodic(INTERVAL_MS)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .build()
                try {
                    val result = scheduler.schedule(info)
                    android.util.Log.i("clipsync", "job scheduled persisted=" + persisted + " result=" + result)
                    if (result == JobScheduler.RESULT_SUCCESS) {
                        ClipSyncService.lastEvent = "background check armed"
                        return
                    }
                } catch (e: Exception) {
                    android.util.Log.w("clipsync", "job refused persisted=" + persisted + ": " + e)
                }
            }
            ClipSyncService.lastEvent = "the system would not arm the background check"
        }
    }

    override fun onStartJob(params: JobParameters?): Boolean {
        try {
            if (!ClipSyncService.alive) ClipSyncService.ensureRunning(this)
        } catch (e: Exception) {
        }
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}

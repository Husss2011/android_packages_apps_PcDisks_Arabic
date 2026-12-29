package org.lineageos.pcdisks

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.UserManager
import android.util.Log
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.lineageos.pcdisks.core.DaemonResult
import org.lineageos.pcdisks.core.Disk
import org.lineageos.pcdisks.core.DiskHealth
import org.lineageos.pcdisks.core.DisksClient
import org.lineageos.pcdisks.core.HealthStatus
import org.lineageos.pcdisks.core.HealthWatch

/**
 * Starts the daily disk health check in the person's user once it is unlocked. Android delivers
 * BOOT_COMPLETED in every user; the headless system user has nobody to tell, so it checks nothing.
 */
class HealthWatchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (isHeadlessSystemUser()) return
        val scheduler = context.getSystemService(JobScheduler::class.java)
        // Scheduled once: scheduling it again on every boot would start its day over.
        if (scheduler.getPendingJob(JOB_ID) != null) return
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, HealthWatchJob::class.java))
            .setPeriodic(TimeUnit.DAYS.toMillis(1))
            .setPersisted(true)
            .build()
        scheduler.schedule(job)
    }

    private fun isHeadlessSystemUser(): Boolean = UserManager.isHeadlessSystemUserMode() && Process.myUserHandle().isSystem

    private companion object {
        const val JOB_ID = 701
    }
}

/** Reads every disk's health once, keeps a line per disk and day, and warns when a disk gets worse. */
class HealthWatchJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        thread(name = "pcdisks-health-watch") {
            runCatching { check() }.onFailure { Log.w(TAG, "Health check failed", it) }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = true

    private fun check() {
        val readings = DaemonConnection.withClient { client -> readAll(client) } ?: return
        val today = System.currentTimeMillis() / TimeUnit.DAYS.toMillis(1)
        val historyFile = File(filesDir, HISTORY_FILE)
        var history = HealthWatch.parseHistory(historyFile.takeIf { it.exists() }?.readText().orEmpty())
        readings.forEach { (disk, health) ->
            val key = HealthWatch.keyOf(disk, health)
            history = HealthWatch.appendRecord(history, HealthWatch.Record(today, key, health.status, health.lifeUsed, health.temperature))
            warnIfWorse(key, disk, health.status)
        }
        historyFile.writeText(HealthWatch.formatHistory(history))
    }

    private fun readAll(client: DisksClient): List<Pair<Disk, DiskHealth>> {
        val snapshot = (client.list() as? DaemonResult.Ok)?.value ?: return emptyList()
        return snapshot.disks.filter(HealthWatch::isChecked).mapNotNull { disk ->
            (client.health(disk.name) as? DaemonResult.Ok)?.value?.let { disk to it }
        }
    }

    private fun warnIfWorse(key: String, disk: Disk, status: HealthStatus) {
        val store = getSharedPreferences(STORE, MODE_PRIVATE)
        val lastWarned = store.getString(key, null)?.let(HealthStatus::fromWire)
        if (!HealthWatch.shouldWarn(status, lastWarned)) return
        store.edit().putString(key, status.wire).apply()
        notify(key, disk, status)
    }

    private fun notify(key: String, disk: Disk, status: HealthStatus) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.health_watch_channel), NotificationManager.IMPORTANCE_HIGH),
        )
        val (title, text) = TEXTS.getValue(status)
        val name = disk.model.ifEmpty { disk.name }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE,
        )
        manager.notify(
            key, NOTIFICATION_ID,
            Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle(getString(title, name))
                .setContentText(getString(text))
                .setStyle(Notification.BigTextStyle().bigText(getString(text)))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
    }

    private companion object {
        const val TAG = "PcDisks"
        const val STORE = "health_watch"
        const val HISTORY_FILE = "health_history"
        const val CHANNEL = "disk_health"
        const val NOTIFICATION_ID = 701

        val TEXTS: Map<HealthStatus, Pair<Int, Int>> = mapOf(
            HealthStatus.WARNING to (R.string.health_watch_warning_title to R.string.health_watch_warning_text),
            HealthStatus.FAILING to (R.string.health_watch_failing_title to R.string.health_watch_failing_text),
        )
    }
}

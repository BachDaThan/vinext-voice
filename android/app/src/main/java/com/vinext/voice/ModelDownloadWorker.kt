package com.vinext.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

/**
 * Durable model download (Hạng mục 3): runs [SpeechEngine.downloadBlocking]
 * under WorkManager so a download started by an explicit tap survives the
 * user leaving the app, with a progress notification while foreground.
 *
 * Network constraint CONNECTED + exponential backoff: WorkManager retries
 * after a dropped connection, and ModelStore's HTTP Range resume continues
 * the `.part` file instead of starting over. Nothing downloads on app
 * start — the only enqueue site is the download button (SpeechEngine).
 *
 * Foreground: setForegroundAsync is best-effort. WorkManager's
 * SystemForegroundService is declared in AndroidManifest.xml with
 * foregroundServiceType="dataSync", which Android 14+ requires before it will
 * put a data-sync service in the foreground (without it the service throws
 * MissingForegroundServiceTypeException and the app crashes mid-download).
 * Start restrictions can still refuse it; then the download continues as a
 * plain background worker and progress still reaches the UI through
 * ModelStore state (the panel polls it). A refused foreground start must
 * never fail the download itself, and it is not retried per progress tick.
 */
class ModelDownloadWorker(
    context: Context,
    params: WorkerParameters,
) : Worker(context, params) {

    /** Cleared the first time Android refuses the foreground service. */
    @Volatile
    private var foregroundAllowed = true

    override fun doWork(): Result {
        val id = inputData.getString(KEY_ID) ?: return Result.failure()
        val engine = SpeechEngine.get(applicationContext)
        val notificationId = notificationIdFor(id)
        tryForeground(foregroundInfo(id, notificationId, 0L, 0L), id, 5)
        var lastNotifiedDone = -1L
        engine.downloadBlocking(
            id = id,
            isCancelled = { isStopped },
            onProgress = { done, total ->
                // Notifications at most ~4/s even on fast links.
                if (done - lastNotifiedDone >= NOTIFY_STEP_BYTES || total <= done) {
                    lastNotifiedDone = done
                    val info = foregroundInfo(id, notificationId, done, total)
                    // Once refused, keep updating the notification instead of
                    // asking again (each ask would throw on API 31+).
                    if (foregroundAllowed) tryForeground(info, id, 1)
                    if (!foregroundAllowed) notifyProgress(notificationId, id, done, total)
                }
            },
        )
        return when {
            isStopped -> Result.failure(workDataOf(KEY_ERROR to "cancelled"))
            engine.store.state(id) == ModelStore.State.READY -> Result.success()
            // A dropped connection is transient: retry with the exponential
            // backoff from enqueueDownload; ModelStore resumes the .part.
            // Bounded so a permanently broken URL cannot loop forever.
            runAttemptCount < MAX_ATTEMPTS -> Result.retry()
            else -> Result.failure(
                workDataOf(KEY_ERROR to (engine.downloadError(id) ?: "download failed")),
            )
        }
    }

    /**
     * Put the work in the foreground, or remember that Android said no.
     *
     * The exception types differ by release (ForegroundServiceStartNotAllowed
     * Exception on 31+, MissingForegroundServiceTypeException on 34+, and
     * WorkManager wraps them in an ExecutionException), so catch Throwable
     * and carry on: the download itself must not depend on it.
     */
    private fun tryForeground(info: ForegroundInfo, id: String, timeoutSeconds: Long): Boolean {
        if (!foregroundAllowed) return false
        return try {
            setForegroundAsync(info).get(timeoutSeconds, TimeUnit.SECONDS)
            true
        } catch (t: Throwable) {
            foregroundAllowed = false
            android.util.Log.w(TAG, "foreground refused for $id, background progress only: ${t.message}")
            false
        }
    }

    private fun foregroundInfo(id: String, notificationId: Int, done: Long, total: Long): ForegroundInfo {
        val notification = buildNotification(applicationContext, id, done, total)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notificationId, notification)
        }
    }

    private fun notifyProgress(notificationId: Int, id: String, done: Long, total: Long) {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        manager.notify(notificationId, buildNotification(applicationContext, id, done, total))
    }

    companion object {
        const val KEY_ID = "model_id"
        const val KEY_ERROR = "error"
        private const val TAG = "VinextVoiceDownload"
        private const val CHANNEL = "model_downloads"
        private const val NOTIFY_STEP_BYTES = 256L * 1024L
        private const val MAX_ATTEMPTS = 5

        fun notificationIdFor(id: String): Int = 1000 + (id.hashCode() and 0x3FFF)

        fun buildNotification(context: Context, id: String, done: Long, total: Long): Notification {
            if (Build.VERSION.SDK_INT >= 26) {
                val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                manager?.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL,
                        context.getString(R.string.channel_downloads),
                        NotificationManager.IMPORTANCE_LOW,
                    ).apply { setShowBadge(false) },
                )
            }
            val text = if (total > 0) {
                context.getString(R.string.state_downloading_fmt, EngineCatalog.formatSize(done), EngineCatalog.formatSize(total))
            } else {
                context.getString(R.string.state_downloading_unknown_fmt, EngineCatalog.formatSize(done))
            }
            val builder = if (Build.VERSION.SDK_INT >= 26) {
                NotificationCompat.Builder(context, CHANNEL)
            } else {
                @Suppress("DEPRECATION")
                NotificationCompat.Builder(context)
            }
            val max = if (total > 0 && total <= Int.MAX_VALUE) total.toInt() else 0
            return builder
                .setSmallIcon(R.drawable.ic_reading)
                .setContentTitle(context.getString(R.string.notification_download_title))
                .setContentText(text)
                .setOngoing(true)
                .setProgress(max, done.toInt().coerceAtMost(max.coerceAtLeast(0)), total > 0)
                .setOnlyAlertOnce(true)
                .build()
        }

        /** Drop the progress notification (called when work finishes). */
        fun cancelNotification(context: Context, id: String) {
            try {
                (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                    ?.cancel(notificationIdFor(id))
            } catch (_: Throwable) {
            }
        }

        /** Unique-work name shared with SpeechEngine.enqueueDownload. */
        fun workName(id: String): String = "model-download-$id"

        fun cancel(context: Context, id: String) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(workName(id))
            cancelNotification(context, id)
        }
    }
}

package com.vinext.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.util.Log

/**
 * Keeps [service] reading while the screen is off or Android saves battery.
 *
 * From the first sentence until the engine has been silent for 30 s the
 * service is in the foreground, with a small notification. In between it is
 * not taken down: from Android 12 on, an app in the background may not go back
 * to the foreground, and between two sentences the reader is just that.
 *
 * The service is only bound, by the reading app, and is not started as well:
 * then it cannot outlive its reader, and Android's "did not call
 * startForeground in time" crash cannot happen.
 *
 * Playing sound keeps the processor awake but rendering ahead does not, hence
 * the wake lock. Doze respects it because the service is in the foreground.
 */
class ReadingState(private val service: Service) {

    private var speaking = 0
    private var foreground = false

    private val wakeLock =
        (service.getSystemService(Context.POWER_SERVICE) as? PowerManager)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vinext:reading")
            ?.apply { setReferenceCounted(false) }

    /** Run [block], which speaks, in the foreground. */
    fun speak(block: () -> Unit) {
        synchronized(this) {
            speaking++
            enterForeground()
        }
        wakeLock?.acquire(LONGEST_REQUEST_MS)
        try {
            block()
        } finally {
            // Until the reader has sent its next sentence.
            wakeLock?.acquire(BETWEEN_REQUESTS_MS)
            synchronized(this) { speaking-- }
        }
    }

    /** Leave the foreground, unless a sentence has started meanwhile. */
    fun end() = synchronized(this) {
        if (speaking > 0 || !foreground) return
        foreground = false
        if (Build.VERSION.SDK_INT >= 24) {
            service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            service.stopForeground(true)
        }
    }

    private fun enterForeground() {
        if (foreground) return
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                service.startForeground(
                    NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                )
            } else {
                service.startForeground(NOTIFICATION, notification())
            }
            foreground = true
        } catch (e: RuntimeException) {
            // Android 12+: the reader started while it was in the background
            // itself. Speak all the same; the next sentence tries again. The
            // battery exemption (MainActivity) removes this limit.
            Log.w(TAG, "reading without a foreground service: ${e.message}")
        }
    }

    private fun notification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            val manager = service.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL, service.getString(R.string.channel_reading), NotificationManager.IMPORTANCE_LOW,
                ).apply { setShowBadge(false) },
            )
            Notification.Builder(service, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(service)
        }
        val open = PendingIntent.getActivity(
            service, 0, Intent(service, MainActivity::class.java),
            if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0,
        )
        return builder
            .setSmallIcon(R.drawable.ic_reading)
            .setContentTitle(service.getString(R.string.notification_reading))
            .setContentText(service.getString(R.string.notification_reading_hint))
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .build()
    }

    private companion object {
        const val TAG = "VinextVoice"
        const val CHANNEL = "reading"
        const val NOTIFICATION = 1

        /** A request holds at most 4000 characters, some minutes of speech. */
        const val LONGEST_REQUEST_MS = 15 * 60_000L
        const val BETWEEN_REQUESTS_MS = 5_000L
    }
}

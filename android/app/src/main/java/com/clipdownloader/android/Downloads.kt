package com.clipdownloader.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlin.concurrent.thread

/** The running lookup and download, and the last status, kept outside the screen so they survive rotation and the background. */
object Downloads {
    interface Ui {
        fun render()
        fun onPrefetch(info: Info)
    }

    /** The screen, while it is visible. */
    var ui: Ui? = null
    val main = Handler(Looper.getMainLooper())

    // All of these are only touched on the main thread.
    var prefetch: Prefetch? = null
        private set
    /** Details for [prefetch]'s link, once they arrived. */
    var info: Info? = null
        private set
    var job: DownloadJob? = null
        private set
    var status = "Ready"
    var statusKind = ""
    var permille = 0
    var lastFile: Uri? = null
    var lastName = ""
    var log: String? = null
    var lastClipboard: String? = null
    private var lastNotified = 0L

    /** Starts looking up a link's details; true if that link is already being looked up. */
    fun inspect(analyzed: Links.Analyzed?): Boolean {
        val url = analyzed?.url
        if (url != null && prefetch?.url == url) return true
        prefetch?.cancel()
        prefetch = null
        info = null
        if (analyzed != null && !analyzed.collection) {
            prefetch = Prefetch(analyzed.url, analyzed.site) { i ->
                main.post {
                    if (prefetch?.url == i.url) {
                        info = i
                        ui?.onPrefetch(i)
                    }
                }
            }
        }
        return false
    }

    /** Starts a download; returns an error message if it can't. */
    fun start(context: Context, o: Options): String? {
        if (job != null) return "A download is already running."
        val pf = prefetch?.takeIf { it.url == o.url }?.let { p ->
            // If prefetch just started (<250 ms ago), cancel it so Download runs one yt-dlp pass instead of two.
            if (!p.isReady && SystemClock.elapsedRealtime() - p.started < 250) {
                p.cancel()
                prefetch = null
                null
            } else p
        }
        var last = 0L
        // Called for every progress line; refresh the screen at most ~15 times a second.
        val j = DownloadJob(o) { text, pm ->
            val now = SystemClock.elapsedRealtime()
            if (pm in 0 until 1000 && now - last < 66) return@DownloadJob
            last = now
            main.post {
                if (job == null) return@post
                status = text
                statusKind = ""
                permille = pm
                ui?.render()
                if (now - lastNotified > 1000 || pm !in 0 until 1000) {
                    lastNotified = now
                    notifyProgress(context)
                }
            }
        }
        job = j
        status = "Starting…"
        statusKind = ""
        permille = -1
        lastFile = null
        log = null
        context.startForegroundService(Intent(context, DownloadService::class.java))

        thread {
            val started = SystemClock.elapsedRealtime()
            var outcome: Outcome? = null
            var message: String? = null
            var canceled = false
            try {
                outcome = j.execute(pf)
                if (outcome.files.isEmpty()) message = "Nothing was downloaded."
            } catch (e: Canceled) {
                canceled = true
            } catch (e: Failure) {
                message = e.message
            } catch (e: Exception) {
                message = Errors.friendly(e.message ?: e.toString())
            }
            val seconds = (SystemClock.elapsedRealtime() - started) / 1000.0
            main.post {
                job = null
                when {
                    canceled -> { status = "Canceled."; statusKind = ""; permille = 0 }
                    message != null -> { status = message; statusKind = "error"; permille = 0; log = j.logText() }
                    else -> {
                        val o = outcome!!
                        lastFile = o.files.last()
                        lastName = o.names.last()
                        val what = if (o.files.size == 1) lastName else "${o.files.size} files"
                        status = "✓ Done in %.1f s  —  %s%s".format(seconds, what, if (o.partial) " (some videos failed)" else "")
                        statusKind = "success"
                        permille = 1000
                    }
                }
                context.stopService(Intent(context, DownloadService::class.java))
                if (ui == null && !canceled) notifyDone(context)
                ui?.render()
            }
        }
        return null
    }

    fun cancel() {
        job?.cancel() ?: return
        status = "Canceling…"
        ui?.render()
    }

    // ---- Notifications
    private const val PROGRESS_ID = 1
    private const val DONE_ID = 2

    private fun builder(context: Context, channel: String, name: String, importance: Int): Notification.Builder {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(channel, name, importance))
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(context, channel).setSmallIcon(R.drawable.ic_stat).setContentIntent(open)
    }

    fun progressNotification(context: Context): Notification {
        val cancel = PendingIntent.getService(
            context, 1, Intent(context, DownloadService::class.java).setAction("cancel"), PendingIntent.FLAG_IMMUTABLE,
        )
        return builder(context, "progress", "Download progress", NotificationManager.IMPORTANCE_LOW)
            .setContentTitle("Downloading")
            .setContentText(status)
            .setProgress(1000, permille.coerceAtLeast(0), permille < 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "Cancel", cancel).build())
            .build()
    }

    private fun notifyProgress(context: Context) {
        if (job != null) context.getSystemService(NotificationManager::class.java).notify(PROGRESS_ID, progressNotification(context))
    }

    private fun notifyDone(context: Context) {
        val n = builder(context, "done", "Finished downloads", NotificationManager.IMPORTANCE_DEFAULT)
            .setContentTitle(if (statusKind == "success") "Download finished" else "Download failed")
            .setContentText(if (statusKind == "success") lastName else status)
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(DONE_ID, n)
    }

    const val NOTIFICATION_ID = PROGRESS_ID
}

/** Keeps the app alive while a download runs in the background. */
class DownloadService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(Downloads.NOTIFICATION_ID, Downloads.progressNotification(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (Downloads.job == null) stopSelf()
        if (intent?.action == "cancel") Downloads.cancel()
        return START_NOT_STICKY
    }

    // Android 15+ stops data-sync services after 6 hours a day.
    override fun onTimeout(startId: Int, fgsType: Int) {
        Downloads.cancel()
        stopSelf()
    }
}

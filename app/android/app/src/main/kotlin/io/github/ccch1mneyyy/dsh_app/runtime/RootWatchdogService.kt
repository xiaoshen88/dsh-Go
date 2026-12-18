package io.github.ccch1mneyyy.dsh_app.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import io.github.ccch1mneyyy.dsh_app.MainActivity
import io.github.ccch1mneyyy.dsh_app.R
import io.github.ccch1mneyyy.dsh_app.i18n.AppStrings

/**
 * 「Root 支持 › 守护服务」: a foreground service that starts the engine again when it
 * stops on its own. Only runs while [RootSupport.daemon] is on.
 *
 * It never fights the person: a phase of STOPPING means they asked, and a run of
 * [MAX_ATTEMPTS] failed restarts in a row stops the service (a broken runtime is
 * not something to keep hammering). A start that then runs resets the count.
 */
class RootWatchdogService : Service() {
    private val tick = object : Runnable {
        override fun run() {
            if (!step()) return
            handler.postDelayed(this, INTERVAL_MS)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var attempts = 0
    private var sawRunning = false
    private var stoppedByUser = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            RootSupport.setDaemon(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!RootSupport.daemon(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground()
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, INTERVAL_MS)
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        super.onDestroy()
    }

    /** One look at the engine. Returns whether the service should keep ticking. */
    private fun step(): Boolean {
        if (!RootSupport.daemon(this)) {
            stopSelf()
            return false
        }
        val controller = RuntimeController.get(this)
        when (controller.phase) {
            RuntimeController.Phase.STOPPING -> stoppedByUser = true
            RuntimeController.Phase.STARTING, RuntimeController.Phase.RUNNING -> {
                stoppedByUser = false
                if (!sawRunning) {
                    sawRunning = true
                    attempts = 0
                }
            }
            RuntimeController.Phase.INSTALLED, RuntimeController.Phase.ERROR -> {
                // A stop the person asked for stays stopped until they start it again.
                if (stoppedByUser) return true
                if (attempts >= MAX_ATTEMPTS) {
                    stopSelf()
                    return false
                }
                attempts++
                sawRunning = false
                runCatching {
                    controller.start(
                        emptyMap(),
                        phoneStorage = LaunchStart.phoneStorage(this),
                        mode = null,
                        visualReplies = LaunchStart.visualReplies(this),
                    )
                }
            }
            else -> Unit
        }
        return true
    }

    private fun startForeground() {
        ensureChannel(this)
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, RootWatchdogService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        val notification = builder
            .setSmallIcon(R.drawable.ic_stat_dsh)
            .setContentTitle(AppStrings.get(this, R.string.service_title))
            .setContentText(AppStrings.get(this, R.string.root_daemon_text))
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, AppStrings.get(this, R.string.root_daemon_stop), stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val CHANNEL_ID = "dsh-root-daemon"
        private const val NOTIFICATION_ID = 4211
        private const val ACTION_STOP = "io.github.ccch1mneyyy.dsh_app.root.DAEMON_STOP"
        private const val INTERVAL_MS = 20_000L
        private const val MAX_ATTEMPTS = 3

        /** Idempotent: a second start while it runs is a no-op beyond the notification. */
        fun start(context: Context) {
            if (!RootSupport.daemon(context)) return
            val intent = Intent(context, RootWatchdogService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, RootWatchdogService::class.java)) }
        }

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    AppStrings.get(context, R.string.root_daemon_channel),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = AppStrings.get(context, R.string.root_daemon_channel_description)
                    setShowBadge(false)
                },
            )
        }
    }
}

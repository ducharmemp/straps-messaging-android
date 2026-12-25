package straps.message.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper

internal object RefreshSchedule {
    private const val JOB = 1

    fun set(context: Context, enabled: Boolean): Boolean {
        return try {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return false
            if (!enabled) {
                scheduler.cancel(JOB)
                return true
            }
            if (scheduler.getPendingJob(JOB) != null) return true
            val job = JobInfo.Builder(JOB, ComponentName(context, PeriodicRefresh::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(15 * 60_000L)
                .setPersisted(true)
                .build()
            scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS
        } catch (_: RuntimeException) {
            false
        }
    }
}

class PeriodicRefresh : JobService() {
    @Volatile private var current: JobParameters? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (LiveRefresh.running || current != null) return false
        current = params
        return try {
            MainActivity.background(applicationContext, { current === params && !LiveRefresh.running }) {
                if (current === params) {
                    current = null
                    jobFinished(params, false)
                }
            }
            true
        } catch (_: RuntimeException) {
            current = null
            false
        }
    }

    override fun onStopJob(params: JobParameters): Boolean {
        current = null
        return false
    }

    override fun onDestroy() {
        current = null
        super.onDestroy()
    }
}

class LiveRefresh : Service() {
    companion object {
        private const val CHANNEL = "live_refresh"
        private const val STOP = "straps.message.android.STOP"
        var onChange: (() -> Unit)? = null
        @Volatile var running = false
            private set(value) {
                if (field == value) return
                field = value
                onChange?.invoke()
            }
    }

    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var session: Runnable? = null

    override fun onBind(intent: Intent) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == STOP) {
            stop()
        } else if (session == null) {
            try {
                startForeground(1, notification())
                running = true
                val poll = object : Runnable {
                    override fun run() {
                        if (session !== this) return
                        try {
                            MainActivity.background(applicationContext, { session === this }) {
                                if (session === this) handler.postDelayed(this, 5000)
                            }
                        } catch (_: RuntimeException) {
                            stop()
                        }
                    }
                }
                session = poll
                poll.run()
            } catch (_: RuntimeException) {
                stop()
            }
        }
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        val manager = checkNotNull(getSystemService(NotificationManager::class.java))
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Live refresh", NotificationManager.IMPORTANCE_LOW))
        val intent = Intent(this, LiveRefresh::class.java).setAction(STOP)
        val stop = PendingIntent.getService(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Straps Messages")
            .setContentText("Live refresh is on")
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    override fun onTimeout(startId: Int, fgsType: Int) = stop()

    private fun stop() {
        cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cancel() {
        session = null
        running = false
        handler.removeCallbacksAndMessages(null)
    }

    override fun onDestroy() {
        cancel()
        super.onDestroy()
    }
}

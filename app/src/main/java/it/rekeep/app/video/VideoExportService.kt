package it.rekeep.app.video

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import it.rekeep.app.MainActivity
import it.rekeep.app.R
import it.rekeep.app.work.ScanCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Outlives every screen, and ends with the process. */
internal object Exports {
    private var instance: VideoExports? = null

    fun of(context: Context): VideoExports = instance ?: context.applicationContext.let { app ->
        VideoExports(
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            AndroidVideoSource(app), AndroidExportTools(app), ScanCoordinator(app)::startOrResume,
        )
    }.also { instance = it }

    /** Only while ReKeep is on screen. */
    fun start(context: Context, request: ExportRequest) {
        val exports = of(context)
        if (!exports.start(request)) return
        try {
            ContextCompat.startForegroundService(context, Intent(context, VideoExportService::class.java))
        } catch (_: RuntimeException) {
            exports.stop()
        }
    }
}

/** Android lets the export go on, and shows it in a notification, while another app is on screen. */
class VideoExportService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var awake: PowerManager.WakeLock? = null
    private var watching = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val exports = Exports.of(this)
        try {
            // Not with ServiceCompat, which does not know the type of Android 15 and would leave the service without one.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(NOTIFICATION, notification(null), type())
            else startForeground(NOTIFICATION, notification(null))
        } catch (_: RuntimeException) {
            exports.stop()
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == CANCEL) exports.cancel()
        if (!watching) {
            watching = true
            @Suppress("WakelockTimeout")
            awake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ReKeep:export").apply { acquire(LONGEST_MS) }
            scope.launch {
                exports.state.collect { state ->
                    if (state is ExportState.Running) {
                        getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(state.percent))
                    } else {
                        ServiceCompat.stopForeground(this@VideoExportService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    /** Android 15 and later allow six hours a day. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Exports.of(this).stop()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        awake?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun type() =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC

    private fun notification(percent: Int?): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.export_channel), NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val cancel = PendingIntent.getService(
            this, 0, Intent(this, VideoExportService::class.java).setAction(CANCEL), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_rekeep_mark)
            .setContentTitle(getString(R.string.export_running))
            .setProgress(100, percent ?: 0, percent == null)
            .setContentIntent(open)
            .addAction(0, getString(R.string.export_cancel), cancel)
            .setOngoing(true).setOnlyAlertOnce(true)
            .build()
    }

    private companion object {
        const val CHANNEL = "video-export"
        const val NOTIFICATION = 1
        const val CANCEL = "it.rekeep.app.CANCEL_EXPORT"
        const val LONGEST_MS = 6 * 60 * 60 * 1_000L
    }
}

package io.github.tatarinovs.belka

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
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.tatarinovs.belka.core.AndroidPlatform
import io.github.tatarinovs.belka.core.BelkaCore
import io.github.tatarinovs.belka.core.TransferActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A foreground service that shows the transfer progress: while it runs,
 * Android does not freeze or kill the app, so the Rust side keeps transferring
 * with the screen off or another app open. It also keeps the media server
 * going while an external player streams from it.
 */
class TransferService : Service() {
    companion object {
        private const val CHANNEL = "transfers"
        private const val NOTIFICATION_ID = 1

        // The activity, poller and service callbacks all update this on the main thread.
        private var service: TransferService? = null
        private var startRequested = false
        private var last = TransferActivity()
        private var preparing = 0
        private var actionVersion = 0
        private var awaitingSnapshot = false

        private fun needed() =
            preparing > 0 || awaitingSnapshot || last.active > 0 || last.player.isNotEmpty()

        private fun actionChanged() {
            actionVersion++
            awaitingSnapshot = true
        }

        /** Reserve foreground execution while preparing a user-initiated transfer. */
        suspend fun <T> whilePreparing(context: Context, action: suspend () -> T): T {
            preparing++
            actionChanged()
            try {
                AndroidPlatform.askNotifications()
                requestStart(context)
                return action()
            } finally {
                preparing--
                actionChanged()
            }
        }

        /**
         * Starts the service for an external player before the player takes
         * the screen: an app in the background may not start one.
         */
        fun playing(context: Context, name: String) {
            last = last.copy(player = name)
            actionChanged()
            service?.refreshNotification()
            requestStart(context)
        }

        fun resume(context: Context) {
            if (needed()) requestStart(context)
        }

        private fun requestStart(context: Context) {
            if (service != null || startRequested) return
            startRequested = tryForeground {
                ContextCompat.startForegroundService(context, Intent(context, TransferService::class.java))
            }
        }

        suspend fun poll() {
            val version = actionVersion
            val activity = try {
                withContext(Dispatchers.IO) { BelkaCore.transferActivityBlocking() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("BelkaTransfers", "Cannot read transfer activity", e)
                return
            }
            // A snapshot taken before enqueueing must not stop a newly started service.
            if (version != actionVersion) return
            val changed = activity != last
            last = activity
            awaitingSnapshot = false
            val running = service ?: return
            if (!needed()) running.stopTransferService()
            else if (changed) running.refreshNotification()
        }

        private inline fun tryForeground(action: () -> Unit): Boolean {
            try {
                action()
                return true
            } catch (e: IllegalStateException) {
                Log.w("BelkaTransfers", "Foreground execution is currently unavailable", e)
            } catch (e: SecurityException) {
                Log.w("BelkaTransfers", "Foreground execution was denied", e)
            }
            return false
        }

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = context.getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(CHANNEL) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Передачи файлов", NotificationManager.IMPORTANCE_LOW),
                )
            }
        }

        private fun build(context: Context, args: TransferActivity): Notification {
            ensureChannel(context)
            val open = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            if (args.active == 0 && args.player.isNotEmpty()) {
                return NotificationCompat.Builder(context, CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_media_play)
                    .setContentTitle("Воспроизведение в плеере")
                    .setContentText(args.player)
                    .setContentIntent(open)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setSilent(true)
                    .build()
            }
            val title = when {
                args.active == 0 -> "Подготовка передачи…"
                args.uploads == args.active -> "Загрузка в облако: ${args.active}"
                args.uploads == 0 -> "Скачивание: ${args.active}"
                else -> "Передача файлов: ${args.active}"
            }
            val builder = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(
                    if (args.uploads > 0) android.R.drawable.stat_sys_upload else android.R.drawable.stat_sys_download,
                )
                .setContentTitle(title)
                .setContentText(args.name)
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
            if (args.totalBytes > 0) {
                val permille = (args.doneBytes * 1000 / args.totalBytes).toInt().coerceIn(0, 1000)
                builder.setProgress(1000, permille, false)
            } else {
                builder.setProgress(0, 0, true)
            }
            return builder.build()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun refreshNotification() {
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, build(this, last))
        } catch (e: SecurityException) {
            Log.w("BelkaTransfers", "Transfer notification was denied", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startRequested = false
        val notification = build(this, last)
        val started = tryForeground {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }
        if (started) service = this
        if (!started || !needed()) stopTransferService()
        return START_NOT_STICKY
    }

    private fun stopTransferService() {
        if (service === this) service = null
        stopSelf()
    }

    override fun onDestroy() {
        if (service === this) service = null
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopTransferService()
    }
}

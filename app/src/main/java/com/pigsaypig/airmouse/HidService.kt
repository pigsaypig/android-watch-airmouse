package com.pigsaypig.airmouse

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder

/**
 * Foreground service that keeps the process "foreground" so Android does not
 * unregister the HID mouse when the screen dims or another app is on top.
 */
class HidService : Service() {

    companion object {
        private const val CHANNEL = "airmouse"
        private const val NOTIF_ID = 1
        private const val ACTION_STOP = "com.pigsaypig.airmouse.STOP"

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, HidService::class.java))
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, HidService::class.java))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        HidController.log("Foreground service running", HidController.Level.OK)
        MotionController.init(this)
        HidController.start(this)
        return START_STICKY
    }

    override fun onDestroy() {
        MotionController.shutdown()
        HidController.stop()
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Air Mouse", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, HidService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("Air Mouse active")
            .setContentText("Watch is available as a Bluetooth mouse")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setOngoing(true)
            .build()
    }
}

package com.jonard.pocketcctv

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Binder
import android.os.Build
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService

class CctvService : LifecycleService() {

    inner class LocalBinder : Binder() {
        fun getService(): CctvService = this@CctvService
    }

    private val localBinder = LocalBinder()

    @Volatile
    var isArmed = false
        private set

    @Volatile
    var isRecording = false
        private set

    override fun onBind(intent: Intent): android.os.IBinder {
        super.onBind(intent)
        return localBinder
    }

    companion object {
        const val CHANNEL_ID = "pocket_cctv_service"
        const val NOTIFICATION_ID = 1001
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        super.onStartCommand(intent, flags, startId)

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("Pocket CCTV is running")
            .setContentText("Camera monitoring service is active")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()

        startForeground(NOTIFICATION_ID, notification)

        return START_STICKY
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Pocket CCTV Monitoring",
                NotificationManager.IMPORTANCE_LOW
            )

            val manager =
                getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            manager.createNotificationChannel(channel)
        }
    }
}

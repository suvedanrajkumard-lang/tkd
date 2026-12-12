package com.tkdpulse.host

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

class ScoringServerService : Service() {
    companion object {
        const val CHANNEL_ID = "tkd_pulse_server_channel"
        @Volatile var serverInstance: TkdScoringServer? = null
        @Volatile var isRunning = false
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isRunning) {
            val srv = TkdScoringServer(applicationContext, 8080, 45454)
            srv.start()
            serverInstance = srv
            isRunning = true
            val ip = srv.getPrimaryLocalIp()
            startForeground(1001, buildNotification("Host Live on Wi-Fi: http://$ip:8080"))
        }
        return START_STICKY
    }

    override fun onDestroy() {
        serverInstance?.stop()
        serverInstance = null
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "TKD Pulse Local Wi-Fi Server",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("TKD Pulse Pro Scoring Host")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_host_launcher)
            .setOngoing(true)
            .build()
    }
}

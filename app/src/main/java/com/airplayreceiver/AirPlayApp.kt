package com.airplayreceiver

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager

class AirPlayApp : Application() {

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
        }
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(channel)
        DisplaySettings.init(this)
    }

    companion object {
        const val CHANNEL_ID = "airplay_service"
    }
}

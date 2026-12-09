package com.airplayreceiver.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.airplayreceiver.AirPlayApp
import com.airplayreceiver.AirPlayState
import com.airplayreceiver.MainActivity
import com.airplayreceiver.airplay.NativeAirPlay
import com.airplayreceiver.DisplaySettings
import com.airplayreceiver.discovery.NsdRegistration
import com.airplayreceiver.ui.FloatingMirrorWindow
import android.content.res.Configuration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import java.io.File
import java.security.SecureRandom

class AirPlayService : Service(), NativeAirPlay.Listener {

    private val TAG = "AirPlayService"
    private var nsd: NsdRegistration? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var running = false
    private var scope: CoroutineScope? = null
    private var floatingWindow: FloatingMirrorWindow? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        floatingWindow?.onScreenChanged()
    }

    /** Shows the floating window while mirroring, when that mode is on and permitted. */
    private fun startFloatingWindow() {
        val window = FloatingMirrorWindow(
            this,
            onFullscreen = ::openFullscreen,
            onClose = { NativeAirPlay.nativeDisconnect() },
        )
        floatingWindow = window
        val s = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = s
        s.launch {
            combine(AirPlayState.status, DisplaySettings.floating, DisplaySettings.overlayAllowed) { status, floating, allowed ->
                status == AirPlayState.Status.MIRRORING && floating && allowed
            }.distinctUntilChanged().collect { show ->
                if (show) window.show() else window.hide()
            }
        }
        s.launch {
            AirPlayState.videoSize.filterNotNull().collect { (w, h) -> window.setVideoSize(w, h) }
        }
    }

    private fun stopFloatingWindow() {
        scope?.cancel()
        scope = null
        floatingWindow?.hide()
        floatingWindow = null
    }

    private fun openFullscreen() {
        DisplaySettings.setFloating(this, false)
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startAirPlay()
            ACTION_STOP -> stopAirPlay()
        }
        return START_NOT_STICKY
    }

    private fun startAirPlay() {
        if (running) return
        running = true
        AirPlayState.updateStatus(AirPlayState.Status.STARTING)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }

        val prefs = getSharedPreferences("airplay", Context.MODE_PRIVATE)
        val name = prefs.getString("name", null) ?: Build.MODEL
        // A stable MAC and key file keep the receiver's identity the same across restarts,
        // so the iPhone doesn't treat it as a new device each time.
        val mac = prefs.getString("mac", null) ?: randomMac().also { prefs.edit().putString("mac", it).apply() }
        val keyFile = File(filesDir, "airplay_key.pem").absolutePath

        AirPlayState.updateDeviceName(name)
        AirPlayState.updateIpAddress(NsdRegistration.getLocalIpAddress())

        NativeAirPlay.listener = this
        val port = NativeAirPlay.nativeStart(name, mac, keyFile, 1920, 1080, 60)
        if (port <= 0) {
            Log.e(TAG, "Native AirPlay server failed to start ($port)")
            NativeAirPlay.nativeStop()
            NativeAirPlay.listener = null
            running = false
            AirPlayState.updateError("Could not start the AirPlay server (error $port)")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        nsd = NsdRegistration(this, name, mac, port).also { it.register() }

        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        wifiLock = wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "airplay").apply {
            setReferenceCounted(false)
            acquire()
        }

        startFloatingWindow()

        AirPlayState.updatePort(port)
        AirPlayState.updateStatus(AirPlayState.Status.ADVERTISING)
        Log.i(TAG, "AirPlay receiver \"$name\" on port $port")
    }

    private fun stopAirPlay() {
        if (running) {
            stopFloatingWindow()
            nsd?.unregister()
            nsd = null
            NativeAirPlay.nativeStop()
            NativeAirPlay.listener = null
            wifiLock?.release()
            wifiLock = null
            running = false
        }
        AirPlayState.reset()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopAirPlay()
        super.onDestroy()
    }

    // Native callbacks arrive on native threads; AirPlayState is thread-safe.

    override fun onClientConnected(name: String) {
        AirPlayState.updateConnectedClient(name)
        if (AirPlayState.status.value != AirPlayState.Status.MIRRORING) {
            AirPlayState.updateStatus(AirPlayState.Status.CONNECTED)
        }
    }

    override fun onMirroringStarted() {
        AirPlayState.updateStatus(AirPlayState.Status.MIRRORING)
    }

    override fun onMirroringStopped() {
        if (AirPlayState.status.value == AirPlayState.Status.MIRRORING) {
            AirPlayState.updateStatus(AirPlayState.Status.CONNECTED)
        }
    }

    override fun onVideoSize(width: Int, height: Int) {
        AirPlayState.updateVideoSize(width, height)
    }

    override fun onDisconnected() {
        AirPlayState.updateConnectedClient(null)
        if (running) AirPlayState.updateStatus(AirPlayState.Status.ADVERTISING)
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, AirPlayApp.CHANNEL_ID)
            .setContentTitle("AirPlay Receiver")
            .setContentText("Ready for Screen Mirroring")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    private fun randomMac(): String {
        val bytes = ByteArray(6).also { SecureRandom().nextBytes(it) }
        bytes[0] = ((bytes[0].toInt() and 0xFE) or 0x02).toByte()
        return bytes.joinToString(":") { "%02X".format(it) }
    }

    companion object {
        const val ACTION_START = "com.airplayreceiver.START"
        const val ACTION_STOP = "com.airplayreceiver.STOP"
        private const val NOTIFICATION_ID = 1
    }
}

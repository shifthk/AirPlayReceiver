package com.airplayreceiver.airplay

import android.view.Surface

/** Bridge to UxPlay's AirPlay server (app/src/main/cpp). */
object NativeAirPlay {

    interface Listener {
        fun onClientConnected(name: String)
        fun onMirroringStarted()
        fun onMirroringStopped()
        fun onVideoSize(width: Int, height: Int)
        fun onDisconnected()
    }

    const val SERVICE_AIRPLAY = 0
    const val SERVICE_RAOP = 1

    private const val EVENT_CLIENT = 1
    private const val EVENT_MIRROR_START = 2
    private const val EVENT_MIRROR_STOP = 3
    private const val EVENT_VIDEO_SIZE = 4
    private const val EVENT_DISCONNECTED = 5

    @Volatile
    var listener: Listener? = null

    init {
        System.loadLibrary("airplay")
    }

    /** Returns the TCP port the server listens on, or a negative error code. */
    external fun nativeStart(name: String, mac: String, keyFile: String, width: Int, height: Int, fps: Int): Int

    external fun nativeStop()

    /** Use [VideoSurfaces] instead of calling this directly, so two views don't fight over the video. */
    external fun nativeSetSurface(surface: Surface?)

    /** Ends the current iPhone session; the receiver stays available for the next one. */
    external fun nativeDisconnect()

    /** TXT record entries ("key=value") for SERVICE_AIRPLAY or SERVICE_RAOP; valid after nativeStart. */
    external fun nativeGetTxt(service: Int): Array<String>

    @Suppress("unused")
    private fun onNativeEvent(type: Int, a: Int, b: Int, text: ByteArray?) {
        val l = listener ?: return
        when (type) {
            EVENT_CLIENT -> l.onClientConnected(text?.toString(Charsets.UTF_8) ?: "iPhone")
            EVENT_MIRROR_START -> l.onMirroringStarted()
            EVENT_MIRROR_STOP -> l.onMirroringStopped()
            EVENT_VIDEO_SIZE -> l.onVideoSize(a, b)
            EVENT_DISCONNECTED -> l.onDisconnected()
        }
    }
}

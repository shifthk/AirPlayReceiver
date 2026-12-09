package com.airplayreceiver.airplay

import android.view.Surface
import androidx.annotation.MainThread

/**
 * The decoder draws to one surface at a time. The full-screen view and the floating window each
 * attach their surface here; the most recently attached one gets the video, and when it goes away
 * the video falls back to whichever is still attached (or to no surface).
 */
object VideoSurfaces {
    private val attached = LinkedHashMap<Any, Surface>()
    private var current: Surface? = null

    @MainThread
    fun attach(owner: Any, surface: Surface) {
        attached.remove(owner)
        attached[owner] = surface
        update()
    }

    @MainThread
    fun detach(owner: Any) {
        if (attached.remove(owner) != null) update()
    }

    private fun update() {
        val top = attached.values.lastOrNull()
        if (top !== current) {
            current = top
            NativeAirPlay.nativeSetSurface(top)
        }
    }
}

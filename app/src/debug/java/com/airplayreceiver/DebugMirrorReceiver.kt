package com.airplayreceiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Debug builds only: fakes the mirroring state so the floating window can be tried without an iPhone.
 *   adb shell am broadcast -n com.airplayreceiver/.DebugMirrorReceiver --ez on true --ei w 886 --ei h 1920
 */
class DebugMirrorReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.getBooleanExtra("on", true)) {
            AirPlayState.updateVideoSize(intent.getIntExtra("w", 886), intent.getIntExtra("h", 1920))
            AirPlayState.updateStatus(AirPlayState.Status.MIRRORING)
        } else {
            AirPlayState.updateStatus(AirPlayState.Status.ADVERTISING)
        }
    }
}

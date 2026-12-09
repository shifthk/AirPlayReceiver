package com.airplayreceiver.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import com.airplayreceiver.airplay.NativeAirPlay
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Advertises the receiver over Bonjour. iPhones need both services: _airplay._tcp for
 * screen mirroring and _raop._tcp ("<MAC>@<name>") for the audio stream.
 */
class NsdRegistration(
    private val context: Context,
    private val name: String,
    private val mac: String,
    private val port: Int,
) {
    private val TAG = "NsdRegistration"
    private var nsdManager: NsdManager? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private val listeners = mutableListOf<NsdManager.RegistrationListener>()

    fun register() {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifiManager.createMulticastLock("airplay_multicast").apply {
            setReferenceCounted(false)
            acquire()
        }
        nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager

        registerService(name, "_airplay._tcp", NativeAirPlay.nativeGetTxt(NativeAirPlay.SERVICE_AIRPLAY))
        registerService("${mac.replace(":", "")}@$name", "_raop._tcp", NativeAirPlay.nativeGetTxt(NativeAirPlay.SERVICE_RAOP))
    }

    private fun registerService(serviceName: String, type: String, txt: Array<String>) {
        val info = NsdServiceInfo().apply {
            this.serviceName = serviceName
            serviceType = type
            port = this@NsdRegistration.port
            for (entry in txt) {
                val eq = entry.indexOf('=')
                if (eq > 0) setAttribute(entry.substring(0, eq), entry.substring(eq + 1))
            }
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.i(TAG, "Registered $type as \"${info.serviceName}\" on port $port")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "Registration of $type failed: error $errorCode")
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
        }
        listeners += listener
        nsdManager?.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    fun unregister() {
        for (listener in listeners) {
            try {
                nsdManager?.unregisterService(listener)
            } catch (e: Exception) {
                Log.w(TAG, "Unregister error", e)
            }
        }
        listeners.clear()
        multicastLock?.release()
        multicastLock = null
    }

    companion object {
        fun getLocalIpAddress(): String? {
            try {
                for (intf in NetworkInterface.getNetworkInterfaces()) {
                    if (!intf.isUp || intf.isLoopback) continue
                    for (addr in intf.inetAddresses) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            return addr.hostAddress
                        }
                    }
                }
            } catch (_: Exception) {}
            return null
        }
    }
}

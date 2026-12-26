package com.touqeer.dropsync

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build

internal class HotspotManager(context: Context) {
    private val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null

    fun start(onReady: (String, String) -> Unit, onError: (String) -> Unit) {
        if (Build.VERSION.SDK_INT < 26) {
            onError("Local hotspot requires Android 8 or newer")
            return
        }
        if (reservation != null) {
            onError("Local hotspot is already active")
            return
        }
        try {
            wifi.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(value: WifiManager.LocalOnlyHotspotReservation) {
                    reservation = value
                    val (ssid, password) = if (Build.VERSION.SDK_INT >= 30) {
                        val configuration = value.softApConfiguration
                        configuration.ssid to configuration.passphrase
                    } else {
                        @Suppress("DEPRECATION")
                        val configuration = value.wifiConfiguration
                            ?: throw IllegalStateException("Android did not provide hotspot credentials")
                        configuration.SSID to configuration.preSharedKey
                    }
                    onReady(ssid.orEmpty().trim('"'), password.orEmpty())
                }

                override fun onFailed(reason: Int) {
                    onError("Android could not start a local hotspot (code $reason)")
                }
            }, android.os.Handler(android.os.Looper.getMainLooper()))
        } catch (e: SecurityException) {
            onError(e.message ?: "Android denied local hotspot access")
        } catch (e: IllegalStateException) {
            onError(e.message ?: "Android could not start a local hotspot")
        }
    }

    fun stop() {
        reservation?.close()
        reservation = null
    }

    val isActive: Boolean get() = reservation != null
}

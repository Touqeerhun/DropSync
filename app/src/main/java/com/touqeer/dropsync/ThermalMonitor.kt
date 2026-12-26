package com.touqeer.dropsync

import android.content.Context
import android.os.Build
import android.os.PowerManager
import java.util.concurrent.Executor

internal class ThermalMonitor(context: Context, private val onStatus: (Int) -> Unit) {
    private val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val executor = Executor { command -> command.run() }
    private val listener = PowerManager.OnThermalStatusChangedListener(onStatus)
    private var listening = false

    fun start() {
        if (Build.VERSION.SDK_INT < 29 || listening) return
        power.addThermalStatusListener(executor, listener)
        listening = true
        onStatus(power.currentThermalStatus)
    }

    fun close() {
        if (!listening) return
        power.removeThermalStatusListener(listener)
        listening = false
    }

    companion object {
        fun current(context: Context): Int =
            if (Build.VERSION.SDK_INT >= 29) {
                (context.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus
            } else {
                PowerManager.THERMAL_STATUS_NONE
            }

        fun throttle(context: Context) {
            val status = current(context)
            val delay = when {
                status >= PowerManager.THERMAL_STATUS_CRITICAL -> 1_000L
                status >= PowerManager.THERMAL_STATUS_SEVERE -> 250L
                status >= PowerManager.THERMAL_STATUS_MODERATE -> 20L
                else -> 0L
            }
            if (delay > 0L) Thread.sleep(delay)
        }

        fun label(status: Int): String = when (status) {
            PowerManager.THERMAL_STATUS_NONE -> "Normal"
            PowerManager.THERMAL_STATUS_LIGHT -> "Light"
            PowerManager.THERMAL_STATUS_MODERATE -> "Moderate"
            PowerManager.THERMAL_STATUS_SEVERE -> "Severe · transfer throttled"
            PowerManager.THERMAL_STATUS_CRITICAL -> "Critical · transfer throttled"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "Emergency"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "Shutdown risk"
            else -> "Unavailable"
        }
    }
}

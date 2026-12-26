package com.touqeer.dropsync

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class DiscoveredDevice(
    val id: String,
    val name: String,
    val model: String,
    val address: String
) {
    override fun toString(): String = "$name · $model · $address"
}

internal data class TrustedDevice(
    val id: String,
    val name: String,
    val model: String,
    val address: String,
    val addedAt: Long
) {
    override fun toString(): String = "$name · $model\n$address"
}

internal object DeviceDirectory {
    private const val PREFS = "dropsync_devices"
    private const val DEVICES = "trusted"
    private const val ID = "device_id"

    fun localId(context: Context): String {
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return preferences.getString(ID, null) ?: UUID.randomUUID().toString().also {
            preferences.edit().putString(ID, it).apply()
        }
    }

    fun localName(context: Context): String =
        android.provider.Settings.Global.getString(context.contentResolver, "device_name")
            ?.takeIf(String::isNotBlank) ?: Build.MODEL.orEmpty().ifBlank { "Android device" }

    @Synchronized
    fun trusted(context: Context): List<TrustedDevice> {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(DEVICES, "[]")
            ?: "[]"
        return try {
            val array = JSONArray(saved)
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                TrustedDevice(
                    item.optString("id"),
                    item.optString("name"),
                    item.optString("model"),
                    item.optString("address"),
                    item.optLong("addedAt")
                ).takeIf { it.id.isNotBlank() }
            }
        } catch (_: org.json.JSONException) {
            emptyList()
        }
    }

    @Synchronized
    fun trust(context: Context, device: TrustedDevice) {
        val devices = trusted(context).filterNot { it.id == device.id }.toMutableList()
        devices.add(0, device)
        save(context, devices.take(100))
    }

    @Synchronized
    fun forget(context: Context, id: String) {
        save(context, trusted(context).filterNot { it.id == id })
    }

    fun isTrusted(context: Context, id: String): Boolean =
        id.isNotBlank() && trusted(context).any { it.id == id }

    private fun save(context: Context, devices: List<TrustedDevice>) {
        val array = JSONArray()
        devices.forEach { device ->
            array.put(JSONObject()
                .put("id", device.id)
                .put("name", device.name)
                .put("model", device.model)
                .put("address", device.address)
                .put("addedAt", device.addedAt))
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(DEVICES, array.toString())
            .apply()
    }
}

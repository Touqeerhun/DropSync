package com.touqeer.dropsync

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class ReceiveRecord(
    val id: String,
    val name: String,
    val uri: Uri?,
    val size: Long,
    val timestamp: Long,
    val sender: String,
    val failed: Boolean,
    val detail: String
)

internal object ReceiveHistory {
    private const val FILE_NAME = "receive-history.json"

    @Synchronized
    fun list(context: Context): List<ReceiveRecord> {
        val file = context.getFileStreamPath(FILE_NAME)
        if (!file.exists()) return emptyList()
        return try {
            val array = JSONArray(file.readText())
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                ReceiveRecord(
                    id = item.optString("id"),
                    name = item.optString("name"),
                    uri = item.optString("uri").takeIf(String::isNotBlank)?.let(Uri::parse),
                    size = item.optLong("size"),
                    timestamp = item.optLong("timestamp"),
                    sender = item.optString("sender"),
                    failed = item.optBoolean("failed"),
                    detail = item.optString("detail")
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun add(context: Context, record: ReceiveRecord) {
        val records = list(context).toMutableList()
        records.add(0, record.copy(id = record.id.ifBlank { UUID.randomUUID().toString() }))
        val array = JSONArray()
        records.take(200).forEach { item ->
            array.put(JSONObject()
                .put("id", item.id)
                .put("name", item.name)
                .put("uri", item.uri?.toString().orEmpty())
                .put("size", item.size)
                .put("timestamp", item.timestamp)
                .put("sender", item.sender)
                .put("failed", item.failed)
                .put("detail", item.detail))
        }
        val temporary = context.getFileStreamPath("$FILE_NAME.tmp")
        temporary.writeText(array.toString())
        val destination = context.getFileStreamPath(FILE_NAME)
        if (!temporary.renameTo(destination)) {
            temporary.copyTo(destination, overwrite = true)
            temporary.delete()
        }
    }
}

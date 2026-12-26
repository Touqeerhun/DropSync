package com.touqeer.dropsync

import android.content.Context
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap

internal object IncomingApprovals {
    const val ACTION_REQUEST = "com.touqeer.dropsync.INCOMING_APPROVAL"
    const val ACTION_DECISION = "com.touqeer.dropsync.APPROVAL_DECISION"
    const val EXTRA_ID = "approval_id"
    const val EXTRA_NAME = "approval_name"
    const val EXTRA_SIZE = "approval_size"
    const val EXTRA_SENDER = "approval_sender"
    const val EXTRA_APPROVED = "approval_approved"

    private class Request {
        val latch = CountDownLatch(1)
        @Volatile var approved = false
    }

    private val pending = ConcurrentHashMap<String, Request>()

    fun shouldPrompt(context: Context, senderId: String): Boolean {
        return when (context.getSharedPreferences("dropsync_settings", Context.MODE_PRIVATE)
            .getString("approval_policy", "always")) {
            "never" -> false
            "trusted" -> !DeviceDirectory.isTrusted(context, senderId)
            else -> true
        }
    }

    fun begin(id: String) {
        val request = Request()
        check(pending.putIfAbsent(id, request) == null) { "Duplicate incoming approval request" }
    }

    fun await(id: String, timeoutSeconds: Long = 120L): Boolean {
        val request = pending[id] ?: throw IllegalStateException("Incoming approval request is not registered")
        return try {
            request.latch.await(timeoutSeconds, TimeUnit.SECONDS) && request.approved
        } finally {
            pending.remove(id, request)
        }
    }

    fun resolve(id: String, approved: Boolean) {
        pending[id]?.let { request ->
            request.approved = approved
            request.latch.countDown()
        }
    }
}

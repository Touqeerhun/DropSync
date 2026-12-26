package com.touqeer.dropsync

internal object ClipboardInbox {
    const val ACTION = "com.touqeer.dropsync.CLIPBOARD_PENDING"

    @Volatile
    var pendingText: String? = null
}

package com.touqeer.dropsync

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket

internal object ClipboardTransfer {
    fun send(address: String, pin: String, text: String) {
        val payload = text.toByteArray(Charsets.UTF_8)
        require(payload.isNotEmpty() && payload.size <= 32_768) { "Clipboard text must be 1–32 KiB" }
        Socket().use { socket ->
            socket.connect(InetSocketAddress(address, 45455), 10_000)
            socket.soTimeout = 30_000
            val channel = SecureChannel.client(socket, pin)
            val request = ByteArrayOutputStream().use { bytes ->
                DataOutputStream(bytes).use { output ->
                    output.writeUTF("CLIPBOARD")
                    output.writeInt(payload.size)
                    output.write(payload)
                }
                bytes.toByteArray()
            }
            channel.send(request)
            val response = DataInputStream(ByteArrayInputStream(channel.receive()))
            val accepted = response.readBoolean()
            response.readLong()
            val message = response.readUTF()
            if (response.available() != 0) throw SecurityException("Malformed clipboard response")
            if (!accepted) throw IllegalStateException(message)
        }
    }
}

package com.touqeer.dropsync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.os.StatFs
import android.provider.MediaStore
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

class ReceiverService : Service() {
    companion object {
        @Volatile var isActive: Boolean = false
            private set

        fun stop(context: android.content.Context) {
            isActive = false
            context.stopService(Intent(context, ReceiverService::class.java))
        }
    }
    @Volatile private var running = false
    private var discoverySocket: DatagramSocket? = null
    private var transferServer: ServerSocket? = null
    @Volatile private var activeClient: Socket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var cpuLock: PowerManager.WakeLock? = null
    @Volatile private var receiving = false

    override fun onCreate() {
        super.onCreate()
        isActive = true
        val channelId = "dropsync_receiver"
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(channelId, "DropSync receiver", NotificationManager.IMPORTANCE_LOW)
            channel.description = "Keeps DropSync ready to receive files"
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        startForeground(1, buildNotification("Waiting for files over Wi-Fi"))
        acquireLocks()
        running = true
        startDiscovery()
        startTransferServer()
    }

    private fun buildNotification(message: String): Notification {
        return if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, "dropsync_receiver")
                .setContentTitle("DropSync is receiving")
                .setContentText(message)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("DropSync is receiving")
                .setContentText(message)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(true)
                .build()
        }
    }

    private fun acquireLocks() {
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("dropsync-multicast").apply {
            setReferenceCounted(false)
            acquire()
        }
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "dropsync-wifi").apply {
            setReferenceCounted(false)
            acquire()
        }
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        cpuLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DropSync:Receiver").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun startDiscovery() {
        thread(name = "DropSync-discovery") {
            try {
                DatagramSocket(45454).use { server ->
                    discoverySocket = server
                    server.broadcast = true
                    while (running) {
                        val bytes = ByteArray(256)
                        val packet = DatagramPacket(bytes, bytes.size)
                        server.receive(packet)
                        if (String(packet.data, 0, packet.length) == "DROPSYNC_DISCOVER") {
                            val reply = "DROPSYNC_HERE".toByteArray()
                            server.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                        }
                    }
                }
            } catch (e: Exception) {
                if (running) updateNotification("Discovery stopped: ${e.message ?: "network error"}")
            }
        }
    }

    private fun startTransferServer() {
        thread(name = "DropSync-transfer-server") {
            try {
                ServerSocket(45455).use { server ->
                    transferServer = server
                    while (running) {
                        val client = server.accept()
                        if (receiving) {
                            client.close()
                            continue
                        }
                        activeClient = client
                        receiving = true
                        try { receiveFile(client) } finally {
                            if (activeClient === client) activeClient = null
                            receiving = false
                        }
                    }
                }
            } catch (e: Exception) {
                if (running) {
                    isActive = false
                    updateNotification("Receiver stopped: ${e.message ?: "network error"}")
                    stopSelf()
                }
            }
        }
    }

    private fun receiveFile(client: Socket) {
        client.use { socket ->
            try {
                socket.soTimeout = 30_000
                val input = DataInputStream(socket.getInputStream())
                val protocol = input.readUTF()
                if (protocol != "DROPSYNC2") throw IllegalArgumentException("Update DropSync on both devices")
                val rawName = input.readUTF().substringAfterLast('/').substringAfterLast('\\')
                val name = rawName.replace(Regex("[^A-Za-z0-9._ -]"), "_")
                    .trim().trimEnd('.').take(180).ifBlank { "received_file" }
                val size = input.readLong()
                if (size < 0L) throw IllegalArgumentException("Sender could not determine file size")
                val availableBytes = StatFs(Environment.getExternalStorageDirectory().path).availableBytes
                if (size > availableBytes) throw IllegalStateException("Not enough free storage to receive this file")
                val expectedHash = ByteArray(32)
                input.readFully(expectedHash)
                socket.soTimeout = 120_000
                val receivedHash = if (Build.VERSION.SDK_INT >= 29) {
                    receiveToMediaStore(input, name, size, expectedHash)
                } else {
                    receiveToLegacyDownloads(input, name, size, expectedHash)
                }
                if (!MessageDigest.isEqual(expectedHash, receivedHash)) {
                    throw IllegalStateException("SHA-256 verification failed; file rejected")
                }
                val output = DataOutputStream(socket.getOutputStream())
                output.writeBoolean(true)
                output.writeUTF("Saved to Downloads/DropSync")
                output.flush()
                updateNotification("Received: $name")
            } catch (e: Exception) {
                try {
                    val output = DataOutputStream(socket.getOutputStream())
                    output.writeBoolean(false)
                    output.writeUTF(e.message ?: "Receive failed")
                    output.flush()
                } catch (_: Exception) { }
                updateNotification("Transfer failed: ${e.message ?: "unknown error"}")
            }
        }
    }

    private fun receiveToMediaStore(
        input: DataInputStream,
        name: String,
        size: Long,
        expectedHash: ByteArray
    ): ByteArray {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, uniqueName(name))
            put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/DropSync")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Could not create file in Downloads")
        try {
            val actualHash = contentResolver.openOutputStream(uri, "w")?.use { output ->
                copyExactlyOrEof(input, output, size, name)
            } ?: throw IllegalStateException("Could not open destination file")
            if (!MessageDigest.isEqual(expectedHash, actualHash)) {
                throw IllegalStateException("SHA-256 verification failed; file rejected")
            }
            val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            if (contentResolver.update(uri, done, null, null) != 1) {
                throw IllegalStateException("Could not publish verified file")
            }
            return actualHash
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        }
    }

    private fun receiveToLegacyDownloads(
        input: DataInputStream,
        name: String,
        size: Long,
        expectedHash: ByteArray
    ): ByteArray {
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val folder = File(dir, "DropSync").apply {
            if (!exists() && !mkdirs()) throw IllegalStateException("Cannot create Downloads/DropSync")
        }
        val finalFile = File(folder, uniqueName(name))
        val temporaryFile = File(folder, ".${finalFile.name}.dropsync-part")
        try {
            val actualHash = temporaryFile.outputStream().use { output ->
                copyExactlyOrEof(input, output, size, name)
            }
            if (!MessageDigest.isEqual(expectedHash, actualHash)) {
                throw IllegalStateException("SHA-256 verification failed; file rejected")
            }
            if (!temporaryFile.renameTo(finalFile)) {
                throw IllegalStateException("Could not finalize received file")
            }
            return actualHash
        } catch (e: Exception) {
            temporaryFile.delete()
            throw e
        }
    }

    private fun copyExactlyOrEof(
        input: DataInputStream,
        output: java.io.OutputStream,
        size: Long,
        name: String
    ): ByteArray {
        val buffer = ByteArray(256 * 1024)
        var total = 0L
        var lastNotice = 0L
        val digest = MessageDigest.getInstance("SHA-256")
        while (total < size) {
            val wanted = minOf(buffer.size.toLong(), size - total).toInt()
            val count = input.read(buffer, 0, wanted)
            if (count < 0) throw IllegalStateException("Connection ended before file completed")
            output.write(buffer, 0, count)
            digest.update(buffer, 0, count)
            total += count
            if (total - lastNotice >= 4L * 1024L * 1024L) {
                lastNotice = total
                updateNotification("Receiving $name: ${total / 1048576} / ${size / 1048576} MB")
            }
        }
        output.flush()
        return digest.digest()
    }

    @Synchronized
    private fun uniqueName(original: String): String {
        var candidate = original
        var index = 1
        while (getNameExists(candidate)) {
            val dot = original.lastIndexOf('.')
            candidate = if (dot > 0) original.substring(0, dot) + " ($index)" + original.substring(dot)
                        else "$original ($index)"
            index++
        }
        return candidate
    }

    private fun getNameExists(name: String): Boolean {
        if (Build.VERSION.SDK_INT >= 29) {
            val projection = arrayOf(MediaStore.Downloads.DISPLAY_NAME)
            val selection = "${MediaStore.Downloads.DISPLAY_NAME} = ? AND ${MediaStore.Downloads.RELATIVE_PATH} = ?"
            val args = arrayOf(name, Environment.DIRECTORY_DOWNLOADS + "/DropSync/")
            contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, selection, args, null)?.use {
                return it.moveToFirst()
            }
        }
        val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DropSync")
        return File(folder, name).exists()
    }

    private fun updateNotification(message: String) {
        getSystemService(NotificationManager::class.java).notify(1, buildNotification(message))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_NOT_STICKY

    override fun onDestroy() {
        isActive = false
        running = false
        try { discoverySocket?.close() } catch (_: Exception) { }
        try { transferServer?.close() } catch (_: Exception) { }
        try { activeClient?.close() } catch (_: Exception) { }
        try { if (multicastLock?.isHeld == true) multicastLock?.release() } catch (_: Exception) { }
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) { }
        try { if (cpuLock?.isHeld == true) cpuLock?.release() } catch (_: Exception) { }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

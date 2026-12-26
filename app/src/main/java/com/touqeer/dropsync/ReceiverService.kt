package com.touqeer.dropsync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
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
    private lateinit var thermalMonitor: ThermalMonitor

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
        thermalMonitor = ThermalMonitor(this) { status ->
            if (status >= PowerManager.THERMAL_STATUS_SEVERE) {
                updateNotification("Device is hot; transfer speed is being reduced")
            }
        }.also { it.start() }
        acquireLocks()
        cleanExpiredTransfers()
        running = true
        startDiscovery()
        startTransferServer()
    }

    private fun buildNotification(message: String): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, "dropsync_receiver")
                .setContentTitle("DropSync is receiving")
                .setContentText(message)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentIntent(openApp)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("DropSync is receiving")
                .setContentText(message)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentIntent(openApp)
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
                socket.soTimeout = 15_000
                val channel = SecureChannel.server(socket, PairingPin.get(this), this)
                socket.soTimeout = 120_000
                val request = DataInputStream(ByteArrayInputStream(channel.receive()))
                when (request.readUTF()) {
                    "FILE" -> receiveFile(channel, request)
                    "CLIPBOARD" -> receiveClipboard(channel, request)
                    else -> throw SecurityException("Unsupported secure request")
                }
            } catch (e: Exception) {
                updateNotification("Transfer failed: ${e.message ?: "unknown error"}")
            }
        }
    }

    private fun receiveFile(channel: SecureChannel, request: DataInputStream) {
        val name = request.readUTF().substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._ -]"), "_").trim().trimEnd('.').take(180).ifBlank { "received_file" }
        val size = request.readLong()
        val expectedHash = ByteArray(32).also(request::readFully)
        if (size < 0L) throw IllegalArgumentException("Invalid file size")
        val availableBytes = StatFs(Environment.getExternalStorageDirectory().path).availableBytes
        if (size > availableBytes) {
            channel.send(response(false, 0L, "Not enough free storage to receive this file"))
            return
        }
        val id = expectedHash.joinToString("") { "%02x".format(it) }
        val directory = File(filesDir, "incoming").apply {
            if (!exists() && !mkdirs()) throw IllegalStateException("Cannot create transfer recovery directory")
        }
        val part = File(directory, "$id.part")
        if (part.exists() && part.length() > size) part.delete()
        var offset = if (part.exists()) part.length() else 0L
        channel.send(response(true, offset, "Ready"))
        val digest = MessageDigest.getInstance("SHA-256")
        if (offset > 0L) FileInputStream(part).use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        FileOutputStream(part, true).use { output ->
            while (offset < size) {
                ThermalMonitor.throttle(this)
                val frame = DataInputStream(ByteArrayInputStream(channel.receive()))
                val frameOffset = frame.readLong()
                val count = frame.readInt()
                if (frameOffset != offset || count !in 1..(256 * 1024) || count > size - offset) {
                    throw SecurityException("Invalid or out-of-order transfer chunk")
                }
                val chunk = ByteArray(count).also(frame::readFully)
                if (frame.available() != 0) throw SecurityException("Malformed transfer chunk")
                output.write(chunk)
                digest.update(chunk)
                offset += count
                output.fd.sync()
                channel.send(response(true, offset, ""))
                if (offset % (4L * 1024 * 1024) < count) {
                    updateNotification("Receiving $name: ${offset / 1048576} / ${size / 1048576} MB")
                }
            }
        }
        if (!MessageDigest.isEqual(expectedHash, digest.digest())) {
            part.delete()
            channel.send(response(false, 0L, "SHA-256 verification failed; received data discarded"))
            return
        }
        publishVerifiedFile(part, name)
        part.delete()
        channel.send(response(true, size, "Saved to Downloads/DropSync"))
        updateNotification("Received: $name")
    }

    private fun cleanExpiredTransfers() {
        val directory = File(filesDir, "incoming")
        val expiry = System.currentTimeMillis() - 7L * 24L * 60L * 60L * 1000L
        directory.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".part") && it.lastModified() < expiry }
            ?.forEach { it.delete() }
    }

    private fun receiveClipboard(channel: SecureChannel, request: DataInputStream) {
        val length = request.readInt()
        if (length !in 1..32_768) throw IllegalArgumentException("Clipboard text must be 1–32 KiB")
        val text = ByteArray(length).also(request::readFully).toString(Charsets.UTF_8)
        if (request.available() != 0) throw SecurityException("Malformed clipboard request")
        ClipboardInbox.pendingText = text
        sendBroadcast(Intent(ClipboardInbox.ACTION).setPackage(packageName))
        channel.send(response(true, length.toLong(), "Awaiting receiver approval in the app"))
        updateNotification("Clipboard text waiting for approval")
    }

    private fun publishVerifiedFile(source: File, name: String) {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, uniqueName(name))
                put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/DropSync")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Could not create file in Downloads")
            try {
                FileInputStream(source).use { input ->
                    contentResolver.openOutputStream(uri, "w")?.use { output -> input.copyTo(output, 256 * 1024) }
                        ?: throw IllegalStateException("Could not open destination file")
                }
                val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                if (contentResolver.update(uri, done, null, null) != 1) throw IllegalStateException("Could not publish verified file")
            } catch (e: Exception) {
                contentResolver.delete(uri, null, null)
                throw e
            }
        } else {
            val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DropSync")
            if (!folder.exists() && !folder.mkdirs()) throw IllegalStateException("Cannot create Downloads/DropSync")
            val finalFile = File(folder, uniqueName(name))
            val temporaryFile = File(folder, ".${finalFile.name}.dropsync-part")
            try {
                FileInputStream(source).use { input -> temporaryFile.outputStream().use { input.copyTo(it, 256 * 1024) } }
                if (!temporaryFile.renameTo(finalFile)) throw IllegalStateException("Could not finalize received file")
            } catch (e: Exception) {
                temporaryFile.delete()
                throw e
            }
        }
    }

    private fun response(ok: Boolean, offset: Long, message: String): ByteArray =
        ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeBoolean(ok)
                output.writeLong(offset)
                output.writeUTF(message)
            }
            bytes.toByteArray()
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
        if (::thermalMonitor.isInitialized) thermalMonitor.close()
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

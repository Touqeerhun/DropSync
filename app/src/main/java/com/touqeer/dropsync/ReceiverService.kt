package com.touqeer.dropsync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.os.StatFs
import android.provider.MediaStore
import android.provider.DocumentsContract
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
import java.util.UUID
import kotlin.concurrent.thread
import org.json.JSONObject

class ReceiverService : Service() {
    companion object {
        @Volatile var isActive: Boolean = false
            private set

        fun stop(context: android.content.Context) {
            isActive = false
            context.stopService(Intent(context, ReceiverService::class.java))
        }

        private fun mimeType(name: String): String =
            android.webkit.MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                ?: "application/octet-stream"
    }
    @Volatile private var running = false
    private var discoverySocket: DatagramSocket? = null
    private var transferServer: ServerSocket? = null
    @Volatile private var activeClient: Socket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var cpuLock: PowerManager.WakeLock? = null
    @Volatile private var receiving = false
    @Volatile private var incomingFileName: String? = null
    @Volatile private var incomingFileSize = 0L
    @Volatile private var incomingSender = ""
    private lateinit var thermalMonitor: ThermalMonitor
    @Volatile private var thermalStatus = PowerManager.THERMAL_STATUS_NONE
    private var lowBatteryNotified = false
    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_BATTERY_CHANGED) return
            val level = intent.getIntExtra("level", -1)
            val scale = intent.getIntExtra("scale", -1)
            val plugged = intent.getIntExtra("plugged", 0) != 0
            val percent = if (level >= 0 && scale > 0) level * 100 / scale else null
            if (!plugged && percent != null && percent < 15 && !lowBatteryNotified) {
                lowBatteryNotified = true
                showLowBatteryWarning(percent)
            } else if (plugged || percent == null || percent >= 15) {
                lowBatteryNotified = false
                getSystemService(NotificationManager::class.java).cancel(3)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isActive = true
        val channelId = "dropsync_receiver"
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(channelId, "DropSync receiver", NotificationManager.IMPORTANCE_LOW)
            channel.description = "Keeps DropSync ready to receive files"
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel("dropsync_approval", "Incoming file approvals", NotificationManager.IMPORTANCE_HIGH)
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel("dropsync_alerts", "Transfer warnings", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        startForeground(1, buildNotification("Waiting for files over Wi-Fi"))
        thermalMonitor = ThermalMonitor(this) { status ->
            thermalStatus = status
            if (status >= PowerManager.THERMAL_STATUS_SEVERE) {
                updateNotification("Device is hot; active transfer paused until it cools")
            } else if (thermalStatus < PowerManager.THERMAL_STATUS_SEVERE && receiving) {
                updateNotification("Device cooled; transfer resumed")
            }
        }.also { it.start() }
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        sendStickyBatteryStatus()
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
                            val reply = JSONObject()
                                .put("type", "DROPSYNC_HERE")
                                .put("id", DeviceDirectory.localId())
                                .put("name", DeviceDirectory.localName(this@ReceiverService).take(60))
                                .put("model", Build.MODEL.orEmpty().take(48))
                                .toString()
                                .toByteArray()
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
                socket.soTimeout = 600_000
                val request = DataInputStream(ByteArrayInputStream(channel.receive()))
                val senderAddress = socket.inetAddress.hostAddress.orEmpty()
                when (request.readUTF()) {
                    "FILE" -> receiveFile(channel, request, senderAddress)
                    "CLIPBOARD" -> receiveClipboard(channel, request)
                    else -> throw SecurityException("Unsupported secure request")
                }
            } catch (e: Exception) {
                incomingFileName?.let { name ->
                    recordReceive(ReceiveRecord(
                        "", name, null, incomingFileSize, System.currentTimeMillis(),
                        incomingSender, true, e.message ?: "Incoming transfer failed"
                    ))
                }
                updateNotification("Transfer failed: ${e.message ?: "unknown error"}")
            } finally {
                incomingFileName = null
                incomingFileSize = 0L
                incomingSender = ""
            }
        }
    }

    private fun receiveFile(channel: SecureChannel, request: DataInputStream, senderAddress: String) {
        val rawName = request.readUTF().take(240)
        val name = rawName.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._ -]"), "_").trim().trimEnd('.').take(180).ifBlank { "received_file" }
        val size = request.readLong()
        val expectedHash = ByteArray(32).also(request::readFully)
        val senderId = if (request.available() > 0) request.readUTF() else ""
        val senderName = if (request.available() > 0) request.readUTF() else senderAddress
        val identitySignature = if (request.available() > 0) {
            val length = request.readInt()
            if (length !in 1..256) throw SecurityException("Invalid sender identity signature")
            ByteArray(length).also(request::readFully)
        } else {
            ByteArray(0)
        }
        incomingFileName = name
        incomingFileSize = size
        incomingSender = senderName
        if (request.available() != 0) throw SecurityException("Malformed file request")
        if (size < 0L) throw IllegalArgumentException("Invalid file size")
        val availableBytes = StatFs(Environment.getExternalStorageDirectory().path).availableBytes
        if (size > availableBytes) {
            recordReceive(ReceiveRecord(
                "", name, null, size, System.currentTimeMillis(), senderName, true,
                "Not enough free storage to receive this file"
            ))
            channel.send(response(false, 0L, "Not enough free storage to receive this file"))
            return
        }
        val trustedSender = DeviceDirectory.isVerifiedTrustedSender(
            this, senderId, rawName, size, expectedHash, identitySignature
        )
        if (IncomingApprovals.shouldPrompt(this, trustedSender)) {
            val approvalId = UUID.randomUUID().toString()
            IncomingApprovals.begin(approvalId)
            notifyIncomingApproval(approvalId, name, size, senderName)
            sendBroadcast(Intent(IncomingApprovals.ACTION_REQUEST).setPackage(packageName)
                .putExtra(IncomingApprovals.EXTRA_ID, approvalId)
                .putExtra(IncomingApprovals.EXTRA_NAME, name)
                .putExtra(IncomingApprovals.EXTRA_SIZE, size)
                .putExtra(IncomingApprovals.EXTRA_SENDER, senderName))
            val approved = IncomingApprovals.await(approvalId)
            getSystemService(NotificationManager::class.java).cancel(approvalNotificationId(approvalId))
            if (!approved) {
                recordReceive(ReceiveRecord(
                    "", name, null, size, System.currentTimeMillis(), senderName, true,
                    "Incoming transfer was declined or approval timed out"
                ))
                channel.send(response(false, 0L, "Receiver declined or did not approve this file"))
                return
            }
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
                ThermalMonitor.pauseUntilSafe(this) { !running || !receiving }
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
            recordReceive(ReceiveRecord(
                "", name, null, size, System.currentTimeMillis(), senderName, true,
                "SHA-256 verification failed"
            ))
            channel.send(response(false, 0L, "SHA-256 verification failed; received data discarded"))
            return
        }
        val savedUri = publishVerifiedFile(part, name)
        part.delete()
        channel.send(response(true, size, "Saved to selected location"))
        recordReceive(ReceiveRecord(
            "", name, savedUri, size, System.currentTimeMillis(), senderName, false, "Received and verified"
        ))
        updateNotification("Received: $name")
    }

    private fun cleanExpiredTransfers() {
        val directory = File(filesDir, "incoming")
        val expiry = System.currentTimeMillis() - 7L * 24L * 60L * 60L * 1000L
        directory.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".part") && it.lastModified() < expiry }
            ?.forEach { it.delete() }
    }

    private fun recordReceive(record: ReceiveRecord) {
        try {
            ReceiveHistory.add(this, record)
        } catch (e: java.io.IOException) {
            updateNotification("File saved, but transfer history could not be written: ${e.message ?: "storage error"}")
        }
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

    private fun publishVerifiedFile(source: File, name: String): Uri {
        val selectedTree = getSharedPreferences("dropsync_settings", MODE_PRIVATE)
            .getString("save_tree_uri", null)
        if (!selectedTree.isNullOrBlank()) {
            return publishToTree(source, name, Uri.parse(selectedTree))
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, uniqueName(name))
                put(MediaStore.Downloads.MIME_TYPE, mimeType(name))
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
                return uri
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
                return Uri.parse("content://$packageName.files/${Uri.encode(finalFile.name)}")
            } catch (e: Exception) {
                temporaryFile.delete()
                throw e
            }
        }
    }

    private fun publishToTree(source: File, name: String, tree: Uri): Uri {
        val treeId = DocumentsContract.getTreeDocumentId(tree)
        val directory = DocumentsContract.buildDocumentUriUsingTree(tree, treeId)
        val mime = mimeType(name)
        val existingNames = mutableSetOf<String>()
        contentResolver.query(
            DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeId),
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null
        )?.use { cursor ->
            val column = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            while (cursor.moveToNext()) if (column >= 0) existingNames.add(cursor.getString(column))
        }
        val unique = uniqueName(name, existingNames)
        val uri = DocumentsContract.createDocument(contentResolver, directory, mime, unique)
            ?: throw IllegalStateException("Could not create file in selected save location")
        try {
            FileInputStream(source).use { input ->
                contentResolver.openOutputStream(uri, "w")?.use { input.copyTo(it, 256 * 1024) }
                    ?: throw IllegalStateException("Could not open selected save location")
            }
            return uri
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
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

    private fun uniqueName(original: String, existing: Set<String>): String {
        if (original !in existing) return original
        var index = 1
        while (true) {
            val dot = original.lastIndexOf('.')
            val candidate = if (dot > 0) {
                original.substring(0, dot) + " ($index)" + original.substring(dot)
            } else "$original ($index)"
            if (candidate !in existing) return candidate
            index++
        }
    }

    private fun updateNotification(message: String) {
        getSystemService(NotificationManager::class.java).notify(1, buildNotification(message))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == IncomingApprovals.ACTION_DECISION) {
            IncomingApprovals.resolve(
                intent.getStringExtra(IncomingApprovals.EXTRA_ID).orEmpty(),
                intent.getBooleanExtra(IncomingApprovals.EXTRA_APPROVED, false)
            )
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isActive = false
        running = false
        if (::thermalMonitor.isInitialized) thermalMonitor.close()
        try { unregisterReceiver(batteryReceiver) } catch (_: IllegalArgumentException) { }
        try { discoverySocket?.close() } catch (_: Exception) { }
        try { transferServer?.close() } catch (_: Exception) { }
        try { activeClient?.close() } catch (_: Exception) { }
        try { if (multicastLock?.isHeld == true) multicastLock?.release() } catch (_: Exception) { }
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) { }
        try { if (cpuLock?.isHeld == true) cpuLock?.release() } catch (_: Exception) { }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notifyIncomingApproval(id: String, name: String, size: Long, sender: String) {
        val notificationId = approvalNotificationId(id)
        fun decisionIntent(approved: Boolean): PendingIntent {
            val intent = Intent(this, ReceiverService::class.java)
                .setAction(IncomingApprovals.ACTION_DECISION)
                .putExtra(IncomingApprovals.EXTRA_ID, id)
                .putExtra(IncomingApprovals.EXTRA_APPROVED, approved)
            return PendingIntent.getService(
                this, notificationId + if (approved) 1 else 2, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        val notification = Notification.Builder(this, "dropsync_approval")
            .setContentTitle("Approve incoming file?")
            .setContentText("$name · ${formatSize(size)} · $sender")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setAutoCancel(true)
            .addAction(Notification.Action.Builder(null, "Decline", decisionIntent(false)).build())
            .addAction(Notification.Action.Builder(null, "Approve", decisionIntent(true)).build())
            .build()
        getSystemService(NotificationManager::class.java).notify(notificationId, notification)
    }

    private fun showLowBatteryWarning(percent: Int) {
        val notification = Notification.Builder(this, "dropsync_alerts")
            .setContentTitle("DropSync receiver battery is low")
            .setContentText("Battery is at $percent%; connect the device to power to avoid an interrupted transfer.")
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(3, notification)
    }

    private fun sendStickyBatteryStatus() {
        val current = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        batteryReceiver.onReceive(this, current)
    }

    private fun approvalNotificationId(id: String): Int = 10_000 + (id.hashCode() and 0x3fffffff)

    private fun formatSize(size: Long): String {
        if (size < 1024L) return "$size B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = size.toDouble()
        var unit = -1
        while (value >= 1024.0 && unit < units.lastIndex) {
            value /= 1024.0
            unit++
        }
        return String.format(java.util.Locale.getDefault(), "%.1f %s", value, units[unit])
    }
}

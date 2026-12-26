package com.touqeer.dropsync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.ServerSocket
import kotlin.concurrent.thread

class ReceiverService : Service() {
    @Volatile private var running = true
    private var multicast: WifiManager.MulticastLock? = null
    override fun onCreate() {
        super.onCreate()
        val channelId = "dropsync_receiver"
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(channelId, "DropSync receiver", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification: Notification = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, channelId).setContentTitle("DropSync is ready")
                .setContentText("Listening for incoming files on Wi-Fi")
                .setSmallIcon(android.R.drawable.stat_sys_download).build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).setContentTitle("DropSync is ready")
                .setContentText("Listening for incoming files").setSmallIcon(android.R.drawable.stat_sys_download).build()
        }
        startForeground(1, notification)
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicast = wifi.createMulticastLock("dropsync-multicast").apply { setReferenceCounted(false); acquire() }
        listenDiscovery()
        listenTransfers()
    }

    private fun listenDiscovery() {
        thread {
            try {
                DatagramSocket(45454).use { server ->
                    server.broadcast = true
                    while (running) {
                        val buf = ByteArray(256)
                        val packet = DatagramPacket(buf, buf.size)
                        server.receive(packet)
                        val msg = String(packet.data, 0, packet.length)
                        if (msg == "DROPSYNC_DISCOVER") {
                            val reply = "DROPSYNC_HERE".toByteArray()
                            server.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                        }
                    }
                }
            } catch (_: Exception) { }
        }
    }

    private fun listenTransfers() {
        thread {
            try {
                ServerSocket(45455).use { server ->
                    while (running) {
                        val client = server.accept()
                        thread {
                            client.use { s ->
                                try {
                                    val input = DataInputStream(s.getInputStream())
                                    val rawName = input.readUTF().substringAfterLast('/').substringAfterLast('\\')
                                    val name = rawName.replace(Regex("[^A-Za-z0-9._ -]"), "_").ifBlank { "received_file" }
                                    val size = input.readLong()
                                    val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
                                    val target = java.io.File(dir, "DropSync").apply { mkdirs() }
                                    val file = java.io.File(target, name)
                                    file.outputStream().use { out ->
                                        val buffer = ByteArray(1024 * 1024)
                                        var total = 0L
                                        while (size < 0 || total < size) {
                                            val wanted = if (size < 0) buffer.size else minOf(buffer.size.toLong(), size - total).toInt()
                                            val count = input.read(buffer, 0, wanted)
                                            if (count < 0) break
                                            out.write(buffer, 0, count); total += count
                                        }
                                    }
                                } catch (_: Exception) { }
                            }
                        }
                    }
                }
            } catch (_: Exception) { }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY
    override fun onDestroy() { running = false; multicast?.let { if (it.isHeld) it.release() }; super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null
}
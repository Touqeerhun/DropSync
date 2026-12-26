package com.touqeer.dropsync

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var status: TextView
    private var deviceIp: String? = null
    private val discoverPort = 45454
    private val transferPort = 45455

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 48, 32, 32)
        }
        status = TextView(this).apply { textSize = 17f; text = "DropSync\n\nConnect both devices to the same Wi-Fi." }
        val start = Button(this).apply { text = "Start receiving on this device" }
        val find = Button(this).apply { text = "Find nearby device" }
        val choose = Button(this).apply { text = "Choose file and send" }
        root.addView(status); root.addView(start); root.addView(find); root.addView(choose)
        setContentView(root)
        start.setOnClickListener {
            startForegroundService(Intent(this, ReceiverService::class.java))
            status.text = "Receiver started. Keep DropSync running on this device."
        }
        find.setOnClickListener { discover() }
        choose.setOnClickListener {
            if (deviceIp == null) Toast.makeText(this, "First find the receiving device", Toast.LENGTH_SHORT).show()
            else startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "*/*"; addCategory(Intent.CATEGORY_OPENABLE)
            }, 100)
        }
    }

    private fun discover() {
        status.text = "Searching for DropSync devices..."
        thread {
            try {
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    val msg = "DROPSYNC_DISCOVER".toByteArray()
                    socket.send(DatagramPacket(msg, msg.size, InetAddress.getByName("255.255.255.255"), discoverPort))
                    socket.soTimeout = 4000
                    val buf = ByteArray(256)
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    deviceIp = packet.address.hostAddress
                    runOnUiThread { status.text = "Device found: $deviceIp\nNow choose a file to send." }
                }
            } catch (_: Exception) {
                runOnUiThread { status.text = "No device found. Check same Wi-Fi and start receiver on the other device." }
            }
        }
    }

    @Deprecated("Deprecated in Android")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 100 && resultCode == RESULT_OK) data?.data?.let { sendFile(it) }
    }

    private fun sendFile(uri: Uri) {
        thread {
            try {
                val name = (contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val ix = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (c.moveToFirst() && ix >= 0) c.getString(ix) else null
                } ?: "received_file").take(180)
                val size = contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
                val ip = deviceIp ?: return@thread
                Socket(ip, transferPort).use { socket ->
                    val out = DataOutputStream(socket.getOutputStream())
                    out.writeUTF(name)
                    out.writeLong(size)
                    contentResolver.openInputStream(uri)!!.use { input -> input.copyTo(out, 1024 * 1024) }
                    out.flush()
                }
                runOnUiThread { status.text = "File sent: $name" }
            } catch (e: Exception) {
                runOnUiThread { status.text = "Send failed: ${e.message}" }
            }
        }
    }
}
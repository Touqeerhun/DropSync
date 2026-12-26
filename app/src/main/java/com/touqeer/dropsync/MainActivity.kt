package com.touqeer.dropsync

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var progress: TextView
    private lateinit var receiverButton: Button
    private var deviceIp: String? = null
    private var pendingShare: Uri? = null
    @Volatile private var busy = false
    private var startReceiverAfterPermission = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildScreen()
        handleShareIntent(intent)
        requestNotificationPermission()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    private fun buildScreen() {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 34, 28, 28)
            setBackgroundColor(0xFFF5F6FA.toInt())
        }
        val title = TextView(this).apply {
            text = "DropSync"
            textSize = 30f
            setTextColor(0xFF172033.toInt())
            gravity = Gravity.CENTER_VERTICAL
        }
        val subtitle = TextView(this).apply {
            text = "Fast, direct file sharing over your Wi-Fi"
            textSize = 14f
            setTextColor(0xFF64748B.toInt())
            setPadding(0, 4, 0, 22)
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 20, 20, 20)
            setBackgroundColor(0xFFFFFFFF.toInt())
        }
        status = TextView(this).apply {
            text = "Ready. Connect both devices to the same Wi-Fi network."
            textSize = 16f
            setTextColor(0xFF172033.toInt())
        }
        progress = TextView(this).apply {
            text = "No transfer in progress"
            textSize = 13f
            setTextColor(0xFF64748B.toInt())
            setPadding(0, 10, 0, 8)
        }
        receiverButton = Button(this).apply {
            text = "Start receiving on this device"
            setOnClickListener { startReceiverWithPermissionCheck() }
        }
        val find = Button(this).apply {
            text = "Find receiving device"
            setOnClickListener { discover() }
        }
        val choose = Button(this).apply {
            text = "Choose file and send"
            setOnClickListener {
                if (deviceIp == null) toast("Find the receiving device first")
                else openFilePicker()
            }
        }
        panel.addView(status)
        panel.addView(progress)
        panel.addView(receiverButton)
        panel.addView(find)
        panel.addView(choose)
        page.addView(title)
        page.addView(subtitle)
        page.addView(panel)
        val scroll = ScrollView(this)
        scroll.addView(page)
        setContentView(scroll)
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 300)
        }
    }

    private fun startReceiverWithPermissionCheck() {
        if (Build.VERSION.SDK_INT <= 28 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            startReceiverAfterPermission = true
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 301)
            return
        }
        startReceiver()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 301) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (startReceiverAfterPermission && granted) startReceiver()
            else if (!granted) status.text = "Storage permission is needed on Android 8–9 to save received files."
            startReceiverAfterPermission = false
        }
    }

    private fun startReceiver() {
        try {
            val serviceIntent = Intent(this, ReceiverService::class.java)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(serviceIntent) else startService(serviceIntent)
            receiverButton.text = "Receiving is ON"
            status.text = "This device is ready to receive. Keep Wi-Fi on."
        } catch (e: Exception) {
            status.text = "Could not start receiver: ${e.message}"
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND) {
            val uri = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                      else @Suppress("DEPRECATION") (intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)
            if (uri != null) {
                pendingShare = uri
                status.text = "File received from Share menu. Find the receiving device to send it."
            }
        }
    }

    private fun openFilePicker() {
        val shared = pendingShare
        if (shared != null) {
            pendingShare = null
            sendFile(shared)
        } else {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "*/*"
                addCategory(Intent.CATEGORY_OPENABLE)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, 100)
        }
    }

    private fun discover() {
        if (busy) return
        status.text = "Searching for a DropSync receiver..."
        thread {
            var found: String? = null
            try {
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    socket.soTimeout = 1200
                    val message = "DROPSYNC_DISCOVER".toByteArray()
                    for (attempt in 0 until 3) {
                        try {
                            socket.send(DatagramPacket(message, message.size, InetAddress.getByName("255.255.255.255"), 45454))
                            val buffer = ByteArray(256)
                            val packet = DatagramPacket(buffer, buffer.size)
                            socket.receive(packet)
                            if (String(packet.data, 0, packet.length) == "DROPSYNC_HERE") {
                                found = packet.address.hostAddress
                                break
                            }
                        } catch (_: java.net.SocketTimeoutException) {
                            // Try discovery again.
                        }
                    }
                }
            } catch (_: Exception) { }
            deviceIp = found
            runOnUiThread {
                if (found != null) {
                    status.text = "Receiver found: $found"
                    if (pendingShare != null) openFilePicker()
                } else {
                    status.text = "No receiver found. Start receiving on the other device and check same Wi-Fi."
                }
            }
        }
    }

    @Deprecated("Deprecated by Android")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 100 && resultCode == RESULT_OK) data?.data?.let { sendFile(it) }
    }

    private fun displayName(uri: Uri): String {
        return contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && column >= 0) cursor.getString(column) else null
        } ?: "shared_file"
    }

    private fun sendFile(uri: Uri) {
        val ip = deviceIp ?: run { toast("Find a receiver first"); return }
        if (busy) return
        busy = true
        val name = displayName(uri).take(240)
        status.text = "Sending: $name"
        progress.text = "Connecting..."
        thread {
            try {
                val size = contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
                Socket().use { socket ->
                    socket.connect(java.net.InetSocketAddress(ip, 45455), 10000)
                    socket.soTimeout = 30000
                    val output = DataOutputStream(socket.getOutputStream())
                    output.writeUTF("DROPSYNC1")
                    output.writeUTF(name)
                    output.writeLong(size)
                    var sent = 0L
                    contentResolver.openInputStream(uri)?.use { input ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            sent += count
                            val current = sent
                            runOnUiThread {
                                progress.text = if (size > 0) "Sent ${current / 1048576} MB of ${size / 1048576} MB"
                                                else "Sent ${current / 1048576} MB"
                            }
                        }
                    } ?: throw IllegalStateException("Cannot open selected file")
                    if (size >= 0L && sent != size) throw IllegalStateException("File changed or could not be read completely")
                    output.flush()
                    socket.shutdownOutput()
                    val input = DataInputStream(socket.getInputStream())
                    val ok = input.readBoolean()
                    val message = input.readUTF()
                    if (!ok) throw IllegalStateException(message)
                }
                runOnUiThread {
                    status.text = "Transfer complete: $name"
                    progress.text = "File sent successfully"
                }
            } catch (e: Exception) {
                runOnUiThread {
                    status.text = "Transfer failed: ${e.message ?: "Unknown error"}"
                    progress.text = "Please keep both devices on the same Wi-Fi"
                }
            } finally {
                busy = false
            }
        }
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}

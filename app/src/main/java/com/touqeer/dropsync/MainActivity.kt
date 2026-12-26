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
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(24), dp(22), dp(30))
            background = rounded(0xFF071426.toInt(), 0)
        }
        val scroll = ScrollView(this).apply { isFillViewport = true; setBackgroundColor(0xFF071426.toInt()) }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val mark = TextView(this).apply {
            text = "⇄"; textSize = 27f; gravity = Gravity.CENTER
            setTextColor(0xFF071426.toInt()); background = rounded(0xFF55E6D0.toInt(), 18)
        }
        top.addView(mark, LinearLayout.LayoutParams(dp(52), dp(52)))
        val brand = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, 0, 0) }
        brand.addView(label("DropSync", 24f, 0xFFF4FAFF.toInt(), true))
        brand.addView(label("PRIVATE • DIRECT • WIRELESS", 10f, 0xFF8DA7BD.toInt(), true))
        top.addView(brand, LinearLayout.LayoutParams(0, -2, 1f))
        val version = TextView(this).apply {
            text = "BETA"; textSize = 10f; setTextColor(0xFF071426.toInt())
            setPadding(dp(11), dp(7), dp(11), dp(7)); background = rounded(0xFF55E6D0.toInt(), 20)
        }
        top.addView(version)
        root.addView(top)

        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(21), dp(22), dp(21), dp(22))
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF123B57.toInt(), 0xFF0D2942.toInt(), 0xFF123B3E.toInt())
            ).apply { cornerRadius = dp(25).toFloat(); setStroke(dp(1), 0xFF286078.toInt()) }
        }
        hero.addView(label("YOUR FILES. YOUR DEVICES.", 11f, 0xFF72E8D8.toInt(), true))
        val headline = label("Move it.\nKeep it yours.", 32f, 0xFFF4FAFF.toInt(), true)
        headline.setPadding(0, dp(10), 0, dp(8))
        hero.addView(headline)
        hero.addView(label("Send files directly over your local Wi-Fi. No cloud, no upload queue.", 14f, 0xFFB4C9D9.toInt(), false))
        root.addView(hero, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(24) })

        val section = label("YOUR CONNECTION", 11f, 0xFF8DA7BD.toInt(), true)
        section.setPadding(dp(2), dp(25), 0, dp(10))
        root.addView(section)
        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(17), dp(16), dp(17), dp(16))
            background = rounded(0xFF10243A.toInt(), 20, 0xFF1C3850.toInt())
        }
        val statusHead = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val dot = TextView(this).apply { text = "●"; textSize = 12f; setTextColor(0xFF55E6D0.toInt()) }
        statusHead.addView(dot)
        val statusTitle = label("  Ready to connect", 15f, 0xFFF4FAFF.toInt(), true)
        statusHead.addView(statusTitle)
        statusCard.addView(statusHead)
        status = label("Connect both devices to the same Wi-Fi network.", 13f, 0xFFA8BDCE.toInt(), false)
        status.setPadding(0, dp(9), 0, 0)
        statusCard.addView(status)
        root.addView(statusCard)

        val actionsTitle = label("QUICK ACTIONS", 11f, 0xFF8DA7BD.toInt(), true)
        actionsTitle.setPadding(dp(2), dp(25), 0, dp(10))
        root.addView(actionsTitle)

        receiverButton = Button(this).apply {
            text = "◉   Turn on receiving"
            isAllCaps = false; textSize = 15f; setTextColor(0xFF071426.toInt())
            background = rippleBackground(0xFF55E6D0.toInt(), 0x6655FFFF, 17)
            elevation = dp(3).toFloat()
            setPadding(dp(12), dp(7), dp(12), dp(7))
            setOnClickListener { toggleReceiver() }
        }
        root.addView(receiverButton, LinearLayout.LayoutParams(-1, dp(58)))
        val find = Button(this).apply {
            text = "⌕   Find my other device"
            isAllCaps = false; textSize = 15f; setTextColor(0xFFEAF5FF.toInt())
            background = rippleBackground(0xFF18334C.toInt(), 0x6680DFFF, 17, 0xFF2A4B64.toInt())
            elevation = dp(2).toFloat()
            setOnClickListener { discover() }
        }
        root.addView(find, LinearLayout.LayoutParams(-1, dp(56)).apply { topMargin = dp(10) })
        val choose = Button(this).apply {
            text = "↑   Choose a file to send"
            isAllCaps = false; textSize = 15f; setTextColor(0xFFEAF5FF.toInt())
            background = rippleBackground(0xFF18334C.toInt(), 0x6680DFFF, 17, 0xFF2A4B64.toInt())
            elevation = dp(2).toFloat()
            setOnClickListener {
                if (deviceIp == null) toast("Find the receiving device first")
                else openFilePicker()
            }
        }
        root.addView(choose, LinearLayout.LayoutParams(-1, dp(56)).apply { topMargin = dp(10) })

        val transferTitle = label("TRANSFER ACTIVITY", 11f, 0xFF8DA7BD.toInt(), true)
        transferTitle.setPadding(dp(2), dp(25), 0, dp(10))
        root.addView(transferTitle)
        val transferCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(17), dp(16), dp(17), dp(16))
            background = rounded(0xFF10243A.toInt(), 20, 0xFF1C3850.toInt())
        }
        progress = label("No transfers yet — your next file is one tap away.", 13f, 0xFFA8BDCE.toInt(), false)
        transferCard.addView(progress)
        root.addView(transferCard)

        val foot = label("TIP  •  Keep DropSync open on the receiving device. Screen-off reception depends on device battery settings.", 11f, 0xFF7892A8.toInt(), false)
        foot.setPadding(dp(3), dp(20), dp(3), 0)
        root.addView(foot)
        scroll.addView(root)
        setContentView(scroll)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun rippleBackground(base: Int, ripple: Int, radius: Int, stroke: Int? = null): android.graphics.drawable.Drawable {
        val content = rounded(base, radius, stroke)
        val mask = rounded(0xFFFFFFFF.toInt(), radius)
        return android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(ripple), content, mask
        )
    }

    override fun onResume() {
        super.onResume()
        refreshReceiverButton()
    }

    private fun refreshReceiverButton() {
        if (!::receiverButton.isInitialized) return
        val active = ReceiverService.isActive
        receiverButton.text = if (active) "■   Turn receiving OFF" else "◉   Turn on receiving"
        receiverButton.setTextColor(if (active) 0xFFFFFFFF.toInt() else 0xFF071426.toInt())
        receiverButton.background = if (active) {
            rippleBackground(0xFFB64252.toInt(), 0x66FFFFFF, 17)
        } else {
            rippleBackground(0xFF55E6D0.toInt(), 0x6655FFFF, 17)
        }
    }

    private fun toggleReceiver() {
        if (ReceiverService.isActive) {
            stopService(Intent(this, ReceiverService::class.java))
            deviceIp = null
            status.text = "Receiving is OFF. Background receiver stopped."
            toast("Receiving stopped")
        } else {
            startReceiverWithPermissionCheck()
        }
        refreshReceiverButton()
    }

    private fun rounded(color: Int, radius: Int, stroke: Int? = null): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(color); cornerRadius = dp(radius).toFloat()
            if (stroke != null) setStroke(dp(1), stroke)
        }

    private fun label(value: String, size: Float, color: Int, bold: Boolean): TextView =
        TextView(this).apply {
            text = value; textSize = size; setTextColor(color)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            includeFontPadding = true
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
            status.text = "This device is ready to receive. Keep Wi-Fi on."
            refreshReceiverButton()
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

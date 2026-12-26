package com.touqeer.dropsync

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.security.MessageDigest
import org.json.JSONArray
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var root: LinearLayout
    private lateinit var body: LinearLayout
    private lateinit var receiverButton: Button
    private lateinit var status: TextView
    private lateinit var progressText: TextView
    private lateinit var progressBar: ProgressBar
    private var deviceIp: String? = null
    private var pendingShare: Uri? = null
    @Volatile private var busy = false
    private var startReceiverAfterPermission = false
    private var currentPage = "home"
    private var radarView: RadarView? = null
    @Volatile private var scanning = false
    private val queue = java.util.concurrent.CopyOnWriteArrayList<Uri>()
    private val history = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val stateStore by lazy { getSharedPreferences("dropsync_state", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        restoreState()
        window.statusBarColor = 0xFF080D16.toInt()
        window.navigationBarColor = 0xFF080D16.toInt()
        window.decorView.systemUiVisibility = 0
        buildShell()
        handleShareIntent(intent)
        requestNotificationPermission()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    private fun buildShell() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF080D16.toInt())
            setPadding(dp(18), dp(12), dp(18), dp(10))
        }
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; orientation = LinearLayout.HORIZONTAL }
        val brandDot = TextView(this).apply {
            text = "●"; textSize = 16f; setTextColor(0xFF31C8F4.toInt())
        }
        header.addView(brandDot)
        val brand = text("DROPSYNC", 19f, 0xFFF1F7FF.toInt(), true)
        brand.setPadding(dp(8), 0, 0, 0)
        header.addView(brand, LinearLayout.LayoutParams(0, -2, 1f))
        val live = text("APEX  •  BETA", 10f, 0xFF42C8F5.toInt(), true)
        live.background = pill(0xFF102D43.toInt(), 22)
        live.setPadding(dp(12), dp(8), dp(12), dp(8))
        header.addView(live)
        root.addView(header, LinearLayout.LayoutParams(-1, dp(44)))

        val ticker = text("●  LOCAL TRANSFER  ·  NO CLOUD UPLOAD", 10f, 0xFF9CB2C9.toInt(), true)
        ticker.background = pill(0xFF111C2A.toInt(), 20, 0xFF26384D.toInt())
        ticker.setPadding(dp(13), dp(10), dp(13), dp(10))
        root.addView(ticker, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        val scroll = ScrollView(this).apply { isFillViewport = true; overScrollMode = View.OVER_SCROLL_NEVER }
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(12), 0, dp(20)) }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val dock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = pill(0xFF111B29.toInt(), 28, 0xFF29394D.toInt())
            setPadding(dp(5), dp(5), dp(5), dp(5))
            elevation = dp(8).toFloat()
        }
        addDockItem(dock, "⌂", "Home", "home")
        addDockItem(dock, "↗", "Send", "send")
        addDockItem(dock, "◷", "History", "history")
        addDockItem(dock, "☷", "Control", "control")
        root.addView(dock, LinearLayout.LayoutParams(-1, dp(58)).apply {
            leftMargin = dp(8); rightMargin = dp(8); bottomMargin = dp(2)
        })
        setContentView(root)
        showPage("home")
    }

    private fun addDockItem(dock: LinearLayout, symbol: String, label: String, page: String) {
        val item = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener { showPage(page) }
        }
        val icon = text(symbol, 22f, 0xFFB6C9DB.toInt(), true)
        icon.gravity = Gravity.CENTER
        val caption = text(label, 9f, 0xFF8298AF.toInt(), true)
        caption.gravity = Gravity.CENTER
        item.addView(icon)
        item.addView(caption)
        dock.addView(item, LinearLayout.LayoutParams(0, -1, 1f))
    }

    private fun showPage(page: String) {
        currentPage = page
        body.removeAllViews()
        when (page) {
            "home" -> homePage()
            "send" -> sendPage()
            "history" -> historyPage()
            else -> controlPage()
        }
    }

    private fun homePage() {
        body.addView(text("YOUR DEVICES, IN ORBIT", 11f, 0xFF7E9AB4.toInt(), true))
        body.addView(text("Beam files. Keep control.", 27f, 0xFFF2F7FC.toInt(), true).apply {
            setPadding(0, dp(7), 0, dp(4))
        })
        body.addView(text("Direct device-to-device transfer over your local network.", 13f, 0xFF91A8BE.toInt(), false))
        val radarCard = card()
        radarView = RadarView(this)
        radarCard.addView(radarView, LinearLayout.LayoutParams(-1, dp(270)))
        radarCard.addView(text(
            if (deviceIp == null) "NO DEVICE PAIRED" else "DEVICE FOUND  •  " + deviceIp,
            11f, 0xFF4BCDF5.toInt(), true
        ).apply { gravity = Gravity.CENTER; setPadding(0, dp(5), 0, dp(4)) })
        body.addView(radarCard, topMargin(18))

        val receiverCard = card()
        receiverCard.addView(text("RECEIVER POWER CORE", 11f, 0xFF91A8BE.toInt(), true))
        receiverButton = Button(this).apply {
            isAllCaps = false
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { toggleReceiver() }
        }
        receiverCard.addView(receiverButton, LinearLayout.LayoutParams(-1, dp(56)).apply { topMargin = dp(12) })
        status = text("Turn receiving on here, then find this device from your other phone.", 12f, 0xFF9CB1C5.toInt(), false)
        status.setPadding(0, dp(10), 0, 0)
        receiverCard.addView(status)
        body.addView(receiverCard, topMargin(14))
        refreshReceiverButton()

        val discover = actionButton("⌕   FIND NEARBY DEVICE", true) { discover() }
        body.addView(discover, topMargin(12))
        val send = actionButton("↑   CHOOSE FILES TO BEAM", false) { showPage("send") }
        body.addView(send, topMargin(9))
        body.addView(text("PRIVATE BY DESIGN  •  TRANSFERS STAY ON YOUR NETWORK", 9f, 0xFF607A93.toInt(), true).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(22), 0, dp(8))
        }, topMargin(10))
    }

    private fun sendPage() {
        body.addView(text("QUICK-DROP", 11f, 0xFF45C8F2.toInt(), true))
        body.addView(text("Choose what to beam", 27f, 0xFFF2F7FC.toInt(), true).apply { setPadding(0, dp(7), 0, dp(6)) })
        body.addView(text("Select one or many files. They will be sent one by one.", 13f, 0xFF91A8BE.toInt(), false))
        val categories = card()
        categories.addView(text("FILE CATEGORIES", 10f, 0xFF819BB3.toInt(), true))
        addCategory(categories, "▧   Photos & Videos", "image/*")
        addCategory(categories, "▤   Documents & Other Files", "*/*")
        addCategory(categories, "◇   APK installer files", "application/vnd.android.package-archive")
        body.addView(categories, topMargin(18))
        val clipboard = card()
        clipboard.addView(text("CLIPBOARD BEAM", 11f, 0xFF45C8F2.toInt(), true))
        clipboard.addView(text("Clipboard sharing will be enabled after the encrypted pairing channel is implemented. Text and OTPs should not travel over the current unencrypted beta connection.", 12f, 0xFF9CB1C5.toInt(), false).apply {
            setPadding(0, dp(8), 0, dp(12))
        })
        body.addView(clipboard, topMargin(12))
        val queueCard = card()
        val queueBytes = queue.sumOf { fileSize(it).coerceAtLeast(0L) }
        queueCard.addView(text("ORBIT QUEUE  ·  " + queue.size + " FILES  ·  " + formatSize(queueBytes), 11f, 0xFF45C8F2.toInt(), true))
        if (queue.isEmpty()) {
            queueCard.addView(text("Your selected files will appear here.", 12f, 0xFFB4C6D8.toInt(), false).apply {
                setPadding(0, dp(9), 0, dp(10))
            })
        } else {
            queue.toList().forEachIndexed { index, uri ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(7), 0, dp(7))
                }
                val size = fileSize(uri).takeIf { it >= 0L }?.let(::formatSize) ?: "Size unavailable"
                row.addView(text("${index + 1}. ${displayName(uri)}\n$size", 12f, 0xFFB4C6D8.toInt(), false),
                    LinearLayout.LayoutParams(0, -2, 1f))
                row.addView(actionButton("REMOVE", false) {
                    queue.remove(uri)
                    persistState()
                    showPage("send")
                })
                queueCard.addView(row)
            }
            queueCard.addView(actionButton("CLEAR QUEUE", false) {
                queue.clear()
                persistState()
                showPage("send")
            }, topMargin(5))
        }
        queueCard.addView(actionButton("＋   ADD FILES TO QUEUE", false) { openMultiPicker("*/*") })
        queueCard.addView(actionButton("BEAM QUEUE", true) { sendQueue() }, topMargin(9))
        body.addView(queueCard, topMargin(12))
        progressText = text("Ready when you are.", 12f, 0xFF91A8BE.toInt(), false)
        progressText.setPadding(dp(3), dp(15), dp(3), dp(5))
        body.addView(progressText)
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        progressBar.max = 100
        progressBar.progress = 0
        body.addView(progressBar, LinearLayout.LayoutParams(-1, dp(5)))
    }

    private fun addCategory(parent: LinearLayout, title: String, mime: String) {
        parent.addView(actionButton(title + "   ＋", false) { openMultiPicker(mime) }, topMargin(9))
    }

    private fun historyPage() {
        body.addView(text("FLIGHT LOG", 11f, 0xFF45C8F2.toInt(), true))
        body.addView(text("Transfer history", 27f, 0xFFF2F7FC.toInt(), true).apply { setPadding(0, dp(7), 0, dp(12)) })
        val c = card()
        val historyList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (history.isEmpty()) {
            historyList.addView(text("No transfers recorded yet.", 13f, 0xFFB4C6D8.toInt(), false))
        } else {
            history.forEach { entry ->
                historyList.addView(text(entry, 13f, 0xFFB4C6D8.toInt(), false).apply {
                    setPadding(0, dp(8), 0, dp(8))
                })
                val divider = View(this).apply { setBackgroundColor(0xFF263B50.toInt()) }
                historyList.addView(divider, LinearLayout.LayoutParams(-1, dp(1)))
            }
        }
        c.addView(historyList)
        if (history.isNotEmpty()) {
            c.addView(actionButton("CLEAR HISTORY", false) {
                history.clear()
                persistState()
                showPage("history")
            }, topMargin(12))
        }
        body.addView(c)
    }

    private fun controlPage() {
        body.addView(text("CONTROL CENTER", 11f, 0xFF45C8F2.toInt(), true))
        body.addView(text("Your transfer controls", 27f, 0xFFF2F7FC.toInt(), true).apply { setPadding(0, dp(7), 0, dp(12)) })
        val c = card()
        c.addView(text("RECEIVER", 11f, 0xFF45C8F2.toInt(), true))
        receiverButton = Button(this).apply {
            isAllCaps = false; textSize = 15f; setOnClickListener { toggleReceiver() }
        }
        c.addView(receiverButton, LinearLayout.LayoutParams(-1, dp(56)).apply { topMargin = dp(10) })
        status = text("Receiver status", 12f, 0xFF9CB1C5.toInt(), false)
        c.addView(status, topMargin(8))
        c.addView(text("Keep DropSync open and allow unrestricted battery use on the receiving device for more reliable screen-off reception.", 12f, 0xFF9CB1C5.toInt(), false).apply {
            setPadding(0, dp(12), 0, 0)
        })
        body.addView(c)
        val info = card()
        info.addView(text("TRANSFER & PRIVACY", 11f, 0xFF45C8F2.toInt(), true))
        info.addView(text(
            "Files are streamed directly over your local network and checked with SHA-256 before they become visible. The current DROPSYNC2 transport is not encrypted or authenticated; use only a trusted private network and do not send sensitive files.",
            12f, 0xFF9CB1C5.toInt(), false
        ).apply { setPadding(0, dp(9), 0, 0) })
        info.addView(text("QR/PIN pairing, Wi-Fi Direct, pause/resume, and clipboard transfer are not available in this build.",
            12f, 0xFF9CB1C5.toInt(), false).apply { setPadding(0, dp(9), 0, 0) })
        body.addView(info, topMargin(12))
        refreshReceiverButton()
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(16), dp(16), dp(16))
        background = pill(0xFF111E2D.toInt(), 22, 0xFF263B50.toInt())
    }

    private fun actionButton(caption: String, primary: Boolean, click: () -> Unit): Button =
        Button(this).apply {
            text = caption
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(if (primary) 0xFF06121D.toInt() else 0xFFE8F4FF.toInt())
            background = ripple(
                if (primary) 0xFF35C7F3.toInt() else 0xFF1A3046.toInt(),
                0x6677E5FF, 17,
                if (primary) null else 0xFF2B4A63.toInt()
            )
            elevation = dp(2).toFloat()
            setOnClickListener { click() }
        }

    private fun refreshReceiverButton() {
        if (!::receiverButton.isInitialized) return
        val active = ReceiverService.isActive
        receiverButton.text = if (active) "■   TURN RECEIVING OFF" else "◉   TURN RECEIVING ON"
        receiverButton.setTextColor(if (active) 0xFFFFFFFF.toInt() else 0xFF06121D.toInt())
        receiverButton.background = ripple(
            if (active) 0xFFB84355.toInt() else 0xFF35C7F3.toInt(),
            0x66FFFFFF, 18
        )
    }

    private fun toggleReceiver() {
        if (ReceiverService.isActive) {
            ReceiverService.stop(this)
            deviceIp = null
            if (::status.isInitialized) status.text = "Receiving is OFF. Background receiver stopped."
            toast("Receiving stopped")
        } else {
            startReceiverWithPermissionCheck()
        }
        refreshReceiverButton()
    }

    private fun discover() {
        if (busy || scanning) return
        scanning = true
        deviceIp = null
        radarView?.invalidate()
        if (::status.isInitialized) status.text = "Scanning nearby for DropSync..."
        thread {
            var found: String? = null
            var failure: String? = null
            try {
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    socket.soTimeout = 1200
                    val message = "DROPSYNC_DISCOVER".toByteArray()
                    for (attempt in 0 until 4) {
                        socket.send(DatagramPacket(message, message.size, InetAddress.getByName("255.255.255.255"), 45454))
                        val buffer = ByteArray(256)
                        val packet = DatagramPacket(buffer, buffer.size)
                        try {
                            socket.receive(packet)
                            if (String(packet.data, 0, packet.length) == "DROPSYNC_HERE") {
                                found = packet.address.hostAddress
                                break
                            }
                        } catch (_: java.net.SocketTimeoutException) { }
                    }
                }
            } catch (e: Exception) {
                failure = e.message ?: "network error"
            }
            deviceIp = found
            scanning = false
            runOnUiThread {
                radarView?.invalidate()
                if (::status.isInitialized) status.text = when {
                    found != null -> "Receiver found on local network: $found"
                    failure != null -> "Discovery failed: $failure"
                    else -> "No device found. Turn receiving ON on the other device and use the same Wi-Fi."
                }
                if (found != null) toast("DropSync device found")
            }
        }
    }

    private fun openMultiPicker(mime: String) {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            type = mime
            addCategory(Intent.CATEGORY_OPENABLE)
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(i, 101)
    }

    @Deprecated("Deprecated by Android")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 101 && resultCode == RESULT_OK && data != null) {
            val selected = ArrayList<Uri>()
            data.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) selected.add(clip.getItemAt(i).uri)
            }
            if (selected.isEmpty()) data.data?.let { selected.add(it) }
            val granted = data.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION
            if (granted != 0) selected.forEach { uri ->
                try {
                    contentResolver.takePersistableUriPermission(uri, granted)
                } catch (_: SecurityException) {
                    // Some document providers grant a temporary, non-persistable URI.
                }
            }
            selected.forEach { uri ->
                if (!queue.contains(uri)) queue.add(uri)
            }
            persistState()
            showPage("send")
            toast(selected.size.toString() + " file(s) added to queue")
        }
    }

    private fun sendQueue() {
        if (queue.isEmpty()) { toast("Add files to the queue first"); return }
        if (deviceIp == null) { toast("Find the receiving device first"); return }
        if (busy) return
        val items = queue.toList()
        busy = true
        thread {
            var completed = 0
            var failed = 0
            for (uri in items) {
                val itemStartedAt = System.currentTimeMillis()
                var transferredBytes = 0L
                try {
                    sendOne(uri) { sent, total ->
                        transferredBytes = sent
                        runOnUiThread {
                            val elapsedMillis = System.currentTimeMillis() - itemStartedAt
                            val speed = if (elapsedMillis >= 1_000L) {
                                (sent.toDouble() * 1_000.0 / elapsedMillis).toLong()
                            } else 0L
                            val eta = if (total > sent && speed > 0L) {
                                " · ETA ${formatDuration((total - sent) / speed)}"
                            } else ""
                            if (::progressText.isInitialized) progressText.text =
                                "Sending " + (completed + 1) + "/" + items.size + "  ·  " +
                                formatSize(sent) + (if (total > 0) " / " + formatSize(total) else "") +
                                (if (speed > 0L) " · " + formatSize(speed) + "/s" else "") + eta
                            if (::progressBar.isInitialized && total > 0) progressBar.progress =
                                ((sent.toDouble() * 100.0) / total).toInt().coerceIn(0, 100)
                        }
                    }
                    completed++
                    queue.remove(uri)
                    val elapsedSeconds = ((System.currentTimeMillis() - itemStartedAt) / 1000L).coerceAtLeast(1L)
                    val averageSpeed = formatSize(transferredBytes / elapsedSeconds) + "/s"
                    addHistory("COMPLETED  ·  ${displayName(uri)}  ·  ${formatSize(transferredBytes)}  ·  $averageSpeed  ·  $elapsedSeconds s  ·  $deviceIp  ·  ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date())}")
                } catch (e: Exception) {
                    failed++
                    addHistory("FAILED  ·  ${displayName(uri)}  ·  ${formatSize(transferredBytes)} sent  ·  ${e.message ?: "Transfer failed"}  ·  ${deviceIp ?: "unknown device"}  ·  ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date())}")
                }
                persistState()
                val elapsedSeconds = ((System.currentTimeMillis() - itemStartedAt) / 1000L).coerceAtLeast(1L)
                runOnUiThread {
                    if (::progressText.isInitialized) progressText.text =
                        "Queue progress: $completed completed · $failed failed · ${items.size - completed - failed} waiting · ${elapsedSeconds}s"
                }
            }
            runOnUiThread {
                busy = false
                if (::progressText.isInitialized) progressText.text =
                    "Queue finished: $completed completed · $failed failed. Failed files remain queued."
                if (::progressBar.isInitialized && failed == 0) progressBar.progress = 100
                toast("Queue finished: $completed completed, $failed failed")
                showPage("send")
            }
        }
    }

    private fun sendOne(uri: Uri, update: (Long, Long) -> Unit) {
        val ip = deviceIp ?: throw IllegalStateException("Receiver not found")
        val name = displayName(uri).take(240)
        val size = contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
        Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress(ip, 45455), 10000)
            socket.soTimeout = 30000
            val output = DataOutputStream(socket.getOutputStream())
            if (size < 0L) throw IllegalStateException("This provider does not report file size; cannot verify transfer")
            val hash = MessageDigest.getInstance("SHA-256")
            contentResolver.openInputStream(uri)?.use { source ->
                val hashBuffer = ByteArray(256 * 1024)
                while (true) { val n = source.read(hashBuffer); if (n < 0) break; hash.update(hashBuffer, 0, n) }
            } ?: throw IllegalStateException("Cannot read file for verification")
            output.writeUTF("DROPSYNC2")
            output.writeUTF(name)
            output.writeLong(size)
            output.write(hash.digest())
            var sent = 0L
            contentResolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    sent += count
                    update(sent, size)
                }
            } ?: throw IllegalStateException("Cannot open selected file")
            if (sent != size) throw IllegalStateException("File read incomplete")
            output.flush()
            socket.shutdownOutput()
            val input = DataInputStream(socket.getInputStream())
            val ok = input.readBoolean()
            val message = input.readUTF()
            if (!ok) throw IllegalStateException(message)
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND) {
            val uri = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                      else @Suppress("DEPRECATION") (intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)
            if (uri != null) {
                pendingShare = uri
                if (!queue.contains(uri)) queue.add(uri)
                persistState()
                showPage("send")
                toast("Shared file added to Orbit Queue")
            }
        }
    }

    private fun displayName(uri: Uri): String =
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && column >= 0) cursor.getString(column) else null
        } ?: "shared_file"

    private fun fileSize(uri: Uri): Long =
        try {
            contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
        } catch (_: Exception) {
            -1L
        }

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

    private fun formatDuration(seconds: Long): String {
        if (seconds < 60L) return "${seconds}s"
        val minutes = seconds / 60L
        val remainingSeconds = seconds % 60L
        if (minutes < 60L) return "${minutes}m ${remainingSeconds}s"
        return "${minutes / 60L}h ${minutes % 60L}m"
    }

    private fun addHistory(entry: String) {
        history.add(0, entry)
        while (history.size > 200) history.removeAt(history.lastIndex)
    }

    private fun restoreState() {
        val savedQueue = stateStore.getString("queue", null)
        if (savedQueue != null) try {
            val values = JSONArray(savedQueue)
            for (index in 0 until values.length()) {
                Uri.parse(values.getString(index)).takeIf { !queue.contains(it) }?.let(queue::add)
            }
        } catch (_: org.json.JSONException) {
            stateStore.edit().remove("queue").apply()
        }
        val savedHistory = stateStore.getString("history", null)
        if (savedHistory != null) try {
            val values = JSONArray(savedHistory)
            for (index in 0 until values.length()) history.add(values.getString(index))
        } catch (_: org.json.JSONException) {
            stateStore.edit().remove("history").apply()
        }
    }

    private fun persistState() {
        val savedQueue = JSONArray()
        queue.forEach { savedQueue.put(it.toString()) }
        val savedHistory = JSONArray()
        history.forEach { savedHistory.put(it) }
        stateStore.edit()
            .putString("queue", savedQueue.toString())
            .putString("history", savedHistory.toString())
            .apply()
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
            else if (!granted && ::status.isInitialized) status.text = "Storage permission is needed on Android 8–9."
            startReceiverAfterPermission = false
        }
    }

    private fun startReceiver() {
        try {
            val i = Intent(this, ReceiverService::class.java)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
            if (::status.isInitialized) status.text = "Receiver starting. This device will appear to nearby DropSync devices."
            refreshReceiverButton()
        } catch (e: Exception) {
            if (::status.isInitialized) status.text = "Could not start receiver: " + (e.message ?: "unknown error")
        }
    }

    private fun text(value: String, size: Float, color: Int, bold: Boolean): TextView =
        TextView(this).apply {
            text = value; textSize = size; setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = true
        }

    private fun pill(color: Int, radius: Int, stroke: Int? = null): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(color); cornerRadius = dp(radius).toFloat()
            if (stroke != null) setStroke(dp(1), stroke)
        }

    private fun ripple(base: Int, color: Int, radius: Int, stroke: Int? = null): android.graphics.drawable.Drawable =
        android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(color), pill(base, radius, stroke), pill(0xFFFFFFFF.toInt(), radius)
        )

    private fun topMargin(value: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(-1, -2).apply { topMargin = value }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private inner class RadarView(context: android.content.Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val r = minOf(width, height) * 0.39f
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1).toFloat()
            paint.color = 0xFF263A50.toInt()
            canvas.drawCircle(cx, cy, r, paint)
            paint.color = 0xFF1B526C.toInt()
            canvas.drawCircle(cx, cy, r * 0.67f, paint)
            paint.color = 0xFF2BC5F4.toInt()
            paint.strokeWidth = dp(2).toFloat()
            canvas.drawCircle(cx, cy, r * 0.36f, paint)
            paint.style = Paint.Style.FILL
            if (deviceIp != null) {
                paint.color = 0xFF2BC5F4.toInt()
                canvas.drawCircle(cx + r * 0.64f, cy - r * 0.57f, dp(12).toFloat(), paint)
                paint.strokeWidth = dp(2).toFloat()
                canvas.drawLine(cx, cy, cx + r * 0.64f, cy - r * 0.57f, paint)
            }
            paint.style = Paint.Style.FILL
            paint.color = 0xFFF0F7FF.toInt()
            paint.textAlign = Paint.Align.CENTER
            paint.textSize = dp(12).toFloat()
            canvas.drawText("DROP", cx, cy + dp(4), paint)
            paint.color = 0xFF6E8BA5.toInt()
            paint.textSize = dp(9).toFloat()
            canvas.drawText(
                if (deviceIp != null) "DEVICE FOUND" else if (ReceiverService.isActive) "RECEIVER ONLINE" else "READY TO SCAN",
                cx, height - dp(10).toFloat(), paint
            )
        }
    }
}

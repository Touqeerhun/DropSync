package com.touqeer.dropsync

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.ClipData
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.text.InputType
import android.content.pm.ApplicationInfo
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import com.journeyapps.barcodescanner.BarcodeEncoder
import com.google.zxing.BarcodeFormat
import com.google.zxing.integration.android.IntentIntegrator
import com.google.zxing.integration.android.IntentResult
import android.animation.ValueAnimator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.content.ActivityNotFoundException
import java.net.NetworkInterface
import java.util.Collections
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var root: LinearLayout
    private lateinit var body: LinearLayout
    private lateinit var receiverButton: Button
    private lateinit var status: TextView
    private lateinit var progressText: TextView
    private lateinit var progressBar: ProgressBar
    private var deviceIp: String? = null
    @Volatile private var busy = false
    @Volatile private var cancelRequested = false
    private var startReceiverAfterPermission = false
    private var currentPage = "home"
    private var radarView: RadarView? = null
    @Volatile private var scanning = false
    @Volatile private var pauseRequested = false
    @Volatile private var activeSenderSocket: Socket? = null
    @Volatile private var activeSenderUri: Uri? = null
    private var thermalStatus = PowerManager.THERMAL_STATUS_NONE
    private lateinit var thermalMonitor: ThermalMonitor
    private lateinit var wifiDirectManager: WifiDirectManager
    private var wifiPeers: List<android.net.wifi.p2p.WifiP2pDevice> = emptyList()
    private var nearbyDevices: List<DiscoveredDevice> = emptyList()
    @Volatile private var wifiDirectAddress: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var manualDiscovery = false
    private lateinit var hotspotManager: HotspotManager
    private var hotspotCredentials: Pair<String, String>? = null
    private var startHotspotAfterPermission = false
    private val dockItems = mutableMapOf<String, LinearLayout>()
    private val dockIcons = mutableMapOf<String, TextView>()
    private val dockCaptions = mutableMapOf<String, TextView>()
    private var approvalReceiverRegistered = false
    private val approvalReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            if (intent?.action != IncomingApprovals.ACTION_REQUEST) return
            val id = intent.getStringExtra(IncomingApprovals.EXTRA_ID) ?: return
            val name = intent.getStringExtra(IncomingApprovals.EXTRA_NAME) ?: "Incoming file"
            val size = intent.getLongExtra(IncomingApprovals.EXTRA_SIZE, 0L)
            val sender = intent.getStringExtra(IncomingApprovals.EXTRA_SENDER) ?: "Unknown sender"
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Approve incoming file?")
                .setMessage("$name · ${formatSize(size)}\nFrom $sender")
                .setNegativeButton("Decline") { _, _ -> respondToApproval(id, false) }
                .setPositiveButton("Approve") { _, _ -> respondToApproval(id, true) }
                .setOnCancelListener { respondToApproval(id, false) }
                .show()
        }
    }
    private val liveDiscovery = object : Runnable {
        override fun run() {
            if (currentPage == "home" && !scanning) discover(manual = false)
            mainHandler.postDelayed(this, 15_000L)
        }
    }
    private var clipboardReceiverRegistered = false
    private val clipboardReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            val text = ClipboardInbox.pendingText ?: return
            ClipboardInbox.pendingText = null
            runOnUiThread { approveClipboard(text) }
        }
    }
    private val queue = java.util.concurrent.CopyOnWriteArrayList<Uri>()
    private val history = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val stateStore by lazy { getSharedPreferences("dropsync_state", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        restoreState()
        hotspotManager = HotspotManager(this)
        thermalMonitor = ThermalMonitor(this) { status ->
            thermalStatus = status
            runOnUiThread {
                if (currentPage == "control") showPage("control")
                if (busy && ::progressText.isInitialized) {
                    progressText.text = if (status >= PowerManager.THERMAL_STATUS_SEVERE) {
                        "Transfer paused until the device cools."
                    } else {
                        "Device temperature is safe; transfer continuing."
                    }
                }
            }
        }
        wifiDirectManager = WifiDirectManager(
            this,
            onPeers = { peers ->
                wifiPeers = peers
                val direct = peers.mapNotNull { peer ->
                    val address = peer.deviceAddress ?: return@mapNotNull null
                    DiscoveredDevice("wifi:$address", peer.deviceName.orEmpty().ifBlank { "Wi-Fi Direct device" }, "Wi-Fi Direct", address)
                }
                nearbyDevices = (nearbyDevices.filterNot { it.id.startsWith("wifi:") } + direct).distinctBy { it.address }
                runOnUiThread { showWifiPeers() }
            },
            onConnection = { address ->
                if (address != null) {
                    wifiDirectAddress = address
                    deviceIp = address
                    nearbyDevices = (nearbyDevices + DiscoveredDevice(
                        "wifi:$address", "Wi-Fi Direct device", "Wi-Fi Direct", address
                    )).distinctBy { it.address }
                } else {
                    wifiDirectAddress = null
                }
                runOnUiThread {
                    radarView?.invalidate()
                    if (::status.isInitialized) status.text =
                        if (address == null) "Wi-Fi Direct disconnected" else "Wi-Fi Direct connected: $address"
                }
            },
            onError = { message -> runOnUiThread { toast(message) } }
        )
        window.statusBarColor = 0xFF080D16.toInt()
        window.navigationBarColor = 0xFF080D16.toInt()
        window.decorView.systemUiVisibility = 0
        buildShell()
        handleShareIntent(intent)
        requestNotificationPermission()
    }

    override fun onStart() {
        super.onStart()
        thermalMonitor.start()
        mainHandler.removeCallbacks(liveDiscovery)
        mainHandler.postDelayed(liveDiscovery, 1_000L)
        if (!clipboardReceiverRegistered) {
            val filter = IntentFilter(ClipboardInbox.ACTION)
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(clipboardReceiver, filter, RECEIVER_NOT_EXPORTED)
            else @Suppress("DEPRECATION") registerReceiver(clipboardReceiver, filter)
            clipboardReceiverRegistered = true
        }
        if (!approvalReceiverRegistered) {
            val filter = IntentFilter(IncomingApprovals.ACTION_REQUEST)
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(approvalReceiver, filter, RECEIVER_NOT_EXPORTED)
            else @Suppress("DEPRECATION") registerReceiver(approvalReceiver, filter)
            approvalReceiverRegistered = true
        }
    }

    override fun onStop() {
        mainHandler.removeCallbacks(liveDiscovery)
        thermalMonitor.close()
        if (approvalReceiverRegistered) {
            try { unregisterReceiver(approvalReceiver) } catch (_: IllegalArgumentException) { }
            approvalReceiverRegistered = false
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        ClipboardInbox.pendingText?.let { pending ->
            ClipboardInbox.pendingText = null
            approveClipboard(pending)
        }
    }

    override fun onDestroy() {
        wifiDirectManager.close()
        hotspotManager.stop()
        if (clipboardReceiverRegistered) {
            try { unregisterReceiver(clipboardReceiver) } catch (_: IllegalArgumentException) { }
            clipboardReceiverRegistered = false
        }
        if (approvalReceiverRegistered) {
            try { unregisterReceiver(approvalReceiver) } catch (_: IllegalArgumentException) { }
            approvalReceiverRegistered = false
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    private fun buildShell() {
        val tablet = resources.configuration.smallestScreenWidthDp >= 600
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF080D16.toInt())
            setPadding(dp(if (tablet) 28 else 18), dp(if (tablet) 18 else 12), dp(if (tablet) 28 else 18), dp(10))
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
        val screenWidth = resources.displayMetrics.widthPixels
        val contentWidth = if (tablet) minOf(screenWidth - dp(56), dp(820)) else -1
        scroll.addView(body, FrameLayout.LayoutParams(contentWidth, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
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
        dockItems[page] = item
        dockIcons[page] = icon
        dockCaptions[page] = caption
    }

    private fun showPage(page: String) {
        currentPage = page
        dockItems.forEach { (id, item) ->
            val selected = id == page
            item.background = if (selected) pill(0xFF1A3046.toInt(), 22) else null
            dockIcons[id]?.setTextColor(if (selected) 0xFF35C7F3.toInt() else 0xFFB6C9DB.toInt())
            dockCaptions[id]?.setTextColor(if (selected) 0xFF35C7F3.toInt() else 0xFF8298AF.toInt())
        }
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
            if (nearbyDevices.isEmpty()) "NO DEVICE FOUND" else "${nearbyDevices.size} DEVICE(S) FOUND",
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
        clipboard.addView(text("Send text only after secure PIN pairing. The receiver must approve before its clipboard changes; clipboard content is not saved in transfer history.", 12f, 0xFF9CB1C5.toInt(), false).apply {
            setPadding(0, dp(8), 0, dp(12))
        })
        clipboard.addView(actionButton("PREVIEW & SEND CLIPBOARD TEXT", false) { sendClipboard() })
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
                row.addView(actionButton("↑", false) { moveQueueItem(index, -1) }.apply { isEnabled = !busy })
                row.addView(actionButton("↓", false) { moveQueueItem(index, 1) }.apply { isEnabled = !busy })
                row.addView(actionButton("REMOVE", false) {
                    queue.remove(uri)
                    persistState()
                    showPage("send")
                }.apply { isEnabled = !busy })
                queueCard.addView(row)
            }
            queueCard.addView(actionButton("CLEAR QUEUE", false) {
                queue.clear()
                persistState()
                showPage("send")
            }.apply { isEnabled = !busy }, topMargin(5))
        }
        queueCard.addView(actionButton("＋   ADD FILES TO QUEUE", false) { openMultiPicker("*/*") })
        queueCard.addView(actionButton("SHARE INSTALLED APP (APK BUNDLE)", false) { showInstalledApps() }, topMargin(8))
        queueCard.addView(actionButton("BEAM QUEUE", true) { sendQueue() }.apply { isEnabled = !busy }, topMargin(9))
        if (busy) queueCard.addView(actionButton("PAUSE CURRENT TRANSFER", false) {
            pauseRequested = true
            activeSenderSocket?.close()
            progressText.text = "Pausing safely; received chunks can be resumed."
        }, topMargin(8))
        if (busy) queueCard.addView(actionButton("CANCEL CURRENT FILE", false) {
            cancelRequested = true
            activeSenderUri?.let(queue::remove)
            activeSenderSocket?.close()
            persistState()
            progressText.text = "Cancelling current file; remaining queue will stay available."
        }, topMargin(8))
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
        val query = EditText(this).apply {
            hint = "Search files or devices"
            isSingleLine = true
            setTextColor(0xFFF1F7FF.toInt())
            setHintTextColor(0xFF8298AF.toInt())
        }
        c.addView(query)
        val filter = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("All activity", "Sent", "Received", "Failed")
            )
        }
        c.addView(filter, topMargin(8))
        val historyList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        c.addView(historyList)
        fun renderHistory() {
            historyList.removeAllViews()
            val needle = query.text.toString().trim().lowercase()
            val selectedFilter = filter.selectedItem?.toString().orEmpty()
            val receiveRecords = ReceiveHistory.list(this)
                .filter { record ->
                    (selectedFilter == "All activity" || selectedFilter == "Received" ||
                        selectedFilter == "Failed" && record.failed) &&
                        (needle.isBlank() || "${record.name} ${record.sender} ${record.detail}".lowercase().contains(needle))
                }
            val sentRecords = history.toList().filter { entry ->
                (selectedFilter == "All activity" || selectedFilter == "Sent" ||
                    selectedFilter == "Failed" && entry.startsWith("FAILED")) &&
                    (needle.isBlank() || entry.lowercase().contains(needle))
            }
            if (receiveRecords.isEmpty() && sentRecords.isEmpty()) {
                historyList.addView(text("No matching transfers.", 13f, 0xFFB4C6D8.toInt(), false))
                return
            }
            receiveRecords.forEach { record ->
                val date = java.text.DateFormat.getDateTimeInstance()
                    .format(java.util.Date(record.timestamp))
                historyList.addView(text(
                    "${if (record.failed) "FAILED" else "RECEIVED"} · ${record.name} · ${formatSize(record.size)}\n" +
                        "From ${record.sender} · $date\n${record.detail}",
                    13f, if (record.failed) 0xFFFFB45E.toInt() else 0xFFB4C6D8.toInt(), false
                ).apply { setPadding(0, dp(9), 0, dp(5)) })
                if (!record.failed && record.uri != null) {
                    val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    actions.addView(actionButton("OPEN", false) { openReceivedFile(record.uri) })
                    actions.addView(actionButton("SHARE", false) { shareReceivedFile(record.uri) })
                    historyList.addView(actions)
                } else if (record.failed) {
                    historyList.addView(actionButton("REQUEST RETRY FROM SENDER", false) {
                        if (!ReceiverService.isActive) startReceiverWithPermissionCheck()
                        toast("Receiver is ready; ask the sender to retry the file")
                    })
                }
            }
            sentRecords.forEach { entry ->
                historyList.addView(text(entry, 13f, 0xFFB4C6D8.toInt(), false).apply {
                    setPadding(0, dp(9), 0, dp(7))
                })
                if (entry.startsWith("FAILED") && queue.isNotEmpty()) {
                    historyList.addView(actionButton("RETRY QUEUED FILES", false) {
                        showPage("send")
                        sendQueue()
                    })
                }
            }
        }
        c.addView(actionButton("APPLY SEARCH & FILTER", false) { renderHistory() }, topMargin(8))
        renderHistory()
        if (history.isNotEmpty() || ReceiveHistory.list(this).isNotEmpty()) {
            c.addView(actionButton("CLEAR HISTORY", false) {
                history.clear()
                persistState()
                deleteFile("receive-history.json")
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
            "Files use ephemeral ECDH, a shared pairing PIN, AES-GCM authenticated encryption, and SHA-256 verification. Use the same 6–12 digit PIN on both devices; a wrong PIN is rejected and repeated failures are temporarily rate-limited.",
            12f, 0xFF9CB1C5.toInt(), false
        ).apply { setPadding(0, dp(9), 0, 0) })
        info.addView(actionButton("SET / CHANGE PAIRING PIN", false) { setPairingPin() }, topMargin(10))
        info.addView(text("Current device PIN: " + if (PairingPin.get(this).isEmpty()) "not set" else "configured (hidden)",
            12f, 0xFF9CB1C5.toInt(), false).apply { setPadding(0, dp(8), 0, 0) })
        info.addView(actionButton("DISCOVER WI-FI DIRECT DEVICES", false) { discoverWifiDirect() }, topMargin(12))
        if (wifiPeers.isNotEmpty()) info.addView(text("${wifiPeers.size} Wi-Fi Direct peer(s) found. Tap one below to connect.", 12f, 0xFF9CB1C5.toInt(), false))
        info.addView(text(
            "Thermal status: " + if (ThermalMonitor.isAvailable()) ThermalMonitor.label(thermalStatus) else "Unavailable on this Android version",
            12f, 0xFF9CB1C5.toInt(), false
        )
            .apply { setPadding(0, dp(10), 0, 0) })
        val batteryLevel = batteryLevelPercent()
        info.addView(text(
            "Battery: ${batteryLevel?.let { "$it%" } ?: "unavailable"}" +
                if (batteryLevel != null && batteryLevel < 15) " · Low battery warning notification is active" else "",
            12f, if (batteryLevel != null && batteryLevel < 15) 0xFFFFB45E.toInt() else 0xFF9CB1C5.toInt(), false
        ).apply { setPadding(0, dp(8), 0, 0) })
        info.addView(text("Resumable transfers retain authenticated chunks in app-private storage. Existing APKs can be selected above; installed apps are exported with their split APK parts bundled together.",
            12f, 0xFF9CB1C5.toInt(), false).apply { setPadding(0, dp(9), 0, 0) })
        body.addView(info, topMargin(12))
        val pairing = card()
        pairing.addView(text("PAIRING & TRUSTED DEVICES", 11f, 0xFF45C8F2.toInt(), true))
        pairing.addView(text(
            "QR pairing codes contain this device's address and shared PIN. Only scan or share a code with someone you intend to pair.",
            12f, 0xFF9CB1C5.toInt(), false
        ).apply { setPadding(0, dp(8), 0, 0) })
        pairing.addView(actionButton("SHOW MY PAIRING QR", false) { showPairingQr() }, topMargin(9))
        pairing.addView(actionButton("SCAN PAIRING QR", false) { scanPairingQr() }, topMargin(8))
        pairing.addView(actionButton("MANAGE TRUSTED DEVICES", false) { manageTrustedDevices() }, topMargin(8))
        body.addView(pairing, topMargin(12))

        val network = card()
        network.addView(text("NETWORK FALLBACK", 11f, 0xFF45C8F2.toInt(), true))
        network.addView(text(
            "A temporary local-only hotspot lets another device join when no shared Wi-Fi network is available.",
            12f, 0xFF9CB1C5.toInt(), false
        ).apply { setPadding(0, dp(8), 0, 0) })
        val hotspotLabel = if (hotspotManager.isActive) "STOP LOCAL HOTSPOT" else "START LOCAL HOTSPOT"
        network.addView(actionButton(hotspotLabel, false) { toggleHotspot() }, topMargin(9))
        hotspotCredentials?.let { (ssid, password) ->
            network.addView(text("Network: $ssid\nPassword: $password", 12f, 0xFFB4C6D8.toInt(), false)
                .apply { setPadding(0, dp(8), 0, 0) })
        }
        body.addView(network, topMargin(12))

        val settings = card()
        settings.addView(text("RECEIVE SETTINGS", 11f, 0xFF45C8F2.toInt(), true))
        val settingsPrefs = getSharedPreferences("dropsync_settings", MODE_PRIVATE)
        val autoRetry = CheckBox(this).apply {
            text = "Automatically retry a failed outgoing file once"
            setTextColor(0xFFB4C6D8.toInt())
            isChecked = settingsPrefs.getBoolean("auto_retry", false)
            setOnCheckedChangeListener { _, checked ->
                settingsPrefs.edit().putBoolean("auto_retry", checked).apply()
            }
        }
        settings.addView(autoRetry)
        val approvalPolicy = settingsPrefs.getString("approval_policy", "always")
        settings.addView(text(
            "Incoming files: " + when (approvalPolicy) {
                "never" -> "auto-approve"
                "trusted" -> "prompt for untrusted devices"
                else -> "always ask"
            },
            12f, 0xFF9CB1C5.toInt(), false
        ).apply { setPadding(0, dp(7), 0, 0) })
        settings.addView(actionButton("CHANGE APPROVAL POLICY", false) { chooseApprovalPolicy() }, topMargin(8))
        val saveUri = settingsPrefs.getString("save_tree_uri", null)
        settings.addView(text(
            "Save location: " + if (saveUri == null) "Downloads/DropSync" else "custom folder selected",
            12f, 0xFF9CB1C5.toInt(), false
        ).apply { setPadding(0, dp(7), 0, 0) })
        settings.addView(actionButton("CHOOSE SAVE LOCATION", false) { chooseSaveLocation() }, topMargin(8))
        if (saveUri != null) settings.addView(actionButton("USE DEFAULT DOWNLOADS FOLDER", false) {
            settingsPrefs.edit().remove("save_tree_uri").apply()
            showPage("control")
        }, topMargin(8))
        body.addView(settings, topMargin(12))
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
        discover(manual = true)
    }

    private fun discover(manual: Boolean) {
        if (busy || scanning) return
        manualDiscovery = manual
        scanning = true
        radarView?.invalidate()
        if (::status.isInitialized) status.text = "Scanning nearby for DropSync..."
        thread {
            val found = linkedMapOf<String, DiscoveredDevice>()
            var failure: String? = null
            try {
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    socket.soTimeout = 500
                    val message = "DROPSYNC_DISCOVER".toByteArray()
                    for (attempt in 0 until 3) {
                        socket.send(DatagramPacket(message, message.size, InetAddress.getByName("255.255.255.255"), 45454))
                        val until = System.currentTimeMillis() + 500L
                        while (System.currentTimeMillis() < until) {
                            socket.soTimeout = (until - System.currentTimeMillis()).toInt().coerceAtLeast(1)
                            val buffer = ByteArray(256)
                            val packet = DatagramPacket(buffer, buffer.size)
                            try {
                                socket.receive(packet)
                                val message = String(packet.data, 0, packet.length)
                                val address = packet.address.hostAddress
                                if (address != null) {
                                    val discovered = try {
                                        val json = JSONObject(message)
                                        if (json.optString("type") != "DROPSYNC_HERE") null
                                        else DiscoveredDevice(
                                            json.optString("id", address),
                                            json.optString("name", "DropSync device"),
                                            json.optString("model", "Android"),
                                            address
                                        )
                                    } catch (_: org.json.JSONException) {
                                        if (message == "DROPSYNC_HERE") {
                                            DiscoveredDevice(address, "DropSync device", "Android", address)
                                        } else null
                                    }
                                    if (discovered != null) found[address] = discovered
                                }
                            } catch (_: java.net.SocketTimeoutException) {
                                break
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                failure = e.message ?: "network error"
            }
            val direct = wifiDirectAddress?.let {
                DiscoveredDevice("wifi:$it", "Wi-Fi Direct device", "Wi-Fi Direct", it)
            }
            nearbyDevices = (found.values + listOfNotNull(direct)).distinctBy { it.address }
            if (deviceIp !in nearbyDevices.map { it.address }) deviceIp = nearbyDevices.firstOrNull()?.address
            scanning = false
            runOnUiThread {
                radarView?.invalidate()
                if (::status.isInitialized) status.text = when {
                    nearbyDevices.isNotEmpty() -> "${nearbyDevices.size} receiver(s) found: ${nearbyDevices.joinToString { it.toString() }}"
                    failure != null -> "Discovery failed: $failure"
                    else -> "No device found. Turn receiving ON on the other device and use the same Wi-Fi."
                }
                if (manualDiscovery && nearbyDevices.isNotEmpty()) selectNearbyDevice()
            }
        }
    }

    private fun selectNearbyDevice() {
        val devices = nearbyDevices
        if (devices.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("Nearby DropSync devices")
            .setItems(devices.map { it.toString() }.toTypedArray()) { _, index ->
                deviceIp = devices[index].address
                radarView?.invalidate()
                if (::status.isInitialized) status.text = "Selected receiver: ${devices[index]}"
            }
            .setNegativeButton("Keep current", null)
            .show()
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
        val scanResult: IntentResult? = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
        if (scanResult != null) {
            if (!scanResult.contents.isNullOrBlank()) handlePairingCode(scanResult.contents)
            return
        }
        if (requestCode == 102 && resultCode == RESULT_OK && data?.data != null) {
            val uri = data.data!!
            val flags = data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            try {
                contentResolver.takePersistableUriPermission(uri, flags)
                getSharedPreferences("dropsync_settings", MODE_PRIVATE).edit()
                    .putString("save_tree_uri", uri.toString()).apply()
                toast("Save location updated")
                showPage("control")
            } catch (e: SecurityException) {
                toast("Android did not grant persistent access to that folder")
            }
            return
        }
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
        pauseRequested = false
        cancelRequested = false
        showPage("send")
        thread {
            var completed = 0
            var failed = 0
            for (uri in items) {
                if (pauseRequested || cancelRequested) break
                activeSenderUri = uri
                val itemStartedAt = System.currentTimeMillis()
                var transferredBytes = 0L
                try {
                    var attempt = 0
                    while (true) {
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
                            break
                        } catch (e: Exception) {
                            val retryEnabled = getSharedPreferences("dropsync_settings", MODE_PRIVATE)
                                .getBoolean("auto_retry", false)
                            if (retryEnabled && e is java.io.IOException && attempt == 0 &&
                                !pauseRequested && !cancelRequested) {
                                attempt++
                                runOnUiThread {
                                    if (::progressText.isInitialized) progressText.text =
                                        "Retrying ${displayName(uri)} once…"
                                }
                                Thread.sleep(1_000L)
                            } else {
                                throw e
                            }
                        }
                    }
                    completed++
                    queue.remove(uri)
                    val elapsedSeconds = ((System.currentTimeMillis() - itemStartedAt) / 1000L).coerceAtLeast(1L)
                    val averageSpeed = formatSize(transferredBytes / elapsedSeconds) + "/s"
                    addHistory("COMPLETED  ·  ${displayName(uri)}  ·  ${formatSize(transferredBytes)}  ·  $averageSpeed  ·  $elapsedSeconds s  ·  $deviceIp  ·  ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date())}")
                } catch (e: Exception) {
                    if (pauseRequested) {
                        addHistory("PAUSED  ·  ${displayName(uri)}  ·  ${formatSize(transferredBytes)} acknowledged  ·  Resume from Beam Queue")
                        persistState()
                        break
                    }
                    if (cancelRequested) {
                        queue.remove(uri)
                        persistState()
                        break
                    }
                    failed++
                    addHistory("FAILED  ·  ${displayName(uri)}  ·  ${formatSize(transferredBytes)} sent  ·  ${e.message ?: "Transfer failed"}  ·  ${deviceIp ?: "unknown device"}  ·  ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date())}")
                }
                activeSenderUri = null
                persistState()
                val elapsedSeconds = ((System.currentTimeMillis() - itemStartedAt) / 1000L).coerceAtLeast(1L)
                runOnUiThread {
                    if (::progressText.isInitialized) progressText.text =
                        "Queue progress: $completed completed · $failed failed · ${items.size - completed - failed} waiting · ${elapsedSeconds}s"
                }
            }
            runOnUiThread {
                busy = false
                pauseRequested = false
                cancelRequested = false
                activeSenderUri = null
                if (::progressText.isInitialized) progressText.text =
                    if (queue.isNotEmpty()) "Paused or finished: $completed completed · $failed failed · ${queue.size} queued. Tap Beam Queue to resume."
                    else "Queue finished: $completed completed · $failed failed."
                if (::progressBar.isInitialized && failed == 0) progressBar.progress = 100
                toast("Queue finished: $completed completed, $failed failed")
                showPage("send")
            }
        }
    }

    private fun sendOne(uri: Uri, update: (Long, Long) -> Unit) {
        val ip = deviceIp ?: throw IllegalStateException("Receiver not found")
        val name = displayName(uri).take(240)
        val size = sourceSize(uri)
        try {
            Socket().use { socket ->
                activeSenderSocket = socket
                socket.connect(java.net.InetSocketAddress(ip, 45455), 10000)
                socket.soTimeout = 600_000
                val channel = SecureChannel.client(socket, PairingPin.get(this))
                if (size < 0L) throw IllegalStateException("This provider does not report file size; cannot verify transfer")
                val hash = MessageDigest.getInstance("SHA-256")
                openSource(uri)?.use { source ->
                    val hashBuffer = ByteArray(256 * 1024)
                    while (true) { val n = source.read(hashBuffer); if (n < 0) break; hash.update(hashBuffer, 0, n) }
                } ?: throw IllegalStateException("Cannot read file for verification")
                val fileHash = hash.digest()
                channel.send(ByteArrayOutputStream().use { bytes ->
                    DataOutputStream(bytes).use { output ->
                        output.writeUTF("FILE")
                        output.writeUTF(name)
                        output.writeLong(size)
                        output.write(fileHash)
                        output.writeUTF(DeviceDirectory.localId())
                        output.writeUTF(DeviceDirectory.localName(this@MainActivity))
                        val signature = DeviceDirectory.signFileRequest(name, size, fileHash)
                        output.writeInt(signature.size)
                        output.write(signature)
                    }
                    bytes.toByteArray()
                })
                val ready = readResponse(channel.receive())
                if (!ready.ok) throw IllegalStateException(ready.message)
                var sent = ready.offset
                if (sent !in 0L..size) throw SecurityException("Receiver returned an invalid resume offset")
                openSource(uri)?.use { input ->
                    skipExactly(input, sent)
                    val buffer = ByteArray(256 * 1024)
                    while (sent < size) {
                        if (pauseRequested) throw java.io.IOException("Transfer paused")
                        if (cancelRequested) throw java.io.IOException("Transfer cancelled")
                        ThermalMonitor.pauseUntilSafe(this) { pauseRequested || cancelRequested }
                        ThermalMonitor.throttle(this)
                        val count = input.read(buffer, 0, minOf(buffer.size.toLong(), size - sent).toInt())
                        if (count < 0) throw IllegalStateException("File read incomplete")
                        val chunkOffset = sent
                        val frame = ByteArrayOutputStream(count + 12)
                        DataOutputStream(frame).use { output ->
                            output.writeLong(chunkOffset)
                            output.writeInt(count)
                            output.write(buffer, 0, count)
                        }
                        channel.send(frame.toByteArray())
                        val ack = readResponse(channel.receive())
                        if (!ack.ok || ack.offset != chunkOffset + count) {
                            throw IllegalStateException(ack.message.ifBlank { "Receiver acknowledged an invalid chunk offset" })
                        }
                        sent += count
                        update(sent, size)
                    }
                } ?: throw IllegalStateException("Cannot open selected file")
                val result = readResponse(channel.receive())
                if (!result.ok) throw IllegalStateException(result.message)
            }
        } finally {
            activeSenderSocket = null
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND) {
            val uri = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                      else @Suppress("DEPRECATION") (intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)
            if (uri != null) {
                if (!queue.contains(uri)) queue.add(uri)
                persistState()
                showPage("send")
                toast("Shared file added to Orbit Queue")
            }
        }
    }

    private fun moveQueueItem(index: Int, direction: Int) {
        val target = index + direction
        synchronized(queue) {
            if (index !in queue.indices || target !in queue.indices) return
            java.util.Collections.swap(queue, index, target)
            persistState()
        }
        showPage("send")
    }

    private fun showPairingQr() {
        val pin = PairingPin.get(this)
        if (!pin.matches(Regex("[0-9]{6,12}"))) {
            toast("Set a 6–12 digit pairing PIN first")
            setPairingPin()
            return
        }
        val address = localIpv4Address()
        if (address == null) {
            toast("No local IPv4 address is available. Join Wi-Fi or start the local hotspot first.")
            return
        }
        val code = JSONObject()
            .put("type", "dropsync-pair")
            .put("version", 1)
            .put("id", DeviceDirectory.localId())
            .put("name", DeviceDirectory.localName(this))
            .put("model", Build.MODEL.orEmpty())
            .put("address", address)
            .put("publicKey", DeviceDirectory.localPublicKey())
            .put("pin", pin)
            .toString()
        try {
            val bitmap: Bitmap = BarcodeEncoder().encodeBitmap(code, BarcodeFormat.QR_CODE, 840, 840)
            val image = ImageView(this).apply {
                setImageBitmap(bitmap)
                adjustViewBounds = true
                setPadding(dp(20), dp(16), dp(20), dp(8))
            }
            AlertDialog.Builder(this)
                .setTitle("Scan to pair")
                .setMessage("This QR contains your local address and shared PIN. Only show it to the device you want to pair.")
                .setView(image)
                .setPositiveButton("Done", null)
                .show()
        } catch (e: Exception) {
            toast("Could not generate pairing QR: ${e.message ?: "QR encoder failed"}")
        }
    }

    private fun scanPairingQr() {
        IntentIntegrator(this)
            .setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
            .setPrompt("Scan a DropSync pairing code")
            .setBeepEnabled(false)
            .setOrientationLocked(false)
            .initiateScan()
    }

    private fun handlePairingCode(contents: String) {
        try {
            require(contents.length <= 2_048) { "Pairing code is too large" }
            val code = JSONObject(contents)
            require(code.optString("type") == "dropsync-pair" && code.optInt("version") == 1) {
                "This is not a supported DropSync pairing code"
            }
            val id = code.getString("id")
            val name = code.getString("name").take(80)
            val model = code.optString("model", "Android").take(80)
            val address = code.getString("address")
            val publicKey = code.getString("publicKey")
            val pin = code.getString("pin")
            require(id.isNotBlank() && id != DeviceDirectory.localId()) { "Cannot pair this device with itself" }
            require(isIpv4Address(address)) { "Pairing code contains an invalid local address" }
            require(DeviceDirectory.isValidPublicKey(id, publicKey)) { "Pairing code contains an invalid identity" }
            require(pin.matches(Regex("[0-9]{6,12}"))) { "Pairing code contains an invalid PIN" }
            AlertDialog.Builder(this)
                .setTitle("Trust $name?")
                .setMessage("$model\n$address\n\nThe shared pairing PIN will be saved on this device. Transfers still use the authenticated secure channel.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Pair & trust") { _, _ ->
                    try {
                        PairingPin.set(this, pin)
                        DeviceDirectory.trust(
                            this,
                            TrustedDevice(id, name, model, address, publicKey, System.currentTimeMillis())
                        )
                        deviceIp = address
                        nearbyDevices = (nearbyDevices + DiscoveredDevice(id, name, model, address))
                            .distinctBy { it.address }
                        persistState()
                        showPage("home")
                        toast("Paired with $name")
                    } catch (e: Exception) {
                        toast(e.message ?: "Could not save pairing")
                    }
                }
                .show()
        } catch (e: Exception) {
            toast(e.message ?: "Invalid pairing code")
        }
    }

    private fun manageTrustedDevices() {
        val devices = DeviceDirectory.trusted(this)
        if (devices.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Trusted devices")
                .setMessage("No trusted devices yet. Scan a DropSync pairing QR to add one.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Trusted devices")
            .setItems(devices.map { it.toString() }.toTypedArray()) { _, index ->
                val device = devices[index]
                AlertDialog.Builder(this)
                    .setTitle("Forget ${device.name}?")
                    .setMessage("Future transfers from this device will follow the incoming approval policy.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Forget") { _, _ ->
                        DeviceDirectory.forget(this, device.id)
                        toast("${device.name} removed from trusted devices")
                    }
                    .show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun chooseApprovalPolicy() {
        val values = arrayOf(
            "Always ask before receiving files",
            "Auto-approve trusted devices only",
            "Auto-approve all incoming files"
        )
        val keys = arrayOf("always", "trusted", "never")
        val preferences = getSharedPreferences("dropsync_settings", MODE_PRIVATE)
        val current = keys.indexOf(preferences.getString("approval_policy", "always")).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Incoming file approval")
            .setSingleChoiceItems(values, current) { dialog, which ->
                preferences.edit().putString("approval_policy", keys[which]).apply()
                dialog.dismiss()
                showPage("control")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun chooseSaveLocation() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        try {
            startActivityForResult(intent, 102)
        } catch (_: ActivityNotFoundException) {
            toast("No folder picker is available on this device")
        }
    }

    private fun toggleHotspot() {
        if (hotspotManager.isActive) {
            hotspotManager.stop()
            hotspotCredentials = null
            showPage("control")
            toast("Local hotspot stopped")
            return
        }
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
            else Manifest.permission.ACCESS_FINE_LOCATION
        if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            startHotspotAfterPermission = true
            requestPermissions(arrayOf(permission), 402)
            return
        }
        hotspotManager.start(
            onReady = { ssid, password ->
                runOnUiThread {
                    hotspotCredentials = ssid to password
                    showPage("control")
                    AlertDialog.Builder(this)
                        .setTitle("Local hotspot ready")
                        .setMessage("Join Wi-Fi network \"$ssid\" with password:\n$password\n\nThen turn receiving ON and discover the device.")
                        .setPositiveButton("OK", null)
                        .show()
                }
            },
            onError = { message -> runOnUiThread { toast(message) } }
        )
    }

    private fun respondToApproval(id: String, approved: Boolean) {
        val intent = Intent(this, ReceiverService::class.java)
            .setAction(IncomingApprovals.ACTION_DECISION)
            .putExtra(IncomingApprovals.EXTRA_ID, id)
            .putExtra(IncomingApprovals.EXTRA_APPROVED, approved)
        try {
            startService(intent)
        } catch (e: Exception) {
            toast("Could not submit file approval: ${e.message ?: "receiver service unavailable"}")
        }
    }

    private fun localIpv4Address(): String? {
        return try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            interfaces.asSequence()
                .filter { it.isUp && !it.isLoopback }
                .sortedBy { if (it.name.startsWith("wlan") || it.name.startsWith("p2p")) 0 else 1 }
                .flatMap { Collections.list(it.inetAddresses).asSequence() }
                .firstOrNull { it is InetAddress && it is java.net.Inet4Address && it.isSiteLocalAddress }
                ?.hostAddress
        } catch (_: Exception) {
            null
        }
    }

    private fun isIpv4Address(value: String): Boolean {
        val parts = value.split('.')
        return parts.size == 4 && parts.all { part ->
            part.isNotEmpty() && part.length <= 3 && part.all(Char::isDigit) &&
                part.toIntOrNull()?.let { it in 0..255 } == true
        }
    }

    private fun openReceivedFile(uri: Uri) {
        try {
            val mime = contentResolver.getType(uri) ?: "*/*"
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: ActivityNotFoundException) {
            toast("No app can open this file")
        } catch (e: Exception) {
            toast("Could not open file: ${e.message ?: "access denied"}")
        }
    }

    private fun shareReceivedFile(uri: Uri) {
        val mime = contentResolver.getType(uri) ?: "*/*"
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(send, "Share received file"))
        } catch (_: ActivityNotFoundException) {
            toast("No app can share this file")
        }
    }

    private fun setPairingPin() {
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "6–12 digits; enter the same PIN on both devices"
            setText(PairingPin.get(this@MainActivity))
        }
        AlertDialog.Builder(this)
            .setTitle("Secure pairing PIN")
            .setMessage("Both devices must use the same PIN. A new PIN is required before secure transfers can start.")
            .setView(field)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                try {
                    PairingPin.set(this, field.text.toString())
                    toast("Pairing PIN saved on this device")
                    showPage("control")
                } catch (e: IllegalArgumentException) {
                    toast(e.message ?: "Invalid PIN")
                }
            }
            .show()
    }

    private fun sendClipboard() {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        if (text.isNullOrBlank()) {
            toast("Clipboard is empty")
            return
        }
        if (text.toByteArray(Charsets.UTF_8).size > 32_768) {
            toast("Clipboard text is limited to 32 KiB")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Preview clipboard text")
            .setMessage(text)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Send securely") { _, _ ->
                thread {
                    try {
                        val ip = deviceIp ?: throw IllegalStateException("Find a receiver first")
                        ClipboardTransfer.send(ip, PairingPin.get(this), text)
                        runOnUiThread { toast("Encrypted clipboard sent; receiver approval is required") }
                    } catch (e: Exception) {
                        runOnUiThread { toast(e.message ?: "Clipboard transfer failed") }
                    }
                }
            }
            .show()
    }

    private fun approveClipboard(text: String) {
        AlertDialog.Builder(this)
            .setTitle("Clipboard text received")
            .setMessage(text)
            .setNegativeButton("Discard", null)
            .setPositiveButton("Copy to clipboard") { _, _ ->
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("DropSync received text", text))
                toast("Copied to clipboard")
            }
            .show()
    }

    private fun discoverWifiDirect() {
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
            else Manifest.permission.ACCESS_FINE_LOCATION
        if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(permission), 401)
            return
        }
        wifiPeers = emptyList()
        wifiDirectManager.discover()
        toast("Searching for Wi-Fi Direct peers…")
    }

    private fun showWifiPeers() {
        if (wifiPeers.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("Wi-Fi Direct devices")
            .setItems(wifiPeers.map { "${it.deviceName} · ${it.deviceAddress}" }.toTypedArray()) { _, index ->
                wifiDirectManager.connect(wifiPeers[index])
                if (::status.isInitialized) status.text = "Connecting to ${wifiPeers[index].deviceName}…"
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showInstalledApps() {
        thread {
            val apps = packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
                .filter { it.packageName != packageName && packageManager.getLaunchIntentForPackage(it.packageName) != null }
                .sortedBy { packageManager.getApplicationLabel(it).toString().lowercase() }
            runOnUiThread {
                if (apps.isEmpty()) {
                    toast("No launchable installed apps found")
                    return@runOnUiThread
                }
                showInstalledAppChoices(apps)
            }
        }
    }

    private fun showInstalledAppChoices(apps: List<ApplicationInfo>) {
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(8)) }
        val scroll = ScrollView(this).apply { addView(list) }
        lateinit var dialog: AlertDialog
        apps.forEach { app ->
            val packageInfo = try {
                packageManager.getPackageInfo(app.packageName, 0)
            } catch (_: PackageManager.NameNotFoundException) {
                null
            }
            val apkSize = (listOfNotNull(app.sourceDir) + app.splitSourceDirs.orEmpty())
                .sumOf { File(it).length() }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(10), dp(8), dp(10))
                setOnClickListener {
                    dialog.dismiss()
                    exportInstalledApp(app)
                }
            }
            row.addView(ImageView(this).apply { setImageDrawable(app.loadIcon(packageManager)) },
                LinearLayout.LayoutParams(dp(44), dp(44)))
            row.addView(text(
                "${packageManager.getApplicationLabel(app)}\n${app.packageName} · v${packageInfo?.versionName ?: "unknown"} · ${formatSize(apkSize)}",
                12f, 0xFFB4C6D8.toInt(), false
            ).apply { setPadding(dp(12), 0, 0, 0) }, LinearLayout.LayoutParams(0, -2, 1f))
            list.addView(row)
            val divider = View(this).apply { setBackgroundColor(0xFF263B50.toInt()) }
            list.addView(divider, LinearLayout.LayoutParams(-1, dp(1)))
        }
        dialog = AlertDialog.Builder(this)
            .setTitle("Select an installed app")
            .setView(scroll)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.show()
    }

    private fun exportInstalledApp(app: ApplicationInfo) {
        thread {
            try {
                val directory = File(cacheDir, "app_exports").apply {
                    if (!exists() && !mkdirs()) throw IllegalStateException("Cannot create APK export folder")
                }
                val archive = File(directory, "${app.packageName}.zip")
                ZipOutputStream(FileOutputStream(archive)).use { zip ->
                    val sources = listOfNotNull(app.sourceDir) + app.splitSourceDirs.orEmpty()
                    sources.forEachIndexed { index, source ->
                        val entryName = if (index == 0) "base.apk" else "split_${index}.apk"
                        zip.putNextEntry(ZipEntry(entryName))
                        FileInputStream(source).use { it.copyTo(zip, 256 * 1024) }
                        zip.closeEntry()
                    }
                }
                val uri = Uri.fromFile(archive)
                if (!queue.contains(uri)) queue.add(uri)
                persistState()
                runOnUiThread {
                    showPage("send")
                    toast("${packageManager.getApplicationLabel(app)} APK bundle added to queue")
                }
            } catch (e: Exception) {
                runOnUiThread { toast("Could not export app: ${e.message ?: "read failed"}") }
            }
        }
    }

    private data class TransferResponse(val ok: Boolean, val offset: Long, val message: String)

    private fun readResponse(bytes: ByteArray): TransferResponse {
        val input = DataInputStream(ByteArrayInputStream(bytes))
        val response = TransferResponse(input.readBoolean(), input.readLong(), input.readUTF())
        if (input.available() != 0) throw SecurityException("Malformed transfer response")
        return response
    }

    private fun sourceSize(uri: Uri): Long {
        if (uri.scheme == "file") return File(uri.path ?: return -1L).length()
        return try {
            contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
        } catch (_: Exception) {
            -1L
        }
    }

    private fun batteryLevelPercent(): Int? {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        val level = intent.getIntExtra("level", -1)
        val scale = intent.getIntExtra("scale", -1)
        return if (level >= 0 && scale > 0) level * 100 / scale else null
    }

    private fun openSource(uri: Uri): java.io.InputStream? =
        if (uri.scheme == "file") uri.path?.let(::FileInputStream) else contentResolver.openInputStream(uri)

    private fun skipExactly(input: java.io.InputStream, bytes: Long) {
        var remaining = bytes
        val buffer = ByteArray(32 * 1024)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (count < 0) throw IllegalStateException("Source file ended before the resume offset")
                remaining -= count
            }
        }
    }

    private fun displayName(uri: Uri): String =
        if (uri.scheme == "file") File(uri.path ?: "").name else contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && column >= 0) cursor.getString(column) else null
        } ?: "shared_file"

    private fun fileSize(uri: Uri): Long =
        sourceSize(uri)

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
        if (requestCode == 401) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) discoverWifiDirect()
            else toast("Nearby-device permission is required for Wi-Fi Direct discovery")
        }
        if (requestCode == 402) {
            val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
            if (startHotspotAfterPermission && granted) toggleHotspot()
            else if (!granted) toast("Nearby-device permission is required for the local hotspot")
            startHotspotAfterPermission = false
        }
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
        private var pulse = 0f
        private val pulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2_200L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                pulse = it.animatedValue as Float
                invalidate()
            }
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (!pulseAnimator.isStarted) pulseAnimator.start()
        }

        override fun onDetachedFromWindow() {
            pulseAnimator.cancel()
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val r = minOf(width, height) * 0.39f
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1).toFloat()
            paint.color = 0xFF263A50.toInt()
            canvas.drawCircle(cx, cy, r * (0.94f + 0.06f * pulse), paint)
            paint.color = 0xFF1B526C.toInt()
            canvas.drawCircle(cx, cy, r * (0.65f + 0.04f * pulse), paint)
            paint.color = 0xFF2BC5F4.toInt()
            paint.strokeWidth = dp(2).toFloat()
            canvas.drawCircle(cx, cy, r * (0.31f + 0.05f * pulse), paint)
            paint.color = 0xFF2BC5F4.toInt()
            paint.alpha = ((1f - pulse) * 90).toInt()
            paint.strokeWidth = dp(2).toFloat()
            canvas.drawCircle(cx, cy, r * (0.55f + 0.4f * pulse), paint)
            paint.alpha = 255
            paint.style = Paint.Style.FILL
            nearbyDevices.forEachIndexed { index, _ ->
                val angle = (2.0 * Math.PI * index / nearbyDevices.size) - Math.PI / 2.0
                val x = cx + (r * 0.76f * kotlin.math.cos(angle)).toFloat()
                val y = cy + (r * 0.76f * kotlin.math.sin(angle)).toFloat()
                val device = nearbyDevices[index]
                paint.color = if (device.address == deviceIp) 0xFF2BC5F4.toInt() else 0xFF91A8BE.toInt()
                canvas.drawCircle(
                    x, y,
                    dp(if (device.address == deviceIp) 7 else 5).toFloat(),
                    paint
                )
                paint.color = 0xFFB4C6D8.toInt()
                paint.textAlign = if (kotlin.math.cos(angle) < 0) Paint.Align.RIGHT else Paint.Align.LEFT
                paint.textSize = dp(9).toFloat()
                canvas.drawText(device.name.take(12), x + if (kotlin.math.cos(angle) < 0) -dp(9) else dp(9), y, paint)
            }
            paint.style = Paint.Style.FILL
            paint.color = 0xFFF0F7FF.toInt()
            paint.textAlign = Paint.Align.CENTER
            paint.textSize = dp(12).toFloat()
            canvas.drawText("DROP", cx, cy + dp(4), paint)
            paint.color = 0xFF6E8BA5.toInt()
            paint.textSize = dp(9).toFloat()
            canvas.drawText(
                if (nearbyDevices.isNotEmpty()) "LIVE DISCOVERY · ${nearbyDevices.size} FOUND"
                else if (ReceiverService.isActive) "RECEIVER ONLINE" else "READY TO SCAN",
                cx, height - dp(10).toFloat(), paint
            )
        }
    }
}

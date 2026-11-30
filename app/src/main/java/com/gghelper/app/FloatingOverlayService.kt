package com.gghelper.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Foreground Service displaying a draggable floating "GG" bubble and expandable
 * control panel directly on top of the target game, preventing Android from
 * backgrounding or killing the game while scanning/modifying memory.
 */
class FloatingOverlayService : Service() {

    companion object {
        private const val CHANNEL_ID = "gg_helper_overlay_channel"
        private const val NOTIF_ID = 1001
    }

    private lateinit var windowManager: WindowManager
    private lateinit var rootClient: RootClient
    private val worker = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var bubbleView: View? = null
    private var panelView: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var isPanelOpen = false

    private lateinit var spinnerProcess: Spinner
    private lateinit var spinnerType: Spinner
    private lateinit var spinnerRefine: Spinner
    private lateinit var editValue: EditText
    private lateinit var editAddress: EditText
    private lateinit var editNewVal: EditText
    private lateinit var textLog: TextView
    private lateinit var scrollLog: ScrollView

    private val processList = ArrayList<Pair<Int, String>>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startAsForeground()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        rootClient = RootClient(this)
        setupBubble()
        setupPanel()
        connectAndLoadProcesses()
    }

    override fun onDestroy() {
        super.onDestroy()
        removeViews()
        worker.execute { rootClient.stop() }
        worker.shutdown()
    }

    private fun startAsForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "GG Helper Overlay",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notif = builder
            .setContentTitle("GG Helper Floating Mode")
            .setContentText("Tap the floating GG icon over your game")
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .build()
        startForeground(NOTIF_ID, notif)
    }

    private fun overlayWindowType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    private fun themedInflater(): LayoutInflater {
        val themedCtx = ContextThemeWrapper(this, R.style.Theme_GGHelper)
        return LayoutInflater.from(themedCtx)
    }

    private fun setupBubble() {
        val view = themedInflater().inflate(R.layout.overlay_bubble, null)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 180
        }

        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 8 || abs(dy) > 8) moved = true
                    params.x = initialX + dx
                    params.y = initialY + dy
                    windowManager.updateViewLayout(view, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) showPanel()
                    true
                }
                else -> false
            }
        }

        bubbleView = view
        bubbleParams = params
        windowManager.addView(view, params)
    }

    private fun setupPanel() {
        val view = themedInflater().inflate(R.layout.overlay_panel, null)
        // FLAG_NOT_TOUCH_MODAL allows typing in EditText fields while panel is open
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        }

        spinnerProcess = view.findViewById(R.id.ovSpinnerProcess)
        spinnerType = view.findViewById(R.id.ovSpinnerType)
        spinnerRefine = view.findViewById(R.id.ovSpinnerRefine)
        editValue = view.findViewById(R.id.ovEditValue)
        editAddress = view.findViewById(R.id.ovEditAddress)
        editNewVal = view.findViewById(R.id.ovEditNewVal)
        textLog = view.findViewById(R.id.ovTextLog)
        scrollLog = view.findViewById(R.id.ovScrollLog)

        val themedCtx = ContextThemeWrapper(this, R.style.Theme_GGHelper)
        val types = listOf("int32", "float", "int64", "double", "uint32", "int16", "int8")
        spinnerType.adapter = ArrayAdapter(themedCtx, R.layout.spinner_item_dark, types)

        val modes = listOf("exact", "changed", "unchanged", "increased", "decreased", "greater", "less")
        spinnerRefine.adapter = ArrayAdapter(themedCtx, R.layout.spinner_item_dark, modes)

        view.findViewById<Button>(R.id.ovBtnMinimize).setOnClickListener { hidePanel() }
        view.findViewById<Button>(R.id.ovBtnClose).setOnClickListener { stopSelf() }
        view.findViewById<Button>(R.id.ovBtnRefresh).setOnClickListener { runAsync { loadProcessesInternal() } }
        view.findViewById<Button>(R.id.ovBtnScan).setOnClickListener { doScan() }
        view.findViewById<Button>(R.id.ovBtnRefine).setOnClickListener { doRefine() }
        view.findViewById<Button>(R.id.ovBtnRead).setOnClickListener { doRead() }
        view.findViewById<Button>(R.id.ovBtnWrite).setOnClickListener { doWrite() }
        view.findViewById<Button>(R.id.ovBtnWriteAll).setOnClickListener { doWriteAll() }
        view.findViewById<Button>(R.id.ovBtnFreeze).setOnClickListener { doFreeze() }
        view.findViewById<Button>(R.id.ovBtnUnfreeze).setOnClickListener { doUnfreezeAll() }

        panelView = view
        panelParams = params
    }

    private fun showPanel() {
        if (isPanelOpen) return
        bubbleView?.visibility = View.GONE
        val pv = panelView ?: return
        val pp = panelParams ?: return
        windowManager.addView(pv, pp)
        isPanelOpen = true
        runAsync { loadProcessesInternal() }
    }

    private fun hidePanel() {
        if (!isPanelOpen) return
        try {
            panelView?.let { windowManager.removeView(it) }
        } catch (_: Exception) {
        }
        isPanelOpen = false
        bubbleView?.visibility = View.VISIBLE
    }

    private fun removeViews() {
        if (isPanelOpen) {
            try {
                panelView?.let { windowManager.removeView(it) }
            } catch (_: Exception) {
            }
            isPanelOpen = false
        }
        try {
            bubbleView?.let { windowManager.removeView(it) }
        } catch (_: Exception) {
        }
        bubbleView = null
        panelView = null
    }

    private fun selectedPid(): Int? {
        val idx = spinnerProcess.selectedItemPosition
        if (idx < 0 || idx >= processList.size) {
            appendLog("[!] Tap ↻ and select a target app.")
            return null
        }
        return processList[idx].first
    }

    private fun selectedType(): String = spinnerType.selectedItem?.toString() ?: "int32"

    private fun runAsync(action: () -> Unit) {
        worker.execute {
            try {
                action()
            } catch (t: Throwable) {
                appendLog("[ERR] ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    private fun connectAndLoadProcesses() = runAsync {
        val ping = rootClient.start()
        appendLog("[+] Root ready (${ping.optString("uid")})")
        loadProcessesInternal()
    }

    private fun loadProcessesInternal() {
        val res = rootClient.send(JSONObject().put("cmd", "list_processes"))
        if (!res.optBoolean("ok")) {
            appendLog("[!] ${res.optString("error")}")
            return
        }
        val arr = res.getJSONArray("processes")
        val items = ArrayList<Pair<Int, String>>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val name = obj.getString("name")
            if (name != packageName) {
                items.add(obj.getInt("pid") to name)
            }
        }
        // Keep server order (foreground app is placed first)

        mainHandler.post {
            val prevSelectedPid = processList.getOrNull(spinnerProcess.selectedItemPosition)?.first
            processList.clear()
            processList.addAll(items)
            val themedCtx = ContextThemeWrapper(this, R.style.Theme_GGHelper)
            val labels = items.map { "${it.second} (${it.first})" }
            spinnerProcess.adapter = ArrayAdapter(
                themedCtx,
                R.layout.spinner_item_dark,
                labels
            )
            if (prevSelectedPid != null) {
                val keepIdx = items.indexOfFirst { it.first == prevSelectedPid }
                if (keepIdx >= 0) spinnerProcess.setSelection(keepIdx)
            }
            appendLog("[+] ${items.size} apps loaded")
        }
    }

    private fun doScan() {
        val pid = selectedPid() ?: return
        val valStr = editValue.text.toString().trim()
        if (valStr.isEmpty()) {
            appendLog("[!] Enter a value.")
            return
        }
        val type = selectedType()
        runAsync {
            appendLog("[*] Scanning $valStr ($type) in PID $pid...")
            val res = rootClient.send(
                JSONObject()
                    .put("cmd", "scan_value")
                    .put("pid", pid)
                    .put("value", valStr)
                    .put("type", type)
                    .put("limit", 100000)
            )
            logScan("Scan", res)
        }
    }

    private fun doRefine() {
        val pid = selectedPid() ?: return
        val mode = spinnerRefine.selectedItem?.toString() ?: "exact"
        val valStr = editValue.text.toString().trim()
        val type = selectedType()
        runAsync {
            val req = JSONObject()
                .put("cmd", "refine")
                .put("pid", pid)
                .put("mode", mode)
                .put("type", type)
            if (valStr.isNotEmpty()) req.put("value", valStr)
            val res = rootClient.send(req)
            logScan("Refine($mode)", res)
        }
    }

    private fun doRead() {
        val pid = selectedPid() ?: return
        val addr = editAddress.text.toString().trim()
        if (addr.isEmpty()) return
        val type = selectedType()
        runAsync {
            val res = rootClient.send(
                JSONObject()
                    .put("cmd", "read")
                    .put("pid", pid)
                    .put("address", addr)
                    .put("type", type)
            )
            if (res.optBoolean("ok")) {
                appendLog("[READ] ${res.optString("address")} = ${res.optString("value")}")
            } else {
                appendLog("[!] ${res.optString("error")}")
            }
        }
    }

    private fun doWrite() {
        val pid = selectedPid() ?: return
        val addr = editAddress.text.toString().trim()
        val value = editNewVal.text.toString().trim()
        if (addr.isEmpty() || value.isEmpty()) return
        val type = selectedType()
        runAsync {
            val res = rootClient.send(
                JSONObject()
                    .put("cmd", "write")
                    .put("pid", pid)
                    .put("address", addr)
                    .put("value", value)
                    .put("type", type)
            )
            if (res.optBoolean("ok")) {
                appendLog("[WRITE] ${res.optString("address")} = $value")
            } else {
                appendLog("[!] ${res.optString("error")}")
            }
        }
    }

    private fun doWriteAll() {
        val pid = selectedPid() ?: return
        val value = editNewVal.text.toString().trim()
        if (value.isEmpty()) {
            appendLog("[!] Enter New Val first.")
            return
        }
        val type = selectedType()
        runAsync {
            val res = rootClient.send(
                JSONObject()
                    .put("cmd", "write_all")
                    .put("pid", pid)
                    .put("value", value)
                    .put("type", type)
            )
            if (res.optBoolean("ok")) {
                appendLog("[WRITE ALL] Updated ${res.optInt("written")}/${res.optInt("total")} address(es) = $value")
            } else {
                appendLog("[!] ${res.optString("error")}")
            }
        }
    }

    private fun doFreeze() {
        val pid = selectedPid() ?: return
        val addr = editAddress.text.toString().trim()
        val value = editNewVal.text.toString().trim()
        if (addr.isEmpty() || value.isEmpty()) return
        val type = selectedType()
        runAsync {
            val res = rootClient.send(
                JSONObject()
                    .put("cmd", "freeze")
                    .put("pid", pid)
                    .put("address", addr)
                    .put("value", value)
                    .put("type", type)
                    .put("intervalMs", 100)
            )
            if (res.optBoolean("ok")) {
                appendLog("[FREEZE] #${res.optInt("id")} ${res.optString("address")} = $value")
            } else {
                appendLog("[!] ${res.optString("error")}")
            }
        }
    }

    private fun doUnfreezeAll() = runAsync {
        val res = rootClient.send(JSONObject().put("cmd", "unfreeze_all").put("restore", true))
        appendLog("[+] Unfroze ${res.optInt("count")} item(s)")
    }

    private fun logScan(label: String, res: JSONObject) {
        if (!res.optBoolean("ok")) {
            appendLog("[!] $label: ${res.optString("error")}")
            return
        }
        val count = res.optInt("count")
        val arr = res.optJSONArray("addresses") ?: JSONArray()
        val preview = (0 until minOf(arr.length(), 8)).map { arr.getString(it) }
        appendLog("[+] $label: $count hit(s) ${preview.joinToString(", ")}")
        if (preview.isNotEmpty()) {
            mainHandler.post {
                editAddress.setText(preview.first())
            }
        }
    }

    private fun appendLog(msg: String) {
        mainHandler.post {
            if (::textLog.isInitialized) {
                textLog.append("$msg\n")
                scrollLog.post { scrollLog.fullScroll(ScrollView.FOCUS_DOWN) }
            }
        }
    }
}

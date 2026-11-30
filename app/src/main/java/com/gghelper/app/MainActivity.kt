package com.gghelper.app

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var rootClient: RootClient
    private val worker = Executors.newSingleThreadExecutor()

    private lateinit var spinnerProcess: Spinner
    private lateinit var spinnerType: Spinner
    private lateinit var spinnerRefineMode: Spinner
    private lateinit var editScanValue: EditText
    private lateinit var editAobPattern: EditText
    private lateinit var editAddress: EditText
    private lateinit var editWriteValue: EditText
    private lateinit var editFreezeCond: EditText
    private lateinit var editPtrBase: EditText
    private lateinit var editPtrOffsets: EditText
    private lateinit var textLog: TextView
    private lateinit var scrollLog: ScrollView

    private val processList = ArrayList<Pair<Int, String>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        rootClient = RootClient(this)

        spinnerProcess = findViewById(R.id.spinnerProcess)
        spinnerType = findViewById(R.id.spinnerType)
        spinnerRefineMode = findViewById(R.id.spinnerRefineMode)
        editScanValue = findViewById(R.id.editScanValue)
        editAobPattern = findViewById(R.id.editAobPattern)
        editAddress = findViewById(R.id.editAddress)
        editWriteValue = findViewById(R.id.editWriteValue)
        editFreezeCond = findViewById(R.id.editFreezeCond)
        editPtrBase = findViewById(R.id.editPtrBase)
        editPtrOffsets = findViewById(R.id.editPtrOffsets)
        textLog = findViewById(R.id.textLog)
        scrollLog = findViewById(R.id.scrollLog)

        val types = listOf("int32", "int64", "float", "double", "uint32", "int16", "int8")
        spinnerType.adapter = ArrayAdapter(this, R.layout.spinner_item_dark, types)

        val refineModes = listOf("exact", "changed", "unchanged", "increased", "decreased", "greater", "less")
        spinnerRefineMode.adapter = ArrayAdapter(this, R.layout.spinner_item_dark, refineModes)

        findViewById<Button>(R.id.btnStartOverlay).setOnClickListener { launchFloatingOverlay() }
        findViewById<Button>(R.id.btnConnectRoot).setOnClickListener { connectRootAndLoadProcesses() }
        findViewById<Button>(R.id.btnRefreshProcs).setOnClickListener { loadProcesses() }
        findViewById<Button>(R.id.btnScanValue).setOnClickListener { doScanValue() }
        findViewById<Button>(R.id.btnRefine).setOnClickListener { doRefine() }
        findViewById<Button>(R.id.btnScanAob).setOnClickListener { doScanAob() }
        findViewById<Button>(R.id.btnRead).setOnClickListener { doRead() }
        findViewById<Button>(R.id.btnWrite).setOnClickListener { doWrite() }
        findViewById<Button>(R.id.btnFreeze).setOnClickListener { doFreeze() }
        findViewById<Button>(R.id.btnUnfreezeAll).setOnClickListener { doUnfreezeAll() }
        findViewById<Button>(R.id.btnResolvePtr).setOnClickListener { doResolvePtr() }
        findViewById<Button>(R.id.btnStartFrida).setOnClickListener { doStartFrida() }
        findViewById<Button>(R.id.btnStopFrida).setOnClickListener { doStopFrida() }
        findViewById<Button>(R.id.btnClearLog).setOnClickListener { textLog.text = "" }

        appendLog("[*] Tip: Tap 'Start Floating GG Icon' to overlay directly on top of your game!")
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.execute { rootClient.stop() }
        worker.shutdown()
    }

    private fun launchFloatingOverlay() {
        runAsync {
            if (!Settings.canDrawOverlays(this)) {
                // Try auto-granting overlay permission via root first on emulator
                try {
                    rootClient.runRootShell("appops set $packageName SYSTEM_ALERT_WINDOW allow")
                } catch (_: Exception) {
                }
            }
            runOnUiThread {
                if (!Settings.canDrawOverlays(this)) {
                    appendLog("[!] Grant 'Display over other apps' permission, then tap again.")
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                    return@runOnUiThread
                }
                val svcIntent = Intent(this, FloatingOverlayService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svcIntent)
                } else {
                    startService(svcIntent)
                }
                appendLog("[+] Floating GG icon started! Switch to your game now.")
                moveTaskToBack(true)
            }
        }
    }

    private fun selectedPid(): Int? {
        val idx = spinnerProcess.selectedItemPosition
        if (idx < 0 || idx >= processList.size) {
            appendLog("[!] Select a target process first.")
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
                appendLog("[ERROR] ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    private fun connectRootAndLoadProcesses() = runAsync {
        appendLog("[*] Starting root daemon via su + app_process...")
        val ping = rootClient.start()
        appendLog("[+] Root daemon online (${ping.optString("uid")})")
        loadProcessesInternal()
    }

    private fun loadProcesses() = runAsync {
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
            items.add(obj.getInt("pid") to obj.getString("name"))
        }
        // Keep server order (foreground app first)

        runOnUiThread {
            processList.clear()
            processList.addAll(items)
            val labels = items.map { "${it.second} (PID ${it.first})" }
            spinnerProcess.adapter = ArrayAdapter(
                this,
                R.layout.spinner_item_dark,
                labels
            )
            appendLog("[+] Loaded ${items.size} running Android app processes.")
        }
    }

    private fun doScanValue() {
        val pid = selectedPid() ?: return
        val valStr = editScanValue.text.toString().trim()
        if (valStr.isEmpty()) {
            appendLog("[!] Enter a value to scan.")
            return
        }
        val type = selectedType()
        runAsync {
            appendLog("[*] Scanning PID $pid for $valStr ($type)...")
            val res = rootClient.send(
                JSONObject()
                    .put("cmd", "scan_value")
                    .put("pid", pid)
                    .put("value", valStr)
                    .put("type", type)
                    .put("limit", 100000)
            )
            logScanResult("Value scan", res)
        }
    }

    private fun doRefine() {
        val pid = selectedPid() ?: return
        val mode = spinnerRefineMode.selectedItem?.toString() ?: "exact"
        val valStr = editScanValue.text.toString().trim()
        val type = selectedType()
        runAsync {
            val req = JSONObject()
                .put("cmd", "refine")
                .put("pid", pid)
                .put("mode", mode)
                .put("type", type)
            if (valStr.isNotEmpty()) req.put("value", valStr)
            val res = rootClient.send(req)
            logScanResult("Refine ($mode)", res)
        }
    }

    private fun doScanAob() {
        val pid = selectedPid() ?: return
        val pat = editAobPattern.text.toString().trim()
        if (pat.isEmpty()) {
            appendLog("[!] Enter an AOB hex pattern (e.g. '64 00 00 00 ?? 01').")
            return
        }
        runAsync {
            appendLog("[*] AOB scanning PID $pid for '$pat'...")
            val res = rootClient.send(
                JSONObject()
                    .put("cmd", "scan_aob")
                    .put("pid", pid)
                    .put("pattern", pat)
                    .put("limit", 200)
            )
            logScanResult("AOB scan", res)
        }
    }

    private fun doRead() {
        val pid = selectedPid() ?: return
        val addr = editAddress.text.toString().trim()
        if (addr.isEmpty()) {
            appendLog("[!] Enter a hex address to read.")
            return
        }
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
                appendLog("[READ] ${res.optString("address")} ($type) = ${res.optString("value")}")
            } else {
                appendLog("[!] ${res.optString("error")}")
            }
        }
    }

    private fun doWrite() {
        val pid = selectedPid() ?: return
        val addr = editAddress.text.toString().trim()
        val value = editWriteValue.text.toString().trim()
        if (addr.isEmpty() || value.isEmpty()) {
            appendLog("[!] Enter both address and value to write.")
            return
        }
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
                appendLog("[WRITE] ${res.optString("address")} = $value ($type)")
            } else {
                appendLog("[!] ${res.optString("error")}")
            }
        }
    }

    private fun doFreeze() {
        val pid = selectedPid() ?: return
        val addr = editAddress.text.toString().trim()
        val value = editWriteValue.text.toString().trim()
        if (addr.isEmpty() || value.isEmpty()) {
            appendLog("[!] Enter address and value to freeze.")
            return
        }
        val type = selectedType()
        val condRaw = editFreezeCond.text.toString().trim()
        runAsync {
            val req = JSONObject()
                .put("cmd", "freeze")
                .put("pid", pid)
                .put("address", addr)
                .put("value", value)
                .put("type", type)
                .put("intervalMs", 100)

            if (condRaw.isNotEmpty()) {
                val parts = condRaw.split(Regex("\\s+"))
                if (parts.size == 2) {
                    req.put("condOp", parts[0]).put("condThreshold", parts[1].toDouble())
                }
            }

            val res = rootClient.send(req)
            if (res.optBoolean("ok")) {
                appendLog(
                    "[FREEZE] id=${res.optInt("id")} ${res.optString("address")} = $value " +
                        "(orig=${res.optString("original")})"
                )
            } else {
                appendLog("[!] ${res.optString("error")}")
            }
        }
    }

    private fun doUnfreezeAll() = runAsync {
        val res = rootClient.send(JSONObject().put("cmd", "unfreeze_all").put("restore", true))
        appendLog("[+] Unfroze ${res.optInt("count")} active freeze(s) and restored originals.")
    }

    private fun doResolvePtr() {
        val pid = selectedPid() ?: return
        val base = editPtrBase.text.toString().trim()
        val offsetsRaw = editPtrOffsets.text.toString().trim()
        if (base.isEmpty() || offsetsRaw.isEmpty()) {
            appendLog("[!] Enter base address and space/comma-separated offsets (e.g. 0x20 0x40).")
            return
        }
        val tokens = offsetsRaw.split(Regex("[,\\s]+")).filter { it.isNotEmpty() }
        val arr = JSONArray()
        tokens.forEach { arr.put(it) }
        runAsync {
            val res = rootClient.send(
                JSONObject()
                    .put("cmd", "resolve_ptr")
                    .put("pid", pid)
                    .put("base", base)
                    .put("offsets", arr)
            )
            if (res.optBoolean("ok")) {
                val resolved = res.optString("address")
                appendLog("[PTR] Resolved -> $resolved")
                runOnUiThread { editAddress.setText(resolved) }
            } else {
                appendLog("[!] ${res.optString("error")}")
            }
        }
    }

    private fun doStartFrida() = runAsync {
        appendLog("[*] Starting /data/local/tmp/frida-server...")
        appendLog("[FRIDA] ${rootClient.startFridaServer()}")
    }

    private fun doStopFrida() = runAsync {
        appendLog("[FRIDA] ${rootClient.stopFridaServer()}")
    }

    private fun logScanResult(label: String, res: JSONObject) {
        if (!res.optBoolean("ok")) {
            appendLog("[!] $label failed: ${res.optString("error")}")
            return
        }
        val count = res.optInt("count")
        val arr = res.optJSONArray("addresses") ?: JSONArray()
        val preview = (0 until minOf(arr.length(), 15)).map { arr.getString(it) }
        appendLog("[+] $label: $count match(es)")
        if (preview.isNotEmpty()) {
            appendLog("    ${preview.joinToString(", ")}")
            runOnUiThread {
                editAddress.setText(preview.first())
            }
        }
    }

    private fun appendLog(msg: String) {
        runOnUiThread {
            textLog.append("$msg\n")
            scrollLog.post { scrollLog.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }
}

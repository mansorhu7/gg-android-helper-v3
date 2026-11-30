package com.gghelper.app

import android.content.Context
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter

/**
 * Manages the root-privileged RootMemoryService process over stdin/stdout JSON-RPC,
 * plus helper utilities for starting/stopping frida-server on the emulator.
 */
class RootClient(private val context: Context) {

    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null
    private val lock = Any()

    fun isConnected(): Boolean = synchronized(lock) { process?.isAlive == true }

    fun start(): JSONObject = synchronized(lock) {
        stopLocked()
        val apkPath = context.packageCodePath
        val cmd = "CLASSPATH=\"$apkPath\" /system/bin/app_process / com.gghelper.app.root.RootMemoryService"
        val proc = ProcessBuilder("su", "-c", cmd)
            .redirectErrorStream(false)
            .start()
        process = proc
        writer = BufferedWriter(OutputStreamWriter(proc.outputStream))
        reader = BufferedReader(InputStreamReader(proc.inputStream))

        val ping = sendLocked(JSONObject().put("cmd", "ping"))
        if (!ping.optBoolean("ok", false)) {
            val err = proc.errorStream.bufferedReader().readText().trim()
            stopLocked()
            throw IllegalStateException("Root daemon failed to start. $err")
        }
        ping
    }

    fun send(request: JSONObject): JSONObject = synchronized(lock) {
        if (process?.isAlive != true) {
            start()
        }
        sendLocked(request)
    }

    private fun sendLocked(request: JSONObject): JSONObject {
        val w = writer ?: throw IllegalStateException("Root service not started")
        val r = reader ?: throw IllegalStateException("Root service not started")
        w.write(request.toString())
        w.newLine()
        w.flush()
        val line = r.readLine()
            ?: throw IllegalStateException("Root service terminated unexpectedly")
        return JSONObject(line)
    }

    fun stop() = synchronized(lock) {
        stopLocked()
    }

    private fun stopLocked() {
        try {
            writer?.close()
        } catch (_: Exception) {
        }
        try {
            reader?.close()
        } catch (_: Exception) {
        }
        try {
            process?.destroy()
        } catch (_: Exception) {
        }
        writer = null
        reader = null
        process = null
    }

    fun runRootShell(command: String): String {
        val proc = ProcessBuilder("su", "-c", command)
            .redirectErrorStream(true)
            .start()
        val out = proc.inputStream.bufferedReader().readText().trim()
        proc.waitFor()
        return out
    }

    fun startFridaServer(path: String = "/data/local/tmp/frida-server"): String {
        return runRootShell(
            "if [ ! -f \"$path\" ]; then echo 'ERROR: $path not found'; exit 1; fi; " +
                "chmod 755 \"$path\"; " +
                "nohup \"$path\" >/dev/null 2>&1 & " +
                "sleep 1; pidof frida-server || echo 'Started (check logcat if not running)'"
        )
    }

    fun stopFridaServer(): String {
        return runRootShell("killall frida-server 2>/dev/null && echo 'frida-server stopped' || echo 'frida-server was not running'")
    }
}

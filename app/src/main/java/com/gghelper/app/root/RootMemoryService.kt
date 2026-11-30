package com.gghelper.app.root

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Root-privileged memory engine launched inside the emulator via:
 *   su -c "CLASSPATH=<apkPath> /system/bin/app_process / com.gghelper.app.root.RootMemoryService"
 *
 * Reads JSON commands from stdin (one per line) and writes JSON responses to stdout.
 */
object RootMemoryService {

    data class MemRegion(
        val start: Long,
        val end: Long,
        val perms: String,
        val path: String
    ) {
        val size: Long get() = end - start
    }

    data class FreezeEntry(
        val id: Int,
        val pid: Int,
        val address: Long,
        val value: String,
        val type: String,
        val original: String,
        val future: ScheduledFuture<*>
    )

    private val scheduler = Executors.newScheduledThreadPool(2)
    private val freezes = ConcurrentHashMap<Int, FreezeEntry>()
    private val nextFreezeId = AtomicInteger(1)
    private val lastCandidates = ArrayList<Long>()
    private val lastSnapshot = HashMap<Long, Double>()
    private var lastScanType: String = "int32"

    @JvmStatic
    fun main(args: Array<String>) {
        val reader = BufferedReader(InputStreamReader(System.`in`))
        while (true) {
            val line = reader.readLine() ?: break
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val response = try {
                handleCommand(JSONObject(trimmed))
            } catch (t: Throwable) {
                JSONObject()
                    .put("ok", false)
                    .put("error", "${t.javaClass.simpleName}: ${t.message}")
            }
            println(response.toString())
            System.out.flush()
        }
        unfreezeAll(false)
        scheduler.shutdownNow()
    }

    private fun handleCommand(req: JSONObject): JSONObject {
        return when (val cmd = req.optString("cmd")) {
            "ping" -> JSONObject().put("ok", true).put("uid", readUid())
            "list_processes" -> cmdListProcesses()
            "regions" -> cmdRegions(req.getInt("pid"), req.optString("perms", "rw"))
            "scan_value" -> cmdScanValue(req)
            "scan_aob" -> cmdScanAob(req)
            "scan_range" -> cmdScanRange(req)
            "refine" -> cmdRefine(req)
            "read" -> cmdRead(req)
            "write" -> cmdWrite(req)
            "write_all" -> cmdWriteAll(req)
            "resolve_ptr" -> cmdResolvePtr(req)
            "freeze" -> cmdFreeze(req)
            "unfreeze" -> cmdUnfreeze(req)
            "unfreeze_all" -> JSONObject().put("ok", true).put("count", unfreezeAll(req.optBoolean("restore", false)))
            "list_freezes" -> cmdListFreezes()
            else -> JSONObject().put("ok", false).put("error", "Unknown command: $cmd")
        }
    }

    private fun readUid(): String {
        return try {
            File("/proc/self/status").readLines()
                .firstOrNull { it.startsWith("Uid:") }
                ?.trim() ?: "unknown"
        } catch (_: Exception) {
            "unknown"
        }
    }

    private fun detectForegroundPackage(): String {
        return try {
            val p = ProcessBuilder("sh", "-c", "dumpsys window windows | grep -E 'mCurrentFocus|mFocusedApp' | head -n 4")
                .redirectErrorStream(true)
                .start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            val m = Regex("""([a-zA-Z0-9_]+(?:\.[a-zA-Z0-9_]+)+)/""").find(out)
            m?.groupValues?.get(1) ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun cmdListProcesses(): JSONObject {
        val fgPkg = detectForegroundPackage()
        val found = ArrayList<Pair<Int, String>>()
        val procDir = File("/proc")
        val entries = procDir.listFiles() ?: emptyArray()
        val skipPrefixes = listOf("android.ext.", "com.android.systemui", "com.android.providers.", "com.android.phone")
        for (dir in entries) {
            val pid = dir.name.toIntOrNull() ?: continue
            val cmdlineFile = File(dir, "cmdline")
            val name = try {
                cmdlineFile.readBytes()
                    .takeWhile { it != 0.toByte() }
                    .toByteArray()
                    .toString(Charsets.UTF_8)
                    .trim()
            } catch (_: Exception) {
                ""
            }
            if (name.contains(".") && !name.startsWith("/") && skipPrefixes.none { name.startsWith(it) }) {
                found.add(pid to name)
            }
        }
        found.sortWith(compareByDescending<Pair<Int, String>> { it.second == fgPkg }.thenBy { it.second })
        val procs = JSONArray()
        for ((pid, name) in found) {
            procs.put(JSONObject().put("pid", pid).put("name", name).put("foreground", name == fgPkg))
        }
        return JSONObject().put("ok", true).put("foreground", fgPkg).put("processes", procs)
    }

    private fun parseMaps(pid: Int, permsFilter: String): List<MemRegion> {
        val mapsFile = File("/proc/$pid/maps")
        if (!mapsFile.exists()) throw IllegalStateException("Process $pid not found")
        val result = ArrayList<MemRegion>()
        mapsFile.forEachLine { line ->
            val parts = line.trim().split(Regex("\\s+"), limit = 6)
            if (parts.size < 2) return@forEachLine
            val perms = parts[1]
            if (!perms.contains(permsFilter)) return@forEachLine
            val range = parts[0].split("-")
            if (range.size != 2) return@forEachLine
            val start = java.lang.Long.parseUnsignedLong(range[0], 16)
            val end = java.lang.Long.parseUnsignedLong(range[1], 16)
            val path = if (parts.size >= 6) parts[5] else ""
            // Skip special kernel/device mappings that can hang reads
            if (path.startsWith("/dev/") || path == "[vvar]" || path == "[vdso]") return@forEachLine
            if (end > start) {
                result.add(MemRegion(start, end, perms, path))
            }
        }
        return result
    }

    private fun cmdRegions(pid: Int, perms: String): JSONObject {
        val regs = parseMaps(pid, perms)
        val arr = JSONArray()
        for (r in regs.take(200)) {
            arr.put(
                JSONObject()
                    .put("start", toHex(r.start))
                    .put("end", toHex(r.end))
                    .put("size", r.size)
                    .put("perms", r.perms)
                    .put("path", r.path)
            )
        }
        return JSONObject().put("ok", true).put("total", regs.size).put("regions", arr)
    }

    private fun cmdScanValue(req: JSONObject): JSONObject {
        val pid = req.getInt("pid")
        val type = req.optString("type", "int32")
        val rawValue = req.getString("value")
        val epsilon = if (req.has("epsilon") && !req.isNull("epsilon")) req.getDouble("epsilon") else null
        val limit = req.optInt("limit", 100000)

        if (epsilon != null) {
            val center = rawValue.toDouble()
            return scanRangeInternal(pid, center - epsilon, center + epsilon, type, limit)
        }

        val needle = packValue(rawValue, type)
        val hits = scanBytesInternal(pid, needle.map { it.toInt() and 0xFF }.toTypedArray(), "rw", limit)
        lastCandidates.clear()
        lastSnapshot.clear()
        lastScanType = type
        val numericVal = rawValue.toDoubleOrNull() ?: 0.0
        for (addr in hits) {
            lastCandidates.add(addr)
            lastSnapshot[addr] = numericVal
        }
        return JSONObject()
            .put("ok", true)
            .put("count", hits.size)
            .put("addresses", toHexArray(hits.take(50)))
    }

    private fun cmdScanAob(req: JSONObject): JSONObject {
        val pid = req.getInt("pid")
        val patternStr = req.getString("pattern")
        val perms = req.optString("perms", "rw")
        val limit = req.optInt("limit", 100000)
        val tokens = patternStr.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        require(tokens.isNotEmpty()) { "AOB pattern cannot be empty" }

        val pattern = Array<Int?>(tokens.size) { i ->
            val t = tokens[i]
            if (t == "??" || t == "?") null else t.toInt(16)
        }

        val hits = scanBytesInternal(pid, pattern, perms, limit)
        return JSONObject()
            .put("ok", true)
            .put("count", hits.size)
            .put("addresses", toHexArray(hits.take(50)))
    }

    private fun cmdScanRange(req: JSONObject): JSONObject {
        val pid = req.getInt("pid")
        val minVal = req.getDouble("min")
        val maxVal = req.getDouble("max")
        val type = req.optString("type", "int32")
        val limit = req.optInt("limit", 1500)
        return scanRangeInternal(pid, minVal, maxVal, type, limit)
    }

    private fun scanRangeInternal(
        pid: Int,
        minVal: Double,
        maxVal: Double,
        type: String,
        limit: Int
    ): JSONObject {
        val elemSize = typeSize(type)
        val regions = parseMaps(pid, "rw")
        val hits = ArrayList<Long>()
        val snap = HashMap<Long, Double>()
        val chunkSize = 256 * 1024
        val buf = ByteArray(chunkSize)

        if (!File("/proc/$pid/mem").exists()) throw IllegalStateException("Process PID $pid exited or restarted. Tap Refresh Apps.")
        RandomAccessFile("/proc/$pid/mem", "r").use { mem ->
            for (region in regions) {
                if (hits.size >= limit) break
                var offset = 0L
                while (offset < region.size && hits.size < limit) {
                    val toRead = minOf(chunkSize.toLong(), region.size - offset).toInt()
                    if (toRead < elemSize) break
                    val read = try {
                        mem.seek(region.start + offset)
                        mem.read(buf, 0, toRead)
                    } catch (_: Exception) {
                        -1
                    }
                    if (read < elemSize) {
                        offset += chunkSize
                        continue
                    }
                    val bb = ByteBuffer.wrap(buf, 0, read).order(ByteOrder.LITTLE_ENDIAN)
                    var pos = 0
                    while (pos + elemSize <= read && hits.size < limit) {
                        val v = readBufferDouble(bb, pos, type)
                        if (!v.isNaN() && v >= minVal && v <= maxVal) {
                            val addr = region.start + offset + pos
                            hits.add(addr)
                            snap[addr] = v
                        }
                        pos += elemSize
                    }
                    offset += chunkSize
                }
            }
        }

        lastCandidates.clear()
        lastCandidates.addAll(hits)
        lastSnapshot.clear()
        lastSnapshot.putAll(snap)
        lastScanType = type

        return JSONObject()
            .put("ok", true)
            .put("count", hits.size)
            .put("addresses", toHexArray(hits.take(50)))
    }

    private fun scanBytesInternal(
        pid: Int,
        pattern: Array<Int?>,
        perms: String,
        limit: Int
    ): List<Long> {
        val regions = parseMaps(pid, perms)
        val hits = ArrayList<Long>()
        val chunkSize = 256 * 1024
        val patLen = pattern.size
        val buf = ByteArray(chunkSize + patLen)

        if (!File("/proc/$pid/mem").exists()) throw IllegalStateException("Process PID $pid exited or restarted. Tap Refresh Apps.")
        RandomAccessFile("/proc/$pid/mem", "r").use { mem ->
            for (region in regions) {
                if (hits.size >= limit) break
                var offset = 0L
                while (offset < region.size && hits.size < limit) {
                    val toRead = minOf((chunkSize + patLen).toLong(), region.size - offset).toInt()
                    if (toRead < patLen) break
                    val read = try {
                        mem.seek(region.start + offset)
                        mem.read(buf, 0, toRead)
                    } catch (_: Exception) {
                        -1
                    }
                    if (read < patLen) {
                        offset += chunkSize
                        continue
                    }
                    val maxI = read - patLen
                    val first = pattern[0]
                    var i = 0
                    while (i <= maxI && hits.size < limit) {
                        if (first == null || (buf[i].toInt() and 0xFF) == first) {
                            var match = true
                            for (j in 1 until patLen) {
                                val expected = pattern[j]
                                if (expected != null && (buf[i + j].toInt() and 0xFF) != expected) {
                                    match = false
                                    break
                                }
                            }
                            if (match) {
                                hits.add(region.start + offset + i)
                            }
                        }
                        i++
                    }
                    offset += chunkSize
                }
            }
        }
        return hits
    }

    private fun cmdRefine(req: JSONObject): JSONObject {
        val pid = req.getInt("pid")
        val mode = req.getString("mode")
        val type = req.optString("type", lastScanType)
        val targetVal = if (req.has("value") && !req.isNull("value") && req.optString("value").isNotEmpty()) {
            req.getString("value").toDouble()
        } else null
        val epsilon = req.optDouble("epsilon", 1e-4)

        if (lastCandidates.isEmpty()) {
            return JSONObject().put("ok", false).put("error", "No active scan candidates. Run a scan first.")
        }

        val elemSize = typeSize(type)
        val raw = ByteArray(elemSize)
        val nextCandidates = ArrayList<Long>()
        val nextSnap = HashMap<Long, Double>()

        if (!File("/proc/$pid/mem").exists()) throw IllegalStateException("Process PID $pid exited or restarted. Tap Refresh Apps.")
        RandomAccessFile("/proc/$pid/mem", "r").use { mem ->
            for (addr in lastCandidates) {
                val cur = try {
                    mem.seek(addr)
                    if (mem.read(raw) != elemSize) continue
                    readBufferDouble(ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN), 0, type)
                } catch (_: Exception) {
                    continue
                }
                val prev = lastSnapshot[addr]
                val keep = when (mode) {
                    "exact" -> {
                        val tv = targetVal ?: throw IllegalArgumentException("value required for exact")
                        if (type == "float" || type == "double") abs(cur - tv) <= epsilon else cur == tv
                    }
                    "greater" -> cur > (targetVal ?: throw IllegalArgumentException("value required"))
                    "less" -> cur < (targetVal ?: throw IllegalArgumentException("value required"))
                    "changed" -> prev != null && cur != prev
                    "unchanged" -> prev != null && cur == prev
                    "increased" -> prev != null && cur > prev
                    "decreased" -> prev != null && cur < prev
                    else -> throw IllegalArgumentException("Unknown refine mode: $mode")
                }
                if (keep) {
                    nextCandidates.add(addr)
                    nextSnap[addr] = cur
                }
            }
        }

        lastCandidates.clear()
        lastCandidates.addAll(nextCandidates)
        lastSnapshot.clear()
        lastSnapshot.putAll(nextSnap)
        lastScanType = type

        return JSONObject()
            .put("ok", true)
            .put("count", nextCandidates.size)
            .put("addresses", toHexArray(nextCandidates.take(50)))
    }

    private fun cmdRead(req: JSONObject): JSONObject {
        val pid = req.getInt("pid")
        val addr = parseHex(req.getString("address"))
        val type = req.optString("type", "int32")
        val value = readTypedString(pid, addr, type)
        return JSONObject().put("ok", true).put("address", toHex(addr)).put("type", type).put("value", value)
    }

    private fun cmdWrite(req: JSONObject): JSONObject {
        val pid = req.getInt("pid")
        val addr = parseHex(req.getString("address"))
        val type = req.optString("type", "int32")
        val value = req.getString("value")
        writeTypedString(pid, addr, value, type)
        return JSONObject().put("ok", true).put("address", toHex(addr)).put("value", value)
    }

    private fun cmdWriteAll(req: JSONObject): JSONObject {
        val pid = req.getInt("pid")
        val type = req.optString("type", lastScanType)
        val value = req.getString("value")
        val maxWrite = req.optInt("maxWrite", 200)
        if (lastCandidates.isEmpty()) {
            return JSONObject().put("ok", false).put("error", "No active candidates. Run Scan/Refine first.")
        }
        if (lastCandidates.size > maxWrite) {
            return JSONObject().put("ok", false).put(
                "error",
                "Too many candidates (${lastCandidates.size} > $maxWrite). Refine first to avoid crashing the game."
            )
        }
        val bytes = packValue(value, type)
        if (!File("/proc/$pid/mem").exists()) {
            throw IllegalStateException("Process PID $pid exited or restarted. Tap Refresh Apps.")
        }
        var written = 0
        RandomAccessFile("/proc/$pid/mem", "rw").use { mem ->
            for (addr in lastCandidates) {
                try {
                    mem.seek(addr)
                    mem.write(bytes)
                    written++
                } catch (_: Exception) {
                }
            }
        }
        return JSONObject().put("ok", true).put("written", written).put("total", lastCandidates.size)
    }

    private fun cmdResolvePtr(req: JSONObject): JSONObject {
        val pid = req.getInt("pid")
        var addr = parseHex(req.getString("base"))
        val offsetsJson = req.getJSONArray("offsets")
        val ptrSize = req.optInt("ptrSize", 8)
        val derefBase = req.optBoolean("derefBase", true)

        if (!File("/proc/$pid/mem").exists()) throw IllegalStateException("Process PID $pid exited or restarted. Tap Refresh Apps.")
        RandomAccessFile("/proc/$pid/mem", "r").use { mem ->
            if (derefBase) {
                addr = readPointer(mem, addr, ptrSize)
                if (addr == 0L) return JSONObject().put("ok", false).put("error", "Base pointer is NULL")
            }
            for (i in 0 until offsetsJson.length()) {
                val off = parseHexOrDec(offsetsJson.getString(i))
                addr += off
                if (i < offsetsJson.length() - 1) {
                    addr = readPointer(mem, addr, ptrSize)
                    if (addr == 0L) {
                        return JSONObject().put("ok", false).put("error", "NULL pointer at hop $i")
                    }
                }
            }
        }
        return JSONObject().put("ok", true).put("address", toHex(addr))
    }

    private fun cmdFreeze(req: JSONObject): JSONObject {
        val pid = req.getInt("pid")
        val addr = parseHex(req.getString("address"))
        val value = req.getString("value")
        val type = req.optString("type", "int32")
        val intervalMs = maxOf(20L, req.optLong("intervalMs", 100L))
        val condOp = req.optString("condOp", "")
        val condThreshold = if (req.has("condThreshold") && !req.isNull("condThreshold")) {
            req.getDouble("condThreshold")
        } else null

        val original = readTypedString(pid, addr, type)
        val id = nextFreezeId.getAndIncrement()

        val task = Runnable {
            try {
                if (condOp.isNotEmpty() && condThreshold != null) {
                    val cur = readTypedString(pid, addr, type).toDouble()
                    val pass = when (condOp) {
                        "<" -> cur < condThreshold
                        "<=" -> cur <= condThreshold
                        ">" -> cur > condThreshold
                        ">=" -> cur >= condThreshold
                        "==" -> cur == condThreshold
                        "!=" -> cur != condThreshold
                        else -> true
                    }
                    if (!pass) return@Runnable
                }
                writeTypedString(pid, addr, value, type)
            } catch (_: Exception) {
                // Process may have exited or page unmapped
            }
        }

        task.run()
        val future = scheduler.scheduleAtFixedRate(task, intervalMs, intervalMs, TimeUnit.MILLISECONDS)
        freezes[id] = FreezeEntry(id, pid, addr, value, type, original, future)

        return JSONObject()
            .put("ok", true)
            .put("id", id)
            .put("address", toHex(addr))
            .put("original", original)
    }

    private fun cmdUnfreeze(req: JSONObject): JSONObject {
        val id = req.getInt("id")
        val restore = req.optBoolean("restore", false)
        val entry = freezes.remove(id) ?: return JSONObject().put("ok", false).put("error", "Freeze ID $id not found")
        entry.future.cancel(false)
        if (restore) {
            try {
                writeTypedString(entry.pid, entry.address, entry.original, entry.type)
            } catch (_: Exception) {
            }
        }
        return JSONObject().put("ok", true).put("id", id)
    }

    private fun unfreezeAll(restore: Boolean): Int {
        var count = 0
        for (id in freezes.keys.toList()) {
            val entry = freezes.remove(id) ?: continue
            entry.future.cancel(false)
            if (restore) {
                try {
                    writeTypedString(entry.pid, entry.address, entry.original, entry.type)
                } catch (_: Exception) {
                }
            }
            count++
        }
        return count
    }

    private fun cmdListFreezes(): JSONObject {
        val arr = JSONArray()
        for (e in freezes.values) {
            arr.put(
                JSONObject()
                    .put("id", e.id)
                    .put("pid", e.pid)
                    .put("address", toHex(e.address))
                    .put("value", e.value)
                    .put("type", e.type)
                    .put("original", e.original)
            )
        }
        return JSONObject().put("ok", true).put("freezes", arr)
    }

    private fun readPointer(mem: RandomAccessFile, addr: Long, ptrSize: Int): Long {
        val buf = ByteArray(ptrSize)
        mem.seek(addr)
        if (mem.read(buf) != ptrSize) throw IllegalStateException("Short read at ${toHex(addr)}")
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        return if (ptrSize == 4) bb.int.toLong() and 0xFFFFFFFFL else bb.long
    }

    private fun readTypedString(pid: Int, addr: Long, type: String): String {
        val sz = typeSize(type)
        val buf = ByteArray(sz)
        if (!File("/proc/$pid/mem").exists()) throw IllegalStateException("Process PID $pid exited or restarted. Tap Refresh Apps.")
        RandomAccessFile("/proc/$pid/mem", "r").use { mem ->
            mem.seek(addr)
            if (mem.read(buf) != sz) throw IllegalStateException("Failed to read $sz bytes at ${toHex(addr)}")
        }
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        return when (type) {
            "int8" -> bb.get().toString()
            "uint8" -> (bb.get().toInt() and 0xFF).toString()
            "int16" -> bb.short.toString()
            "uint16" -> (bb.short.toInt() and 0xFFFF).toString()
            "int32" -> bb.int.toString()
            "uint32" -> (bb.int.toLong() and 0xFFFFFFFFL).toString()
            "int64" -> bb.long.toString()
            "uint64" -> java.lang.Long.toUnsignedString(bb.long)
            "float" -> bb.float.toString()
            "double" -> bb.double.toString()
            else -> throw IllegalArgumentException("Unsupported type: $type")
        }
    }

    private fun writeTypedString(pid: Int, addr: Long, value: String, type: String) {
        val bytes = packValue(value, type)
        if (!File("/proc/$pid/mem").exists()) throw IllegalStateException("Process PID $pid exited or restarted. Tap Refresh Apps.")
        RandomAccessFile("/proc/$pid/mem", "rw").use { mem ->
            mem.seek(addr)
            mem.write(bytes)
        }
    }

    private fun packValue(value: String, type: String): ByteArray {
        val bb = ByteBuffer.allocate(typeSize(type)).order(ByteOrder.LITTLE_ENDIAN)
        when (type) {
            "int8" -> bb.put(value.toByte())
            "uint8" -> bb.put((value.toInt() and 0xFF).toByte())
            "int16" -> bb.putShort(value.toShort())
            "uint16" -> bb.putShort((value.toInt() and 0xFFFF).toShort())
            "int32" -> bb.putInt(value.toInt())
            "uint32" -> bb.putInt(value.toLong().toInt())
            "int64" -> bb.putLong(value.toLong())
            "uint64" -> bb.putLong(java.lang.Long.parseUnsignedLong(value))
            "float" -> bb.putFloat(value.toFloat())
            "double" -> bb.putDouble(value.toDouble())
            else -> throw IllegalArgumentException("Unsupported type: $type")
        }
        return bb.array()
    }

    private fun readBufferDouble(bb: ByteBuffer, pos: Int, type: String): Double {
        return when (type) {
            "int8" -> bb.get(pos).toDouble()
            "uint8" -> (bb.get(pos).toInt() and 0xFF).toDouble()
            "int16" -> bb.getShort(pos).toDouble()
            "uint16" -> (bb.getShort(pos).toInt() and 0xFFFF).toDouble()
            "int32" -> bb.getInt(pos).toDouble()
            "uint32" -> (bb.getInt(pos).toLong() and 0xFFFFFFFFL).toDouble()
            "int64" -> bb.getLong(pos).toDouble()
            "uint64" -> bb.getLong(pos).toULong().toDouble()
            "float" -> bb.getFloat(pos).toDouble()
            "double" -> bb.getDouble(pos)
            else -> throw IllegalArgumentException("Unsupported type: $type")
        }
    }

    private fun typeSize(type: String): Int = when (type) {
        "int8", "uint8" -> 1
        "int16", "uint16" -> 2
        "int32", "uint32", "float" -> 4
        "int64", "uint64", "double" -> 8
        else -> throw IllegalArgumentException("Unsupported type: $type")
    }

    private fun parseHex(s: String): Long {
        val clean = s.trim().removePrefix("0x").removePrefix("0X")
        return java.lang.Long.parseUnsignedLong(clean, 16)
    }

    private fun parseHexOrDec(s: String): Long {
        val t = s.trim()
        return if (t.startsWith("0x", ignoreCase = true)) {
            java.lang.Long.parseUnsignedLong(t.substring(2), 16)
        } else {
            t.toLong()
        }
    }

    private fun toHex(addr: Long): String = "0x${java.lang.Long.toHexString(addr)}"

    private fun toHexArray(list: List<Long>): JSONArray {
        val arr = JSONArray()
        for (a in list) arr.put(toHex(a))
        return arr
    }
}

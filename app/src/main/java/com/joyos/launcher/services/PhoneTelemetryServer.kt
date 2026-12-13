package com.joyos.launcher.services

import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Ultra-lightweight local HTTP + UDP Broadcast receiver on port 8765 for exact 1% phone battery
 * and charging state while the phone shares Wi-Fi / Hotspot with the Chevrolet Joy head unit.
 *
 * Supported zero-dependency integrations (MacroDroid, Tasker, Samsung Routines, iOS Shortcuts, curl):
 *  - HTTP GET:  http://<tablet-ip>:8765/phone?batt=73&charging=1
 *  - HTTP POST: http://<tablet-ip>:8765/phone  body: {"batt":73,"charging":true} or batt=73&charging=1
 *  - HTTP PING: http://<tablet-ip>:8765/ping   -> live JSON status
 *  - UDP Broadcast (works even if Hotspot IP changes!): 255.255.255.255:8765
 *               payload: JOYOS:73:1  OR  {"batt":73,"charging":1}  OR  batt=73&charging=1
 */
class PhoneTelemetryServer(
    private val port: Int = DEFAULT_PORT,
    private val onExactTelemetry: (Snapshot) -> Unit
) {

    data class Snapshot(
        val exact: Boolean,
        val battery: Int,
        val charging: Boolean,
        val deviceName: String,
        val source: String,
        val ageSec: Int
    )

    companion object {
        private const val TAG = "PhoneTelemetrySrv"
        const val DEFAULT_PORT = 8765
        const val FRESH_TTL_MS = 12L * 60L * 1000L // 12 minutes freshness window
    }

    private val running = AtomicBoolean(false)
    private var httpSocket: ServerSocket? = null
    private var udpSocket: DatagramSocket? = null
    private var httpAcceptThread: Thread? = null
    private var udpThread: Thread? = null
    private val httpWorkerPool = Executors.newFixedThreadPool(2)

    @Volatile private var lastBattery: Int = -1
    @Volatile private var lastCharging: Boolean = false
    @Volatile private var lastDeviceName: String = ""
    @Volatile private var lastSource: String = "none"
    @Volatile private var lastUpdatedElapsedMs: Long = 0L

    fun isRunning(): Boolean = running.get()

    fun getPort(): Int = port

    fun start() {
        if (!running.compareAndSet(false, true)) return

        httpAcceptThread = Thread({
            try {
                val ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port))
                }
                httpSocket = ss
                Log.i(TAG, "HTTP phone battery telemetry server listening on :$port")
                while (running.get() && !ss.isClosed) {
                    val client = try {
                        ss.accept()
                    } catch (_: Throwable) {
                        if (!running.get()) break
                        continue
                    }
                    httpWorkerPool.execute { handleHttpClient(client) }
                }
            } catch (e: Throwable) {
                if (running.get()) {
                    Log.w(TAG, "HTTP server stopped: ${e.message}")
                }
            }
        }, "JoyOS-PhoneTelHTTP").apply {
            isDaemon = true
            start()
        }

        udpThread = Thread({
            try {
                val ds = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(port))
                }
                udpSocket = ds
                Log.i(TAG, "UDP broadcast phone battery listener active on :$port")
                val buf = ByteArray(512)
                while (running.get() && !ds.isClosed) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try {
                        ds.receive(pkt)
                    } catch (_: Throwable) {
                        if (!running.get()) break
                        continue
                    }
                    val raw = try {
                        String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8).trim()
                    } catch (_: Throwable) {
                        ""
                    }
                    if (raw.isNotEmpty()) {
                        parseAndApplyPayload(raw, source = "wifi-udp")
                    }
                }
            } catch (e: Throwable) {
                if (running.get()) {
                    Log.w(TAG, "UDP listener stopped: ${e.message}")
                }
            }
        }, "JoyOS-PhoneTelUDP").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try { httpSocket?.close() } catch (_: Throwable) {}
        try { udpSocket?.close() } catch (_: Throwable) {}
        httpSocket = null
        udpSocket = null
        try { httpWorkerPool.shutdownNow() } catch (_: Throwable) {}
    }

    fun clearExactTelemetry() {
        lastBattery = -1
        lastCharging = false
        lastSource = "none"
        lastUpdatedElapsedMs = 0L
    }

    fun getSnapshot(wifiConnected: Boolean): Snapshot {
        val ts = lastUpdatedElapsedMs
        val batt = lastBattery
        if (!wifiConnected || ts <= 0L || batt !in 0..100) {
            return Snapshot(
                exact = false,
                battery = -1,
                charging = false,
                deviceName = lastDeviceName,
                source = "none",
                ageSec = -1
            )
        }
        val ageMs = (SystemClock.elapsedRealtime() - ts).coerceAtLeast(0L)
        if (ageMs > FRESH_TTL_MS) {
            return Snapshot(
                exact = false,
                battery = -1,
                charging = false,
                deviceName = lastDeviceName,
                source = "stale",
                ageSec = (ageMs / 1000L).toInt()
            )
        }
        return Snapshot(
            exact = true,
            battery = batt,
            charging = lastCharging,
            deviceName = lastDeviceName,
            source = lastSource,
            ageSec = (ageMs / 1000L).toInt()
        )
    }

    private fun handleHttpClient(socket: Socket) {
        try {
            socket.soTimeout = 2500
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0)?.uppercase(Locale.US) ?: "GET"
            val rawTarget = parts.getOrNull(1) ?: "/"

            var contentLength = 0
            while (true) {
                val hdr = reader.readLine() ?: break
                if (hdr.isEmpty()) break
                val colon = hdr.indexOf(':')
                if (colon > 0) {
                    val key = hdr.substring(0, colon).trim().lowercase(Locale.US)
                    if (key == "content-length") {
                        contentLength = hdr.substring(colon + 1).trim().toIntOrNull()?.coerceIn(0, 4096) ?: 0
                    }
                }
            }

            var body = ""
            if (method == "POST" && contentLength > 0) {
                val cbuf = CharArray(contentLength)
                var readTotal = 0
                while (readTotal < contentLength) {
                    val n = reader.read(cbuf, readTotal, contentLength - readTotal)
                    if (n <= 0) break
                    readTotal += n
                }
                body = String(cbuf, 0, readTotal).trim()
            }

            val qIdx = rawTarget.indexOf('?')
            val path = (if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget).lowercase(Locale.US)
            val query = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""

            var updated = false
            if (method != "OPTIONS") {
                if (query.isNotEmpty() && (path == "/phone" || path == "/battery" || path == "/telemetry" || path == "/")) {
                    updated = parseAndApplyPayload(query, source = "wifi-http")
                }
                if (!updated && body.isNotEmpty()) {
                    updated = parseAndApplyPayload(body, source = "wifi-http")
                }
            }

            val snap = getSnapshot(wifiConnected = true)
            val respJson = JSONObject().apply {
                put("ok", true)
                put("app", "JoyOS")
                put("port", port)
                put("updated", updated)
                put("exact", snap.exact)
                put("battery", snap.battery)
                put("charging", snap.charging)
                put("source", snap.source)
                put("ageSec", snap.ageSec)
            }.toString()

            val respBytes = respJson.toByteArray(Charsets.UTF_8)
            val writer = OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)
            writer.write("HTTP/1.1 200 OK\r\n")
            writer.write("Content-Type: application/json; charset=utf-8\r\n")
            writer.write("Access-Control-Allow-Origin: *\r\n")
            writer.write("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            writer.write("Content-Length: ${respBytes.size}\r\n")
            writer.write("Connection: close\r\n\r\n")
            writer.write(respJson)
            writer.flush()
        } catch (_: Throwable) {
        } finally {
            try { socket.close() } catch (_: Throwable) {}
        }
    }

    private fun parseAndApplyPayload(rawInput: String, source: String): Boolean {
        val raw = rawInput.trim()
        if (raw.isEmpty()) return false
        var batt = -1
        var chargingVal: Boolean? = null
        var devName = ""

        // 1. JSON payload: {"batt":73,"charging":true}
        if (raw.startsWith("{") && raw.endsWith("}")) {
            try {
                val obj = JSONObject(raw)
                batt = extractBatteryInt(obj)
                chargingVal = extractChargingBool(obj)
                devName = obj.optString("device", obj.optString("name", "")).trim()
            } catch (_: Throwable) {}
        }

        // 2. Query / form-encoded payload: batt=73&charging=1
        if (batt < 0 && raw.contains('=')) {
            val map = mutableMapOf<String, String>()
            raw.split('&').forEach { pair ->
                val eq = pair.indexOf('=')
                if (eq > 0) {
                    val k = safeUrlDecode(pair.substring(0, eq)).trim().lowercase(Locale.US)
                    val v = safeUrlDecode(pair.substring(eq + 1)).trim()
                    if (k.isNotEmpty()) map[k] = v
                }
            }
            val rawBattStr = map["batt"] ?: map["battery"] ?: map["level"] ?: map["pct"] ?: map["b"]
            batt = parseBatteryString(rawBattStr)
            val rawChgStr = map["charging"] ?: map["charge"] ?: map["plugged"] ?: map["ac"] ?: map["usb"] ?: map["power"] ?: map["c"]
            if (rawChgStr != null) chargingVal = parseChargingString(rawChgStr)
            devName = (map["device"] ?: map["name"] ?: "").trim()
        }

        // 3. Compact UDP format: "JOYOS:73:1" or "73,1" or "73"
        if (batt < 0) {
            val cleaned = raw.removePrefix("JOYOS_BATT:").removePrefix("JOYOS:").removePrefix("joyos:")
            val tokens = cleaned.split(':', ',', ';', ' ').map { it.trim() }.filter { it.isNotEmpty() }
            if (tokens.isNotEmpty()) {
                batt = parseBatteryString(tokens[0])
                if (tokens.size >= 2) {
                    chargingVal = parseChargingString(tokens[1])
                }
                if (tokens.size >= 3) {
                    devName = tokens[2]
                }
            }
        }

        if (batt !in 0..100) return false
        lastBattery = batt
        if (chargingVal != null) {
            lastCharging = chargingVal
        }
        if (devName.isNotEmpty()) {
            lastDeviceName = devName
        }
        lastSource = source
        lastUpdatedElapsedMs = SystemClock.elapsedRealtime()

        val snap = Snapshot(
            exact = true,
            battery = lastBattery,
            charging = lastCharging,
            deviceName = lastDeviceName,
            source = lastSource,
            ageSec = 0
        )
        Log.i(TAG, "Phone telemetry received ($source): batt=${snap.battery}%, charging=${snap.charging}")
        try {
            onExactTelemetry(snap)
        } catch (_: Throwable) {}
        return true
    }

    private fun extractBatteryInt(obj: JSONObject): Int {
        for (k in listOf("batt", "battery", "level", "pct", "b")) {
            if (!obj.has(k)) continue
            val v = obj.opt(k)
            val parsed = when (v) {
                is Number -> v.toInt()
                is String -> parseBatteryString(v)
                else -> -1
            }
            if (parsed in 0..100) return parsed
        }
        return -1
    }

    private fun extractChargingBool(obj: JSONObject): Boolean? {
        for (k in listOf("charging", "charge", "plugged", "ac", "usb", "power", "c")) {
            if (!obj.has(k)) continue
            val v = obj.opt(k)
            return when (v) {
                is Boolean -> v
                is Number -> v.toInt() != 0
                is String -> parseChargingString(v)
                else -> null
            }
        }
        return null
    }

    private fun parseBatteryString(raw: String?): Int {
        if (raw.isNullOrBlank()) return -1
        val numStr = raw.trim().removeSuffix("%").trim()
        val asDouble = numStr.toDoubleOrNull() ?: return -1
        val rounded = Math.round(asDouble).toInt()
        return if (rounded in 0..100) rounded else -1
    }

    private fun parseChargingString(raw: String): Boolean {
        val low = raw.trim().lowercase(Locale.US)
        return low == "1" || low == "true" || low == "yes" || low == "si" || low == "sí" ||
            low == "on" || low.startsWith("on ") || low.startsWith("on(") ||
            low == "charging" || low == "cargando" || low == "ac" ||
            low == "usb" || low == "wireless" || low == "plugged" ||
            (low.contains("charg") && !low.contains("discharg") && !low.contains("not"))
    }

    private fun safeUrlDecode(s: String): String {
        return try {
            URLDecoder.decode(s, "UTF-8")
        } catch (_: Throwable) {
            s
        }
    }
}

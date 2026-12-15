package com.joyos.launcher.services

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.location.LocationManager
import android.os.ParcelUuid
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class ObdState(
    val rpm: Int = 0,
    val coolantTempC: Int = -99,
    val speedKmh: Int = 0,
    val batteryVoltage: Double = -1.0,
    val engineLoadPct: Int = -1,
    val consumptionKmL: Double = -1.0,
    val throttlePct: Int = -1,
    val mapKpa: Int = -1,
    val intakeTempC: Int = -99,
    val timingAdvanceDeg: Double = Double.NaN,
    val stftPct: Double = Double.NaN,
    val fuelLevelPct: Int = -1,
    val milOn: Boolean = false,
    val dtcCount: Int = 0,
    val hasFreshSpeed: Boolean = false,
    val connected: Boolean = false,
    val transport: String = "disconnected",
    val deviceName: String = "",
    val lastError: String = ""
)

/**
 * Dual-mode OBD2 telemetry & diagnostics manager engineered for Vgate iCar Pro BLE 4.0 Dual
 * & Chevrolet Joy 1.4L 8V (SAE J1979 / ISO 15765-4 CAN):
 * - Fast loop (~220ms): RPM (010C), ECU Speed (010D), Throttle Position (0111)
 * - Medium loop: Coolant (0105), Load (0104), Intake MAP (010B), Timing Advance (010E), STFT (0106)
 * - Slow loop: Voltage (ATRV / 0142), IAT (010F), Fuel Level (012F), MIL/DTC count (0101), Fuel Economy
 * - On-demand Check Engine DTC Scanner (Mode 03 stored + Mode 07 pending) & Clear (Mode 04)
 */
class ObdBleManager(
    private val context: Context,
    private val onPrepareAutoPin: ((address: String, pin: String) -> Unit)? = null,
    private val isA2dpAudioActive: () -> Boolean = { false },
    private val onTelemetry: (ObdState) -> Unit
) {
    companion object {
        private const val TAG = "JoyOBD"
        private const val PREFS_NAME = "joyos_obd_prefs"
        private const val KEY_SAVED_MAC = "obd_mac"
        private const val KEY_SAVED_NAME = "obd_name"
        private const val KEY_SAVED_TRANSPORT = "obd_transport"
        private const val KEY_SAVED_PIN = "obd_pin"

        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        // Known OBD2 BLE GATT service/characteristic triples
        private val VGATE_SVC_UUID: UUID = UUID.fromString("000018f0-0000-1000-8000-00805f9b34fb")
        private val VGATE_NOTIFY_UUID: UUID = UUID.fromString("00002af0-0000-1000-8000-00805f9b34fb")
        private val VGATE_WRITE_UUID: UUID = UUID.fromString("00002af1-0000-1000-8000-00805f9b34fb")
        private val FFE0_SVC_UUID: UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
        private val FFE1_CHAR_UUID: UUID = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")
        private val FFF0_SVC_UUID: UUID = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
        private val FFF1_NOTIFY_UUID: UUID = UUID.fromString("0000fff1-0000-1000-8000-00805f9b34fb")
        private val FFF2_WRITE_UUID: UUID = UUID.fromString("0000fff2-0000-1000-8000-00805f9b34fb")
        private val NUS_SVC_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        private val NUS_WRITE_UUID: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        private val NUS_NOTIFY_UUID: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        private val ISSC_SVC_UUID: UUID = UUID.fromString("49535343-fe7d-4ae5-8fa9-9fafd205e455")
        private val ISSC_NOTIFY_UUID: UUID = UUID.fromString("49535343-1e4d-4bd9-ba61-23c647249616")
        private val ISSC_WRITE_UUID: UUID = UUID.fromString("49535343-8841-43f4-a8d4-ecbe34729bb3")
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private val GENERIC_SKIP_SERVICES = setOf(
            "00001800-0000-1000-8000-00805f9b34fb",
            "00001801-0000-1000-8000-00805f9b34fb",
            "0000180a-0000-1000-8000-00805f9b34fb"
        )

        private val DTC_DESCRIPTIONS_ES = mapOf(
            "P0105" to "Sensor presión múltiple MAP — fallo circuito",
            "P0106" to "Sensor presión MAP — rango o desempeño",
            "P0107" to "Sensor presión MAP — entrada baja",
            "P0108" to "Sensor presión MAP — entrada alta",
            "P0112" to "Sensor temperatura aire admisión (IAT) — entrada baja",
            "P0113" to "Sensor temperatura aire admisión (IAT) — entrada alta",
            "P0115" to "Sensor temperatura refrigerante (ECT) — circuito",
            "P0117" to "Sensor temperatura refrigerante (ECT) — señal baja",
            "P0118" to "Sensor temperatura refrigerante (ECT) — señal alta",
            "P0120" to "Sensor posición acelerador (TPS A) — circuito",
            "P0121" to "Sensor posición acelerador (TPS A) — rango",
            "P0122" to "Sensor posición acelerador (TPS A) — voltaje bajo",
            "P0123" to "Sensor posición acelerador (TPS A) — voltaje alto",
            "P0128" to "Termostato: temperatura refrigerante por debajo de rango",
            "P0130" to "Sensor de oxígeno (Banco 1, Sensor 1) — circuito",
            "P0131" to "Sensor de oxígeno B1S1 — voltaje bajo",
            "P0132" to "Sensor de oxígeno B1S1 — voltaje alto",
            "P0133" to "Sensor de oxígeno B1S1 — respuesta lenta",
            "P0134" to "Sensor de oxígeno B1S1 — sin actividad",
            "P0135" to "Calefactor sensor de oxígeno B1S1 — circuito",
            "P0136" to "Sensor de oxígeno posterior (B1S2) — circuito",
            "P0141" to "Calefactor sensor de oxígeno posterior (B1S2)",
            "P0171" to "Mezcla demasiado pobre (exceso aire / fuga vacío / inyector)",
            "P0172" to "Mezcla demasiado rica (exceso gasolina / sensor O2)",
            "P0201" to "Inyector cilindro 1 — fallo circuito",
            "P0202" to "Inyector cilindro 2 — fallo circuito",
            "P0203" to "Inyector cilindro 3 — fallo circuito",
            "P0204" to "Inyector cilindro 4 — fallo circuito",
            "P0220" to "Sensor posición acelerador (TPS B) — circuito",
            "P0300" to "Fallo de encendido aleatorio/múltiple (bujías/cables/bobina)",
            "P0301" to "Fallo de encendido detectado en cilindro 1",
            "P0302" to "Fallo de encendido detectado en cilindro 2",
            "P0303" to "Fallo de encendido detectado en cilindro 3",
            "P0304" to "Fallo de encendido detectado en cilindro 4",
            "P0325" to "Sensor de detonación (Knock) — circuito",
            "P0335" to "Sensor posición cigüeñal (CKP) — fallo señal",
            "P0340" to "Sensor posición árbol de levas (CMP) — circuito",
            "P0351" to "Bobina de encendido A — fallo primario/secundario",
            "P0352" to "Bobina de encendido B — fallo primario/secundario",
            "P0420" to "Eficiencia catalizador por debajo del umbral (Banco 1)",
            "P0440" to "Sistema evaporativo EVAP — falla general",
            "P0442" to "Fuga pequeña en sistema EVAP (revisar tapa gasolina)",
            "P0443" to "Válvula purga canister EVAP — circuito",
            "P0455" to "Fuga grande en sistema EVAP (tapa gasolina floja)",
            "P0500" to "Sensor velocidad vehículo (VSS) — sin señal",
            "P0505" to "Sistema control de ralentí — falla",
            "P0506" to "Ralentí por debajo de RPM esperadas",
            "P0507" to "Ralentí por encima de RPM esperadas",
            "P0560" to "Voltaje de sistema irregular",
            "P0562" to "Voltaje de batería/alternador demasiado bajo",
            "P0563" to "Voltaje de batería/alternador demasiado alto",
            "P0606" to "Procesador interno ECU — fallo",
            "P2101" to "Actuador cuerpo de aceleración electrónico — rango",
            "P2135" to "Correlación sensores acelerador TPS A/B",
            "U0100" to "Pérdida de comunicación con módulo ECU/PCM"
        )

        fun matchesObdDeviceName(name: String?): Boolean {
            if (name.isNullOrBlank()) return false
            val u = name.uppercase(Locale.US)
            return u.contains("VLINK") || u.contains("V-LINK") ||
                u.contains("VGATE") || u.contains("ICAR") ||
                u.contains("OBD") || u.contains("ELM") ||
                u.contains("VEEPEAK") || u.contains("KONNWEI") || u.contains("CARISTA")
        }

        fun isLikelyBleObdName(name: String?): Boolean {
            if (name.isNullOrBlank()) return false
            val u = name.uppercase(Locale.US)
            return u.contains("IOS-VLINK") || u.contains("IOS-V") || u.contains("BLE")
        }

        fun describeDtcEs(code: String): String {
            return DTC_DESCRIPTIONS_ES[code.uppercase(Locale.US)] ?: when (code.firstOrNull()?.uppercaseChar()) {
                'P' -> "Código motor / transmisión ($code)"
                'C' -> "Código chasis / frenos ABS ($code)"
                'B' -> "Código carrocería / cabina ($code)"
                'U' -> "Código comunicación red CAN ($code)"
                else -> "Código de diagnóstico OBD2 ($code)"
            }
        }

        fun parseDtcResponse(raw: String, modeHeader: String): List<String> {
            val clean = raw.uppercase(Locale.US)
                .replace("\r", " ")
                .replace("\n", " ")
                .replace(">", " ")
                .trim()
            if (clean.isEmpty() || clean.contains("NO DATA") || clean.contains("ERROR") || clean.contains("?")) {
                return emptyList()
            }
            val hexOnly = clean.replace(Regex("[^0-9A-F]"), "")
            val out = LinkedHashSet<String>()
            var pos = 0
            while (pos < hexOnly.length) {
                val hdrIdx = hexOnly.indexOf(modeHeader, pos)
                if (hdrIdx < 0) break
                var cursor = hdrIdx + modeHeader.length
                // On ISO 15765-4 CAN, byte immediately after 43/47 can be the DTC count if total remaining nibbles is odd-byte (e.g. 43 02 01 33 03 00)
                val remHex = hexOnly.substring(cursor)
                val remBytes = remHex.length / 2
                if (remBytes >= 3 && remBytes % 2 == 1) {
                    val maybeCount = remHex.substring(0, 2).toIntOrNull(16) ?: 0
                    if (maybeCount in 1..20 && maybeCount * 2 <= remBytes - 1) {
                        cursor += 2
                    }
                }
                while (cursor + 4 <= hexOnly.length) {
                    val b1 = hexOnly.substring(cursor, cursor + 2).toIntOrNull(16) ?: break
                    val b2 = hexOnly.substring(cursor + 2, cursor + 4).toIntOrNull(16) ?: break
                    cursor += 4
                    if (b1 == 0 && b2 == 0) continue
                    val prefix = when ((b1 and 0xC0) shr 6) {
                        0 -> 'P'
                        1 -> 'C'
                        2 -> 'B'
                        else -> 'U'
                    }
                    val d2 = (b1 and 0x30) shr 4
                    val d3 = b1 and 0x0F
                    val code = String.format(Locale.US, "%c%d%X%02X", prefix, d2, d3, b2)
                    out.add(code)
                }
                pos = cursor.coerceAtLeast(hdrIdx + 2)
            }
            return out.toList()
        }
    }

    @Volatile
    var currentState: ObdState = ObdState()
        private set

    private var connectionJob: Job? = null
    private val isRunning = AtomicBoolean(false)
    private val scanPaused = AtomicBoolean(false)
    @Volatile
    private var pausedUntilMs: Long = 0L
    private var parentScope: CoroutineScope? = null

    private var sppSocket: BluetoothSocket? = null
    private var activeGatt: BluetoothGatt? = null
    private var gattWriteChar: BluetoothGattCharacteristic? = null
    private val gattReady = AtomicBoolean(false)

    // BLE response assembly
    private val gattBuffer = StringBuilder()
    @Volatile
    private var pendingGattCmd: CompletableDeferred<String>? = null

    // On-demand Check Engine DTC scan/clear requests processed cleanly inside the active ELM327 loop
    @Volatile
    private var pendingDtcScanReq: CompletableDeferred<JSONObject>? = null
    @Volatile
    private var pendingDtcClearReq: CompletableDeferred<JSONObject>? = null

    private fun prefs() = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getSavedMac(): String = prefs().getString(KEY_SAVED_MAC, "")?.trim() ?: ""
    fun getSavedName(): String = prefs().getString(KEY_SAVED_NAME, "")?.trim() ?: ""
    fun getSavedTransport(): String = prefs().getString(KEY_SAVED_TRANSPORT, "auto")?.trim() ?: "auto"
    fun getSavedPin(): String = prefs().getString(KEY_SAVED_PIN, "1234")?.trim()?.ifEmpty { "1234" } ?: "1234"

    suspend fun requestDtcScan(): JSONObject {
        if (!currentState.connected) {
            return JSONObject().apply {
                put("ok", false)
                put("error", "Conecta primero el Vgate iCar Pro en Ajustes → Bluetooth → OBD2")
                put("stored", JSONArray())
                put("pending", JSONArray())
            }
        }
        val def = CompletableDeferred<JSONObject>()
        pendingDtcScanReq = def
        return withTimeoutOrNull(9000L) { def.await() } ?: JSONObject().apply {
            pendingDtcScanReq = null
            put("ok", false)
            put("error", "Tiempo de espera agotado leyendo códigos DTC de la ECU")
            put("stored", JSONArray())
            put("pending", JSONArray())
        }
    }

    suspend fun requestClearDtcs(): JSONObject {
        if (!currentState.connected) {
            return JSONObject().apply {
                put("ok", false)
                put("error", "OBD2 desconectado")
            }
        }
        val def = CompletableDeferred<JSONObject>()
        pendingDtcClearReq = def
        return withTimeoutOrNull(8000L) { def.await() } ?: JSONObject().apply {
            pendingDtcClearReq = null
            put("ok", false)
            put("error", "La ECU no confirmó el borrado de fallas")
        }
    }

    fun getSetupStatusJson(): JSONObject {
        val adapter = getAdapter()
        val bleAvailable = try { adapter?.bluetoothLeScanner != null } catch (_: Throwable) { false }
        val locEnabled = isLocationEnabled()
        return JSONObject().apply {
            put("connected", currentState.connected)
            put("transport", currentState.transport)
            put("deviceName", currentState.deviceName)
            put("lastError", currentState.lastError)
            put("rpm", currentState.rpm)
            put("voltage", if (currentState.batteryVoltage > 5.0) currentState.batteryVoltage else JSONObject.NULL)
            put("milOn", currentState.milOn)
            put("dtcCount", currentState.dtcCount)
            put("savedMac", getSavedMac())
            put("savedName", getSavedName())
            put("savedTransport", getSavedTransport())
            put("savedPin", getSavedPin())
            put("btEnabled", adapter?.isEnabled == true)
            put("bleAvailable", bleAvailable)
            put("locationEnabled", locEnabled)
        }
    }

    fun pauseBackgroundScan(paused: Boolean) {
        scanPaused.set(paused)
    }

    /**
     * Immediately releases BLE GATT and SPP handles and keeps OBD2 radio silent for [durationMs]
     * so A2DP Sink recovery or full Bluetooth chip reset runs with zero 2.4 GHz radio contention.
     */
    fun suspendForBtRecovery(durationMs: Long) {
        pausedUntilMs = System.currentTimeMillis() + durationMs.coerceIn(2000L, 45_000L)
        closeSpp()
        closeGatt()
        emitState(
            currentState.copy(
                connected = false,
                transport = "bt-recovering",
                lastError = "OBD2 en pausa temporal durante recuperación Bluetooth"
            )
        )
    }

    private fun isAudioStreaming(): Boolean {
        return try { isA2dpAudioActive() } catch (_: Throwable) { false }
    }

    fun connectToTarget(address: String, name: String, transportHint: String, pin: String) {
        val cleanMac = address.trim().uppercase(Locale.US)
        val cleanPin = pin.trim().ifEmpty { "1234" }
        val cleanMode = when (transportHint.lowercase(Locale.ROOT)) {
            "ble", "le", "gatt" -> "ble"
            "classic", "spp", "bredr" -> "classic"
            else -> "auto"
        }
        prefs().edit()
            .putString(KEY_SAVED_MAC, cleanMac)
            .putString(KEY_SAVED_NAME, name.trim())
            .putString(KEY_SAVED_TRANSPORT, cleanMode)
            .putString(KEY_SAVED_PIN, cleanPin)
            .apply()
        scanPaused.set(false)
        emitState(
            currentState.copy(
                connected = false,
                transport = if (cleanMode == "ble") "connecting-ble" else "connecting-spp",
                deviceName = name.trim().ifEmpty { cleanMac },
                lastError = ""
            )
        )
        triggerReconnect()
    }

    fun clearSavedTarget() {
        prefs().edit()
            .remove(KEY_SAVED_MAC)
            .remove(KEY_SAVED_NAME)
            .remove(KEY_SAVED_TRANSPORT)
            .apply()
        triggerReconnect()
    }

    private fun getAdapter(): BluetoothAdapter? {
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return bm?.adapter ?: BluetoothAdapter.getDefaultAdapter()
    }

    private fun isLocationEnabled(): Boolean {
        return try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return true
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        } catch (_: Throwable) {
            true
        }
    }

    private var scanBackoffMs: Long = 10_000L
    private var directBleMisses: Int = 0
    private var coldStartSettled: Boolean = false

    fun start(scope: CoroutineScope) {
        parentScope = scope
        if (isRunning.getAndSet(true)) return
        scanBackoffMs = 10_000L
        directBleMisses = 0

        connectionJob = scope.launch(Dispatchers.IO) {
            emitState(currentState.copy(connected = false, transport = "scanning"))
            // Let phone HFP + A2DP Sink handshake finish cleanly on MT6625L before BLE OBD2 joins
            if (!coldStartSettled) {
                coldStartSettled = true
                delay(6000L)
            }
            while (isActive && isRunning.get()) {
                val nowMs = System.currentTimeMillis()
                if (scanPaused.get() || nowMs < pausedUntilMs) {
                    delay(800)
                    continue
                }

                val adapter = getAdapter()
                if (adapter == null || !adapter.isEnabled) {
                    emitState(ObdState(connected = false, transport = "bt-disabled", lastError = "Bluetooth apagado"))
                    delay(6000)
                    continue
                }

                val savedMac = getSavedMac()
                val savedMode = getSavedTransport()
                val savedPin = getSavedPin()
                val savedName = getSavedName()
                val preferBleOnly = savedMac.isNotEmpty() && (savedMode == "ble" || (savedMode == "auto" && isLikelyBleObdName(savedName)))
                var sessionRan = false

                if (savedMac.isNotEmpty() && BluetoothAdapter.checkBluetoothAddress(savedMac)) {
                    val targetDev = try { adapter.getRemoteDevice(savedMac) } catch (_: Throwable) { null }
                    if (targetDev != null) {
                        val targetName = savedName.ifBlank {
                            try { targetDev.name ?: savedMac } catch (_: Throwable) { savedMac }
                        }
                        if (preferBleOnly) {
                            sessionRan = connectAndRunBleGatt(targetDev, targetName)
                            if (sessionRan) directBleMisses = 0 else directBleMisses++
                        } else {
                            sessionRan = runClassicSppSession(adapter, targetDev, savedPin, allowBonding = true)
                            if (!sessionRan && savedMode != "classic") {
                                sessionRan = connectAndRunBleGatt(targetDev, targetName)
                            }
                        }
                    }
                }

                if (!isActive || !isRunning.get()) break
                if (scanPaused.get() || System.currentTimeMillis() < pausedUntilMs) continue

                // Protect shared MT6625L 2.4 GHz radio during active A2DP audio:
                // never run background BLE startScan bursts while music is playing if a direct BLE MAC is already saved
                val audioBusyNow = isAudioStreaming()
                val shouldRunBleScan = !sessionRan &&
                    (!preferBleOnly || (!audioBusyNow && directBleMisses >= 3))
                if (shouldRunBleScan) {
                    try {
                        sessionRan = runBleGattScanAndSession(adapter, savedMac)
                        if (sessionRan) directBleMisses = 0
                    } catch (_: SecurityException) {
                        emitState(ObdState(connected = false, transport = "no-permission", lastError = "Permiso Bluetooth/Ubicación requerido"))
                    } catch (e: Throwable) {
                        Log.d(TAG, "BLE GATT attempt ended: ${e.message}")
                    }
                }

                if (!isActive || !isRunning.get()) break
                if (scanPaused.get() || System.currentTimeMillis() < pausedUntilMs) continue

                // Never run Classic BR/EDR SPP paging storms when user's Vgate is configured for BLE!
                if (!sessionRan && !preferBleOnly) {
                    try {
                        val obdDevice = findPairedObdDevice(adapter)
                        if (obdDevice != null) {
                            sessionRan = runClassicSppSession(adapter, obdDevice, savedPin, allowBonding = false)
                        }
                    } catch (_: SecurityException) {
                        emitState(ObdState(connected = false, transport = "no-permission", lastError = "Permiso Bluetooth requerido"))
                    } catch (e: Throwable) {
                        Log.d(TAG, "SPP attempt ended: ${e.message}")
                    }
                }

                if (!isActive || !isRunning.get()) break
                // Long A2DP-protective backoff so an unplugged OBD2 never causes periodic 2-4s BT audio silence gaps
                val audioBusy = isAudioStreaming()
                val baseBackoff = if (audioBusy) 30_000L else 12_000L
                val maxBackoff = if (audioBusy) 90_000L else 36_000L
                if (sessionRan) {
                    scanBackoffMs = baseBackoff
                } else {
                    scanBackoffMs = (scanBackoffMs + baseBackoff).coerceAtMost(maxBackoff)
                }
                delay(scanBackoffMs)
            }
        }
    }

    fun triggerReconnect() {
        val scope = parentScope ?: return
        stop()
        start(scope)
    }

    fun stop() {
        isRunning.set(false)
        connectionJob?.cancel()
        connectionJob = null
        closeSpp()
        closeGatt()
        emitState(ObdState(connected = false, transport = "disconnected"))
    }

    private fun emitState(state: ObdState) {
        currentState = state
        onTelemetry(state)
    }

    @Suppress("MissingPermission")
    private fun findPairedObdDevice(adapter: BluetoothAdapter): BluetoothDevice? {
        val bonded = try { adapter.bondedDevices } catch (_: Throwable) { emptySet() } ?: emptySet()
        return bonded.firstOrNull { dev ->
            val name = dev.name ?: ""
            matchesObdDeviceName(name) && !isLikelyBleObdName(name)
        } ?: bonded.firstOrNull { matchesObdDeviceName(it.name) }
    }

    @Suppress("MissingPermission")
    private suspend fun ensureClassicBonded(device: BluetoothDevice, devName: String, pin: String): Boolean {
        if (device.bondState == BluetoothDevice.BOND_BONDED) return true
        return try {
            onPrepareAutoPin?.invoke(device.address, pin)
            emitState(
                currentState.copy(
                    connected = false,
                    transport = "bonding",
                    deviceName = devName,
                    lastError = "Emparejando $devName (PIN $pin)..."
                )
            )
            var initiated = false
            try {
                val m = device.javaClass.getMethod("createBond", Int::class.javaPrimitiveType)
                initiated = (m.invoke(device, BluetoothDevice.TRANSPORT_BREDR) as? Boolean) == true
            } catch (_: Throwable) {}
            if (!initiated) {
                initiated = device.createBond()
            }
            if (!initiated) return device.bondState == BluetoothDevice.BOND_BONDED

            val deadline = System.currentTimeMillis() + 9500L
            while (System.currentTimeMillis() < deadline && isRunning.get()) {
                val st = device.bondState
                if (st == BluetoothDevice.BOND_BONDED) return true
                if (st == BluetoothDevice.BOND_NONE && System.currentTimeMillis() > deadline - 7000L) break
                delay(350)
            }
            device.bondState == BluetoothDevice.BOND_BONDED
        } catch (e: Throwable) {
            Log.d(TAG, "createBond handled ($devName): ${e.message}")
            false
        }
    }

    @Suppress("MissingPermission")
    private fun openClassicRfcommSocket(device: BluetoothDevice): Pair<BluetoothSocket?, String> {
        var lastErr = "rfcomm_failed"
        try {
            val s = device.createRfcommSocketToServiceRecord(SPP_UUID)
            s.connect()
            return s to ""
        } catch (e: Throwable) {
            lastErr = e.message ?: "spp_secure_failed"
        }

        try {
            val s = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
            s.connect()
            return s to ""
        } catch (e: Throwable) {
            lastErr = e.message ?: "spp_insecure_failed"
        }

        try {
            val m = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
            val s = m.invoke(device, 1) as? BluetoothSocket
            if (s != null) {
                s.connect()
                return s to ""
            }
        } catch (e: Throwable) {
            lastErr = e.message ?: "rfcomm_ch1_failed"
        }

        return null to lastErr
    }

    @Suppress("MissingPermission")
    private suspend fun runClassicSppSession(
        adapter: BluetoothAdapter,
        device: BluetoothDevice,
        pin: String,
        allowBonding: Boolean
    ): Boolean {
        val devName = try { device.name ?: device.address } catch (_: Throwable) { "Vgate OBD2" }
        var socket: BluetoothSocket? = null
        return try {
            try { adapter.cancelDiscovery() } catch (_: Throwable) {}
            if (allowBonding && device.bondState != BluetoothDevice.BOND_BONDED) {
                ensureClassicBonded(device, devName, pin)
                delay(400)
            }

            emitState(
                currentState.copy(
                    connected = false,
                    transport = "connecting-spp",
                    deviceName = devName,
                    lastError = "Abriendo canal SPP en $devName..."
                )
            )
            onPrepareAutoPin?.invoke(device.address, pin)
            val (opened, errMsg) = openClassicRfcommSocket(device)
            if (opened == null) {
                emitState(
                    currentState.copy(
                        connected = false,
                        transport = "spp-retry",
                        deviceName = devName,
                        lastError = "SPP sin respuesta ($errMsg). Prueba modo BLE (IOS-Vlink)"
                    )
                )
                return false
            }
            socket = opened
            sppSocket = opened

            val input = opened.inputStream
            val output = opened.outputStream
            val sendFn: suspend (String) -> String = { cmd ->
                sendSppCommand(input, output, cmd)
            }
            initializeAndPollElm327(devName, "bt-spp", sendFn)
            true
        } catch (e: Throwable) {
            Log.d(TAG, "Classic SPP connect failed ($devName): ${e.message}")
            emitState(
                currentState.copy(
                    connected = false,
                    transport = "spp-error",
                    deviceName = devName,
                    lastError = e.message ?: "Error SPP"
                )
            )
            false
        } finally {
            try { socket?.close() } catch (_: Throwable) {}
            sppSocket = null
        }
    }

    private fun sendSppCommand(input: InputStream, output: OutputStream, cmd: String): String {
        while (input.available() > 0) input.read()
        output.write("$cmd\r".toByteArray(Charsets.US_ASCII))
        output.flush()

        val sb = StringBuilder()
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < 950) {
            if (input.available() > 0) {
                val b = input.read()
                if (b == -1) break
                val ch = b.toChar()
                if (ch == '>') break
                sb.append(ch)
            } else {
                Thread.sleep(15)
            }
        }
        return sb.toString().trim()
    }

    @Suppress("MissingPermission")
    private suspend fun runBleGattScanAndSession(adapter: BluetoothAdapter, savedMac: String): Boolean {
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            emitState(currentState.copy(connected = false, transport = "ble-unsupported", lastError = "Escáner BLE no disponible en este chip"))
            return false
        }

        val vgateParcel = ParcelUuid(VGATE_SVC_UUID)
        val ffe0Parcel = ParcelUuid(FFE0_SVC_UUID)
        val fff0Parcel = ParcelUuid(FFF0_SVC_UUID)

        data class BleCand(val device: BluetoothDevice, val name: String, val score: Int)
        val candidates = ConcurrentHashMap<String, BleCand>()
        val instantPick = CompletableDeferred<BleCand>()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                val dev = result?.device ?: return
                val addr = dev.address ?: return
                val recName = result.scanRecord?.deviceName?.trim()
                val devName = if (!recName.isNullOrEmpty()) recName else (try { dev.name?.trim() } catch (_: Throwable) { null } ?: "")
                val uuids = result.scanRecord?.serviceUuids
                val hasKnownUuid = uuids != null && (
                    uuids.contains(vgateParcel) ||
                        uuids.contains(ffe0Parcel) ||
                        uuids.contains(fff0Parcel)
                    )
                val isObd = hasKnownUuid || matchesObdDeviceName(devName) || (savedMac.isNotEmpty() && addr.equals(savedMac, ignoreCase = true))
                if (!isObd) return

                var score = 10
                if (savedMac.isNotEmpty() && addr.equals(savedMac, ignoreCase = true)) score += 100
                if (isLikelyBleObdName(devName)) score += 55
                if (hasKnownUuid) score += 45
                if (devName.uppercase(Locale.US).contains("ANDROID-VLINK")) score -= 20

                val label = devName.ifEmpty { "IOS-Vlink BLE" }
                val cand = BleCand(dev, label, score)
                val prev = candidates[addr]
                if (prev == null || cand.score > prev.score) {
                    candidates[addr] = cand
                }
                if (score >= 55 && !instantPick.isCompleted) {
                    instantPick.complete(cand)
                }
            }
        }

        // Use SCAN_MODE_LOW_POWER (10% duty) while A2DP music is active to prevent MT6625L audio dropouts
        val audioBusy = isAudioStreaming()
        val scanMode = if (audioBusy) ScanSettings.SCAN_MODE_LOW_POWER else ScanSettings.SCAN_MODE_BALANCED
        val settings = ScanSettings.Builder()
            .setScanMode(scanMode)
            .build()

        scanner.startScan(null, settings, callback)
        withTimeoutOrNull(if (audioBusy) 1800 else 3400) { instantPick.await() }
        try { scanner.stopScan(callback) } catch (_: Throwable) {}

        val ranked = candidates.values.sortedByDescending { it.score }
        if (ranked.isEmpty()) {
            val hint = if (!isLocationEnabled()) "Activa Ubicación en Android para detectar BLE" else ""
            emitState(currentState.copy(connected = false, transport = "ble-idle", lastError = hint))
            return false
        }

        for (cand in ranked.take(3)) {
            if (!isRunning.get() || scanPaused.get()) return false
            if (connectAndRunBleGatt(cand.device, cand.name)) {
                return true
            }
        }
        return false
    }

    @Suppress("MissingPermission")
    private suspend fun connectAndRunBleGatt(targetDevice: BluetoothDevice, devName: String): Boolean {
        for (attempt in 1..2) {
            if (!isRunning.get() || scanPaused.get()) return false
            emitState(
                currentState.copy(
                    connected = false,
                    transport = "connecting-ble",
                    deviceName = devName,
                    lastError = if (attempt == 1) "Conectando BLE GATT a $devName..." else "Reintentando BLE GATT ($devName)..."
                )
            )
            val connectedReady = CompletableDeferred<Boolean>()
            val servicesTrigger = CompletableDeferred<BluetoothGatt?>()
            var lastGattStatus = 0
            gattReady.set(false)
            gattWriteChar = null

            val gattCallback = object : BluetoothGattCallback() {
                override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                    lastGattStatus = status
                    if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                        Log.d(TAG, "BLE GATT connected to $devName")
                        if (!servicesTrigger.isCompleted) servicesTrigger.complete(gatt)
                    } else {
                        gattReady.set(false)
                        if (!servicesTrigger.isCompleted) servicesTrigger.complete(null)
                        if (!connectedReady.isCompleted) connectedReady.complete(false)
                        pendingGattCmd?.complete("")
                    }
                }

                override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        if (!connectedReady.isCompleted) connectedReady.complete(false)
                        return
                    }
                    when (configureGattCharacteristics(gatt)) {
                        2 -> {
                            gattReady.set(true)
                            if (!connectedReady.isCompleted) connectedReady.complete(true)
                        }
                        0 -> {
                            if (!connectedReady.isCompleted) connectedReady.complete(false)
                        }
                    }
                }

                override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                    val ok = (status == BluetoothGatt.GATT_SUCCESS)
                    gattReady.set(ok)
                    if (!connectedReady.isCompleted) connectedReady.complete(ok)
                }

                @Deprecated("Deprecated in Java")
                override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                    val chunk = characteristic.value?.toString(Charsets.US_ASCII) ?: return
                    synchronized(gattBuffer) {
                        gattBuffer.append(chunk)
                        val endIdx = gattBuffer.indexOf(">")
                        if (endIdx >= 0) {
                            val resp = gattBuffer.substring(0, endIdx).trim()
                            gattBuffer.clear()
                            pendingGattCmd?.complete(resp)
                        }
                    }
                }
            }

            val gatt = try {
                targetDevice.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            } catch (e: Throwable) {
                Log.w(TAG, "connectGatt error: ${e.message}")
                null
            }
            if (gatt == null) return false
            activeGatt = gatt

            try {
                val connectedGatt = withTimeoutOrNull(6500) { servicesTrigger.await() }
                if (connectedGatt != null) {
                    delay(280)
                    connectedGatt.discoverServices()
                }

                val ready = if (connectedGatt != null) {
                    withTimeoutOrNull(6500) { connectedReady.await() } ?: false
                } else {
                    false
                }

                if (ready && gattWriteChar != null) {
                    // Request LOW_POWER BLE interval (100-125ms) so MT6625L radio prioritizes A2DP music packets
                    try {
                        gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER)
                    } catch (_: Throwable) {}
                    delay(260)
                    initializeAndPollElm327(devName, "ble-gatt") { cmd ->
                        sendGattCommand(gatt, cmd)
                    }
                    return true
                } else {
                    Log.d(TAG, "BLE GATT attempt $attempt failed on $devName (status=$lastGattStatus)")
                    if (attempt == 1 && (lastGattStatus == 133 || lastGattStatus == 8 || lastGattStatus == 0)) {
                        closeGatt()
                        delay(500)
                        continue
                    }
                    emitState(
                        currentState.copy(
                            connected = false,
                            transport = "ble-retry",
                            deviceName = devName,
                            lastError = "BLE GATT sin respuesta (code $lastGattStatus)"
                        )
                    )
                    return false
                }
            } finally {
                closeGatt()
            }
        }
        return false
    }

    @Suppress("MissingPermission", "DEPRECATION")
    private fun configureGattCharacteristics(gatt: BluetoothGatt): Int {
        val candidates = listOf(
            Triple(VGATE_SVC_UUID, VGATE_NOTIFY_UUID, VGATE_WRITE_UUID),
            Triple(FFE0_SVC_UUID, FFE1_CHAR_UUID, FFE1_CHAR_UUID),
            Triple(FFF0_SVC_UUID, FFF1_NOTIFY_UUID, FFF2_WRITE_UUID),
            Triple(NUS_SVC_UUID, NUS_NOTIFY_UUID, NUS_WRITE_UUID),
            Triple(ISSC_SVC_UUID, ISSC_NOTIFY_UUID, ISSC_WRITE_UUID)
        )
        var notifyChar: BluetoothGattCharacteristic? = null
        var writeChar: BluetoothGattCharacteristic? = null

        for ((svcId, nId, wId) in candidates) {
            val svc = gatt.getService(svcId) ?: continue
            val n = svc.getCharacteristic(nId)
            val w = svc.getCharacteristic(wId)
            if (n != null && w != null) {
                notifyChar = n
                writeChar = w
                break
            }
        }

        if (notifyChar == null || writeChar == null) {
            for (svc in gatt.services ?: emptyList()) {
                val svcStr = svc.uuid.toString().lowercase(Locale.ROOT)
                if (GENERIC_SKIP_SERVICES.contains(svcStr)) continue
                var foundN: BluetoothGattCharacteristic? = null
                var foundW: BluetoothGattCharacteristic? = null
                for (ch in svc.characteristics ?: emptyList()) {
                    val p = ch.properties
                    val canNotify = (p and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0
                    val canWrite = (p and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0
                    if (canNotify && foundN == null) foundN = ch
                    if (canWrite && foundW == null) foundW = ch
                }
                if (foundN != null && foundW != null) {
                    notifyChar = foundN
                    writeChar = foundW
                    break
                }
            }
        }

        if (notifyChar == null || writeChar == null) return 0

        gattWriteChar = writeChar
        gatt.setCharacteristicNotification(notifyChar, true)
        val cccd = notifyChar.getDescriptor(CCCD_UUID)
        if (cccd != null) {
            val hasNotify = (notifyChar.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
            cccd.value = if (hasNotify) {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            } else {
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            }
            return if (gatt.writeDescriptor(cccd)) 1 else 0
        }
        return 2
    }

    @Suppress("MissingPermission", "DEPRECATION")
    private suspend fun sendGattCommand(gatt: BluetoothGatt, cmd: String): String {
        val ch = gattWriteChar ?: return ""
        if (!gattReady.get()) return ""

        val deferred = CompletableDeferred<String>()
        synchronized(gattBuffer) { gattBuffer.clear() }
        pendingGattCmd = deferred

        val bytes = "$cmd\r".toByteArray(Charsets.US_ASCII)
        val hasNoResp = (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        ch.writeType = if (hasNoResp) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        ch.value = bytes
        if (!gatt.writeCharacteristic(ch)) {
            pendingGattCmd = null
            return ""
        }
        val res = withTimeoutOrNull(1300) { deferred.await() } ?: ""
        pendingGattCmd = null
        // Give shared MT6625L radio generous breather while A2DP music plays so audio packets never drop
        delay(if (isAudioStreaming()) 85L else 30L)
        return res
    }

    private fun isPidUnsupported(raw: String): Boolean {
        return raw.contains("NO DATA", ignoreCase = true) || raw.contains("?", ignoreCase = true)
    }

    private suspend fun initializeAndPollElm327(
        devName: String,
        transport: String,
        sendCmd: suspend (String) -> String
    ) {
        val initGap = if (isAudioStreaming()) 130L else 60L
        sendCmd("ATZ")
        delay(380)
        sendCmd("ATE0"); delay(initGap)
        sendCmd("ATL0"); delay(initGap)
        sendCmd("ATS0"); delay(initGap)
        sendCmd("ATST32"); delay(initGap)
        sendCmd("ATSP0"); delay(initGap)

        var voltage = parseVoltage(sendCmd("ATRV"))
        delay(initGap)
        var rpm = 0
        var coolantC = -99
        var obdSpeed = 0
        var hasFreshSpeed = false
        var loadPct = -1
        var throttlePct = -1
        var mapKpa = -1
        var intakeTempC = -99
        var timingDeg = Double.NaN
        var stftPct = Double.NaN
        var fuelLevelPct = -1
        var milOn = false
        var dtcCount = 0
        var kmL = -1.0
        var iatK = 298.0

        // Auto-probed PID availability flags (avoids wasting polling cycles on unsupported PIDs)
        var hasMafPid = true
        var hasThrottlePid = true
        var hasMapPid = true
        var hasTimingPid = true
        var hasStftPid = true
        var hasFuelPid = true
        var hasCtrlVoltPid = true
        var emptyCycles = 0
        var speedMissCycles = 0

        // Initial check of MIL / DTC count (PID 0101)
        val initMil = parseMilAndDtcCount(sendCmd("0101"))
        if (initMil != null) {
            milOn = initMil.first
            dtcCount = initMil.second
        }

        emitState(
            ObdState(
                rpm = rpm,
                coolantTempC = coolantC,
                speedKmh = obdSpeed,
                batteryVoltage = voltage,
                engineLoadPct = loadPct,
                consumptionKmL = kmL,
                throttlePct = throttlePct,
                mapKpa = mapKpa,
                intakeTempC = intakeTempC,
                timingAdvanceDeg = timingDeg,
                stftPct = stftPct,
                fuelLevelPct = fuelLevelPct,
                milOn = milOn,
                dtcCount = dtcCount,
                hasFreshSpeed = hasFreshSpeed,
                connected = true,
                transport = transport,
                deviceName = devName
            )
        )

        var tick = 0
        while (isRunning.get() && System.currentTimeMillis() >= pausedUntilMs && (transport != "ble-gatt" || gattReady.get())) {
            // Process on-demand Check Engine DTC scan/clear requests cleanly on the same ELM327 channel
            val scanReq = pendingDtcScanReq
            if (scanReq != null) {
                pendingDtcScanReq = null
                try {
                    val m01 = parseMilAndDtcCount(sendCmd("0101"))
                    if (m01 != null) {
                        milOn = m01.first
                        dtcCount = m01.second
                    }
                    val stored = parseDtcResponse(sendCmd("03"), "43")
                    val pending = parseDtcResponse(sendCmd("07"), "47")
                    val storedArr = JSONArray()
                    stored.forEach { c ->
                        storedArr.put(JSONObject().put("code", c).put("desc", describeDtcEs(c)))
                    }
                    val pendingArr = JSONArray()
                    pending.forEach { c ->
                        pendingArr.put(JSONObject().put("code", c).put("desc", describeDtcEs(c)))
                    }
                    if (stored.size > dtcCount) dtcCount = stored.size
                    scanReq.complete(JSONObject().apply {
                        put("ok", true)
                        put("milOn", milOn || stored.isNotEmpty())
                        put("dtcCount", dtcCount)
                        put("stored", storedArr)
                        put("pending", pendingArr)
                    })
                } catch (e: Throwable) {
                    scanReq.complete(JSONObject().put("ok", false).put("error", e.message ?: "Error leyendo DTC"))
                }
            }

            val clearReq = pendingDtcClearReq
            if (clearReq != null) {
                pendingDtcClearReq = null
                try {
                    val resp = sendCmd("04")
                    delay(350)
                    val m01 = parseMilAndDtcCount(sendCmd("0101"))
                    if (m01 != null) {
                        milOn = m01.first
                        dtcCount = m01.second
                    } else {
                        milOn = false
                        dtcCount = 0
                    }
                    val ok = resp.contains("44", ignoreCase = true) || !resp.contains("ERROR", ignoreCase = true)
                    clearReq.complete(JSONObject().apply {
                        put("ok", ok)
                        put("milOn", milOn)
                        put("dtcCount", dtcCount)
                    })
                } catch (e: Throwable) {
                    clearReq.complete(JSONObject().put("ok", false).put("error", e.message ?: "Error borrando DTC"))
                }
            }

            // FAST LOOP (A2DP-friendly radio cadence): RPM (010C), Speed (010D), alternating Throttle (0111)
            val rpmHex = sendCmd("010C")
            val parsedRpm = parseRpm(rpmHex)
            if (parsedRpm >= 0) {
                rpm = parsedRpm
                emptyCycles = 0
            } else {
                emptyCycles++
            }

            val spdHex = sendCmd("010D")
            val parsedSpd = parseSingleBytePid(spdHex, "410D")
            if (parsedSpd >= 0) {
                obdSpeed = parsedSpd
                hasFreshSpeed = true
                speedMissCycles = 0
            } else {
                speedMissCycles++
                if (speedMissCycles >= 4) {
                    // Prevent stale 3 km/h ghost speed if 010D stops answering while idling
                    if (rpm <= 950 && obdSpeed <= 6) obdSpeed = 0
                    hasFreshSpeed = false
                }
            }

            val audioBusy = isAudioStreaming()
            if (hasThrottlePid && tick % (if (audioBusy) 4 else 2) == 0) {
                val thrHex = sendCmd("0111")
                val rawThr = parseSingleBytePid(thrHex, "4111")
                if (rawThr >= 0) {
                    throttlePct = ((rawThr * 100.0) / 255.0).toInt().coerceIn(0, 100)
                } else if (isPidUnsupported(thrHex)) {
                    hasThrottlePid = false
                }
            }

            // STAGGERED MEDIUM/SLOW LOOP (halved cadence while A2DP music plays to keep radio clean)
            val runSlowPid = !audioBusy || (tick % 2 == 0)
            val slowSlot = if (audioBusy) ((tick / 2) % 8) else (tick % 8)
            if (runSlowPid) when (slowSlot) {
                0 -> {
                    val tempHex = sendCmd("0105")
                    val parsedTemp = parseCoolantTemp(tempHex)
                    if (parsedTemp > -90) coolantC = parsedTemp
                }
                1 -> {
                    val loadHex = sendCmd("0104")
                    val parsedLoad = parseSingleBytePid(loadHex, "4104")
                    if (parsedLoad >= 0) loadPct = ((parsedLoad * 100.0) / 255.0).toInt().coerceIn(0, 100)
                }
                2 -> {
                    if (hasMapPid) {
                        val mapHex = sendCmd("010B")
                        val mVal = parseSingleBytePid(mapHex, "410B")
                        if (mVal > 0) mapKpa = mVal
                        else if (isPidUnsupported(mapHex)) hasMapPid = false
                    }
                }
                3 -> {
                    if (hasTimingPid) {
                        val timHex = sendCmd("010E")
                        val rawTim = parseSingleBytePid(timHex, "410E")
                        if (rawTim >= 0) timingDeg = (rawTim / 2.0) - 64.0
                        else if (isPidUnsupported(timHex)) hasTimingPid = false
                    }
                }
                4 -> {
                    if (hasStftPid) {
                        val stftHex = sendCmd("0106")
                        val rawStft = parseSingleBytePid(stftHex, "4106")
                        if (rawStft >= 0) stftPct = ((rawStft - 128) * 100.0) / 128.0
                        else if (isPidUnsupported(stftHex)) hasStftPid = false
                    }
                }
                5 -> {
                    val v = parseVoltage(sendCmd("ATRV"))
                    if (v > 5.0) {
                        voltage = v
                    } else if (hasCtrlVoltPid) {
                        val cvHex = sendCmd("0142")
                        val cvRaw = parseTwoBytePid(cvHex, "4142")
                        if (cvRaw > 5000) voltage = cvRaw / 1000.0
                        else if (isPidUnsupported(cvHex)) hasCtrlVoltPid = false
                    }
                }
                6 -> {
                    val iatHex = sendCmd("010F")
                    val iatRaw = parseSingleBytePid(iatHex, "410F")
                    if (iatRaw >= 0) {
                        intakeTempC = iatRaw - 40
                        iatK = (intakeTempC + 273.15).coerceIn(240.0, 360.0)
                    }
                }
                7 -> {
                    if (hasFuelPid && tick % 16 == 7) {
                        val fuelHex = sendCmd("012F")
                        val rawFuel = parseSingleBytePid(fuelHex, "412F")
                        if (rawFuel >= 0) fuelLevelPct = ((rawFuel * 100.0) / 255.0).toInt().coerceIn(0, 100)
                        else if (isPidUnsupported(fuelHex)) hasFuelPid = false
                    } else if (tick % 16 == 15) {
                        val m01 = parseMilAndDtcCount(sendCmd("0101"))
                        if (m01 != null) {
                            milOn = m01.first
                            dtcCount = m01.second
                        }
                    }
                }
            }

            // Fuel economy: Prefer physical MAF (0110) only every 4 ticks, fallback to Speed-Density MAP+IAT
            var instantMafGps = -1.0
            if (hasMafPid && tick % 4 == 1) {
                val mafHex = sendCmd("0110")
                val m = parseTwoBytePid(mafHex, "4110")
                if (m >= 0) {
                    instantMafGps = m / 100.0
                } else if (isPidUnsupported(mafHex)) {
                    hasMafPid = false
                }
            }
            if (!hasMafPid && rpm > 350 && mapKpa > 10) {
                val imap = (rpm * mapKpa) / (iatK * 2.0)
                instantMafGps = (imap / 60.0) * 0.84 * 1.389 * 28.97 / 8.314
            }

            if (instantMafGps > 0.2 && obdSpeed > 3) {
                val litersPerHour = (instantMafGps / 14.7) * 3600.0 / 740.0
                if (litersPerHour > 0.05) {
                    val instantKmL = (obdSpeed / litersPerHour).coerceIn(2.0, 38.0)
                    kmL = if (kmL > 0.0) (kmL * 0.72 + instantKmL * 0.28) else instantKmL
                }
            }

            // Tolerate brief ECU pauses without tearing down BLE GATT mid-song (avoids 3-6s reconnect paging)
            if (emptyCycles >= 14 && parseVoltage(sendCmd("ATRV")) < 0) {
                break
            }

            emitState(
                ObdState(
                    rpm = rpm,
                    coolantTempC = coolantC,
                    speedKmh = obdSpeed,
                    batteryVoltage = voltage,
                    engineLoadPct = loadPct,
                    consumptionKmL = kmL,
                    throttlePct = throttlePct,
                    mapKpa = mapKpa,
                    intakeTempC = intakeTempC,
                    timingAdvanceDeg = timingDeg,
                    stftPct = stftPct,
                    fuelLevelPct = fuelLevelPct,
                    milOn = milOn,
                    dtcCount = dtcCount,
                    hasFreshSpeed = hasFreshSpeed,
                    connected = true,
                    transport = transport,
                    deviceName = devName
                )
            )
            tick++
            if (audioBusy) {
                delay(780)
            } else {
                delay(340)
            }
        }
    }

    private fun extractPidBytes(raw: String, header: String): List<Int>? {
        val clean = raw.uppercase(Locale.US)
            .replace("\r", "")
            .replace("\n", "")
            .replace(" ", "")
        val idx = clean.indexOf(header)
        if (idx < 0) return null
        val tail = clean.substring(idx + header.length)
        val out = mutableListOf<Int>()
        var i = 0
        while (i + 1 < tail.length && out.size < 4) {
            val byteStr = tail.substring(i, i + 2)
            val v = byteStr.toIntOrNull(16) ?: break
            out.add(v)
            i += 2
        }
        return if (out.isNotEmpty()) out else null
    }

    private fun parseMilAndDtcCount(raw: String): Pair<Boolean, Int>? {
        val b = extractPidBytes(raw, "4101") ?: return null
        val mil = (b[0] and 0x80) != 0
        val count = b[0] and 0x7F
        return mil to count
    }

    private fun parseRpm(raw: String): Int {
        val b = extractPidBytes(raw, "410C") ?: return -1
        if (b.size < 2) return -1
        return ((b[0] * 256) + b[1]) / 4
    }

    private fun parseCoolantTemp(raw: String): Int {
        val b = extractPidBytes(raw, "4105") ?: return -99
        return b[0] - 40
    }

    private fun parseSingleBytePid(raw: String, header: String): Int {
        val b = extractPidBytes(raw, header) ?: return -1
        return b[0]
    }

    private fun parseTwoBytePid(raw: String, header: String): Int {
        val b = extractPidBytes(raw, header) ?: return -1
        if (b.size < 2) return -1
        return (b[0] * 256) + b[1]
    }

    private fun parseVoltage(raw: String): Double {
        val match = Regex("([0-9]+\\.?[0-9]*)").find(raw) ?: return -1.0
        val v = match.groupValues[1].toDoubleOrNull() ?: return -1.0
        return if (v in 5.0..18.5) v else -1.0
    }

    private fun closeSpp() {
        try { sppSocket?.close() } catch (_: Throwable) {}
        sppSocket = null
    }

    @Suppress("MissingPermission")
    private fun closeGatt() {
        gattReady.set(false)
        pendingGattCmd?.cancel()
        pendingGattCmd = null
        try { activeGatt?.disconnect() } catch (_: Throwable) {}
        try { activeGatt?.close() } catch (_: Throwable) {}
        activeGatt = null
        gattWriteChar = null
    }
}

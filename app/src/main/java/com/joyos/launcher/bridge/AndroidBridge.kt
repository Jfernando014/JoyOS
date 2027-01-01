package com.joyos.launcher.bridge

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.hardware.usb.UsbManager
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.media.ToneGenerator
import android.media.audiofx.AudioEffect
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.provider.Settings
import android.telecom.TelecomManager
import android.util.Base64
import android.util.Log
import android.view.KeyEvent
import android.webkit.JavascriptInterface
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.joyos.launcher.services.GpsData
import com.joyos.launcher.services.JoyAudioDspEngine
import com.joyos.launcher.services.JoyHardwareOptimizer
import com.joyos.launcher.services.JoyMediaArtworkHelper
import com.joyos.launcher.services.JoyMediaNotificationListener
import com.joyos.launcher.services.ObdState
import com.joyos.launcher.services.OtaUpdateManager
import com.joyos.launcher.services.PhoneTelemetryServer
import com.joyos.launcher.services.TpmsState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Native bridge interface between JoyOS WebView UI and Android automotive subsystem.
 * Accessible from JavaScript as `window.AndroidBridge`.
 */
class AndroidBridge(
    private val context: Context,
    private val dspEngine: JoyAudioDspEngine? = null,
    private val otaManager: OtaUpdateManager? = null,
    private val hardwareOptimizer: JoyHardwareOptimizer? = null,
    private val getGpsData: (() -> GpsData)? = null,
    private val getObdState: (() -> ObdState)? = null,
    private val getTpmsState: (() -> TpmsState)? = null,
    private val onSetAlertThresholds: ((Int, Int) -> Unit)? = null,
    private val onReconnectHardware: (() -> Unit)? = null,
    private val onSetGpsSource: ((String) -> Unit)? = null,
    private val onResetTrip: (() -> Unit)? = null,
    private val onSetScreenTimeout: ((String) -> Unit)? = null,
    private val onRequestPermissions: (() -> Unit)? = null,
    private val onClearWebCache: (() -> Unit)? = null,
    private val onGetMapTileCacheStats: (() -> String)? = null,
    private val onClearMapTileCache: (() -> String)? = null,
    private val onResetWebViewZoom: (() -> Unit)? = null,
    private val onReloadUi: (() -> Unit)? = null,
    private val onEvaluateJs: ((String) -> Unit)? = null,
    private val onMediaTransportAction: ((String) -> Boolean)? = null,
    private val onSeekMediaPosition: ((Long) -> Boolean)? = null,
    private val onConnectBluetoothDevice: ((String) -> Boolean)? = null,
    private val onDisconnectBluetoothDevice: ((String) -> Boolean)? = null,
    private val onSwitchProfileBluetooth: ((String) -> String)? = null,
    private val onFocusBtAudioSink: (() -> Unit)? = null,
    private val onEnsureOemBtRouted: ((Boolean) -> Boolean)? = null,
    private val onNotifyRadioOpened: (() -> Unit)? = null,
    private val onSyncBtMusicNow: (() -> Unit)? = null,
    private val onStartObdBtScan: (() -> String)? = null,
    private val onStopObdBtScan: (() -> Unit)? = null,
    private val onConnectObdDevice: ((String, String, String, String) -> String)? = null,
    private val onForgetObdDevice: (() -> Unit)? = null,
    private val onGetObdSetupStatus: (() -> String)? = null,
    private val onScanObdDtcsAsync: (() -> Unit)? = null,
    private val onClearObdDtcsAsync: (() -> Unit)? = null,
    private val onRunObdHealthCheckupAsync: (() -> Unit)? = null,
    private val onPairBluetoothDevice: ((String, String) -> Boolean)? = null,
    private val onResetBluetoothStack: (() -> String)? = null,
    private val onRecoverBtAudio: (() -> String)? = null,
    private val isHardwareRadioSupportedFn: (() -> Boolean)? = null,
    private val onActivateHardwareRadio: ((Double) -> String)? = null,
    private val onStopHardwareRadio: (() -> Boolean)? = null,
    private val onTuneHardwareRadio: ((Double) -> Boolean)? = null,
    private val onSeekHardwareRadio: ((Int) -> Boolean)? = null,
    private val onSetHardwareRadioMute: ((Boolean) -> Boolean)? = null,
    private val onGetHardwareRadioStatus: (() -> String)? = null,
    private val getPhoneTelemetrySnapshot: ((Boolean) -> PhoneTelemetryServer.Snapshot)? = null,
    private val isPhoneTelemetryServerRunning: (() -> Boolean)? = null,
    private val onAnswerCallAction: (() -> Boolean)? = null,
    private val onEndCallAction: (() -> Boolean)? = null,
    private val onDialCallAction: ((String) -> Boolean)? = null,
    private val onStartVoiceNav: (() -> String)? = null,
    private val onStopVoiceNav: (() -> Boolean)? = null
) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    private val packageManager: PackageManager = context.packageManager
    private val bluetoothAdapter: BluetoothAdapter? by lazy {
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        bm?.adapter ?: BluetoothAdapter.getDefaultAdapter()
    }
    private val wifiManager: WifiManager? by lazy {
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    }

    private fun isInternetOnline(): Boolean {
        return try {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Throwable) {
            false
        }
    }

    @Volatile private var hfpBatteryPct: Int = -1
    @Volatile private var hfpSignalBars: Int = -1
    @Volatile private var hfpActiveName: String = ""
    @Volatile private var hfpActiveAddress: String = ""
    @Volatile private var hfpA2dpConnected: Boolean = false
    @Volatile private var hfpClientConnected: Boolean = false

    fun updateBluetoothTelemetry(
        battery: Int? = null,
        signal: Int? = null,
        deviceName: String? = null,
        deviceAddress: String? = null,
        a2dp: Boolean? = null,
        hfp: Boolean? = null,
        forceClear: Boolean = false
    ) {
        if (a2dp != null) hfpA2dpConnected = a2dp
        if (hfp != null) hfpClientConnected = hfp
        val stillConnected = hfpA2dpConnected || hfpClientConnected
        if (battery != null) {
            if (battery >= 0) {
                hfpBatteryPct = battery.coerceIn(0, 100)
            } else if (forceClear || !stillConnected) {
                hfpBatteryPct = -1
            }
        }
        if (signal != null) {
            if (signal >= 0) {
                hfpSignalBars = signal.coerceIn(0, 4)
            } else if (forceClear || !stillConnected) {
                hfpSignalBars = -1
            }
        }
        if (deviceName != null) hfpActiveName = deviceName
        if (deviceAddress != null) hfpActiveAddress = deviceAddress
    }

    private fun isHotspotActive(): Boolean {
        return try {
            val wm = wifiManager ?: return false
            val enabledByBool = try {
                val m = wm.javaClass.getDeclaredMethod("isWifiApEnabled")
                m.isAccessible = true
                (m.invoke(wm) as? Boolean) == true
            } catch (_: Throwable) {
                false
            }
            if (enabledByBool) return true
            try {
                val mState = wm.javaClass.getDeclaredMethod("getWifiApState")
                mState.isAccessible = true
                val apState = mState.invoke(wm) as? Int ?: -1
                apState == 13 || apState == 3 // WIFI_AP_STATE_ENABLED (13 on modern, 3 on legacy)
            } catch (_: Throwable) {
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Attempts direct SoftAP Hotspot toggle via reflection (works on Android 8.1/head units when allowed),
     * falling back cleanly to Android's native Tethering/Hotspot settings if the OS restricts background toggles.
     */
    @JavascriptInterface
    fun setHotspotEnabled(enabled: Boolean): String {
        val result = JSONObject()
        var directOk = false
        try {
            val wm = wifiManager
            if (wm != null) {
                if (enabled && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    try {
                        @Suppress("DEPRECATION")
                        if (wm.isWifiEnabled) wm.isWifiEnabled = false
                    } catch (_: Throwable) {}
                }
                val apMethod = wm.javaClass.methods.firstOrNull {
                    it.name == "setWifiApEnabled" && it.parameterTypes.size == 2
                }
                if (apMethod != null) {
                    apMethod.isAccessible = true
                    directOk = (apMethod.invoke(wm, null, enabled) as? Boolean) == true
                }
            }
        } catch (e: Throwable) {
            Log.d("AndroidBridge", "Direct setWifiApEnabled blocked by OS policy: ${e.message}")
            directOk = false
        }

        val currentActive = isHotspotActive()
        if (directOk) {
            result.put("ok", true)
            result.put("active", enabled)
            result.put("openedSettings", false)
            result.put("message", if (enabled) "Zona Wi-Fi activada" else "Zona Wi-Fi desactivada")
            return result.toString()
        }

        val opened = openHotspotSettings()
        result.put("ok", false)
        result.put("active", currentActive)
        result.put("openedSettings", opened)
        result.put("message", "Confirma el interruptor en Ajustes de Zona Wi-Fi de Android")
        return result.toString()
    }

    private fun formatIpv4(ipInt: Int): String {
        if (ipInt == 0) return ""
        return String.format(
            Locale.US,
            "%d.%d.%d.%d",
            ipInt and 0xff,
            (ipInt shr 8) and 0xff,
            (ipInt shr 16) and 0xff,
            (ipInt shr 24) and 0xff
        )
    }

    private fun isWifiConnectedNow(): Boolean {
        return try {
            val enabled = wifiManager?.isWifiEnabled ?: false
            if (!enabled) return false
            @Suppress("DEPRECATION")
            val info = wifiManager?.connectionInfo ?: return false
            info.networkId != -1 && info.ipAddress != 0
        } catch (_: Throwable) {
            false
        }
    }

    private fun getCurrentWifiIpv4(): String {
        return try {
            @Suppress("DEPRECATION")
            val info = wifiManager?.connectionInfo ?: return ""
            if (info.networkId == -1 || info.ipAddress == 0) "" else formatIpv4(info.ipAddress)
        } catch (_: Throwable) {
            ""
        }
    }

    /**
     * Returns live HTTP & UDP Broadcast endpoint configuration for exact 1% phone battery & charging telemetry.
     */
    @JavascriptInterface
    fun getPhoneTelemetryEndpointInfo(): String {
        return try {
            val wifiConn = isWifiConnectedNow()
            val ip = getCurrentWifiIpv4()
            val snap = getPhoneTelemetrySnapshot?.invoke(wifiConn)
            val port = PhoneTelemetryServer.DEFAULT_PORT
            val baseHost = if (ip.isNotEmpty()) ip else "192.168.43.xxx"
            JSONObject().apply {
                put("running", isPhoneTelemetryServerRunning?.invoke() == true)
                put("wifiConnected", wifiConn)
                put("ip", ip)
                put("port", port)
                put("httpUrl", "http://$baseHost:$port/phone?batt=75&charging=1")
                put("macrodroidUrl", "http://$baseHost:$port/phone?batt=[battery]&charging=[power]")
                put("udpTarget", "255.255.255.255:$port")
                put("udpPayload", "JOYOS:[battery]:[power]")
                put("exact", snap?.exact == true)
                put("battery", snap?.battery ?: -1)
                put("charging", snap?.charging == true)
                put("source", snap?.source ?: "none")
                put("ageSec", snap?.ageSec ?: -1)
            }.toString()
        } catch (_: Throwable) {
            "{\"running\":false,\"wifiConnected\":false,\"ip\":\"\",\"port\":8765,\"exact\":false,\"battery\":-1,\"charging\":false,\"source\":\"none\",\"ageSec\":-1}"
        }
    }

    /**
     * Returns real connected Wi-Fi SSID, signal RSSI, link speed, local IPv4, internet reachability, and Hotspot state.
     */
    @JavascriptInterface
    fun getWifiStatus(): String {
        return try {
            val enabled = wifiManager?.isWifiEnabled ?: false
            @Suppress("DEPRECATION")
            val info = wifiManager?.connectionInfo
            val ssid = if (info != null && info.networkId != -1 && !info.ssid.isNullOrBlank()) {
                val clean = info.ssid.replace("\"", "").trim()
                if (clean == "<unknown ssid>" || clean.isEmpty()) "Wi-Fi Conectado" else clean
            } else {
                "Desconectado"
            }
            @Suppress("DEPRECATION")
            val ipStr = if (info != null && ssid != "Desconectado") formatIpv4(info.ipAddress) else ""
            val rssi = if (info != null && ssid != "Desconectado") info.rssi else -127
            val linkMbps = if (info != null && ssid != "Desconectado") info.linkSpeed else 0

            val json = JSONObject()
            json.put("enabled", enabled)
            json.put("connected", ssid != "Desconectado")
            json.put("ssid", ssid)
            json.put("ip", ipStr)
            json.put("rssi", rssi)
            json.put("linkSpeed", linkMbps)
            json.put("internet", isInternetOnline())
            json.put("hotspot", isHotspotActive())
            json.toString()
        } catch (_: Throwable) {
            "{\"enabled\":false,\"connected\":false,\"ssid\":\"Desconectado\",\"ip\":\"\",\"rssi\":-127,\"linkSpeed\":0,\"internet\":false,\"hotspot\":false}"
        }
    }

    /**
     * Enables or disables Wi-Fi directly on Android <= 9 (AC8227L Oreo) or launches Android Wi-Fi Panel on 10+.
     */
    @JavascriptInterface
    fun setWifiEnabled(enabled: Boolean): Boolean {
        return try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                @Suppress("DEPRECATION")
                wifiManager?.setWifiEnabled(enabled) ?: false
            } else {
                val intent = Intent(Settings.Panel.ACTION_WIFI).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                true
            }
        } catch (_: Throwable) {
            openWifiSettings()
        }
    }

    private fun isObdName(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        return name.contains("OBD", true) || name.contains("ELM", true) ||
            name.contains("VGATE", true) || name.contains("VLINK", true) ||
            name.contains("V-LINK", true) || name.contains("ICAR", true)
    }

    /**
     * Checks if a BluetoothDevice currently has an active ACL/profile connection without relying
     * on async ProfileProxy setup (supported across Android 8.1+ AC8227L and API 34).
     */
    private fun isBtDeviceActivelyConnected(dev: BluetoothDevice): Boolean {
        return try {
            val m = dev.javaClass.getMethod("isConnected")
            (m.invoke(dev) as? Boolean) == true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Reads genuine Bluetooth HFP/AT battery level (`getBatteryLevel()` on API 27+/reflection);
     * returns -1 when unavailable instead of inventing a fake 100%.
     */
    private fun getBtDeviceBatteryLevel(dev: BluetoothDevice): Int {
        return try {
            val m = dev.javaClass.getMethod("getBatteryLevel")
            val v = (m.invoke(dev) as? Int) ?: -1
            if (v in 0..100) v else -1
        } catch (_: Throwable) {
            -1
        }
    }

    /**
     * Returns real active Bluetooth connection state, connected phone vs OBD2 distinction,
     * and genuine HFP battery / cellular signal telemetry (-1 when unavailable).
     */
    @JavascriptInterface
    @SuppressLint("MissingPermission")
    fun getBluetoothStatus(): String {
        return try {
            val wifiConn = isWifiConnectedNow()
            val exactSnap = try { getPhoneTelemetrySnapshot?.invoke(wifiConn) } catch (_: Throwable) { null }
            val hasExactWifi = exactSnap != null && exactSnap.exact && exactSnap.battery in 0..100

            val adapter = bluetoothAdapter
            val enabled = adapter?.isEnabled ?: false
            if (!enabled || adapter == null) {
                hfpBatteryPct = -1
                hfpSignalBars = -1
                return JSONObject().apply {
                    put("enabled", false)
                    put("connected", hasExactWifi)
                    put("phoneConnected", hasExactWifi)
                    put("obdConnected", false)
                    put("device", if (hasExactWifi && exactSnap!!.deviceName.isNotEmpty()) exactSnap.deviceName else "Bluetooth apagado")
                    put("deviceAddress", "")
                    put("phoneBattery", if (hasExactWifi) exactSnap!!.battery else -1)
                    put("phoneBatteryExact", hasExactWifi)
                    put("phoneCharging", hasExactWifi && exactSnap!!.charging)
                    put("phoneBatterySource", if (hasExactWifi) exactSnap!!.source else "none")
                    put("phoneSignal", -1)
                    put("pairedCount", 0)
                }.toString()
            }

            val bonded = try { adapter.bondedDevices ?: emptySet() } catch (_: Throwable) { emptySet() }
            val activeBondedPhone = bonded.firstOrNull { isBtDeviceActivelyConnected(it) && !isObdName(it.name) }
            val activeBondedAny = activeBondedPhone ?: bonded.firstOrNull { isBtDeviceActivelyConnected(it) }

            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val gattConnected = try {
                @Suppress("DEPRECATION")
                bm?.getConnectedDevices(BluetoothProfile.GATT)?.firstOrNull()
            } catch (_: Throwable) {
                null
            }

            val a2dpState = try { adapter.getProfileConnectionState(BluetoothProfile.A2DP) } catch (_: Throwable) { BluetoothProfile.STATE_DISCONNECTED }
            val hfpState = try { adapter.getProfileConnectionState(BluetoothProfile.HEADSET) } catch (_: Throwable) { BluetoothProfile.STATE_DISCONNECTED }
            val a2dpSinkState = try { adapter.getProfileConnectionState(11) } catch (_: Throwable) { BluetoothProfile.STATE_DISCONNECTED }
            val hfpClientState = try { adapter.getProfileConnectionState(16) } catch (_: Throwable) { BluetoothProfile.STATE_DISCONNECTED }
            val audioHfpConnected = a2dpState == BluetoothProfile.STATE_CONNECTED ||
                hfpState == BluetoothProfile.STATE_CONNECTED ||
                a2dpSinkState == BluetoothProfile.STATE_CONNECTED ||
                hfpClientState == BluetoothProfile.STATE_CONNECTED

            val obdConnected = getObdState?.invoke()?.connected == true
            val a2dpOn = a2dpState == BluetoothProfile.STATE_CONNECTED ||
                a2dpSinkState == BluetoothProfile.STATE_CONNECTED ||
                hfpA2dpConnected
            val hfpOn = hfpState == BluetoothProfile.STATE_CONNECTED ||
                hfpClientState == BluetoothProfile.STATE_CONNECTED ||
                hfpClientConnected
            val phoneConnected = activeBondedPhone != null || audioHfpConnected || a2dpOn || hfpOn || lastBtPlaying || hfpBatteryPct >= 0 || hasExactWifi
            val isConnected = phoneConnected || obdConnected || gattConnected != null

            if (!phoneConnected) {
                hfpBatteryPct = -1
                hfpSignalBars = -1
                hfpActiveName = ""
                hfpActiveAddress = ""
                hfpA2dpConnected = false
                hfpClientConnected = false
            }

            val fallbackPhone = bonded.firstOrNull { !isObdName(it.name) } ?: bonded.firstOrNull()
            val targetPhone = activeBondedPhone ?: (if (audioHfpConnected || a2dpOn || hfpOn) fallbackPhone else null)
            val directBatt = targetPhone?.let { getBtDeviceBatteryLevel(it) } ?: -1
            val scannedBatt = if (directBatt >= 0) {
                directBatt
            } else if (phoneConnected) {
                bonded.filter { !isObdName(it.name) }.map { getBtDeviceBatteryLevel(it) }.firstOrNull { it >= 0 } ?: -1
            } else {
                -1
            }
            val realPhoneBatt = if (scannedBatt >= 0) {
                hfpBatteryPct = scannedBatt
                scannedBatt
            } else {
                hfpBatteryPct
            }

            val deviceName = activeBondedPhone?.name
                ?: hfpActiveName.ifBlank { null }
                ?: (if (audioHfpConnected || a2dpOn || hfpOn) fallbackPhone?.name else null)
                ?: (if (lastBtPlaying) (fallbackPhone?.name ?: "Audio Bluetooth") else null)
                ?: activeBondedAny?.name
                ?: gattConnected?.name
                ?: (if (obdConnected) (getObdState?.invoke()?.deviceName?.ifBlank { "OBD2" } ?: "OBD2") else null)
                ?: (if (bonded.isNotEmpty()) "${bonded.size} vinculado(s)" else "Sin dispositivo")

            val finalPhoneBatt = if (hasExactWifi) exactSnap!!.battery else realPhoneBatt
            val finalPhoneCharging = hasExactWifi && exactSnap!!.charging
            val finalBattSource = when {
                hasExactWifi -> exactSnap!!.source
                realPhoneBatt >= 0 -> "bt-hfp"
                else -> "none"
            }

            val json = JSONObject()
            json.put("enabled", true)
            json.put("connected", isConnected)
            json.put("phoneConnected", phoneConnected)
            json.put("obdConnected", obdConnected)
            json.put("a2dpConnected", a2dpOn)
            json.put("hfpConnected", hfpOn)
            json.put("device", deviceName)
            json.put("deviceAddress", targetPhone?.address ?: hfpActiveAddress)
            json.put("phoneBattery", finalPhoneBatt)
            json.put("phoneBatteryExact", hasExactWifi)
            json.put("phoneCharging", finalPhoneCharging)
            json.put("phoneBatterySource", finalBattSource)
            json.put("phoneSignal", hfpSignalBars)
            json.put("pairedCount", bonded.size)
            json.toString()
        } catch (_: Throwable) {
            "{\"enabled\":false,\"connected\":false,\"phoneConnected\":false,\"obdConnected\":false,\"device\":\"Sin dispositivo\",\"deviceAddress\":\"\",\"phoneBattery\":-1,\"phoneBatteryExact\":false,\"phoneCharging\":false,\"phoneBatterySource\":\"none\",\"phoneSignal\":-1,\"pairedCount\":0}"
        }
    }

    /**
     * Returns all paired Bluetooth devices as a JSON array with live connection and battery indicator.
     */
    @JavascriptInterface
    @SuppressLint("MissingPermission")
    fun getBluetoothBondedDevices(): String {
        return try {
            val bonded = try { bluetoothAdapter?.bondedDevices ?: emptySet() } catch (_: Throwable) { emptySet() }
            val a2dpOnGlobal = (try { bluetoothAdapter?.getProfileConnectionState(BluetoothProfile.A2DP) } catch (_: Throwable) { 0 }) == BluetoothProfile.STATE_CONNECTED ||
                (try { bluetoothAdapter?.getProfileConnectionState(11) } catch (_: Throwable) { 0 }) == BluetoothProfile.STATE_CONNECTED ||
                hfpA2dpConnected
            val hfpOnGlobal = (try { bluetoothAdapter?.getProfileConnectionState(BluetoothProfile.HEADSET) } catch (_: Throwable) { 0 }) == BluetoothProfile.STATE_CONNECTED ||
                (try { bluetoothAdapter?.getProfileConnectionState(16) } catch (_: Throwable) { 0 }) == BluetoothProfile.STATE_CONNECTED ||
                hfpClientConnected
            val arr = JSONArray()
            for (dev in bonded) {
                val obj = JSONObject()
                val name = dev.name ?: "Dispositivo Bluetooth"
                val addr = dev.address ?: ""
                val isObd = isObdName(name)
                val active = isBtDeviceActivelyConnected(dev) || (!isObd && addr.isNotEmpty() && addr.equals(hfpActiveAddress, ignoreCase = true) && (a2dpOnGlobal || hfpOnGlobal))
                val batt = getBtDeviceBatteryLevel(dev)
                obj.put("name", name)
                obj.put("address", addr)
                obj.put("connected", active)
                obj.put("a2dpConnected", active && !isObd && a2dpOnGlobal)
                obj.put("hfpConnected", active && !isObd && hfpOnGlobal)
                obj.put("battery", if (batt >= 0) batt else if (active && !isObd) hfpBatteryPct else -1)
                obj.put("signal", if (active && !isObd) hfpSignalBars else -1)
                obj.put("type", if (isObd) "obd" else "phone")
                arr.put(obj)
            }
            arr.toString()
        } catch (_: Throwable) {
            "[]"
        }
    }

    /**
     * Initiates real Bluetooth A2DP/HFP profile connection to a paired device; falls back cleanly
     * to native Bluetooth Settings if OEM stack/Android refuses direct proxy connection.
     */
    @JavascriptInterface
    fun connectBluetoothDevice(address: String): String {
        val result = JSONObject()
        val cleanAddr = address.trim()
        val ok = try {
            if (cleanAddr.isNotEmpty()) onConnectBluetoothDevice?.invoke(cleanAddr) == true else false
        } catch (_: Throwable) {
            false
        }
        if (ok) {
            result.put("ok", true)
            result.put("requested", true)
            result.put("address", cleanAddr)
            result.put("openedSettings", false)
            result.put("message", "Conectando perfil Bluetooth A2DP/HFP...")
            return result.toString()
        }
        val opened = openBluetoothSettings()
        result.put("ok", false)
        result.put("requested", false)
        result.put("address", cleanAddr)
        result.put("openedSettings", opened)
        result.put("message", "Abriendo Ajustes de Bluetooth del sistema...")
        return result.toString()
    }

    @JavascriptInterface
    fun disconnectBluetoothDevice(address: String): String {
        val result = JSONObject()
        val cleanAddr = address.trim()
        val ok = try {
            if (cleanAddr.isNotEmpty()) onDisconnectBluetoothDevice?.invoke(cleanAddr) == true else false
        } catch (_: Throwable) {
            false
        }
        result.put("ok", ok)
        result.put("requested", ok)
        result.put("address", cleanAddr)
        result.put("message", if (ok) "Desconectando perfil Bluetooth..." else "Desconecta desde Ajustes Bluetooth de Android")
        return result.toString()
    }

    /**
     * Switches active phone audio/HFP connection to the active driver's preferred phone address
     * without disturbing any paired/connected OBD2 scanner or redirecting to system Settings.
     */
    @JavascriptInterface
    fun switchProfileBluetooth(targetAddress: String): String {
        val cleanAddr = targetAddress.trim()
        if (cleanAddr.isEmpty()) {
            return JSONObject().apply {
                put("ok", false)
                put("message", "Sin teléfono predeterminado asignado al perfil")
            }.toString()
        }
        return try {
            onSwitchProfileBluetooth?.invoke(cleanAddr) ?: JSONObject().apply {
                put("ok", false)
                put("address", cleanAddr)
                put("message", "Servicio Bluetooth no disponible")
            }.toString()
        } catch (e: Throwable) {
            JSONObject().apply {
                put("ok", false)
                put("address", cleanAddr)
                put("message", e.message ?: "No se pudo iniciar cambio automático Bluetooth")
            }.toString()
        }
    }

    /**
     * Persists per-profile default phone bindings in native SharedPreferences (commit sync)
     * so ACC ignition cut never loses the profile's pinned Bluetooth phone.
     */
    @JavascriptInterface
    fun saveProfileBluetooth(profileId: String, address: String, name: String): Boolean {
        return try {
            val cleanId = profileId.trim()
            if (cleanId.isEmpty()) return false
            val prefs = context.getSharedPreferences("joyos_profile_bt_prefs", Context.MODE_PRIVATE)
            val editor = prefs.edit()
            val cleanAddr = address.trim().uppercase(Locale.US)
            if (cleanAddr.isEmpty()) {
                editor.remove("addr_$cleanId").remove("name_$cleanId")
            } else {
                editor.putString("addr_$cleanId", cleanAddr)
                editor.putString("name_$cleanId", name.trim())
            }
            editor.commit()
        } catch (_: Throwable) {
            false
        }
    }

    @JavascriptInterface
    fun getProfileBluetoothMap(): String {
        return try {
            val prefs = context.getSharedPreferences("joyos_profile_bt_prefs", Context.MODE_PRIVATE)
            val all = prefs.all
            val out = JSONObject()
            for ((k, v) in all) {
                if (k.startsWith("addr_") && v is String && v.isNotBlank()) {
                    val id = k.removePrefix("addr_")
                    val name = prefs.getString("name_$id", "") ?: ""
                    out.put(id, JSONObject().put("address", v).put("name", name))
                }
            }
            out.toString()
        } catch (_: Throwable) {
            "{}"
        }
    }

    @JavascriptInterface
    fun scanObdDtcsAsync(): Boolean {
        return try {
            onScanObdDtcsAsync?.invoke()
            true
        } catch (_: Throwable) {
            false
        }
    }

    @JavascriptInterface
    fun clearObdDtcsAsync(): Boolean {
        return try {
            onClearObdDtcsAsync?.invoke()
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Runs a comprehensive Pre-Trip OBD2 Diagnostic Health Checkup asynchronously on the active ELM327 link
     * and pushes the scored JSON balance report to `window.onObdHealthCheckupResult(report)`.
     */
    @JavascriptInterface
    fun runObdHealthCheckupAsync(): Boolean {
        return try {
            onRunObdHealthCheckupAsync?.invoke()
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Starts an interactive dual-mode Classic BT + BLE 4.0 scan inside JoyOS to discover
     * Vgate iCar Pro (`IOS-Vlink` / `Android-Vlink`) and nearby Bluetooth devices without
     * relying on stripped AC8227L OEM Settings.
     */
    @JavascriptInterface
    fun startObdBluetoothScan(): String {
        return try {
            onStartObdBtScan?.invoke() ?: "{\"ok\":false,\"error\":\"Scanner no inicializado\"}"
        } catch (e: Throwable) {
            JSONObject().apply {
                put("ok", false)
                put("error", e.message ?: "Error al iniciar escaneo")
            }.toString()
        }
    }

    @JavascriptInterface
    fun stopObdBluetoothScan(): Boolean {
        return try {
            onStopObdBtScan?.invoke()
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Saves the selected OBD2 adapter (BLE or Classic SPP) and initiates immediate connection
     * with automatic PIN injection (default 1234) when Classic bonding is needed.
     */
    @JavascriptInterface
    fun connectObdDevice(address: String, name: String, transport: String, pin: String): String {
        return try {
            onConnectObdDevice?.invoke(address, name, transport, pin)
                ?: "{\"ok\":false,\"error\":\"Motor OBD2 no disponible\"}"
        } catch (e: Throwable) {
            JSONObject().apply {
                put("ok", false)
                put("error", e.message ?: "Error al conectar OBD2")
            }.toString()
        }
    }

    @JavascriptInterface
    fun forgetObdDevice(): Boolean {
        return try {
            onForgetObdDevice?.invoke()
            true
        } catch (_: Throwable) {
            false
        }
    }

    @JavascriptInterface
    fun getObdSetupStatus(): String {
        return try {
            onGetObdSetupStatus?.invoke() ?: "{}"
        } catch (_: Throwable) {
            "{}"
        }
    }

    @JavascriptInterface
    fun pairBluetoothDevice(address: String, pin: String): Boolean {
        return try {
            onPairBluetoothDevice?.invoke(address, pin) == true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Full Bluetooth stack power-cycle (pauses OBD2, turns MT6625L BT off/on, re-binds A2DP/HFP,
     * and reconnects the active phone) to recover from silent/frozen A2DP without rebooting the car.
     */
    @JavascriptInterface
    fun resetBluetoothStack(): String {
        return try {
            onResetBluetoothStack?.invoke()
                ?: "{\"ok\":false,\"message\":\"Reinicio Bluetooth no disponible\"}"
        } catch (e: Throwable) {
            JSONObject().apply {
                put("ok", false)
                put("message", e.message ?: "Error al reiniciar Bluetooth")
            }.toString()
        }
    }

    /**
     * Fast soft A2DP Sink audio route recovery (~2s) that pauses OBD2 briefly and bounces A2DP audio focus.
     */
    @JavascriptInterface
    fun recoverBtAudioRoute(): String {
        return try {
            onRecoverBtAudio?.invoke()
                ?: "{\"ok\":false,\"message\":\"Recuperación de audio BT no disponible\"}"
        } catch (e: Throwable) {
            JSONObject().apply {
                put("ok", false)
                put("message", e.message ?: "Error al recuperar audio BT")
            }.toString()
        }
    }

    private fun findOemBluetoothComponent(): ComponentName? {
        return try {
            // 1. Check known AC8227L / WJ / ZXDZ / XYAuto / TS / SYU / QF / Jancar / Forfan BT Phone packages first
            val knownPkgs = listOf(
                "com.xyauto.bt", "com.xygala.bt", "com.xyauto.bluetooth", "com.ts.bt", "com.ts.bluetooth",
                "com.autochips.bluetooth", "com.syu.bt", "com.tw.bt", "com.qf.bt", "com.qf.bluetooth",
                "com.wj.bt", "com.wj.bluetooth", "com.zxdz.bt", "com.zx.bt", "com.goodocom.gocsdk",
                "com.clw.bt", "com.forfan.bt", "com.jancar.bt", "com.winca.bt", "com.hc.bt", "com.hcn.bt",
                "com.car.bt", "com.atc.bt", "com.microntek.bluetooth", "com.ts.btphone", "com.xyauto.btphone",
                "com.autochips.btphone", "com.fyt.bt", "com.carlink.bt", "com.nwd.bt",
                "com.szchoiceway.bt", "com.zhonghong.bluetooth", "com.zhonghong.bt", "com.yf.bt"
            )
            for (pkg in knownPkgs) {
                val launch = packageManager.getLaunchIntentForPackage(pkg)
                if (launch?.component != null) return launch.component
            }

            // 2. Score all installed Launcher activities (matches OEM Bluetooth / BT Phone apps on any AC8227L ROM)
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val activities = packageManager.queryIntentActivities(mainIntent, 0)
            var best: ComponentName? = null
            var bestScore = 0
            for (ri in activities) {
                val ai = ri.activityInfo ?: continue
                val pkg = ai.packageName ?: continue
                if (pkg == context.packageName || pkg == "com.android.settings") continue
                val cls = ai.name ?: ""
                val label = try { ri.loadLabel(packageManager)?.toString()?.trim() ?: "" } catch (_: Throwable) { "" }
                val lowPkg = pkg.lowercase(Locale.ROOT)
                val lowCls = cls.lowercase(Locale.ROOT)
                val lowLbl = label.lowercase(Locale.ROOT)
                val lowAll = "$lowPkg/$lowCls $lowLbl"
                if (lowAll.contains("btmusic") || lowAll.contains("a2dp") || lowAll.contains("música") || lowAll.contains("musica") || lowAll.contains("music")) {
                    continue
                }
                var score = 0
                if (lowPkg.endsWith(".bt") || lowPkg.contains(".bt.") || lowPkg.contains("bluetooth") ||
                    lowPkg.contains("btphone") || lowPkg.contains("btdial") || lowPkg.contains("gocsdk") ||
                    lowPkg.contains("handfree") || lowPkg.contains("carbt") || lowPkg.contains("ivts")
                ) score += 12
                if (lowCls.contains("btphone") || lowCls.contains("btdial") || lowCls.contains("btsetting") ||
                    lowCls.contains("bluetoothactivity") || lowCls.contains("btmain") || lowCls.contains("phoneactivity")
                ) score += 10
                if (lowLbl == "bt" || lowLbl == "bluetooth" || lowLbl == "teléfono" || lowLbl == "telefono" ||
                    lowLbl == "bt phone" || lowLbl == "teléfono bt" || lowLbl == "telefono bt" ||
                    lowLbl == "car bt" || lowLbl == "manos libres" || lowLbl == "handsfree" ||
                    lowLbl == "llamada" || lowLbl == "discador" ||
                    (lowLbl.contains("bluetooth") && !lowLbl.contains("setting") && !lowLbl.contains("ajuste"))
                ) score += 9
                if (score > bestScore) {
                    bestScore = score
                    best = ComponentName(pkg, cls)
                }
            }
            if (best != null) return best

            // 3. Fallback: inspect exported activities on OEM BT packages even if hidden from CATEGORY_LAUNCHER
            @Suppress("DEPRECATION")
            val pkgs = packageManager.getInstalledPackages(PackageManager.GET_ACTIVITIES)
            for (pi in pkgs) {
                val pkg = pi.packageName ?: continue
                if (pkg == context.packageName || pkg == "com.android.settings" || pkg == "com.android.bluetooth") continue
                val lowPkg = pkg.lowercase(Locale.ROOT)
                if (!(lowPkg.endsWith(".bt") || lowPkg.contains(".bt.") || lowPkg.contains("btphone") ||
                    lowPkg.contains("bluetooth") || lowPkg.contains("gocsdk"))) continue
                val acts = pi.activities ?: continue
                for (ai in acts) {
                    if (!ai.exported || !ai.enabled) continue
                    val lowCls = (ai.name ?: "").lowercase(Locale.ROOT)
                    if (lowCls.contains("music") || lowCls.contains("a2dp")) continue
                    var score = 6
                    if (lowCls.contains("main") || lowCls.contains("bt") || lowCls.contains("phone") || lowCls.contains("bluetooth")) score += 6
                    if (score > bestScore) {
                        bestScore = score
                        best = ComponentName(pkg, ai.name)
                    }
                }
            }
            best
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Launches the head unit's factory Bluetooth phone app (if installed) instead of
     * falling back to stripped Android Settings where the Bluetooth row was removed.
     */
    @JavascriptInterface
    fun openOemBluetoothApp(): Boolean {
        return try {
            val best = findOemBluetoothComponent()
            if (best != null) {
                val intent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                    component = best
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                }
                context.startActivity(intent)
                true
            } else {
                openRawAndroidBluetoothSettings()
            }
        } catch (_: Throwable) {
            openRawAndroidBluetoothSettings()
        }
    }

    private fun openRawAndroidBluetoothSettings(): Boolean {
        return try {
            val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Throwable) {
            openAndroidSettings()
        }
    }

    /**
     * Returns real car battery/alternator voltage from OBD2 ATRV first, falling back to real 12V ADC
     * only if exposed by hardware; never emits fake static "12.4" when unavailable.
     */
    @JavascriptInterface
    fun getBatteryStatus(): String {
        return try {
            val obdV = getObdState?.invoke()?.batteryVoltage ?: -1.0
            if (obdV > 5.0) {
                val json = JSONObject()
                json.put("level", 100)
                json.put("voltage", String.format(Locale.US, "%.1f", obdV))
                json.put("source", "obd2")
                return json.toString()
            }

            val iFilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            val bIntent = context.registerReceiver(null, iFilter)
            val level = bIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = bIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val pct = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
            val voltMv = bIntent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1
            val voltStr = if (voltMv in 5000..18000) {
                String.format(Locale.US, "%.1f", voltMv / 1000.0)
            } else {
                ""
            }
            val json = JSONObject()
            json.put("level", pct)
            json.put("voltage", voltStr)
            json.put("source", if (voltStr.isNotEmpty()) "adc" else "none")
            json.toString()
        } catch (_: Throwable) {
            "{\"level\":-1,\"voltage\":\"\",\"source\":\"none\"}"
        }
    }

    /**
     * Reads real CPU thermal temperature from kernel thermal zones; returns -1 when unreadable.
     */
    @JavascriptInterface
    fun getCpuTemperature(): Int {
        return try {
            val paths = listOf(
                "/sys/class/thermal/thermal_zone0/temp",
                "/sys/class/thermal/thermal_zone1/temp",
                "/sys/class/thermal/thermal_zone2/temp",
                "/sys/devices/virtual/thermal/thermal_zone0/temp",
                "/proc/mtktz/mtktscpu"
            )
            for (p in paths) {
                val f = File(p)
                if (f.exists() && f.canRead()) {
                    val raw = f.readText().trim().toIntOrNull() ?: continue
                    val deg = if (raw > 1000) raw / 1000 else raw
                    if (deg in 1..125) return deg
                }
            }
            -1
        } catch (_: Throwable) {
            -1
        }
    }

    /**
     * Dispatches real hardware media keys (Play/Pause, Next, Prev) to active MediaSession or system.
     */
    @JavascriptInterface
    fun sendMediaKeyEvent(action: String) {
        try {
            val normalizedAction = action.lowercase(Locale.ROOT)
            if (normalizedAction == "play") {
                activateBtAudioSink()
            }
            val handledBySession = try {
                onMediaTransportAction?.invoke(normalizedAction) == true
            } catch (_: Throwable) {
                false
            }
            if (handledBySession) return

            val key = when (normalizedAction) {
                "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
                "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
                "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            }
            val down = KeyEvent(KeyEvent.ACTION_DOWN, key)
            val up = KeyEvent(KeyEvent.ACTION_UP, key)
            audioManager?.dispatchMediaKeyEvent(down)
            audioManager?.dispatchMediaKeyEvent(up)
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "Media key event error: ${e.message}")
        }
    }

    @Volatile private var cachedOemBtServices: List<ComponentName>? = null

    private fun discoverExportedOemBtServices(): List<ComponentName> {
        cachedOemBtServices?.let { return it }
        val discovered = mutableListOf<ComponentName>()
        val seen = mutableSetOf<String>()
        fun addIfNew(pkg: String, cls: String) {
            val k = "$pkg/$cls"
            if (seen.add(k)) discovered.add(ComponentName(pkg, cls))
        }
        listOf(
            "com.xyauto.bt" to "com.xyauto.bt.BtService",
            "com.ts.bt" to "com.ts.bt.BtService",
            "com.autochips.bluetooth" to "com.autochips.bluetooth.BluetoothService",
            "com.goodocom.gocsdk" to "com.goodocom.gocsdk.service.GocsdkService"
        ).forEach { (p, c) -> addIfNew(p, c) }

        try {
            val kw = listOf("bt", "bluetooth", "goc", "xyauto", "autochips", "forfan", "nwd", "syu", "fyt", "jancar", "mainui", "carservice", "mcu")
            @Suppress("DEPRECATION")
            val pkgs = packageManager.getInstalledPackages(PackageManager.GET_SERVICES)
            for (pi in pkgs) {
                val pkg = pi.packageName ?: continue
                if (pkg == context.packageName || pkg.startsWith("com.android.bluetooth")) continue
                val lowPkg = pkg.lowercase(Locale.ROOT)
                if (!kw.any { lowPkg.contains(it) }) continue
                val svcs = pi.services ?: continue
                for (si in svcs) {
                    if (!si.exported) continue
                    val lowName = si.name.lowercase(Locale.ROOT)
                    if (lowPkg.contains("bt") || lowPkg.contains("bluetooth") || lowPkg.contains("goc") ||
                        lowName.contains("a2dp") || lowName.contains("avrcp") || lowName.contains("btmusic") ||
                        lowName.contains("goc")
                    ) {
                        addIfNew(pkg, si.name)
                    }
                }
            }
        } catch (_: Throwable) {}
        cachedOemBtServices = discovered
        return discovered
    }

    /**
     * Ensures Android music stream is unmuted, audio mode is normal outside calls,
     * wakes AC8227L OEM A2DP sink services if idle, and asserts A2DP Sink audio focus.
     */
    @JavascriptInterface
    fun activateBtAudioSink(): Boolean {
        return try {
            val wasHardwareFmActive = try {
                onStopHardwareRadio?.invoke() == true
            } catch (_: Throwable) {
                false
            }
            audioManager?.let { am ->
                try {
                    @Suppress("DEPRECATION")
                    am.abandonAudioFocus(null)
                } catch (_: Throwable) {}
                try {
                    @Suppress("DEPRECATION")
                    am.setStreamMute(AudioManager.STREAM_MUSIC, false)
                } catch (_: Throwable) {}
                try {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                } catch (_: Throwable) {}
                val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                if (curVol <= 0) {
                    val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, (max / 3).coerceAtLeast(1), 0)
                }
                val inCall = synchronized(callLock) { callState != "idle" }
                if (!inCall && am.mode != AudioManager.MODE_NORMAL) {
                    am.mode = AudioManager.MODE_NORMAL
                }
            }
            val wakeIntents = listOf(
                Intent("com.ts.bt.ACTION_A2DP_PLAY"),
                Intent("com.ts.MainUI.ACTION_BT_MUSIC"),
                Intent("com.xyauto.bt.A2DP_PLAY"),
                Intent("com.xyauto.broadcast.bt.a2dp.play"),
                Intent("com.xyauto.broadcast.BT_MUSIC"),
                Intent("com.autochips.bluetooth.BtMusic.PLAY"),
                Intent("com.autochips.bluetooth.a2dpsink.ACTION_PLAY"),
                Intent("com.goodocom.gocsdk.A2DP_PLAY"),
                Intent("com.forfan.btmusic.PLAY")
            )
            for (wakeIntent in wakeIntents) {
                try { context.sendBroadcast(wakeIntent) } catch (_: Throwable) {}
            }
            for (svc in discoverExportedOemBtServices()) {
                try {
                    val si = Intent().setComponent(svc)
                    context.startService(si)
                } catch (_: Throwable) {}
            }
            try { onFocusBtAudioSink?.invoke() } catch (_: Throwable) {}
            if (wasHardwareFmActive) {
                try {
                    Handler(Looper.getMainLooper()).postDelayed({
                        try { onEnsureOemBtRouted?.invoke(true) } catch (_: Throwable) {}
                    }, 260L)
                } catch (_: Throwable) {
                    try { onEnsureOemBtRouted?.invoke(true) } catch (_: Throwable) {}
                }
            } else {
                try { onEnsureOemBtRouted?.invoke(false) } catch (_: Throwable) {}
            }
            try {
                bluetoothAdapter?.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
                        if (proxy == null) return
                        try {
                            try {
                                proxy.javaClass.getMethod("setAudioFocusState", Int::class.javaPrimitiveType)
                                    .invoke(proxy, AudioManager.AUDIOFOCUS_GAIN)
                            } catch (_: Throwable) {}
                        } catch (_: Throwable) {
                        } finally {
                            try { bluetoothAdapter?.closeProfileProxy(profile, proxy) } catch (_: Throwable) {}
                        }
                    }
                    override fun onServiceDisconnected(profile: Int) {}
                }, 11)
            } catch (_: Throwable) {}
            true
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "activateBtAudioSink handled: ${e.message}")
            false
        }
    }

    /**
     * Opens the head unit's native Bluetooth / BTMusic app so MCU activates the A2DP audio channel when needed.
     */
    @JavascriptInterface
    fun openNativeBtMusic(): Boolean {
        try {
            val directBtMusicTargets = listOf(
                ComponentName("com.autochips.bluetooth", "com.autochips.bluetooth.BtMusicActivity"),
                ComponentName("com.clw.btmusic", "com.clw.btmusic.MainActivity")
            )
            for (comp in directBtMusicTargets) {
                try {
                    val direct = Intent().setComponent(comp).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    val ri = packageManager.resolveActivity(direct, 0)
                    if (ri?.activityInfo?.exported == true && ri.activityInfo.enabled) {
                        context.startActivity(direct)
                        return true
                    }
                } catch (_: Throwable) {}
            }
            val intent = Intent(Intent.ACTION_MAIN, null).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
            @Suppress("DEPRECATION")
            val activities = packageManager.queryIntentActivities(intent, 0)
            var fallbackPkg: String? = null
            for (ri in activities) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (pkg == context.packageName) continue
                val label = try { ri.loadLabel(packageManager).toString().lowercase(Locale.ROOT) } catch (_: Throwable) { "" }
                val actName = (ri.activityInfo?.name ?: "").lowercase(Locale.ROOT)
                val lowerPkg = pkg.lowercase(Locale.ROOT)
                if (lowerPkg.contains("settings")) continue
                val isDedicatedBtMusic = lowerPkg.contains("btmusic") ||
                    actName.contains("btmusic") ||
                    actName.contains("music") && lowerPkg.contains("bt") ||
                    label.contains("bt music") ||
                    label.contains("música bt") ||
                    label.contains("musica bt") ||
                    label.contains("a2dp")
                if (isDedicatedBtMusic) {
                    val exact = Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_LAUNCHER)
                        setClassName(pkg, ri.activityInfo.name)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    try {
                        context.startActivity(exact)
                        return true
                    } catch (_: Throwable) {
                        if (launchApp(pkg)) return true
                    }
                }
                if (fallbackPkg == null && (label == "bluetooth" || label.contains("bluetooth") || lowerPkg.contains(".bt") || lowerPkg.contains("bluetooth"))) {
                    fallbackPkg = pkg
                }
            }
            if (fallbackPkg != null && launchApp(fallbackPkg)) return true
        } catch (_: Throwable) {}
        val btPkgs = listOf(
            "com.ts.bt",
            "com.xyauto.bt",
            "com.xyauto.btmusic",
            "com.autochips.bluetooth",
            "com.goodocom.gocsdk",
            "com.atc.bt",
            "com.forfan.btmusic",
            "com.forfan.bt",
            "com.nwd.btmusic",
            "com.nwd.bt",
            "com.syu.bt",
            "com.tw.bt",
            "com.jancar.bt",
            "com.qf.bt",
            "com.fyt.bt"
        )
        for (pkg in btPkgs) {
            if (launchApp(pkg)) return true
        }
        return false
    }

    @JavascriptInterface
    fun isNotificationListenerEnabled(): Boolean {
        return try {
            JoyMediaNotificationListener.isEnabled(context)
        } catch (_: Throwable) {
            false
        }
    }

    private val appIconCache = ConcurrentHashMap<String, String>()

    private fun drawableToDataUri(drawable: Drawable?): String {
        if (drawable == null) return ""
        return try {
            val size = 64
            val bmp = if (drawable is BitmapDrawable && drawable.bitmap != null) {
                Bitmap.createScaledBitmap(drawable.bitmap, size, size, true)
            } else {
                Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { out ->
                    val canvas = Canvas(out)
                    drawable.setBounds(0, 0, size, size)
                    drawable.draw(canvas)
                }
            }
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 85, baos)
            "data:image/png;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        } catch (_: Throwable) {
            ""
        }
    }

    private fun getCachedAppIconDataUri(resolveInfo: ResolveInfo, pkg: String): String {
        appIconCache[pkg]?.let { return it }
        val encoded = try {
            drawableToDataUri(resolveInfo.loadIcon(packageManager))
        } catch (_: Throwable) {
            ""
        }
        appIconCache[pkg] = encoded
        return encoded
    }

    /**
     * Seeks playback position (seconds) on the active MediaSession controller if supported.
     */
    @JavascriptInterface
    fun seekActiveMedia(positionSec: Int): Boolean {
        return try {
            val posMs = positionSec.coerceAtLeast(0).toLong() * 1000L
            onSeekMediaPosition?.invoke(posMs) ?: false
        } catch (_: Throwable) {
            false
        }
    }

    @Volatile private var cachedAppsJson: String? = null
    private val appsCacheLock = Any()

    /**
     * Pre-warms the installed app list & base64 icon cache on a background thread during startup
     * so opening the App Drawer or initializing WebView never blocks the UI thread.
     */
    fun warmInstalledAppsCache(): String {
        return synchronized(appsCacheLock) {
            cachedAppsJson?.let { return it }
            val built = buildInstalledAppsJson()
            if (built.length > 2) cachedAppsJson = built
            built
        }
    }

    private fun buildInstalledAppsJson(): String {
        return try {
            val appList = JSONArray()
            val intent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }

            val activities = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.queryIntentActivities(intent, 0)
            }

            for (resolveInfo in activities) {
                val pkg = resolveInfo.activityInfo?.packageName ?: continue
                if (pkg == context.packageName) continue // Skip JoyOS itself

                val label = try {
                    resolveInfo.loadLabel(packageManager).toString()
                } catch (_: Throwable) {
                    pkg
                }

                val iconUri = getCachedAppIconDataUri(resolveInfo, pkg)
                val appObj = JSONObject().apply {
                    put("id", pkg)
                    put("name", label)
                    put("package", pkg)
                    put("category", categorizeApp(pkg))
                    if (iconUri.isNotEmpty()) put("iconDataUri", iconUri)
                }
                appList.put(appObj)
            }

            appList.toString()
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "Safe fallback for installed apps: ${e.message}")
            "[]"
        }
    }

    /**
     * Queries all launchable automotive and system applications installed on the head unit.
     * Uses an in-memory cache pre-warmed off the UI thread for instant non-blocking startup.
     */
    @JavascriptInterface
    fun getInstalledApps(): String {
        cachedAppsJson?.let { return it }
        return warmInstalledAppsCache()
    }

    /**
     * Launches an external application by its package name (e.g. ZLink, Waze, Spotify, Torque).
     */
    @JavascriptInterface
    fun launchApp(packageName: String): Boolean {
        return try {
            val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launchIntent)
                true
            } else {
                Toast.makeText(context, "App not found: $packageName", Toast.LENGTH_SHORT).show()
                false
            }
        } catch (e: Throwable) {
            Toast.makeText(context, "Failed to launch: ${e.message}", Toast.LENGTH_SHORT).show()
            false
        }
    }

    /**
     * Sets master multimedia stream volume (0 to 30 scale).
     */
    private val alertToneHandler = Handler(Looper.getMainLooper())
    @Volatile private var lastAlertToneMs: Long = 0L

    /**
     * Plays a brief non-intrusive system alert tone ONLY on STREAM_NOTIFICATION (never STREAM_MUSIC,
     * never requesting AudioFocus), and STRICTLY skips whenever BT A2DP, Android media, Radio FM,
     * or a hands-free call is active so AC8227L hardware audio routing is NEVER interrupted.
     */
    @JavascriptInterface
    fun playNonIntrusiveAlertTone(kind: String): Boolean {
        return try {
            val now = SystemClock.elapsedRealtime()
            if (now - lastAlertToneMs < 900L) return false
            if (isBtMediaPlayingNow() || hfpA2dpConnected) return false
            if (audioManager?.isMusicActive == true) return false
            val amMode = audioManager?.mode ?: AudioManager.MODE_NORMAL
            if (amMode != AudioManager.MODE_NORMAL) return false
            val radioStatus = try { onGetHardwareRadioStatus?.invoke() ?: "" } catch (_: Throwable) { "" }
            if (radioStatus.contains("\"active\":true")) return false

            lastAlertToneMs = now
            val toneType = when (kind.lowercase(Locale.ROOT)) {
                "danger" -> ToneGenerator.TONE_PROP_BEEP2
                "ok" -> ToneGenerator.TONE_PROP_ACK
                else -> ToneGenerator.TONE_PROP_BEEP
            }
            val durationMs = if (kind.equals("danger", ignoreCase = true)) 180 else 120
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 55)
            tg.startTone(toneType, durationMs)
            alertToneHandler.postDelayed({
                try { tg.stopTone() } catch (_: Throwable) {}
                try { tg.release() } catch (_: Throwable) {}
            }, (durationMs + 180).toLong())
            true
        } catch (_: Throwable) {
            false
        }
    }

    @JavascriptInterface
    fun setMasterVolume(vol: Int) {
        try {
            audioManager?.let { am ->
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val mapped = (vol.coerceIn(0, 30) * max) / 30
                am.setStreamVolume(AudioManager.STREAM_MUSIC, mapped, 0)
            }
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "Volume set handled safely: ${e.message}")
        }
    }

    /**
     * Gets master multimedia stream volume scaled to 0-30.
     */
    @JavascriptInterface
    fun getMasterVolume(): Int {
        return try {
            audioManager?.let { am ->
                val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                if (max > 0) (cur * 30) / max else 15
            } ?: 15
        } catch (e: Throwable) {
            15
        }
    }

    // --- HARDWARE DSP AUDIO ENGINE EXPOSURES ---

    @JavascriptInterface
    fun setEqBand(bandIndex: Int, dbValue: Int) {
        try {
            dspEngine?.setBandLevel(bandIndex, dbValue)
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "Failed to set EQ band: ${e.message}")
        }
    }

    @JavascriptInterface
    fun setEqPreset(presetName: String, barsJson: String) {
        try {
            val jsonArr = JSONArray(barsJson)
            val list = mutableListOf<Int>()
            for (i in 0 until jsonArr.length()) {
                list.add(jsonArr.getInt(i))
            }
            dspEngine?.setEqPreset(presetName, list)
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "Failed to set EQ preset: ${e.message}")
        }
    }

    @JavascriptInterface
    fun setSubwooferLevel(level: Int) {
        try {
            dspEngine?.setSubwoofer(level)
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "Failed to set Subwoofer level: ${e.message}")
        }
    }

    @JavascriptInterface
    fun setSoundStage(x: Int, y: Int) {
        try {
            dspEngine?.setSoundStage(x, y)
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "Failed to set Sound Stage: ${e.message}")
        }
    }

    @JavascriptInterface
    fun setSpeedVolumeEnabled(enabled: Boolean) {
        try {
            dspEngine?.setSpeedVolume(enabled)
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "Failed to toggle Speed Volume: ${e.message}")
        }
    }

    @JavascriptInterface
    fun setNavDuckingEnabled(enabled: Boolean) {
        try {
            dspEngine?.setNavDucking(enabled)
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "Failed to toggle Nav Ducking: ${e.message}")
        }
    }

    @JavascriptInterface
    fun getDspStateJson(): String {
        return dspEngine?.getDspStateJson() ?: "{}"
    }

    // --- HARDWARE SYSTEM CONTROLS (RAM, BRIGHTNESS, BLUETOOTH) ---

    /**
     * Safely trims non-essential background processes (strictly protecting OEM HCN/AutoChips/ZLink,
     * Bluetooth, Radio FM, CAN/Fan, navigation, and active music apps) and returns used RAM string (e.g. "1,42 GB").
     */
    @JavascriptInterface
    fun optimizeSystemRam(): String {
        return try {
            if (hardwareOptimizer != null) {
                hardwareOptimizer.killSafeBackgroundProcesses()
            } else {
                activityManager?.let { am ->
                    val runningProcesses = am.runningAppProcesses ?: emptyList()
                    for (proc in runningProcesses) {
                        val basePkg = (proc.processName ?: continue).substringBefore(':')
                        if (JoyHardwareOptimizer.isProtectedProcess(basePkg, context.packageName)) continue
                        if (proc.importance < ActivityManager.RunningAppProcessInfo.IMPORTANCE_BACKGROUND) continue
                        val pkgs = proc.pkgList
                        if (pkgs != null && pkgs.isNotEmpty()) {
                            if (pkgs.any { JoyHardwareOptimizer.isProtectedProcess(it, context.packageName) }) continue
                            pkgs.forEach { p -> try { am.killBackgroundProcesses(p) } catch (_: Throwable) {} }
                        } else {
                            try { am.killBackgroundProcesses(basePkg) } catch (_: Throwable) {}
                        }
                    }
                }
            }
            System.gc()

            val memInfo = ActivityManager.MemoryInfo()
            activityManager?.getMemoryInfo(memInfo)
            val usedBytes = memInfo.totalMem - memInfo.availMem
            val usedGb = usedBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
            String.format(Locale.US, "%.2f GB", usedGb).replace('.', ',')
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "RAM optimization handled: ${e.message}")
            "-- GB"
        }
    }

    /**
     * Checks if JoyOS has Android permission to modify global system settings (brightness, sleep timeout).
     */
    @JavascriptInterface
    fun canWriteSystemSettings(): Boolean {
        return try {
            Settings.System.canWrite(context)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Opens Android's "Modify system settings" permission toggle directly for JoyOS.
     */
    @JavascriptInterface
    fun openWriteSettingsPermission(): Boolean {
        return try {
            val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${context.packageName}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Throwable) {
            openAndroidSettings()
        }
    }

    /**
     * Applies physical screen brightness (10 to 100 scale) cleanly on Window and System Settings.
     */
    @JavascriptInterface
    fun setSystemBrightness(percent: Int) {
        val clamped = percent.coerceIn(10, 100)
        try {
            if (context is Activity) {
                context.runOnUiThread {
                    val lp = context.window.attributes
                    lp.screenBrightness = clamped / 100f
                    context.window.attributes = lp
                }
            }
            if (Settings.System.canWrite(context)) {
                Settings.System.putInt(
                    context.contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                )
                Settings.System.putInt(
                    context.contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS,
                    (clamped * 255) / 100
                )
            }
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "Screen brightness handled: ${e.message}")
        }
    }

    /**
     * Toggles hardware Bluetooth state.
     * On Android 13+ (API 33+), direct enable()/disable() is blocked for non-system apps,
     * so we gracefully prompt the system Bluetooth enable dialog or settings screen.
     */
    @JavascriptInterface
    fun setBluetoothPower(enabled: Boolean): Boolean {
        return try {
            val adapter = bluetoothAdapter ?: run {
                openBluetoothSettings()
                return false
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
            ) {
                openBluetoothSettings()
                return false
            }
            val toggled = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                try {
                    @Suppress("DEPRECATION")
                    if (enabled) adapter.enable() else adapter.disable()
                } catch (_: SecurityException) {
                    false
                }
            } else {
                false
            }
            if (toggled) {
                true
            } else {
                if (enabled) {
                    try {
                        val reqIntent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(reqIntent)
                    } catch (_: Throwable) {
                        openBluetoothSettings()
                    }
                } else {
                    openBluetoothSettings()
                }
                false
            }
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "Bluetooth power toggle handled: ${e.message}")
            openBluetoothSettings()
            false
        }
    }

    /**
     * Triggers a fast Hot-Update: writes new JoyOS UI HTML to local app storage
     * so UI updates can happen instantly from a USB drive without reinstalling APK.
     */
    @JavascriptInterface
    fun saveHotUpdate(htmlContent: String): Boolean {
        return try {
            val updateFile = File(context.filesDir, "joy_os_live.html")
            updateFile.writeText(htmlContent, Charsets.UTF_8)
            true
        } catch (e: Throwable) {
            false
        }
    }

    /**
     * Installs an APK from local storage or USB drive using secure FileProvider.
     */
    @JavascriptInterface
    fun installApk(filePath: String): Boolean {
        return try {
            val file = File(filePath)
            if (!file.exists()) return false
            otaManager?.installApk(file) ?: false
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Opens a media or document file using the system's default media player or viewer.
     */
    @JavascriptInterface
    fun openFile(filePath: String): Boolean {
        return try {
            val file = File(filePath)
            if (!file.exists()) return false
            val ext = file.extension.lowercase()
            val mimeType = when (ext) {
                "mp3" -> "audio/mpeg"
                "flac" -> "audio/flac"
                "wav" -> "audio/wav"
                "m4a", "aac" -> "audio/mp4"
                "ogg" -> "audio/ogg"
                "mp4", "mkv", "avi" -> "video/*"
                "png", "jpg", "jpeg" -> "image/*"
                else -> "*/*"
            }
            val uri: Uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.provider",
                file
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "Error opening file: ${e.message}")
            false
        }
    }

    private fun findOemRadioComponent(): ComponentName? {
        return try {
            val radioPkgs = listOf(
                "com.hcn.autoradio",
                "com.clw.fmam",
                "com.ts.fmradio",
                "com.xyauto.radio",
                "com.xygala.radio",
                "com.autochips.fmradio",
                "com.android.fmradio",
                "com.microntek.fmradio",
                "com.forfan.fmradio",
                "com.syu.radio",
                "com.qf.radio",
                "com.wj.radio",
                "com.zxdz.radio",
                "com.ww.fmradio",
                "com.tw.radio",
                "com.sds.radio",
                "com.hcn.radio",
                "com.nwd.radio",
                "com.jancar.radio",
                "com.winca.radio",
                "com.atc.radio",
                "com.car.radio",
                "com.autonavi.radio"
            )
            for (pkg in radioPkgs) {
                val launch = packageManager.getLaunchIntentForPackage(pkg)
                if (launch?.component != null) return launch.component
            }
            try {
                val hcnComp = ComponentName("com.hcn.autoradio", "com.hcn.autoradio.RadioMain")
                val ri = packageManager.resolveActivity(Intent().setComponent(hcnComp), 0)
                if (ri?.activityInfo?.exported == true && ri.activityInfo.enabled) return hcnComp
            } catch (_: Throwable) {}
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val activities = packageManager.queryIntentActivities(mainIntent, 0)
            var best: ComponentName? = null
            var bestScore = 0
            for (ri in activities) {
                val ai = ri.activityInfo ?: continue
                val pkg = ai.packageName ?: continue
                if (pkg == context.packageName) continue
                val cls = ai.name ?: ""
                val label = try { ri.loadLabel(packageManager)?.toString()?.trim() ?: "" } catch (_: Throwable) { "" }
                val lowPkg = pkg.lowercase(Locale.ROOT)
                val lowCls = cls.lowercase(Locale.ROOT)
                val lowLbl = label.lowercase(Locale.ROOT)
                // Skip third-party online radio streaming apps when looking for hardware FM tuner
                if (lowPkg.contains("tunein") || lowPkg.contains("spotify") || lowPkg.contains("iheart") || lowPkg.contains("myradio")) continue
                var score = 0
                if (lowPkg.contains("fmradio") || lowPkg.contains("fmam") || lowPkg.endsWith(".radio") || lowPkg.contains(".radio.")) score += 12
                if (lowCls.contains("radio") || lowCls.contains("fmam") || lowCls.contains("fmactivity")) score += 8
                if (lowLbl == "radio" || lowLbl == "fm" || lowLbl == "radio fm" || lowLbl == "fm radio" || lowLbl == "fm/am" || lowLbl == "sintonizador") score += 10
                if (score > bestScore) {
                    bestScore = score
                    best = ComponentName(pkg, cls)
                }
            }
            best
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Pauses Bluetooth media cleanly and launches the vehicle's native stock FM Radio app
     * without sending any blind frequency intents that could corrupt saved presets.
     */
    @JavascriptInterface
    fun openNativeRadio(): Boolean {
        try { sendMediaKeyEvent("pause") } catch (_: Throwable) {}
        try { onStopHardwareRadio?.invoke() } catch (_: Throwable) {}
        try { onNotifyRadioOpened?.invoke() } catch (_: Throwable) {}
        try {
            val comp = findOemRadioComponent()
            if (comp != null) {
                val intent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                    component = comp
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                }
                context.startActivity(intent)
                return true
            }
        } catch (_: Throwable) {}
        try {
            val packages = packageManager.getInstalledPackages(0)
            for (p in packages) {
                val pkgName = p.packageName.lowercase(Locale.ROOT)
                if ((pkgName.contains("fmradio") || pkgName.contains("fmam") || pkgName.endsWith(".radio")) && !pkgName.contains("joyos")) {
                    if (launchApp(p.packageName)) return true
                }
            }
        } catch (_: Throwable) {}
        return false
    }

    /**
     * Finds and launches the head unit's native MCU Equalizer / Speaker Fader-Balance app
     * (e.g. "Igualada", "Ecualizador", "DSP", "com.xyauto.eq", "com.ts.eq") so the driver
     * can control physical FL/FR/RL/RR hardware speaker routing controlled by the car MCU chip.
     */
    @JavascriptInterface
    fun openNativeEqualizer(): Boolean {
        try {
            val intent = Intent(Intent.ACTION_MAIN, null).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
            @Suppress("DEPRECATION")
            val activities = packageManager.queryIntentActivities(intent, 0)
            for (ri in activities) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (pkg == context.packageName) continue
                val label = try { ri.loadLabel(packageManager).toString().lowercase(Locale.ROOT) } catch (_: Throwable) { "" }
                val lowerPkg = pkg.lowercase(Locale.ROOT)
                val actName = (ri.activityInfo?.name ?: "").lowercase(Locale.ROOT)
                val isEqApp = label.contains("igualada") ||
                    label.contains("ecualizador") ||
                    label.contains("equalizer") ||
                    label.contains("fader") ||
                    label == "eq" ||
                    label == "dsp" ||
                    label.contains("sonido") ||
                    lowerPkg.contains(".eq") ||
                    lowerPkg.contains("equalizer") ||
                    lowerPkg.contains("musicfx") ||
                    lowerPkg.contains("audiofx") ||
                    lowerPkg.contains("soundeffect") ||
                    actName.contains("equalizer") ||
                    actName.contains(".eq")
                if (isEqApp) {
                    val exact = Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_LAUNCHER)
                        setClassName(pkg, ri.activityInfo.name)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    try {
                        context.startActivity(exact)
                        return true
                    } catch (_: Throwable) {
                        if (launchApp(pkg)) return true
                    }
                }
            }
        } catch (_: Throwable) {}

        val eqPkgs = listOf(
            "com.hcn.autoeq",
            "com.xyauto.eq",
            "com.ts.eq",
            "com.autochips.eq",
            "com.forfan.eq",
            "com.syu.eq",
            "com.fyt.eq",
            "com.microntek.eq",
            "com.tw.eq",
            "com.android.musicfx"
        )
        for (pkg in eqPkgs) {
            if (launchApp(pkg)) return true
        }
        return try {
            val fxIntent = Intent(AudioEffect.ACTION_DISPLAY_AUDIO_EFFECT_CONTROL_PANEL).apply {
                putExtra(AudioEffect.EXTRA_PACKAGE_NAME, context.packageName)
                putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(fxIntent)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Returns true when the head unit exposes a verified native FM tuner binder
     * (e.g., HCN `com.hcn.autoradio.service.FMPlugService` or `android.radio.RadioPlayer`).
     */
    @JavascriptInterface
    fun isHardwareRadioSupported(): Boolean {
        return try {
            isHardwareRadioSupportedFn?.invoke() == true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Pauses Bluetooth media, notifies the OEM router, and activates the native HCN FM tuner
     * without leaving JoyOS or overwriting any factory radio presets.
     */
    @JavascriptInterface
    fun activateHardwareRadio(freqMhz: Double): String {
        return try {
            try { sendMediaKeyEvent("pause") } catch (_: Throwable) {}
            try { onNotifyRadioOpened?.invoke() } catch (_: Throwable) {}
            onActivateHardwareRadio?.invoke(freqMhz)
                ?: "{\"ok\":false,\"supported\":false,\"active\":false}"
        } catch (e: Throwable) {
            JSONObject().apply {
                put("ok", false)
                put("supported", false)
                put("active", false)
                put("error", e.message ?: "Error al activar radio FM")
            }.toString()
        }
    }

    /**
     * Silences and releases the native HCN FM tuner so Bluetooth A2DP can cleanly reclaim audio.
     */
    @JavascriptInterface
    fun stopHardwareRadio(): Boolean {
        return try {
            onStopHardwareRadio?.invoke() == true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Mutes or unmutes the physical FM tuner hardware without unbinding.
     */
    @JavascriptInterface
    fun setRadioMute(muted: Boolean): Boolean {
        return try {
            onSetHardwareRadioMute?.invoke(muted) == true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Returns live status JSON from the native FM tuner (freqMhz, stereo, rdsName, rdsText, muted, active).
     */
    @JavascriptInterface
    fun getHardwareRadioStatus(): String {
        return try {
            onGetHardwareRadioStatus?.invoke()
                ?: "{\"ok\":false,\"supported\":false,\"active\":false}"
        } catch (_: Throwable) {
            "{\"ok\":false,\"supported\":false,\"active\":false}"
        }
    }

    /**
     * Tunes the verified native HCN FM tuner chip directly via `IRadioServiceAPI.gotoFreq(kHz)`.
     * Never sprays blind generic broadcasts and never touches stock preset slots (`gotoFreqIndex`).
     */
    @JavascriptInterface
    fun tuneRadio(frequency: Double): Boolean {
        return try {
            onTuneHardwareRadio?.invoke(frequency) == true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Seeks to the next/previous strong FM station via verified HCN `IRadioServiceAPI`.
     */
    @JavascriptInterface
    fun seekRadio(direction: Int): Boolean {
        return try {
            onSeekHardwareRadio?.invoke(direction) == true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Opens an external URL in the Android browser (e.g., RUNT, Grupo R5, SIMIT).
     */
    @JavascriptInterface
    fun openExternalUrl(url: String): Boolean {
        return try {
            if (!url.startsWith("https://") && !url.startsWith("http://")) return false
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "Error opening external URL: ${e.message}")
            false
        }
    }

    /**
     * Launches turn-by-turn navigation to exact coordinates in Waze, Google Maps, or any geo handler.
     */
    @JavascriptInterface
    fun navigateToLocation(lat: Double, lon: Double, label: String, preferredApp: String): Boolean {
        return try {
            val safeLabel = Uri.encode(label.ifBlank { "Destino" })
            val targets = if (preferredApp == "waze") {
                listOf(
                    Pair(Uri.parse("waze://?ll=$lat,$lon&navigate=yes"), "com.waze"),
                    Pair(Uri.parse("https://waze.com/ul?ll=$lat,$lon&navigate=yes"), null),
                    Pair(Uri.parse("geo:$lat,$lon?q=$lat,$lon($safeLabel)"), null)
                )
            } else {
                listOf(
                    Pair(Uri.parse("google.navigation:q=$lat,$lon"), "com.google.android.apps.maps"),
                    Pair(Uri.parse("geo:$lat,$lon?q=$lat,$lon($safeLabel)"), null),
                    Pair(Uri.parse("https://www.google.com/maps/dir/?api=1&destination=$lat,$lon"), null)
                )
            }
            for ((uri, pkg) in targets) {
                try {
                    val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        if (pkg != null) setPackage(pkg)
                    }
                    context.startActivity(intent)
                    return true
                } catch (_: Throwable) {}
            }
            false
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "Error navigating to location: ${e.message}")
            false
        }
    }

    /**
     * Saves arbitrary JSON state persistently in SharedPreferences so data survives WebView cache clears.
     */
    @JavascriptInterface
    fun savePersistentJson(key: String, json: String): Boolean {
        return try {
            val prefs = context.getSharedPreferences("joyos_persistent_store", Context.MODE_PRIVATE)
            prefs.edit().putString(key, json).apply()
            true
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "Error saving persistent JSON: ${e.message}")
            false
        }
    }

    /**
     * Loads previously persisted JSON string from SharedPreferences, or empty string if absent.
     */
    @JavascriptInterface
    fun loadPersistentJson(key: String): String {
        return try {
            val prefs = context.getSharedPreferences("joyos_persistent_store", Context.MODE_PRIVATE)
            prefs.getString(key, "") ?: ""
        } catch (_: Throwable) {
            ""
        }
    }

    /**
     * Returns the currently installed JoyOS version name (e.g. "1.1.5").
     */
    @JavascriptInterface
    fun getAppVersion(): String {
        return try {
            val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            pInfo.versionName ?: "1.1.27"
        } catch (_: Throwable) {
            "1.1.27"
        }
    }

    private fun isSemVerHigher(candidate: String, baseline: String): Boolean {
        val pa = candidate.removePrefix("v").trim().split('.').map { it.toIntOrNull() ?: 0 }
        val pb = baseline.removePrefix("v").trim().split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va > vb
        }
        return false
    }

    /**
     * Returns the newer of installed APK versionName or a valid hot-updated joy_os_live.html marker,
     * so hot-updated UIs don't re-prompt for their own version while native APK bumps still match.
     */
    @JavascriptInterface
    fun getEffectiveInstalledVersion(): String {
        val apkVer = getAppVersion()
        return try {
            val liveFile = File(context.filesDir, "joy_os_live.html")
            if (liveFile.exists() && liveFile.length() > 1024) {
                val head = liveFile.bufferedReader(Charsets.UTF_8).use { reader ->
                    val buf = CharArray(4096)
                    val n = reader.read(buf)
                    if (n > 0) String(buf, 0, n) else ""
                }
                val liveVer = Regex("JOYOS_PROD_VER=([0-9]+\\.[0-9]+\\.[0-9]+)").find(head)?.groupValues?.getOrNull(1)
                if (!liveVer.isNullOrBlank() && isSemVerHigher(liveVer, apkVer)) {
                    return liveVer
                }
            }
            apkVer
        } catch (_: Throwable) {
            apkVer
        }
    }

    /**
     * Asynchronously checks GitHub Releases for new JoyOS updates.
     * Evaluates `window.onOtaUpdateAvailable(data)` in JavaScript.
     */
    @JavascriptInterface
    fun checkForUpdates() {
        if (otaManager == null) return
        val currentVer = getEffectiveInstalledVersion()
        CoroutineScope(Dispatchers.IO).launch {
            val result = otaManager.checkLatestRelease(currentVer)
            val json = JSONObject()
            if (result.isSuccess) {
                val info = result.getOrNull()!!
                json.put("status", "success")
                json.put("isNewer", info.isNewer)
                json.put("version", info.version)
                json.put("tagName", info.tagName)
                json.put("changelog", info.changelog)
                json.put("apkUrl", info.apkUrl ?: "")
                json.put("liveHtmlUrl", info.liveHtmlUrl ?: "")
            } else {
                json.put("status", "error")
                json.put("message", result.exceptionOrNull()?.message ?: "Error al conectar con GitHub")
            }
            withContext(Dispatchers.Main) {
                onEvaluateJs?.invoke("if (typeof window.onOtaUpdateAvailable === 'function') window.onOtaUpdateAvailable(${json});")
            }
        }
    }

    /**
     * Downloads and applies an OTA update.
     * @param type "hot" for live HTML reload or "apk" for full system package.
     * @param url Download asset URL from GitHub Releases.
     */
    @JavascriptInterface
    fun startOtaDownload(type: String, url: String) {
        if (otaManager == null) return
        CoroutineScope(Dispatchers.IO).launch {
            if (type.equals("hot", ignoreCase = true)) {
                val res = otaManager.downloadHotUpdate(url) { progress ->
                    CoroutineScope(Dispatchers.Main).launch {
                        onEvaluateJs?.invoke("if (typeof window.onOtaProgress === 'function') window.onOtaProgress($progress);")
                    }
                }
                withContext(Dispatchers.Main) {
                    if (res.isSuccess) {
                        onEvaluateJs?.invoke("if (typeof window.onOtaComplete === 'function') window.onOtaComplete(true, 'hot');")
                    } else {
                        val errMsg = JSONObject.quote(res.exceptionOrNull()?.message ?: "Fallo de descarga")
                        onEvaluateJs?.invoke("if (typeof window.onOtaComplete === 'function') window.onOtaComplete(false, $errMsg);")
                    }
                }
            } else {
                val res = otaManager.downloadApkUpdate(url) { progress ->
                    CoroutineScope(Dispatchers.Main).launch {
                        onEvaluateJs?.invoke("if (typeof window.onOtaProgress === 'function') window.onOtaProgress($progress);")
                    }
                }
                withContext(Dispatchers.Main) {
                    if (res.isSuccess) {
                        val apkFile = res.getOrNull()!!
                        val installed = otaManager.installApk(apkFile)
                        onEvaluateJs?.invoke("if (typeof window.onOtaComplete === 'function') window.onOtaComplete($installed, 'apk');")
                    } else {
                        val errMsg = JSONObject.quote(res.exceptionOrNull()?.message ?: "Fallo al descargar APK")
                        onEvaluateJs?.invoke("if (typeof window.onOtaComplete === 'function') window.onOtaComplete(false, $errMsg);")
                    }
                }
            }
        }
    }

    /**
     * Resets Chromium WebView zoom scale & scroll offset back to JoyOS's baseline overview scale
     * after soft-keyboard input dismissal (prevents stuck input zoom on Android 8.1 WebView).
     */
    @JavascriptInterface
    fun resetWebViewZoom(): Boolean {
        return try {
            onResetWebViewZoom?.invoke()
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Soft reloads the active JoyOS WebView interface from local storage.
     */
    @JavascriptInterface
    fun reloadUi() {
        CoroutineScope(Dispatchers.Main).launch {
            onReloadUi?.invoke()
        }
    }

    /**
     * Returns true if the automotive head unit firmware is pre-rooted.
     */
    @JavascriptInterface
    fun isDeviceRooted(): Boolean {
        return hardwareOptimizer?.isDeviceRooted() ?: false
    }

    /**
     * Executes safe in-app hardware & system optimizations:
     * Protects OEM MCU/BT/Radio/ZLink packages, trims only safe background processes,
     * prunes map tile cache to its 150 MB LRU cap, verifies audio/animation tweaks, and reclaims RAM.
     */
    @JavascriptInterface
    fun optimizeSystemHardware() {
        if (hardwareOptimizer == null) return
        CoroutineScope(Dispatchers.IO).launch {
            val report = hardwareOptimizer.runOptimization()
            withContext(Dispatchers.Main) {
                onEvaluateJs?.invoke("if (typeof window.onHardwareOptimizationComplete === 'function') window.onHardwareOptimizationComplete(${report.toJson()});")
            }
        }
    }

    /**
     * Opens native Android System Settings. Never traps the user.
     */
    @JavascriptInterface
    fun openAndroidSettings(): Boolean {
        return try {
            val intent = Intent(Settings.ACTION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Throwable) {
            launchApp("com.android.settings")
        }
    }

    /**
     * Emergency Exit / Launcher Switcher.
     * Opens Android's default home selector so the user can easily return to the stock launcher.
     */
    @JavascriptInterface
    fun openHomeSettings(): Boolean {
        return try {
            val intent = Intent(Settings.ACTION_HOME_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Throwable) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                true
            } catch (_: Throwable) {
                openAndroidSettings()
            }
        }
    }

    /**
     * Opens native Wi-Fi settings for wireless OBD2 / internet hotspot.
     */
    @JavascriptInterface
    fun openWifiSettings(): Boolean {
        return try {
            val intent = Intent(Settings.ACTION_WIFI_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Throwable) {
            openAndroidSettings()
        }
    }

    /**
     * Opens the car's real OEM Bluetooth app first (since AC8227L strips Bluetooth from Android Settings),
     * falling back to standard Android Bluetooth Settings only when no OEM BT app is installed.
     */
    @JavascriptInterface
    fun openBluetoothSettings(): Boolean {
        return openOemBluetoothApp()
    }

    /**
     * Opens the head unit's factory Vehicle / Car Settings app (where AC8227L/WJ exposes OEM MCU Reboot).
     */
    @JavascriptInterface
    fun openCarVehicleSettings(): Boolean {
        return try {
            val knownCarPkgs = listOf(
                "com.hcn.autosetting",
                "com.xyauto.carsetting", "com.xygala.carsetting", "com.ts.carsetting",
                "com.autochips.carsetting", "com.qf.carsetting", "com.wj.carsetting",
                "com.syu.carset", "com.tw.carsetting", "com.forfan.carsetting",
                "com.jancar.carsetting", "com.atc.carsetting", "com.zxdz.carsetting"
            )
            for (pkg in knownCarPkgs) {
                val launch = packageManager.getLaunchIntentForPackage(pkg)
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launch)
                    return true
                }
            }
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val activities = packageManager.queryIntentActivities(mainIntent, 0)
            for (ri in activities) {
                val ai = ri.activityInfo ?: continue
                val pkg = ai.packageName ?: continue
                if (pkg == context.packageName || pkg == "com.android.settings") continue
                val label = try { ri.loadLabel(packageManager)?.toString()?.lowercase(Locale.ROOT) ?: "" } catch (_: Throwable) { "" }
                val low = "${pkg.lowercase(Locale.ROOT)}/${(ai.name ?: "").lowercase(Locale.ROOT)} $label"
                if (low.contains("carsetting") || low.contains("carset") || low.contains("vehículo") ||
                    low.contains("vehiculo") || low.contains("ajustes del coche") || low.contains("car settings")
                ) {
                    val intent = Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_LAUNCHER)
                        component = ComponentName(pkg, ai.name)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    return true
                }
            }
            openAndroidSettings()
        } catch (_: Throwable) {
            openAndroidSettings()
        }
    }

    /**
     * Attempts to reboot the Android head unit via OEM MCU broadcasts, root `su`, or PowerManager.
     * Returns JSON indicating whether a privileged reboot succeeded or manual RST/ignition is needed.
     */
    @JavascriptInterface
    fun rebootDevice(): String {
        var dispatched = false
        // 1. Try standard Chinese AC8227L / XYAuto / TS / AutoChips / WJ MCU reboot broadcasts
        val mcuIntents = listOf(
            Intent("com.xyauto.broadcast.REBOOT"),
            Intent("com.xyauto.broadcast.SYSTEM_REBOOT"),
            Intent("xyauto.intent.action.REBOOT"),
            Intent("com.ts.MainUI.REBOOT"),
            Intent("com.autochips.ACTION_REBOOT"),
            Intent("com.syu.ms.REBOOT"),
            Intent("com.forfan.REBOOT"),
            Intent("com.tw.action.REBOOT"),
            Intent("com.qf.action.REBOOT"),
            Intent("com.atc.action.REBOOT"),
            Intent("com.winca.action.REBOOT")
        )
        for (intent in mcuIntents) {
            try { context.sendBroadcast(intent) } catch (_: Throwable) {}
        }
        // 2. Try root su reboot (bounded timeout so bridge never blocks)
        try {
            val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", "reboot"))
            if (proc.waitFor(2, java.util.concurrent.TimeUnit.SECONDS) && proc.exitValue() == 0) dispatched = true
            else proc.destroy()
        } catch (_: Throwable) {}
        if (!dispatched) {
            try {
                val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", "svc power reboot"))
                if (proc.waitFor(2, java.util.concurrent.TimeUnit.SECONDS) && proc.exitValue() == 0) dispatched = true
                else proc.destroy()
            } catch (_: Throwable) {}
        }
        // 3. Try PowerManager.reboot (works only on system-signed ROMs)
        if (!dispatched) {
            try {
                val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                pm?.reboot("joyos_user_reboot")
                dispatched = true
            } catch (_: Throwable) {}
        }
        val msg = if (dispatched) {
            "Reiniciando pantalla..."
        } else {
            "Esta tablet no tiene root: usa el botón físico RST o apaga/enciende el switch"
        }
        if (!dispatched) {
            try { Toast.makeText(context, msg, Toast.LENGTH_LONG).show() } catch (_: Throwable) {}
        }
        return JSONObject().apply {
            put("ok", dispatched)
            put("message", msg)
        }.toString()
    }

    /**
     * Re-enables all factory OEM launchers and restores standard animations (Safety Rollback).
     */
    @JavascriptInterface
    fun restoreFactoryLaunchers(): Boolean {
        return try {
            val packages = listOf(
                "com.android.launcher3",
                "com.fyt.launcher",
                "com.ts.main",
                "com.xyauto.launcher",
                "com.autochips.carplay"
            )
            packages.forEach { pkg ->
                try { Runtime.getRuntime().exec(arrayOf("su", "-c", "pm enable $pkg")).waitFor() } catch (_: Throwable) {}
            }
            try { Runtime.getRuntime().exec(arrayOf("su", "-c", "settings put global window_animation_scale 1.0")).waitFor() } catch (_: Throwable) {}
            try { Runtime.getRuntime().exec(arrayOf("su", "-c", "settings put global transition_animation_scale 1.0")).waitFor() } catch (_: Throwable) {}
            try { Runtime.getRuntime().exec(arrayOf("su", "-c", "settings put global animator_duration_scale 1.0")).waitFor() } catch (_: Throwable) {}
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun collectUniqueStorageRoots(includeInternalFolders: Boolean, includeUsb: Boolean): List<File> {
        val roots = mutableListOf<File>()
        val seenCanonical = mutableSetOf<String>()
        val mountedStorageVolNames = mutableSetOf<String>()

        fun addRootIfUnique(dir: File?, recordVolName: Boolean = false) {
            if (dir == null || !dir.exists() || !dir.isDirectory || !dir.canRead()) return
            val canon = try { dir.canonicalPath } catch (_: Throwable) { dir.absolutePath }
            if (seenCanonical.add(canon)) {
                roots.add(dir)
                if (recordVolName) mountedStorageVolNames.add(dir.name.lowercase(Locale.ROOT))
            }
        }

        if (includeUsb) {
            // Prefer user-space /storage/<vol> bind mounts first
            val storageRoot = File("/storage")
            if (storageRoot.exists() && storageRoot.isDirectory) {
                storageRoot.listFiles()?.forEach { file ->
                    val name = file.name.lowercase(Locale.ROOT)
                    if (file.isDirectory && name != "emulated" && name != "self" && file.canRead()) {
                        addRootIfUnique(file, recordVolName = true)
                    }
                }
            }
            try {
                context.getExternalFilesDirs(null)?.forEach { dir ->
                    if (dir != null && Environment.isExternalStorageRemovable(dir)) {
                        var root: File? = dir
                        while (root?.parentFile != null && root.parentFile?.absolutePath != "/storage") {
                            root = root.parentFile
                        }
                        addRootIfUnique(root, recordVolName = true)
                    }
                }
            } catch (_: Throwable) {}

            listOf("/storage/usb0", "/storage/usb1", "/storage/usbotg", "/mnt/usb_storage").forEach { p ->
                addRootIfUnique(File(p), recordVolName = true)
            }

            // Only include /mnt/media_rw/<vol> when /storage/<vol> was NOT already mounted (prevents duplicate listings)
            val mntMedia = File("/mnt/media_rw")
            if (mntMedia.exists() && mntMedia.isDirectory) {
                mntMedia.listFiles()?.forEach { file ->
                    val volLow = file.name.lowercase(Locale.ROOT)
                    if (file.isDirectory && file.canRead() && !mountedStorageVolNames.contains(volLow)) {
                        addRootIfUnique(file, recordVolName = true)
                    }
                }
            }
        }

        if (includeInternalFolders) {
            listOf(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                File("/storage/emulated/0/Music"),
                File("/storage/emulated/0/Download")
            ).forEach { f ->
                addRootIfUnique(f, recordVolName = false)
            }
        }

        return roots
    }

    private fun deduplicateScannedFiles(rawFiles: List<File>): List<File> {
        // Order /storage/... ahead of /mnt/media_rw/... so user-friendly paths always win
        val sorted = rawFiles.sortedBy { if (it.absolutePath.startsWith("/storage/")) 0 else 1 }
        val unique = mutableListOf<File>()
        val seenCanonical = mutableSetOf<String>()
        val seenSignatures = mutableSetOf<String>()
        for (file in sorted) {
            val canon = try { file.canonicalPath } catch (_: Throwable) { file.absolutePath }
            if (!seenCanonical.add(canon)) continue
            val sig = "${file.name.lowercase(Locale.ROOT)}|${file.length()}|${file.lastModified()}"
            if (seenSignatures.add(sig)) {
                unique.add(file)
            }
        }
        return unique
    }

    /**
     * Scans real files from connected USB drives in glovebox or internal storage.
     * Deduplicates bind-mounted paths (/storage/udisk2 vs /mnt/media_rw/udisk2).
     */
    @JavascriptInterface
    fun getStorageFiles(driveType: String): String {
        return try {
            val fileList = JSONArray()
            val targetDirs = if (driveType.equals("usb", ignoreCase = true)) {
                collectUniqueStorageRoots(includeInternalFolders = false, includeUsb = true)
            } else {
                listOfNotNull(
                    Environment.getExternalStorageDirectory(),
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
                ).let { raw ->
                    val seen = mutableSetOf<String>()
                    raw.filter { d ->
                        d.exists() && d.isDirectory && d.canRead() &&
                            seen.add(try { d.canonicalPath } catch (_: Throwable) { d.absolutePath })
                    }
                }
            }

            val validExtensions = setOf("apk", "mp3", "flac", "wav", "m4a", "aac", "ogg", "wma", "mp4", "mkv", "avi", "pdf")
            val foundFiles = mutableListOf<File>()
            val visitedDirCanonical = mutableSetOf<String>()

            fun scanDir(dir: File, depth: Int) {
                if (depth > 3 || foundFiles.size >= 160) return
                val canonDir = try { dir.canonicalPath } catch (_: Throwable) { dir.absolutePath }
                if (!visitedDirCanonical.add(canonDir)) return
                val entries = dir.listFiles() ?: return
                for (entry in entries) {
                    if (entry.isDirectory && !entry.name.startsWith(".")) {
                        scanDir(entry, depth + 1)
                    } else if (entry.isFile) {
                        val ext = entry.extension.lowercase()
                        if (validExtensions.contains(ext)) {
                            foundFiles.add(entry)
                        }
                    }
                }
            }

            for (dir in targetDirs) {
                scanDir(dir, 0)
            }

            val dedupedFiles = deduplicateScannedFiles(foundFiles).take(80)
            for (file in dedupedFiles) {
                val ext = file.extension.lowercase()
                val isApk = ext == "apk"
                val isAudio = ext in setOf("mp3", "flac", "wav", "m4a", "aac", "ogg", "wma")
                val item = JSONObject().apply {
                    put("id", "f_" + file.absolutePath.hashCode())
                    put("name", file.name)
                    put("path", file.absolutePath)
                    put("size", formatFileSize(file.length()))
                    put("bytes", file.length())
                    put("ext", ext)
                    put("isApk", isApk)
                    put("isAudio", isAudio)
                    put("drive", driveType)
                    put("lastModified", file.lastModified())
                }
                fileList.put(item)
            }

            fileList.toString()
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "Error scanning storage files: ${e.message}")
            "[]"
        }
    }

    /**
     * Returns real-time GPS location, bearing, speed, accuracy, provider, satellite UTC time, and fix state.
     */
    @JavascriptInterface
    fun getGpsLocation(): String {
        return try {
            val data = getGpsData?.invoke() ?: GpsData()
            val json = JSONObject().apply {
                put("lat", data.latitude)
                put("lon", data.longitude)
                put("latitude", data.latitude)
                put("longitude", data.longitude)
                put("speed", data.speedKmh)
                put("bearing", data.bearing)
                put("altitude", data.altitude)
                put("hasFix", data.hasFix)
                put("tripKm", data.tripKm)
                put("provider", data.provider)
                put("accuracy", data.accuracyM.toDouble())
                put("gpsTimeMs", data.gpsTimeMs)
            }
            json.toString()
        } catch (_: Throwable) {
            "{\"lat\":4.6534,\"lon\":-74.0836,\"latitude\":4.6534,\"longitude\":-74.0836,\"speed\":0,\"bearing\":0,\"altitude\":2600,\"hasFix\":false,\"tripKm\":0,\"provider\":\"standby\",\"accuracy\":-1,\"gpsTimeMs\":0}"
        }
    }

    /**
     * Scans automotive USB flash drives and internal storage for audio files.
     * Deduplicates bind-mounted directories and extracts ID3 metadata cleanly.
     */
    @JavascriptInterface
    fun getMusicFiles(): String {
        return try {
            val musicList = JSONArray()
            val targetDirs = collectUniqueStorageRoots(includeInternalFolders = true, includeUsb = true)

            val validAudioExts = setOf("mp3", "flac", "wav", "m4a", "aac", "ogg")
            val foundAudio = mutableListOf<File>()
            val visitedDirCanonical = mutableSetOf<String>()

            fun scanDir(dir: File, depth: Int) {
                if (depth > 4 || foundAudio.size >= 160) return
                val canonDir = try { dir.canonicalPath } catch (_: Throwable) { dir.absolutePath }
                if (!visitedDirCanonical.add(canonDir)) return
                val entries = dir.listFiles() ?: return
                for (entry in entries) {
                    if (entry.isDirectory && !entry.name.startsWith(".")) {
                        scanDir(entry, depth + 1)
                    } else if (entry.isFile) {
                        val ext = entry.extension.lowercase()
                        if (validAudioExts.contains(ext)) {
                            foundAudio.add(entry)
                        }
                    }
                }
            }

            for (dir in targetDirs) {
                scanDir(dir, 0)
            }

            val dedupedAudio = deduplicateScannedFiles(foundAudio).take(120)
            val mmr = MediaMetadataRetriever()
            for ((idx, file) in dedupedAudio.withIndex()) {
                var title = file.nameWithoutExtension
                var artist = "Desconocido"
                var album = if (file.absolutePath.contains("usb") || file.absolutePath.contains("mnt")) "Memoria USB" else "Almacenamiento Local"
                var durationSec = 210
                var coverDataUri = ""
                var color1 = ""
                var color2 = ""
                var hasEmbeddedArt = false

                try {
                    mmr.setDataSource(file.absolutePath)
                    val metaTitle = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                    val metaArtist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                    val metaAlbum = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                    val metaDur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)

                    if (!metaTitle.isNullOrBlank()) title = metaTitle.trim()
                    if (!metaArtist.isNullOrBlank()) artist = metaArtist.trim()
                    if (!metaAlbum.isNullOrBlank()) album = metaAlbum.trim()
                    val durMs = metaDur?.toLongOrNull() ?: 0L
                    if (durMs > 0) durationSec = (durMs / 1000).toInt()

                    val pic = try { mmr.embeddedPicture } catch (_: Throwable) { null }
                    if (pic != null && pic.isNotEmpty()) {
                        hasEmbeddedArt = true
                        // Inline data URI for the first 20 tracks; larger libraries lazy-load via getTrackArtwork()
                        if (idx < 20) {
                            val artRes = JoyMediaArtworkHelper.processBytesToArtwork(pic, maxDim = 220, quality = 76)
                            if (artRes != null) {
                                coverDataUri = artRes.dataUri
                                color1 = artRes.color1
                                color2 = artRes.color2
                            }
                        }
                    }
                } catch (_: Throwable) {
                    if (title.contains(" - ")) {
                        val parts = title.split(" - ", limit = 2)
                        artist = parts[0].trim()
                        title = parts[1].trim()
                    }
                }

                val cleanTitle = cleanMediaField(title).ifEmpty { decodeMediaText(file.nameWithoutExtension) }
                val cleanArtist = cleanMediaField(artist).ifEmpty { "Desconocido" }
                val cleanAlbum = cleanMediaField(album).ifEmpty { "Audio Local" }
                val item = JSONObject().apply {
                    put("id", "m_" + file.absolutePath.hashCode())
                    put("title", cleanTitle)
                    put("artist", cleanArtist)
                    put("album", cleanAlbum)
                    put("durationSec", durationSec)
                    put("path", file.absolutePath)
                    put("uri", "file://" + file.absolutePath)
                    put("source", if (file.absolutePath.contains("usb") || file.absolutePath.contains("mnt")) "usb" else "internal")
                    put("size", formatFileSize(file.length()))
                    put("hasEmbeddedArt", hasEmbeddedArt)
                    if (coverDataUri.isNotEmpty()) put("coverDataUri", coverDataUri)
                    if (color1.isNotEmpty()) put("color1", color1)
                    if (color2.isNotEmpty()) put("color2", color2)
                }
                musicList.put(item)
            }
            try { mmr.release() } catch (_: Throwable) {}

            musicList.toString()
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "Error scanning music files: ${e.message}")
            "[]"
        }
    }

    /**
     * Lazy artwork extraction for local/USB audio tracks (keeps initial getMusicFiles() JSON compact).
     */
    @JavascriptInterface
    fun getTrackArtwork(filePath: String): String {
        if (filePath.isBlank()) return "{\"ok\":false}"
        val mmr = MediaMetadataRetriever()
        return try {
            val f = File(filePath)
            if (!f.exists() || !f.canRead()) return "{\"ok\":false}"
            mmr.setDataSource(f.absolutePath)
            val pic = mmr.embeddedPicture ?: return "{\"ok\":false}"
            val res = JoyMediaArtworkHelper.processBytesToArtwork(pic, maxDim = 260, quality = 78)
                ?: return "{\"ok\":false}"
            JSONObject().apply {
                put("ok", true)
                put("coverDataUri", res.dataUri)
                put("color1", res.color1)
                put("color2", res.color2)
            }.toString()
        } catch (_: Throwable) {
            "{\"ok\":false}"
        } finally {
            try { mmr.release() } catch (_: Throwable) {}
        }
    }

    // --- LIVE BLUETOOTH AVRCP / MEDIA SESSION TRACKING ---

    private val btMetaLock = Any()
    private val mediaBridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var artworkLookupJob: Job? = null

    @Volatile private var lastBtTitle: String = ""
    @Volatile private var lastBtArtist: String = ""
    @Volatile private var lastBtAlbum: String = ""
    @Volatile private var lastBtDurationSec: Int = 210
    @Volatile private var lastBtPositionSec: Int = -1
    @Volatile private var lastBtPlaying: Boolean = false
    @Volatile private var lastBtPlayingUpdatedMs: Long = 0L

    fun isBtMediaPlayingNow(): Boolean {
        return lastBtPlaying && (SystemClock.elapsedRealtime() - lastBtPlayingUpdatedMs) < 120_000L
    }
    @Volatile private var lastBtActionSource: String = ""
    @Volatile private var lastBtSourceApp: String = ""
    @Volatile private var lastBtCoverDataUri: String = ""
    @Volatile private var lastBtColor1: String = ""
    @Volatile private var lastBtColor2: String = ""
    @Volatile private var lastBtQueueJson: String = "[]"
    @Volatile private var lastBtSupportsSeek: Boolean = true
    @Volatile private var lastBtPositionUpdatedMs: Long = 0L
    @Volatile private var lastRawBtPosSec: Int = -1
    @Volatile private var lastRawBtPosTrackKey: String = ""
    @Volatile private var lastRawBtPosChangedMs: Long = 0L
    @Volatile private var btPositionStalled: Boolean = false
    @Volatile private var btSawRealPosInSession: Boolean = false

    companion object {
        private val PLUS_WORD_JOIN_REGEX = Regex("[A-Za-z0-9ÁÉÍÓÚÑáéíóúñ\\)\\]\\.'\"!?]\\+[A-Za-z0-9ÁÉÍÓÚÑáéíóúñ\\(\\['\"]")
        private val PLACEHOLDER_MEDIA_VALUES = setOf(
            "not provided", "<unknown>", "unknown", "unknown artist", "unknown album",
            "no title", "n/a", "null", "none", "undefined"
        )

        fun decodeMediaText(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            var s = raw.trim()
            if (s.contains('%')) {
                try {
                    val safe = s.replace("+", "%2B")
                    s = URLDecoder.decode(safe, "UTF-8")
                } catch (_: Throwable) {}
            }
            if (s.contains('+') && !s.contains(' ') && !s.contains("++") && PLUS_WORD_JOIN_REGEX.containsMatchIn(s)) {
                s = s.replace('+', ' ')
            }
            return s.replace(Regex("\\s{2,}"), " ").trim()
        }

        fun cleanMediaField(raw: String?): String {
            val decoded = decodeMediaText(raw)
            if (decoded.isEmpty()) return ""
            return if (PLACEHOLDER_MEDIA_VALUES.contains(decoded.lowercase(Locale.ROOT))) "" else decoded
        }
    }

    private fun buildBtMetadataJson(): JSONObject {
        val dur = if (lastBtDurationSec > 0) lastBtDurationSec else 210
        val computedPos = if (lastBtPositionSec >= 0) {
            if (lastBtPlaying && !btPositionStalled && lastBtPositionUpdatedMs > 0L) {
                val deltaSec = ((SystemClock.elapsedRealtime() - lastBtPositionUpdatedMs).coerceAtLeast(0L) / 1000L).toInt()
                (lastBtPositionSec + deltaSec).coerceIn(0, dur)
            } else {
                lastBtPositionSec.coerceIn(0, dur)
            }
        } else {
            -1
        }
        return JSONObject().apply {
            put("title", lastBtTitle)
            put("artist", if (lastBtArtist.isNotBlank()) lastBtArtist else "Bluetooth Audio")
            put("album", if (lastBtAlbum.isNotBlank()) lastBtAlbum else "A2DP Stream")
            put("durationSec", dur)
            put("positionSec", computedPos)
            put("positionStalled", btPositionStalled)
            put("playing", lastBtPlaying)
            put("source", lastBtActionSource)
            put("sourceApp", lastBtSourceApp)
            put("supportsSeek", lastBtSupportsSeek)
            put("hasNotificationAccess", JoyMediaNotificationListener.isEnabled(context))
            put("queue", try { JSONArray(lastBtQueueJson) } catch (_: Throwable) { JSONArray() })
            if (lastBtCoverDataUri.isNotEmpty()) put("coverDataUri", lastBtCoverDataUri)
            if (lastBtColor1.isNotEmpty()) put("color1", lastBtColor1)
            if (lastBtColor2.isNotEmpty()) put("color2", lastBtColor2)
        }
    }

    fun updateLiveBtMetadata(
        title: String?,
        artist: String?,
        album: String?,
        durationSec: Int,
        isPlaying: Boolean?,
        sourceAction: String,
        positionSec: Int = -1,
        coverDataUri: String? = null,
        color1: String? = null,
        color2: String? = null,
        sourceApp: String? = null,
        artUrlHint: String? = null,
        queueJson: String? = null,
        supportsSeek: Boolean = true
    ) {
        var needOnlineLookup = false
        var queryTitle = ""
        var queryArtist = ""
        var saveArtToDisk: JoyMediaArtworkHelper.ArtworkResult? = null
        val json: JSONObject

        synchronized(btMetaLock) {
            val nowElapsed = SystemClock.elapsedRealtime()
            val nextTitle = cleanMediaField(title)
            val nextArtist = cleanMediaField(artist)
            val nextAlbum = cleanMediaField(album)
            val trackChanged = nextTitle.isNotEmpty() && (
                !nextTitle.equals(lastBtTitle, ignoreCase = true) ||
                    (nextArtist.isNotEmpty() && !nextArtist.equals(lastBtArtist, ignoreCase = true))
                )

            if (trackChanged) {
                lastBtArtist = ""
                lastBtAlbum = ""
                lastBtCoverDataUri = ""
                lastBtColor1 = ""
                lastBtColor2 = ""
                lastRawBtPosSec = -1
                lastRawBtPosTrackKey = ""
                lastRawBtPosChangedMs = nowElapsed
                btPositionStalled = false
                if (positionSec < 0) {
                    lastBtPositionSec = 0
                    lastBtPositionUpdatedMs = nowElapsed
                }
                if (queueJson == null) lastBtQueueJson = "[]"
            }

            if (nextTitle.isNotEmpty()) lastBtTitle = nextTitle
            if (nextArtist.isNotEmpty()) lastBtArtist = nextArtist
            if (nextAlbum.isNotEmpty()) lastBtAlbum = nextAlbum
            if (durationSec > 0) lastBtDurationSec = durationSec

            val curTrackKey = "${lastBtTitle.lowercase(Locale.ROOT)}|${lastBtArtist.lowercase(Locale.ROOT)}"
            if (positionSec >= 0) {
                if (positionSec > 0) btSawRealPosInSession = true
                if (!trackChanged && curTrackKey == lastRawBtPosTrackKey && positionSec == lastRawBtPosSec) {
                    if ((positionSec > 0 || btSawRealPosInSession) && (nowElapsed - lastRawBtPosChangedMs) >= 1800L) {
                        btPositionStalled = true
                    }
                } else {
                    lastRawBtPosSec = positionSec
                    lastRawBtPosTrackKey = curTrackKey
                    lastRawBtPosChangedMs = nowElapsed
                    btPositionStalled = false
                }
                lastBtPositionSec = positionSec
                lastBtPositionUpdatedMs = nowElapsed
            } else if (isPlaying != null && isPlaying != lastBtPlaying && lastBtPositionSec >= 0 && lastBtPositionUpdatedMs > 0L) {
                if (!isPlaying && lastBtPlaying) {
                    if (!btPositionStalled) {
                        val deltaSec = ((nowElapsed - lastBtPositionUpdatedMs).coerceAtLeast(0L) / 1000L).toInt()
                        val capDur = if (lastBtDurationSec > 0) lastBtDurationSec else 210
                        lastBtPositionSec = (lastBtPositionSec + deltaSec).coerceIn(0, capDur)
                    }
                    btPositionStalled = false
                }
                lastBtPositionUpdatedMs = nowElapsed
            }
            if (isPlaying != null) {
                lastBtPlaying = isPlaying
                lastBtPlayingUpdatedMs = nowElapsed
                if (!isPlaying) btPositionStalled = false
            }
            if (sourceAction.isNotBlank()) lastBtActionSource = sourceAction
            if (!sourceApp.isNullOrBlank()) lastBtSourceApp = sourceApp
            if (!queueJson.isNullOrBlank()) lastBtQueueJson = queueJson
            lastBtSupportsSeek = supportsSeek

            if (!coverDataUri.isNullOrBlank()) {
                lastBtCoverDataUri = coverDataUri
                if (!color1.isNullOrBlank()) lastBtColor1 = color1
                if (!color2.isNullOrBlank()) lastBtColor2 = color2
                if (lastBtTitle.isNotBlank()) {
                    queryTitle = lastBtTitle
                    queryArtist = lastBtArtist
                    saveArtToDisk = JoyMediaArtworkHelper.ArtworkResult(
                        dataUri = lastBtCoverDataUri,
                        color1 = lastBtColor1.ifBlank { "#06b6d4" },
                        color2 = lastBtColor2.ifBlank { "#3b82f6" }
                    )
                }
            } else if (lastBtCoverDataUri.isEmpty() && lastBtTitle.isNotBlank()) {
                needOnlineLookup = true
                queryTitle = lastBtTitle
                queryArtist = lastBtArtist
            }

            json = buildBtMetadataJson()
        }

        onEvaluateJs?.invoke("if (typeof window.onBtMusicMetadata === 'function') window.onBtMusicMetadata($json);")

        saveArtToDisk?.let { artToSave ->
            mediaBridgeScope.launch {
                JoyMediaArtworkHelper.saveToCache(context, queryTitle, queryArtist, artToSave)
            }
        }

        if (needOnlineLookup) {
            artworkLookupJob?.cancel()
            artworkLookupJob = mediaBridgeScope.launch {
                val artRes = JoyMediaArtworkHelper.fetchArtworkForTrack(
                    title = queryTitle,
                    artist = queryArtist,
                    urlHint = artUrlHint,
                    context = context
                )
                if (artRes != null) {
                    var updatedJson: JSONObject? = null
                    synchronized(btMetaLock) {
                        if (lastBtTitle.equals(queryTitle, ignoreCase = true) && lastBtCoverDataUri.isEmpty()) {
                            lastBtCoverDataUri = artRes.dataUri
                            lastBtColor1 = artRes.color1
                            lastBtColor2 = artRes.color2
                            updatedJson = buildBtMetadataJson()
                        }
                    }
                    updatedJson?.let { payload ->
                        onEvaluateJs?.invoke("if (typeof window.onBtMusicMetadata === 'function') window.onBtMusicMetadata($payload);")
                    }
                }
            }
        }
    }

    @JavascriptInterface
    fun getBtMusicMetadata(): String {
        return try {
            synchronized(btMetaLock) {
                buildBtMetadataJson().toString()
            }
        } catch (_: Throwable) {
            "{}"
        }
    }

    @JavascriptInterface
    fun syncBtMusicNow(): String {
        try {
            onSyncBtMusicNow?.invoke()
        } catch (_: Throwable) {}
        return getBtMusicMetadata()
    }

    /**
     * Fetches a real road-following driving route on Dispatchers.IO across multiple OSRM providers
     * (including a cleartext HTTP fallback so Android 8.1 devices with outdated root CAs still
     * calculate full street-by-street navigation routes and turn-by-turn maneuvers).
     */
    @JavascriptInterface
    fun fetchDrivingRouteAsync(reqId: Int, fromLat: Double, fromLon: Double, toLat: Double, toLon: Double) {
        mediaBridgeScope.launch(Dispatchers.IO) {
            var lastErr = "no_route"
            if (!fromLat.isFinite() || !fromLon.isFinite() || !toLat.isFinite() || !toLon.isFinite()) {
                val failJson = JSONObject().apply {
                    put("ok", false)
                    put("reqId", reqId)
                    put("error", "invalid_coords")
                }
                onEvaluateJs?.invoke("if (typeof window.onNativeDrivingRoute === 'function') window.onNativeDrivingRoute($failJson);")
                return@launch
            }

            val coordsSeg = String.format(Locale.US, "%.6f,%.6f;%.6f,%.6f", fromLon, fromLat, toLon, toLat)
            val providers = listOf(
                "osmde-https" to "https://routing.openstreetmap.de/routed-car/route/v1/driving/$coordsSeg?overview=full&geometries=geojson&steps=true",
                "osrm-https" to "https://router.project-osrm.org/route/v1/driving/$coordsSeg?overview=full&geometries=geojson&steps=true",
                "osrm-http" to "http://router.project-osrm.org/route/v1/driving/$coordsSeg?overview=full&geometries=geojson&steps=true"
            )

            for ((providerId, urlStr) in providers) {
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 5500
                        readTimeout = 7500
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "JoyOS-Automotive-Launcher/1.1.7")
                        setRequestProperty("Accept", "application/json")
                    }
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        lastErr = "$providerId:http_$code"
                        continue
                    }
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val root = JSONObject(body)
                    val routes = root.optJSONArray("routes")
                    if (routes == null || routes.length() == 0) {
                        lastErr = "$providerId:empty_routes"
                        continue
                    }
                    val route = routes.getJSONObject(0)
                    val geom = route.optJSONObject("geometry")
                    val rawCoords = geom?.optJSONArray("coordinates")
                    if (rawCoords == null || rawCoords.length() < 2) {
                        lastErr = "$providerId:no_geometry"
                        continue
                    }

                    val totalPts = rawCoords.length()
                    val stride = if (totalPts > 1200) (totalPts / 1000).coerceAtLeast(1) else 1
                    val outCoords = JSONArray()
                    for (i in 0 until totalPts) {
                        if (stride > 1 && i != 0 && i != totalPts - 1 && (i % stride) != 0) continue
                        val pt = rawCoords.optJSONArray(i) ?: continue
                        if (pt.length() < 2) continue
                        val lon = pt.optDouble(0, Double.NaN)
                        val lat = pt.optDouble(1, Double.NaN)
                        if (!lat.isFinite() || !lon.isFinite()) continue
                        outCoords.put(JSONArray().put(lat).put(lon))
                    }
                    if (outCoords.length() < 2) {
                        lastErr = "$providerId:too_few_coords"
                        continue
                    }

                    val outSteps = JSONArray()
                    val legs = route.optJSONArray("legs")
                    val firstLeg = if (legs != null && legs.length() > 0) legs.optJSONObject(0) else null
                    val rawSteps = firstLeg?.optJSONArray("steps")
                    if (rawSteps != null) {
                        for (i in 0 until rawSteps.length()) {
                            val st = rawSteps.optJSONObject(i) ?: continue
                            val man = st.optJSONObject("maneuver")
                            val loc = man?.optJSONArray("location")
                            val sLon = if (loc != null && loc.length() >= 2) loc.optDouble(0, toLon) else toLon
                            val sLat = if (loc != null && loc.length() >= 2) loc.optDouble(1, toLat) else toLat
                            outSteps.put(JSONObject().apply {
                                put("type", man?.optString("type", "continue") ?: "continue")
                                put("modifier", man?.optString("modifier", "") ?: "")
                                put("name", st.optString("name", ""))
                                put("distance", st.optDouble("distance", 0.0))
                                put("lat", sLat)
                                put("lon", sLon)
                            })
                        }
                    }

                    val resultJson = JSONObject().apply {
                        put("ok", true)
                        put("reqId", reqId)
                        put("provider", providerId)
                        put("distance", route.optDouble("distance", 0.0))
                        put("duration", route.optDouble("duration", 0.0))
                        put("coords", outCoords)
                        put("steps", outSteps)
                    }
                    onEvaluateJs?.invoke("if (typeof window.onNativeDrivingRoute === 'function') window.onNativeDrivingRoute($resultJson);")
                    return@launch
                } catch (e: Throwable) {
                    lastErr = "$providerId:${e.javaClass.simpleName}"
                } finally {
                    try { conn?.disconnect() } catch (_: Throwable) {}
                }
            }

            val failJson = JSONObject().apply {
                put("ok", false)
                put("reqId", reqId)
                put("error", lastErr)
            }
            onEvaluateJs?.invoke("if (typeof window.onNativeDrivingRoute === 'function') window.onNativeDrivingRoute($failJson);")
        }
    }

    // ─── Native Nearby-First Map Place Search (ArcGIS Local/Category + Photon + Nominatim + Broad) ───

    private data class NativePlaceCandidate(
        val name: String,
        val subtitle: String,
        val category: String,
        val lat: Double,
        val lon: Double,
        val distM: Double,
        val source: String,
        val isMajorAdmin: Boolean = false,
        val providerScore: Double = 100.0
    )

    private fun normalizePlaceText(raw: String): String {
        val decomposed = Normalizer.normalize(raw.lowercase(Locale.ROOT).trim(), Normalizer.Form.NFD)
        return decomposed.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun haversineMetersKt(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2.0) * sin(dLat / 2.0) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2.0) * sin(dLon / 2.0)
        return r * 2.0 * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
    }

    private fun nearestColombiaCityForAddressBias(lat: Double, lon: Double): String? {
        val cities = listOf(
            Triple("Popayán", 2.4419, -76.6063),
            Triple("Cali", 3.4516, -76.5320),
            Triple("Pasto", 1.2136, -77.2811),
            Triple("Bogotá", 4.7110, -74.0721),
            Triple("Medellín", 6.2442, -75.5812),
            Triple("Neiva", 2.9273, -75.2819),
            Triple("Armenia", 4.5339, -75.6811),
            Triple("Pereira", 4.8133, -75.6961),
            Triple("Palmira", 3.5394, -76.3036),
            Triple("Santander de Quilichao", 3.0094, -76.4849)
        )
        var bestName: String? = null
        var bestDist = 45000.0
        for ((name, cLat, cLon) in cities) {
            val d = haversineMetersKt(lat, lon, cLat, cLon)
            if (d < bestDist) {
                bestDist = d
                bestName = name
            }
        }
        return bestName
    }

    private fun enrichStreetAddressQuery(trimmed: String, biasLat: Double, biasLon: Double): String {
        val norm = normalizePlaceText(trimmed)
        val looksLikeStreet = Regex("^(?:calle|cll|cl|carrera|cra|cr|kr|avenida|av|transversal|tv|diagonal|dg|manzana|mz)\\b").containsMatchIn(norm)
        if (!looksLikeStreet || trimmed.contains(",")) return trimmed
        val city = nearestColombiaCityForAddressBias(biasLat, biasLon) ?: return trimmed
        val normCity = normalizePlaceText(city)
        return if (norm.contains(normCity)) trimmed else "$trimmed, $city"
    }

    private fun computePlaceRelevanceScoreKt(cand: NativePlaceCandidate, normQ: String, isCategoryQuery: Boolean): Double {
        if (isCategoryQuery) {
            val catScore = if (cand.source == "arcgis_cat") 95.0 else 92.0
            return catScore
        }
        val normName = normalizePlaceText(cand.name)
        val normSub = normalizePlaceText(cand.subtitle)
        val fullHay = "$normName $normSub".trim()
        val qTokens = normQ.split(" ").filter { it.isNotEmpty() }
        val nameTokens = normName.split(" ").filter { it.isNotEmpty() }.toSet()
        val fullTokens = fullHay.split(" ").filter { it.isNotEmpty() }.toSet()

        var rel = when {
            normName == normQ -> 100.0
            normName.startsWith("$normQ ") || normName.endsWith(" $normQ") || normName.contains(" $normQ ") -> 94.0
            normName.startsWith(normQ) -> 91.0
            qTokens.isNotEmpty() && qTokens.all { tok -> nameTokens.contains(tok) || normName.contains(tok) } -> 88.0
            normName.contains(normQ) -> 85.0
            qTokens.isNotEmpty() && qTokens.all { tok -> fullTokens.contains(tok) || fullHay.contains(tok) } -> 80.0
            qTokens.isNotEmpty() -> {
                val matched = qTokens.count { tok -> fullTokens.contains(tok) || fullHay.contains(tok) }
                if (matched > 0) 48.0 + (26.0 * matched / qTokens.size.toDouble()) else 32.0
            }
            else -> 40.0
        }

        // Demote auxiliary sub-nodes like "Parqueadero Exito" when user searched "Exito" (not "parqueadero")
        val catLow = cand.category.lowercase(Locale.ROOT)
        val queryWantsParking = normQ.contains("parque") || normQ.contains("parking") || normQ.contains("estacion")
        if (!queryWantsParking && (catLow == "parking" || normName.startsWith("parqueadero "))) {
            rel -= 14.0
        }

        // Boost major landmarks (malls, hospitals, airports, terminals, universities) above minor offices/sub-nodes
        if (catLow in setOf("mall", "shopping center", "shopping_center", "airport", "hospital", "bus_station", "university", "commercial")) {
            rel += 9.0
        }

        // Promote exact major city/municipality match (e.g. searching "Cali" or "Pasto" from Popayan)
        if (cand.isMajorAdmin && normName == normQ) {
            rel += 24.0
        }

        // Slight provider quality tie-breaker
        if (cand.providerScore in 1.0..99.0 && cand.providerScore < 80.0) {
            rel -= (80.0 - cand.providerScore) * 0.25
        }
        return rel.coerceIn(0.0, 128.0)
    }

    private fun computeProximityScoreKt(distM: Double): Double {
        val distKm = (distM / 1000.0).coerceAtLeast(0.0)
        return 100.0 / (1.0 + ln(1.0 + distKm * 0.85) * 0.65)
    }

    private fun resolveArcGisCategoryForSpanishQuery(normQuery: String): String? {
        return when {
            normQuery in setOf("gasolina", "gasolinera", "gasolineras", "bomba", "bombas", "combustible", "estacion de servicio", "eds", "tanquear") ->
                "Gas Station"
            normQuery in setOf("farmacia", "farmacias", "drogueria", "droguerias") ->
                "Pharmacy"
            normQuery in setOf("parqueadero", "parqueaderos", "parqueo", "estacionamiento", "parking") ->
                "Parking"
            normQuery in setOf("supermercado", "supermercados", "mercado", "mercados", "tienda", "tiendas") ->
                "Grocery,Supermarket"
            normQuery in setOf("hospital", "hospitales", "clinica", "clinicas", "urgencias", "salud") ->
                "Hospital,Medical Clinic"
            normQuery in setOf("restaurante", "restaurantes", "comida", "almuerzo", "cena", "cafe", "cafeteria") ->
                "Food,Coffee Shop"
            normQuery in setOf("taller", "talleres", "mecanico", "mecanica", "montallantas", "llantas", "lavadero", "autolavado") ->
                "Automotive Repair,Car Wash,Auto Parts"
            normQuery in setOf("cajero", "cajeros", "banco", "bancos", "atm") ->
                "ATM,Bank"
            normQuery in setOf("hotel", "hoteles", "hospedaje") ->
                "Hotel"
            normQuery in setOf("centro comercial", "centros comerciales", "mall") ->
                "Shopping Center"
            normQuery in setOf("parque", "parques") ->
                "Park"
            else -> null
        }
    }

    private fun httpGetJsonText(urlStr: String, connectMs: Int = 4200, readMs: Int = 5200): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = connectMs
                readTimeout = readMs
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "JoyOS-Automotive-Launcher/1.1.27 (Android)")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Accept-Language", "es-CO,es;q=0.9")
            }
            if (conn.responseCode in 200..299) {
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } else null
        } catch (_: Throwable) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun fetchArcGisSearchKt(
        query: String,
        biasLat: Double,
        biasLon: Double,
        localOnly: Boolean,
        categoryOverride: String? = null
    ): List<NativePlaceCandidate> {
        val out = mutableListOf<NativePlaceCandidate>()
        val encQ = URLEncoder.encode(query, "UTF-8")
        val sb = StringBuilder("https://geocode.arcgis.com/arcgis/rest/services/World/GeocodeServer/findAddressCandidates?f=json&forStorage=false&langCode=es")
        if (!categoryOverride.isNullOrBlank()) {
            sb.append("&category=").append(URLEncoder.encode(categoryOverride, "UTF-8"))
        } else {
            sb.append("&SingleLine=").append(encQ)
        }
        sb.append(String.format(Locale.US, "&location=%.5f,%.5f", biasLon, biasLat))
        if (localOnly) {
            val delta = 0.35
            sb.append(
                String.format(
                    Locale.US,
                    "&searchExtent=%.5f,%.5f,%.5f,%.5f",
                    biasLon - delta, biasLat - delta, biasLon + delta, biasLat + delta
                )
            )
            sb.append("&maxLocations=15")
        } else {
            sb.append("&countryCode=COL&maxLocations=10")
        }
        sb.append("&outFields=PlaceName,Place_addr,ShortLabel,City,Region,Type,Nbrhd,StAddr")

        val body = httpGetJsonText(sb.toString()) ?: return out
        return try {
            val root = JSONObject(body)
            val cands = root.optJSONArray("candidates") ?: return out
            for (i in 0 until cands.length()) {
                val c = cands.optJSONObject(i) ?: continue
                val cScore = c.optDouble("score", 100.0)
                if (categoryOverride == null && cScore < 65.0) continue
                val loc = c.optJSONObject("location") ?: continue
                val cLat = loc.optDouble("y", Double.NaN)
                val cLon = loc.optDouble("x", Double.NaN)
                if (!cLat.isFinite() || !cLon.isFinite() || (cLat == 0.0 && cLon == 0.0)) continue
                val at = c.optJSONObject("attributes")
                val placeName = at?.optString("PlaceName", "")?.trim().orEmpty()
                val shortLabel = at?.optString("ShortLabel", "")?.trim().orEmpty()
                val rawAddr = c.optString("address", "").trim()
                val name = when {
                    placeName.isNotEmpty() -> placeName
                    shortLabel.isNotEmpty() -> shortLabel
                    rawAddr.isNotEmpty() -> rawAddr
                    else -> "Lugar"
                }
                val placeAddr = at?.optString("Place_addr", "")?.trim().orEmpty()
                val stAddr = at?.optString("StAddr", "")?.trim().orEmpty()
                val nbrhd = at?.optString("Nbrhd", "")?.trim().orEmpty()
                val city = at?.optString("City", "")?.trim().orEmpty()
                val region = at?.optString("Region", "")?.trim().orEmpty()
                val typeStr = at?.optString("Type", "")?.trim().orEmpty()
                val sub = when {
                    placeAddr.isNotEmpty() -> placeAddr
                    else -> listOf(stAddr, nbrhd, city, region).filter { it.isNotEmpty() }.distinct().joinToString(", ")
                }
                val isAdmin = (typeStr.equals("City", ignoreCase = true) && nbrhd.isEmpty() && city.isNotEmpty() && normalizePlaceText(city) == normalizePlaceText(name)) ||
                    typeStr.equals("Subregion", ignoreCase = true) ||
                    typeStr.equals("State", ignoreCase = true)
                out.add(
                    NativePlaceCandidate(
                        name = name,
                        subtitle = sub,
                        category = typeStr,
                        lat = cLat,
                        lon = cLon,
                        distM = haversineMetersKt(biasLat, biasLon, cLat, cLon),
                        source = if (categoryOverride != null) "arcgis_cat" else if (localOnly) "arcgis_local" else "arcgis_col",
                        isMajorAdmin = isAdmin,
                        providerScore = cScore
                    )
                )
            }
            out
        } catch (_: Throwable) {
            out
        }
    }

    private fun fetchPhotonSearchKt(query: String, biasLat: Double, biasLon: Double, localBbox: Boolean = true): List<NativePlaceCandidate> {
        val out = mutableListOf<NativePlaceCandidate>()
        val encQ = URLEncoder.encode(query, "UTF-8")
        // NOTE: Photon Komoot ONLY supports default/de/en/fr (lang=es returns HTTP 400!). Always omit lang.
        val url = if (localBbox) {
            val d = 0.35
            String.format(
                Locale.US,
                "https://photon.komoot.io/api/?q=%s&lat=%.5f&lon=%.5f&bbox=%.4f,%.4f,%.4f,%.4f&limit=15&location_bias_scale=0.8",
                encQ, biasLat, biasLon, biasLon - d, biasLat - d, biasLon + d, biasLat + d
            )
        } else {
            String.format(
                Locale.US,
                "https://photon.komoot.io/api/?q=%s&lat=%.5f&lon=%.5f&limit=10&location_bias_scale=0.8",
                encQ, biasLat, biasLon
            )
        }
        val body = httpGetJsonText(url) ?: return out
        return try {
            val root = JSONObject(body)
            val feats = root.optJSONArray("features") ?: return out
            for (i in 0 until feats.length()) {
                val f = feats.optJSONObject(i) ?: continue
                val geom = f.optJSONObject("geometry") ?: continue
                val coords = geom.optJSONArray("coordinates") ?: continue
                if (coords.length() < 2) continue
                val cLon = coords.optDouble(0, Double.NaN)
                val cLat = coords.optDouble(1, Double.NaN)
                if (!cLat.isFinite() || !cLon.isFinite() || (cLat == 0.0 && cLon == 0.0)) continue
                val props = f.optJSONObject("properties") ?: JSONObject()
                val countryCode = props.optString("countrycode", "").uppercase(Locale.ROOT)
                val distM = haversineMetersKt(biasLat, biasLon, cLat, cLon)
                if (countryCode.isNotEmpty() && countryCode != "CO" && distM > 250000.0) continue
                val street = props.optString("street", "").trim()
                val house = props.optString("housenumber", "").trim()
                val streetLine = listOf(street, house).filter { it.isNotEmpty() }.joinToString(" ")
                val pName = props.optString("name", "").trim()
                val name = if (pName.isNotEmpty()) pName else if (streetLine.isNotEmpty()) streetLine else "Lugar"
                val district = props.optString("district", "").trim()
                val city = props.optString("city", "").trim()
                val county = props.optString("county", "").trim()
                val state = props.optString("state", "").trim()
                val subParts = mutableListOf<String>()
                if (pName.isNotEmpty() && streetLine.isNotEmpty()) subParts.add(streetLine)
                if (district.isNotEmpty()) subParts.add(district)
                if (city.isNotEmpty()) subParts.add(city) else if (county.isNotEmpty()) subParts.add(county)
                if (state.isNotEmpty() && !state.equals(city, ignoreCase = true)) subParts.add(state)
                val osmVal = props.optString("osm_value", "").trim()
                val pType = props.optString("type", "").trim()
                val isAdmin = pType.equals("city", ignoreCase = true) ||
                    pType.equals("town", ignoreCase = true) ||
                    pType.equals("state", ignoreCase = true)
                out.add(
                    NativePlaceCandidate(
                        name = name,
                        subtitle = subParts.distinct().joinToString(", "),
                        category = osmVal,
                        lat = cLat,
                        lon = cLon,
                        distM = distM,
                        source = "photon",
                        isMajorAdmin = isAdmin
                    )
                )
            }
            out
        } catch (_: Throwable) {
            out
        }
    }

    private fun fetchNominatimLocalKt(query: String, biasLat: Double, biasLon: Double): List<NativePlaceCandidate> {
        val out = mutableListOf<NativePlaceCandidate>()
        val encQ = URLEncoder.encode(query, "UTF-8")
        val delta = 0.32
        val vb = String.format(
            Locale.US,
            "%.4f,%.4f,%.4f,%.4f",
            biasLon - delta, biasLat + delta, biasLon + delta, biasLat - delta
        )
        val url = "https://nominatim.openstreetmap.org/search?q=$encQ&format=jsonv2&addressdetails=1&accept-language=es&countrycodes=co&viewbox=${URLEncoder.encode(vb, "UTF-8")}&bounded=1&limit=10"
        val body = httpGetJsonText(url) ?: return out
        return try {
            val rows = JSONArray(body)
            for (i in 0 until rows.length()) {
                val r = rows.optJSONObject(i) ?: continue
                val cLat = r.optString("lat", "").toDoubleOrNull() ?: continue
                val cLon = r.optString("lon", "").toDoubleOrNull() ?: continue
                if (!cLat.isFinite() || !cLon.isFinite() || (cLat == 0.0 && cLon == 0.0)) continue
                val ad = r.optJSONObject("address")
                val rawName = r.optString("name", "").trim()
                val road = ad?.optString("road", "")?.trim().orEmpty()
                val displayParts = r.optString("display_name", "").split(",")
                val name = when {
                    rawName.isNotEmpty() -> rawName
                    road.isNotEmpty() -> road
                    displayParts.isNotEmpty() && displayParts[0].trim().isNotEmpty() -> displayParts[0].trim()
                    else -> "Lugar"
                }
                val sub = listOf(
                    if (rawName.isNotEmpty() && road.isNotEmpty()) road else "",
                    ad?.optString("neighbourhood", "")?.trim().orEmpty().ifEmpty { ad?.optString("suburb", "")?.trim().orEmpty() },
                    ad?.optString("city", "")?.trim().orEmpty().ifEmpty { ad?.optString("town", "")?.trim().orEmpty() }.ifEmpty { ad?.optString("county", "")?.trim().orEmpty() },
                    ad?.optString("state", "")?.trim().orEmpty()
                ).filter { it.isNotEmpty() }.distinct().joinToString(", ")
                out.add(
                    NativePlaceCandidate(
                        name = name,
                        subtitle = sub.ifEmpty { displayParts.drop(1).take(3).joinToString(",").trim() },
                        category = r.optString("type", ""),
                        lat = cLat,
                        lon = cLon,
                        distM = haversineMetersKt(biasLat, biasLon, cLat, cLon),
                        source = "nominatim_local",
                        isMajorAdmin = false
                    )
                )
            }
            out
        } catch (_: Throwable) {
            out
        }
    }

    /**
     * Multi-engine proximity-first map search executed natively on Dispatchers.IO
     * (bypasses Android 8.1 WebView Chrome 61 CORS/User-Agent restrictions and sorts nearest first).
     */
    @JavascriptInterface
    fun searchMapPlacesAsync(reqId: Int, query: String, lat: Double, lon: Double) {
        mediaBridgeScope.launch(Dispatchers.IO) {
            val trimmed = query.trim()
            if (trimmed.length < 2 || !lat.isFinite() || !lon.isFinite()) {
                val emptyJson = JSONObject().apply {
                    put("ok", true)
                    put("reqId", reqId)
                    put("results", JSONArray())
                }
                onEvaluateJs?.invoke("if (typeof window.onNativeMapSearchResults === 'function') window.onNativeMapSearchResults($emptyJson);")
                return@launch
            }

            val normQ = normalizePlaceText(trimmed)
            val arcCategory = resolveArcGisCategoryForSpanishQuery(normQ)
            val arcLocalQuery = enrichStreetAddressQuery(trimmed, lat, lon)

            val allRaw = try {
                coroutineScope {
                    val dArcLocal = async { fetchArcGisSearchKt(arcLocalQuery, lat, lon, localOnly = true) }
                    val dArcCat = async {
                        if (arcCategory != null) fetchArcGisSearchKt(trimmed, lat, lon, localOnly = true, categoryOverride = arcCategory)
                        else emptyList()
                    }
                    val dPhotonLocal = async { fetchPhotonSearchKt(trimmed, lat, lon, localBbox = true) }
                    val dNomLocal = async { fetchNominatimLocalKt(trimmed, lat, lon) }
                    val dArcBroad = async {
                        if (arcCategory == null) fetchArcGisSearchKt(trimmed, lat, lon, localOnly = false)
                        else emptyList()
                    }
                    val merged = mutableListOf<NativePlaceCandidate>()
                    merged.addAll(dArcCat.await())
                    merged.addAll(dArcLocal.await())
                    merged.addAll(dPhotonLocal.await())
                    merged.addAll(dNomLocal.await())
                    merged.addAll(dArcBroad.await())
                    merged
                }
            } catch (_: Throwable) {
                emptyList()
            }

            // Score every candidate with Hybrid Relevance + Proximity BEFORE dedupe so best representative wins
            val isCatQuery = arcCategory != null
            val scoredPrelim = allRaw.map { c ->
                val rel = computePlaceRelevanceScoreKt(c, normQ, isCatQuery)
                val prox = computeProximityScoreKt(c.distM)
                Triple(c, rel, prox)
            }

            // Detect true multi-branch / chain queries (e.g. Terpel, D1, Exito, Bancolombia):
            // >=2 local high-relevance hits sharing the same normalized name (or a category query).
            val localHighRelNames = scoredPrelim
                .filter { (c, rel, _) -> c.distM <= 35000.0 && rel >= 88.0 }
                .groupingBy { (c, _, _) -> normalizePlaceText(c.name) }
                .eachCount()
            val hasMultiBranchChain = localHighRelNames.values.any { it >= 2 }
            val proximityHeavy = isCatQuery || hasMultiBranchChain
            val relWeight = if (proximityHeavy) 0.32 else 0.62
            val proxWeight = if (proximityHeavy) 0.68 else 0.38

            val rankedAll = scoredPrelim
                .map { (c, rel, prox) -> c to (rel * relWeight + prox * proxWeight) }
                .sortedWith(compareByDescending<Pair<NativePlaceCandidate, Double>> { it.second }.thenBy { it.first.distM })

            // Deduplicate ONLY physical same-location hits (<65m or <220m with same normalized name).
            // Never collapse distinct branches of brands like Terpel, D1, Exito, Farmatodo, etc.
            val hasLocalStrong = scoredPrelim.any { (c, rel, _) -> c.distM <= 35000.0 && (normalizePlaceText(c.name) == normQ || rel >= 100.0) }
            val pinnedCity = if (!hasLocalStrong && !isCatQuery) {
                rankedAll.firstOrNull { (c, _) -> c.isMajorAdmin && normalizePlaceText(c.name) == normQ }?.first
            } else null

            val finalOrdered = mutableListOf<NativePlaceCandidate>()
            if (pinnedCity != null) finalOrdered.add(pinnedCity)
            for ((cand, _) in rankedAll) {
                if (cand === pinnedCity) continue
                val normName = normalizePlaceText(cand.name)
                val isDup = finalOrdered.any { ex ->
                    val d = haversineMetersKt(ex.lat, ex.lon, cand.lat, cand.lon)
                    d < 65.0 || (d < 220.0 && normalizePlaceText(ex.name) == normName)
                }
                if (!isDup) {
                    finalOrdered.add(cand)
                    if (finalOrdered.size >= 14) break
                }
            }

            val arr = JSONArray()
            for (c in finalOrdered) {
                arr.put(JSONObject().apply {
                    put("name", c.name)
                    put("subtitle", c.subtitle)
                    put("category", c.category)
                    put("lat", c.lat)
                    put("lon", c.lon)
                    put("distM", c.distM)
                    put("source", c.source)
                    put("isMajorAdmin", c.isMajorAdmin)
                    put("providerScore", c.providerScore)
                })
            }

            val payload = JSONObject().apply {
                put("ok", true)
                put("reqId", reqId)
                put("results", arr)
            }
            onEvaluateJs?.invoke("if (typeof window.onNativeMapSearchResults === 'function') window.onNativeMapSearchResults($payload);")
        }
    }

    /**
     * Starts native Android voice recognition (SpeechRecognizer inline + RecognizerIntent fallback).
     */
    @JavascriptInterface
    fun startVoiceNav(): String {
        return try {
            onStartVoiceNav?.invoke() ?: JSONObject().apply {
                put("ok", false)
                put("mode", "unavailable")
                put("message", "Reconocimiento de voz no conectado")
            }.toString()
        } catch (e: Throwable) {
            JSONObject().apply {
                put("ok", false)
                put("mode", "error")
                put("message", e.message ?: "Error iniciando voz")
            }.toString()
        }
    }

    /**
     * Stops any active native Android voice listening session cleanly.
     */
    @JavascriptInterface
    fun stopVoiceNav(): Boolean {
        return try {
            onStopVoiceNav?.invoke() ?: false
        } catch (_: Throwable) {
            false
        }
    }

    // ─── Native GPS Weather Fetcher + Persistent Offline Cache (Open-Meteo) ──────────────────

    private fun getWeatherCachePrefs() =
        context.applicationContext.getSharedPreferences("joyos_weather_cache", Context.MODE_PRIVATE)

    /**
     * Returns the last cached real weather snapshot (or empty string if none saved yet).
     */
    @JavascriptInterface
    fun getCachedWeatherJson(): String {
        return try {
            getWeatherCachePrefs().getString("last_weather_json", "") ?: ""
        } catch (_: Throwable) {
            ""
        }
    }

    /**
     * Fetches real current weather (temperature, apparent temperature, WMO weather code, day/night,
     * and rain probability) from Open-Meteo using native GpsTelemetryManager coordinates (fallback
     * to JS coords or Popayán), caches offline, and delivers via window.onNativeWeatherUpdate().
     */
    @JavascriptInterface
    fun fetchWeatherAsync(jsLat: Double, jsLon: Double) {
        mediaBridgeScope.launch(Dispatchers.IO) {
            val gps = try { getGpsData?.invoke() } catch (_: Throwable) { null }
            val useGps = gps != null && gps.hasFix &&
                gps.latitude.isFinite() && gps.longitude.isFinite() &&
                (gps.latitude != 0.0 || gps.longitude != 0.0)
            val useJs = jsLat.isFinite() && jsLon.isFinite() && (jsLat != 0.0 || jsLon != 0.0)

            val lat = when {
                useGps -> gps!!.latitude
                useJs -> jsLat
                else -> 2.4419
            }
            val lon = when {
                useGps -> gps!!.longitude
                useJs -> jsLon
                else -> -76.6063
            }
            val coordSource = when {
                useGps -> "native-gps"
                useJs -> "last-gps"
                else -> "default-popayan"
            }

            val url = String.format(
                Locale.US,
                "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f&current=temperature_2m,apparent_temperature,weather_code,is_day,precipitation_probability&hourly=precipitation_probability&forecast_days=1&timezone=auto",
                lat, lon
            )
            val body = httpGetJsonText(url, connectMs = 5000, readMs = 6000)
            if (body != null) {
                try {
                    val root = JSONObject(body)
                    val cur = root.optJSONObject("current")
                    if (cur != null && cur.has("temperature_2m")) {
                        val tempC = Math.round(cur.optDouble("temperature_2m", 22.0)).toInt()
                        val feelsC = if (cur.has("apparent_temperature")) {
                            Math.round(cur.optDouble("apparent_temperature", tempC.toDouble())).toInt()
                        } else tempC
                        val code = cur.optInt("weather_code", 2)
                        val isDay = cur.optInt("is_day", 1)
                        var rainProb = if (cur.has("precipitation_probability") && !cur.isNull("precipitation_probability")) {
                            cur.optInt("precipitation_probability", -1)
                        } else -1
                        if (rainProb < 0) {
                            val hourly = root.optJSONObject("hourly")
                            val probs = hourly?.optJSONArray("precipitation_probability")
                            if (probs != null && probs.length() > 0) {
                                var peak = -1
                                for (i in 0 until minOf(3, probs.length())) {
                                    val p = probs.optInt(i, -1)
                                    if (p > peak) peak = p
                                }
                                rainProb = peak
                            }
                        }

                        val payload = JSONObject().apply {
                            put("ok", true)
                            put("cached", false)
                            put("tempC", tempC)
                            put("feelsLikeC", feelsC)
                            put("weatherCode", code)
                            put("isDay", isDay)
                            if (rainProb >= 0) put("rainProb", rainProb.coerceIn(0, 100))
                            put("lat", lat)
                            put("lon", lon)
                            put("coordSource", coordSource)
                            put("updatedAt", System.currentTimeMillis())
                        }
                        try {
                            getWeatherCachePrefs().edit().putString("last_weather_json", payload.toString()).apply()
                        } catch (_: Throwable) {}
                        onEvaluateJs?.invoke("if (typeof window.onNativeWeatherUpdate === 'function') window.onNativeWeatherUpdate($payload);")
                        return@launch
                    }
                } catch (_: Throwable) {}
            }

            // Offline / network failure fallback: serve last cached real weather if available
            val cachedStr = getCachedWeatherJson()
            if (cachedStr.isNotEmpty()) {
                try {
                    val cachedJson = JSONObject(cachedStr).apply {
                        put("ok", true)
                        put("cached", true)
                    }
                    onEvaluateJs?.invoke("if (typeof window.onNativeWeatherUpdate === 'function') window.onNativeWeatherUpdate($cachedJson);")
                    return@launch
                } catch (_: Throwable) {}
            }

            val failJson = JSONObject().apply {
                put("ok", false)
                put("error", "offline_no_cache")
            }
            onEvaluateJs?.invoke("if (typeof window.onNativeWeatherUpdate === 'function') window.onNativeWeatherUpdate($failJson);")
        }
    }

    // ─── Hands-Free Calls (HFP Client, Telephony & NotificationListener) ───────────────────────

    private val callLock = Any()
    private var callState: String = "idle"
    private var callName: String = ""
    private var callNumber: String = ""
    private var callAvatar: String = ""
    private var callSource: String = ""
    private var callStartedAtMs: Long = 0L
    private var callMuted: Boolean = false

    fun updateCallState(
        state: String,
        name: String? = null,
        number: String? = null,
        avatar: String? = null,
        source: String = "",
        elapsedSecHint: Long = -1L
    ) {
        val normalized = when (state.lowercase(Locale.ROOT)) {
            "ringing", "incoming", "waiting" -> "ringing"
            "dialing", "alerting", "outgoing" -> "dialing"
            "active", "offhook", "connected", "held" -> "active"
            else -> "idle"
        }

        val payload = synchronized(callLock) {
            if (normalized == "idle") {
                // Only ignore a notification removal if an active HFP/Telephony call owns the state
                if (source == "notification" && callSource.isNotEmpty() && callSource != "notification" && callState != "idle") {
                    return@synchronized null
                }
                if (callState == "idle" && callName.isEmpty() && callNumber.isEmpty()) {
                    return@synchronized null
                }
                callState = "idle"
                callName = ""
                callNumber = ""
                callAvatar = ""
                callSource = ""
                callStartedAtMs = 0L
                callMuted = false
            } else {
                val wasIdle = callState == "idle"
                val cleanName = name?.trim().orEmpty()
                val cleanNum = number?.trim().orEmpty()
                val cleanAvatar = avatar?.trim().orEmpty()

                if (wasIdle) {
                    callName = cleanName
                    callNumber = cleanNum
                    callAvatar = cleanAvatar
                    callStartedAtMs = if (normalized == "active") {
                        if (elapsedSecHint >= 0L) System.currentTimeMillis() - (elapsedSecHint * 1000L) else System.currentTimeMillis()
                    } else 0L
                    callMuted = audioManager?.isMicrophoneMute ?: false
                } else {
                    if (cleanName.isNotEmpty()) callName = cleanName
                    if (cleanNum.isNotEmpty()) callNumber = cleanNum
                    if (cleanAvatar.isNotEmpty()) callAvatar = cleanAvatar
                    if (normalized == "active" && callStartedAtMs == 0L) {
                        callStartedAtMs = if (elapsedSecHint >= 0L) {
                            System.currentTimeMillis() - (elapsedSecHint * 1000L)
                        } else {
                            System.currentTimeMillis()
                        }
                    }
                }
                callState = normalized
                if (source.isNotEmpty() && (wasIdle || source == "hfp" || callSource.isEmpty())) {
                    callSource = source
                }
            }
            buildCallStatusJson().toString()
        } ?: return

        onEvaluateJs?.invoke("if (typeof window.onCallStateChanged === 'function') window.onCallStateChanged($payload);")
    }

    private fun buildCallStatusJson(): JSONObject {
        val now = System.currentTimeMillis()
        val durationSec = if (callState == "active" && callStartedAtMs > 0L) {
            ((now - callStartedAtMs) / 1000L).coerceAtLeast(0L)
        } else 0L
        val realMuted = try {
            audioManager?.isMicrophoneMute ?: callMuted
        } catch (_: Throwable) {
            callMuted
        }
        return JSONObject().apply {
            put("state", callState)
            put("active", callState != "idle")
            put("name", callName)
            put("number", callNumber)
            put("avatar", callAvatar)
            put("source", callSource)
            put("startedAt", callStartedAtMs)
            put("durationSec", durationSec)
            put("muted", realMuted)
        }
    }

    @JavascriptInterface
    fun getCallStatus(): String {
        return try {
            synchronized(callLock) {
                buildCallStatusJson().toString()
            }
        } catch (_: Throwable) {
            "{\"state\":\"idle\",\"active\":false,\"name\":\"\",\"number\":\"\",\"avatar\":\"\",\"source\":\"\",\"startedAt\":0,\"durationSec\":0,\"muted\":false}"
        }
    }

    @JavascriptInterface
    @SuppressLint("MissingPermission")
    fun answerActiveCall(): Boolean {
        return try {
            if (onAnswerCallAction?.invoke() == true) return true
            if (JoyMediaNotificationListener.invokeAnswerAction()) return true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
            ) {
                val tm = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                @Suppress("DEPRECATION")
                tm?.acceptRingingCall()
                return tm != null
            }
            false
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "answerActiveCall handled: ${e.message}")
            false
        }
    }

    @JavascriptInterface
    @SuppressLint("MissingPermission")
    fun endActiveCall(): Boolean {
        return try {
            if (onEndCallAction?.invoke() == true) return true
            if (JoyMediaNotificationListener.invokeDeclineAction()) return true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
            ) {
                val tm = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                @Suppress("DEPRECATION")
                if (tm?.endCall() == true) return true
            }
            false
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "endActiveCall handled: ${e.message}")
            false
        }
    }

    @JavascriptInterface
    fun toggleCallMute(): Boolean {
        return try {
            val current = audioManager?.isMicrophoneMute ?: false
            val target = !current
            audioManager?.isMicrophoneMute = target
            val actual = audioManager?.isMicrophoneMute ?: target
            val payload = synchronized(callLock) {
                callMuted = actual
                buildCallStatusJson().toString()
            }
            onEvaluateJs?.invoke("if (typeof window.onCallStateChanged === 'function') window.onCallStateChanged($payload);")
            actual
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "toggleCallMute handled: ${e.message}")
            false
        }
    }

    @JavascriptInterface
    fun dialPhoneNumber(rawNumber: String): String {
        val clean = rawNumber.filter { it.isDigit() || it == '+' || it == '*' || it == '#' || it == ',' || it == ';' }
        if (clean.isBlank()) {
            return JSONObject().apply {
                put("ok", false)
                put("direct", false)
                put("number", "")
                put("message", "Ingresa un número válido para marcar")
            }.toString()
        }
        if (onDialCallAction?.invoke(clean) == true) {
            return JSONObject().apply {
                put("ok", true)
                put("direct", true)
                put("number", clean)
                put("message", "Marcando vía Bluetooth manos libres a $clean...")
            }.toString()
        }
        val telUri = Uri.fromParts("tel", clean, null)
        val hasCallPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        if (hasCallPerm) {
            try {
                val callIntent = Intent(Intent.ACTION_CALL, telUri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (callIntent.resolveActivity(packageManager) != null) {
                    context.startActivity(callIntent)
                    return JSONObject().apply {
                        put("ok", true)
                        put("direct", true)
                        put("number", clean)
                        put("message", "Llamando a $clean...")
                    }.toString()
                }
            } catch (_: Throwable) {
                // Fallback to ACTION_DIAL below
            }
        }
        return try {
            val dialIntent = Intent(Intent.ACTION_DIAL, telUri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (dialIntent.resolveActivity(packageManager) != null) {
                context.startActivity(dialIntent)
                JSONObject().apply {
                    put("ok", true)
                    put("direct", false)
                    put("number", clean)
                    put("message", "Abriendo marcador para $clean...")
                }.toString()
            } else {
                JSONObject().apply {
                    put("ok", false)
                    put("direct", false)
                    put("number", clean)
                    put("message", "Esta unidad no expone marcador telefónico nativo")
                }.toString()
            }
        } catch (e: Throwable) {
            JSONObject().apply {
                put("ok", false)
                put("direct", false)
                put("number", clean)
                put("message", "No se pudo iniciar la llamada: ${e.message ?: "error"}")
            }.toString()
        }
    }

    /**
     * Returns real filesystem capacity (free GB, total GB, mount path, mounted state) via StatFs.
     * Eliminates burned-in "Kingston DataTraveler 32 GB" or "24,8 GB libres" strings.
     */
    @JavascriptInterface
    fun getStorageStats(driveType: String): String {
        return try {
            var targetDir: File? = null
            if (driveType.equals("usb", ignoreCase = true)) {
                val storageRoot = File("/storage")
                if (storageRoot.exists() && storageRoot.isDirectory) {
                    storageRoot.listFiles()?.forEach { file ->
                        val name = file.name.lowercase()
                        if (targetDir == null && file.isDirectory && name != "emulated" && name != "self" && file.canRead()) {
                            targetDir = file
                        }
                    }
                }
                if (targetDir == null) {
                    listOf("/storage/usb0", "/storage/usb1", "/storage/usbotg", "/mnt/usb_storage", "/mnt/media_rw").forEach { p ->
                        val f = File(p)
                        if (targetDir == null && f.exists() && f.isDirectory && f.canRead() && (f.listFiles()?.isNotEmpty() == true)) {
                            targetDir = f
                        }
                    }
                }
            } else {
                targetDir = Environment.getExternalStorageDirectory()
            }

            if (targetDir == null || !targetDir!!.exists()) {
                return JSONObject().apply {
                    put("mounted", false)
                    put("path", if (driveType.equals("usb", true)) "/storage/usb0" else "/storage/emulated/0")
                    put("label", if (driveType.equals("usb", true)) "Sin unidad USB insertada" else "Almacenamiento Interno")
                    put("freeGb", "0,0")
                    put("totalGb", "0,0")
                    put("usedPercent", 0)
                }.toString()
            }

            val stat = StatFs(targetDir!!.absolutePath)
            val totalBytes = stat.blockCountLong * stat.blockSizeLong
            val freeBytes = stat.availableBlocksLong * stat.blockSizeLong
            val usedBytes = (totalBytes - freeBytes).coerceAtLeast(0L)
            val totalGb = totalBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
            val freeGb = freeBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
            val usedPct = if (totalBytes > 0) ((usedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0

            JSONObject().apply {
                put("mounted", totalBytes > 0)
                put("path", targetDir!!.absolutePath)
                put("label", targetDir!!.name)
                put("freeGb", String.format(Locale.US, "%.1f", freeGb).replace('.', ','))
                put("totalGb", String.format(Locale.US, "%.1f", totalGb).replace('.', ','))
                put("usedPercent", usedPct)
            }.toString()
        } catch (e: Throwable) {
            JSONObject().apply {
                put("mounted", false)
                put("path", "/storage")
                put("label", "No disponible")
                put("freeGb", "0,0")
                put("totalGb", "0,0")
                put("usedPercent", 0)
            }.toString()
        }
    }

    /**
     * Returns real system RAM usage (used, available, total) from ActivityManager.MemoryInfo.
     */
    @JavascriptInterface
    fun getSystemRamInfo(): String {
        return try {
            val memInfo = ActivityManager.MemoryInfo()
            activityManager?.getMemoryInfo(memInfo)
            val totalBytes = memInfo.totalMem
            val availBytes = memInfo.availMem
            val usedBytes = (totalBytes - availBytes).coerceAtLeast(0L)
            val usedGb = usedBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
            val totalGb = totalBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
            val availMb = availBytes / (1024 * 1024)
            JSONObject().apply {
                put("usedGb", String.format(Locale.US, "%.2f GB", usedGb).replace('.', ','))
                put("totalGb", String.format(Locale.US, "%.1f GB", totalGb).replace('.', ','))
                put("availMb", availMb)
            }.toString()
        } catch (_: Throwable) {
            "{\"usedGb\":\"-- GB\",\"totalGb\":\"-- GB\",\"availMb\":0}"
        }
    }

    /**
     * In-App Reverse Engineering (REA) Hardware & Firmware Inspector for ZXDZ_01 (AC8227L / cm69 / WJ).
     * Discovers all OEM MCU, Radio, Bluetooth, CarPlay/ZLink packages, system properties, and serial nodes
     * directly on the head unit without requiring an external PC or USB ADB connection.
     */
    @JavascriptInterface
    fun inspectOemHardware(): String {
        return try {
            val result = JSONObject()
            result.put("model", Build.MODEL ?: "ZXDZ_01")
            result.put("display", Build.DISPLAY ?: "WJ_2024.03.12")
            result.put("board", Build.BOARD ?: "AC8227L")
            result.put("hardware", Build.HARDWARE ?: "mt8227")
            result.put("androidVer", Build.VERSION.RELEASE ?: "8.1.0")
            result.put("sdkInt", Build.VERSION.SDK_INT)

            // 1. Read key automotive system properties via getprop
            val propsObj = JSONObject()
            val propKeys = listOf(
                "ro.build.display.id",
                "ro.custom.build.version",
                "sys.mcu.version",
                "ro.product.model",
                "ro.product.board",
                "ro.mediatek.platform",
                "persist.sys.mcu.version",
                "ro.fyt.platform",
                "ro.xyauto.platform"
            )
            for (key in propKeys) {
                try {
                    val proc = Runtime.getRuntime().exec(arrayOf("getprop", key))
                    val line = proc.inputStream.bufferedReader().readLine()?.trim() ?: ""
                    proc.destroy()
                    if (line.isNotBlank()) propsObj.put(key, line)
                } catch (_: Throwable) {}
            }
            result.put("properties", propsObj)

            // 2. Discover installed OEM / MCU / Radio / BT / CarPlay packages (excluding static theme skins)
            val oemPackages = JSONArray()
            var hiddenThemeCount = 0
            val allPkgs = try { packageManager.getInstalledPackages(0) } catch (_: Throwable) { emptyList() }
            val keywords = listOf(
                "autochips", "xyauto", "xygala", "ts.", "fyt", "microntek", "radio", "fmradio",
                "fmam", "clw", "hcn", "nwd", "syu", "forfan", "jancar", "qf", "tw.", "mainui",
                "carservice", "source", "bt", "bluetooth", "goc", "a2dp", "avrcp", "sound", "mcu",
                "canbus", "zlink", "tlink", "carplay", "wj", "atc"
            )
            val probeTargets = linkedSetOf<String>()
            val detectedRadioComp = findOemRadioComponent()
            val detectedBtComp = findOemBluetoothComponent()
            detectedRadioComp?.packageName?.let { probeTargets.add(it) }
            detectedBtComp?.packageName?.let { probeTargets.add(it) }

            for (pkgInfo in allPkgs) {
                val pkgName = pkgInfo.packageName ?: continue
                val lower = pkgName.lowercase(Locale.ROOT)
                if (lower.contains(".auto.theme.") || lower.contains(".theme.") || lower.contains("autotheme")) {
                    hiddenThemeCount++
                    continue
                }
                if (keywords.any { lower.contains(it) }) {
                    val label = try {
                        pkgInfo.applicationInfo?.loadLabel(packageManager)?.toString() ?: pkgName
                    } catch (_: Throwable) { pkgName }
                    val enabled = pkgInfo.applicationInfo?.enabled ?: true
                    oemPackages.put(JSONObject().apply {
                        put("package", pkgName)
                        put("label", label)
                        put("enabled", enabled)
                    })
                    if (pkgName != context.packageName && (lower.contains("radio") || lower.contains("fm") ||
                        lower.contains("mcu") || lower.contains("mainui") || lower.contains("clw") ||
                        lower.contains("xyauto") || lower.contains("autochips") || lower.contains("hcn") ||
                        lower.contains("carservice") || lower.contains("source") || lower.contains("ts.") ||
                        lower.contains("syu") || lower.contains("wj") || lower.contains("atc"))
                    ) {
                        probeTargets.add(pkgName)
                    }
                }
            }
            result.put("oemPackages", oemPackages)
            result.put("hiddenThemeCount", hiddenThemeCount)

            // 2b. Deep Radio & MCU component probe (services, receivers, activities, sharedUserId, apkPath)
            val radioProbe = JSONArray()
            val compFlags = PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES or PackageManager.GET_RECEIVERS
            for (targetPkg in probeTargets.take(24)) {
                try {
                    @Suppress("DEPRECATION")
                    val pi = packageManager.getPackageInfo(targetPkg, compFlags)
                    val svcsArr = JSONArray()
                    pi.services?.forEach { s ->
                        svcsArr.put(if (s.exported) "${s.name}[exp]" else s.name)
                    }
                    val rcvsArr = JSONArray()
                    pi.receivers?.forEach { r ->
                        rcvsArr.put(if (r.exported) "${r.name}[exp]" else r.name)
                    }
                    val actsArr = JSONArray()
                    pi.activities?.take(4)?.forEach { a ->
                        actsArr.put(if (a.exported) "${a.name}[exp]" else a.name)
                    }
                    radioProbe.put(JSONObject().apply {
                        put("package", targetPkg)
                        put("version", pi.versionName ?: "")
                        put("sharedUserId", pi.sharedUserId ?: "")
                        put("apkPath", pi.applicationInfo?.sourceDir ?: "")
                        put("services", svcsArr)
                        put("receivers", rcvsArr)
                        put("activities", actsArr)
                    })
                } catch (_: Throwable) {}
            }
            result.put("radioProbe", radioProbe)

            // 3. Probe serial / MCU / FM hardware nodes (/dev/ttyMT*, /dev/ttyS*, /dev/fm)
            val serialNodes = JSONArray()
            val candidateNodes = listOf(
                "/dev/ttyMT0", "/dev/ttyMT1", "/dev/ttyMT2", "/dev/ttyMT3",
                "/dev/ttyS0", "/dev/ttyS1", "/dev/ttyS2", "/dev/fm", "/dev/mcu"
            )
            for (nodePath in candidateNodes) {
                val f = File(nodePath)
                if (f.exists()) {
                    serialNodes.put(JSONObject().apply {
                        put("path", nodePath)
                        put("readable", f.canRead())
                        put("writable", f.canWrite())
                    })
                }
            }
            result.put("hardwareNodes", serialNodes)
            result.put("btMetadata", JSONObject(getBtMusicMetadata()))
            result.put("oemBtApp", detectedBtComp?.flattenToShortString() ?: "")
            result.put("oemRadioApp", detectedRadioComp?.flattenToShortString() ?: "")
            result.put("hwRadioSupported", isHardwareRadioSupported())
            result.put("notificationListenerEnabled", JoyMediaNotificationListener.isEnabled(context))
            result.put("audioMusicActive", audioManager?.isMusicActive == true)

            // Discover running OEM background services (BT / MCU / Radio / Gocsdk / XYAuto)
            val runningServices = JSONArray()
            try {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                @Suppress("DEPRECATION")
                val svcs = am?.getRunningServices(100) ?: emptyList()
                for (s in svcs) {
                    val pkg = s.service?.packageName ?: continue
                    val low = pkg.lowercase(Locale.ROOT)
                    if (keywords.any { low.contains(it) } || low.contains("bluetooth") || low.contains("goc")) {
                        runningServices.put(JSONObject().apply {
                            put("package", pkg)
                            put("service", s.service?.className ?: "")
                        })
                    }
                }
            } catch (_: Throwable) {}
            result.put("runningServices", runningServices)

            // 4. Connected USB Host devices (for diagnosing 433.92 MHz TPMS receiver VID:PID)
            val usbArray = JSONArray()
            try {
                val usbMgr = context.applicationContext.getSystemService(Context.USB_SERVICE) as? UsbManager
                usbMgr?.deviceList?.values?.forEach { dev ->
                    usbArray.put(JSONObject().apply {
                        put("vid", String.format(Locale.US, "0x%04X", dev.vendorId))
                        put("pid", String.format(Locale.US, "0x%04X", dev.productId))
                        put("product", dev.productName ?: "USB Device")
                        put("manufacturer", dev.manufacturerName ?: "")
                        put("deviceClass", dev.deviceClass)
                        put("interfaces", dev.interfaceCount)
                        put("hasPermission", usbMgr.hasPermission(dev))
                    })
                }
            } catch (_: Throwable) {}
            result.put("usbDevices", usbArray)

            // 5. Live OBD2 & USB TPMS diagnostics
            val obd = getObdState?.invoke()
            result.put("obd", JSONObject().apply {
                put("connected", obd?.connected ?: false)
                put("transport", obd?.transport ?: "disconnected")
                put("deviceName", obd?.deviceName ?: "")
                put("rpm", obd?.rpm ?: 0)
                put("coolantTempC", obd?.coolantTempC ?: -99)
                put("batteryVoltage", obd?.batteryVoltage ?: -1.0)
                put("lastError", obd?.lastError ?: "")
            })

            val tpms = getTpmsState?.invoke()
            result.put("tpms", JSONObject().apply {
                put("connected", tpms?.connected ?: false)
                put("source", tpms?.source ?: "disconnected")
                put("deviceLabel", tpms?.deviceLabel ?: "")
                put("lastRawHex", tpms?.lastRawHex ?: "")
                put("flPsi", tpms?.flPsi ?: -1)
                put("frPsi", tpms?.frPsi ?: -1)
                put("rlPsi", tpms?.rlPsi ?: -1)
                put("rrPsi", tpms?.rrPsi ?: -1)
            })

            // 6. Display metrics
            val dm = context.resources.displayMetrics
            result.put("screen", JSONObject().apply {
                put("widthPx", dm.widthPixels)
                put("heightPx", dm.heightPixels)
                put("densityDpi", dm.densityDpi)
                put("density", dm.density.toDouble())
            })

            val outJson = result.toString()
            val prettyJson = try { result.toString(2) } catch (_: Throwable) { outJson }
            try {
                File(context.cacheDir, "JoyOS_REA_Report.json").writeText(prettyJson, Charsets.UTF_8)
            } catch (_: Throwable) {}
            try {
                val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (dl != null && (dl.exists() || dl.mkdirs()) && dl.canWrite()) {
                    File(dl, "JoyOS_REA_Report.json").writeText(prettyJson, Charsets.UTF_8)
                }
            } catch (_: Throwable) {}
            outJson
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "Error in inspectOemHardware: ${e.message}")
            "{\"model\":\"ZXDZ_01\",\"error\":\"${e.message}\"}"
        }
    }

    /**
     * Shares the generated `JoyOS_REA_Report.json` via Android's native share sheet using FileProvider.
     */
    @JavascriptInterface
    fun shareReaReportFile(): Boolean {
        return try {
            val cacheFile = File(context.cacheDir, "JoyOS_REA_Report.json")
            if (!cacheFile.exists() || cacheFile.length() < 10L) {
                inspectOemHardware()
            }
            if (!cacheFile.exists()) return false
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", cacheFile)
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "JoyOS REA Hardware & Radio Report")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(sendIntent, "Compartir reporte REA de JoyOS").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
            true
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "Error sharing REA report: ${e.message}")
            false
        }
    }

    @JavascriptInterface
    fun setAlertThresholds(lowPsi: Int, hotTempC: Int) {
        onSetAlertThresholds?.invoke(lowPsi, hotTempC)
    }

    @JavascriptInterface
    fun reconnectHardware() {
        onReconnectHardware?.invoke()
    }

    @JavascriptInterface
    fun setGpsSourceMode(mode: String) {
        onSetGpsSource?.invoke(mode)
    }

    @JavascriptInterface
    fun resetTripOdometer() {
        onResetTrip?.invoke()
    }

    @JavascriptInterface
    fun setScreenTimeoutMode(mode: String) {
        onSetScreenTimeout?.invoke(mode)
    }

    @JavascriptInterface
    fun setOtaAutoCheck(enabled: Boolean) {
        try {
            context.getSharedPreferences("joyos_system_prefs", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("ota_auto_wifi", enabled)
                .apply()
        } catch (_: Throwable) {}
    }

    @JavascriptInterface
    fun isOtaAutoCheckEnabled(): Boolean {
        return try {
            context.getSharedPreferences("joyos_system_prefs", Context.MODE_PRIVATE)
                .getBoolean("ota_auto_wifi", true)
        } catch (_: Throwable) {
            true
        }
    }

    @JavascriptInterface
    fun setCoolingFanMode(mode: String, thresholdC: Int, continuous: Boolean): String {
        val cleanMode = when (mode.lowercase()) {
            "turbo" -> "turbo"
            "silent", "silencio" -> "silent"
            else -> "auto"
        }
        val cpuTemp = getCpuTemperature()
        var hwDispatched = false
        try {
            context.getSharedPreferences("joyos_thermal_prefs", Context.MODE_PRIVATE)
                .edit()
                .putString("fan_mode", cleanMode)
                .putInt("fan_threshold_c", thresholdC.coerceIn(45, 95))
                .putBoolean("fan_continuous", continuous)
                .apply()

            val shouldBoost = cleanMode == "turbo" || continuous || (cpuTemp > 0 && cpuTemp >= thresholdC)
            val fanValue = when {
                cleanMode == "turbo" -> "255"
                cleanMode == "silent" && (cpuTemp <= 0 || cpuTemp < thresholdC) -> "64"
                shouldBoost -> "180"
                else -> "120"
            }

            val fanNodes = listOf(
                "/sys/class/thermal/cooling_device0/cur_state",
                "/sys/class/hwmon/hwmon0/pwm1",
                "/sys/devices/platform/pwm-fan/hwmon/hwmon0/pwm1"
            )
            for (nodePath in fanNodes) {
                val f = File(nodePath)
                if (f.exists() && f.canWrite()) {
                    try {
                        f.writeText(if (nodePath.endsWith("cur_state")) (if (shouldBoost) "1" else "0") else fanValue)
                        hwDispatched = true
                    } catch (_: Throwable) {}
                }
            }

            listOf(
                Intent("com.ts.main.ACTION_FAN_CONTROL").putExtra("mode", cleanMode).putExtra("active", shouldBoost),
                Intent("xyauto.intent.action.FAN_CONTROL").putExtra("mode", cleanMode).putExtra("threshold", thresholdC),
                Intent("com.autochips.fan.CONTROL").putExtra("enable", shouldBoost)
            ).forEach { intent ->
                try { context.sendBroadcast(intent) } catch (_: Throwable) {}
            }
        } catch (e: Throwable) {
            Log.w("AndroidBridge", "Cooling fan control handled: ${e.message}")
        }
        return JSONObject().apply {
            put("mode", cleanMode)
            put("thresholdC", thresholdC)
            put("continuous", continuous)
            put("cpuTempC", cpuTemp)
            put("hwDispatched", hwDispatched)
        }.toString()
    }

    @JavascriptInterface
    fun setIgnitionOffDelay(mode: String): Boolean {
        return try {
            val seconds = when (mode.lowercase()) {
                "5m", "5 min" -> 300
                "never", "nunca" -> -1
                else -> 60
            }
            context.getSharedPreferences("joyos_system_prefs", Context.MODE_PRIVATE)
                .edit()
                .putString("ignition_off_delay", mode)
                .apply()
            listOf(
                Intent("xyauto.intent.action.ACC_OFF_DELAY").putExtra("delay_sec", seconds),
                Intent("com.ts.main.ACTION_ACC_DELAY").putExtra("delay_sec", seconds)
            ).forEach { intent ->
                try { context.sendBroadcast(intent) } catch (_: Throwable) {}
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    @JavascriptInterface
    fun openHotspotSettings(): Boolean {
        val candidates = listOf(
            Intent().setComponent(ComponentName("com.android.settings", "com.android.settings.TetherSettings")),
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return true
            } catch (_: Throwable) {}
        }
        return false
    }

    @JavascriptInterface
    fun openLocationSettings(): Boolean {
        return try {
            context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: Throwable) { openAndroidSettings() }
    }

    @JavascriptInterface
    fun openDisplaySettings(): Boolean {
        return try {
            context.startActivity(Intent(Settings.ACTION_DISPLAY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: Throwable) { openAndroidSettings() }
    }

    @JavascriptInterface
    fun openSoundSettings(): Boolean {
        return try {
            context.startActivity(Intent(Settings.ACTION_SOUND_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: Throwable) { openAndroidSettings() }
    }

    @JavascriptInterface
    fun openDateTimeSettings(): Boolean {
        return try {
            context.startActivity(Intent(Settings.ACTION_DATE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: Throwable) { openAndroidSettings() }
    }

    @JavascriptInterface
    fun openAppSettings(): Boolean {
        return try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (_: Throwable) { openAndroidSettings() }
    }

    @JavascriptInterface
    fun openInstallUnknownAppsPermission(): Boolean {
        return try {
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (_: Throwable) { openAppSettings() }
    }

    @JavascriptInterface
    fun openStoragePermissionSettings(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}"))
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                true
            } catch (_: Throwable) { openAppSettings() }
        } else {
            openAppSettings()
        }
    }

    @JavascriptInterface
    fun openNotificationListenerSettings(): Boolean {
        return try {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (_: Throwable) { openAppSettings() }
    }

    @JavascriptInterface
    fun isZlinkInstalled(): Boolean {
        val candidates = listOf("com.zjinnova.zlink", "com.zlink.app", "com.carplay.zlink", "com.tlink.app", "gb.xxy.hr")
        for (pkg in candidates) {
            if (packageManager.getLaunchIntentForPackage(pkg) != null) return true
        }
        return try {
            val pkgs = packageManager.getInstalledPackages(0)
            pkgs.any { p ->
                val l = p.packageName.lowercase()
                l.contains("zlink") || l.contains("tlink") || l.contains("carplay")
            }
        } catch (_: Throwable) {
            false
        }
    }

    @JavascriptInterface
    fun getSystemPermissionsStatus(): String {
        return try {
            val locGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val btGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
            } else true
            val storageGranted = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> Environment.isExternalStorageManager() ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_AUDIO) == PackageManager.PERMISSION_GRANTED)
                else -> ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            }
            val writeSettings = try { Settings.System.canWrite(context) } catch (_: Throwable) { false }
            val installUnknown = try { packageManager.canRequestPackageInstalls() } catch (_: Throwable) { false }
            val notifListener = JoyMediaNotificationListener.isEnabled(context)
            val phoneGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED &&
                (Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED)
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val defaultHomePkg = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    packageManager.resolveActivity(homeIntent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))?.activityInfo?.packageName
                } else {
                    @Suppress("DEPRECATION")
                    packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
                }
            } catch (_: Throwable) { null }
            val isDefaultLauncher = defaultHomePkg == context.packageName

            JSONObject().apply {
                put("location", locGranted)
                put("bluetooth", btGranted)
                put("storage", storageGranted)
                put("writeSettings", writeSettings)
                put("installPackages", installUnknown)
                put("notificationListener", notifListener)
                put("phone", phoneGranted)
                put("isDefaultLauncher", isDefaultLauncher)
                val count = listOf(locGranted, btGranted, storageGranted, writeSettings, installUnknown, notifListener, phoneGranted).count { it }
                put("grantedCount", count)
                put("totalCount", 7)
            }.toString()
        } catch (_: Throwable) {
            "{\"location\":false,\"bluetooth\":false,\"storage\":false,\"writeSettings\":false,\"installPackages\":false,\"notificationListener\":false,\"phone\":false,\"isDefaultLauncher\":false,\"grantedCount\":0,\"totalCount\":7}"
        }
    }

    @JavascriptInterface
    fun requestMissingPermissions(): Boolean {
        return try {
            onRequestPermissions?.invoke()
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun deleteDirContents(dir: File?): Long {
        if (dir == null || !dir.exists()) return 0L
        var bytes = 0L
        dir.listFiles()?.forEach { f ->
            if (f.isDirectory) {
                bytes += deleteDirContents(f)
                try { f.delete() } catch (_: Throwable) {}
            } else {
                val len = f.length()
                if (try { f.delete() } catch (_: Throwable) { false }) {
                    bytes += len
                }
            }
        }
        return bytes
    }

    @JavascriptInterface
    fun getMapTileCacheStats(): String {
        return try {
            onGetMapTileCacheStats?.invoke() ?: run {
                val dir = File(context.cacheDir, "joy_map_tiles")
                var bytes = 0L
                var tileCount = 0
                if (dir.exists() && dir.isDirectory) {
                    dir.listFiles()?.forEach { f ->
                        if (f.isFile && f.name.endsWith(".tile")) {
                            bytes += f.length()
                            tileCount++
                        }
                    }
                }
                val mb = String.format(Locale.US, "%.1f", bytes.toDouble() / (1024.0 * 1024.0)).toDouble()
                val maxMb = (JoyHardwareOptimizer.MAP_TILE_DISK_MAX_BYTES / (1024L * 1024L)).toInt()
                JSONObject().apply {
                    put("ok", true)
                    put("bytes", bytes)
                    put("mb", mb)
                    put("tileCount", tileCount)
                    put("maxMb", maxMb)
                    put("ramTiles", 0)
                }.toString()
            }
        } catch (e: Throwable) {
            "{\"ok\":false,\"bytes\":0,\"mb\":0,\"tileCount\":0,\"maxMb\":150,\"ramTiles\":0}"
        }
    }

    @JavascriptInterface
    fun clearMapTileCache(): String {
        return try {
            onClearMapTileCache?.invoke() ?: run {
                val dir = File(context.cacheDir, "joy_map_tiles")
                val freedBytes = deleteDirContents(dir)
                val freedKb = freedBytes / 1024L
                val freedMb = String.format(Locale.US, "%.1f", freedBytes.toDouble() / (1024.0 * 1024.0)).toDouble()
                JSONObject().apply {
                    put("ok", true)
                    put("freedBytes", freedBytes)
                    put("freedKb", freedKb)
                    put("freedMb", freedMb)
                }.toString()
            }
        } catch (e: Throwable) {
            "{\"ok\":false,\"freedBytes\":0,\"freedKb\":0,\"freedMb\":0,\"error\":\"${e.message}\"}"
        }
    }

    @JavascriptInterface
    fun clearAppCache(): String {
        return try {
            onClearWebCache?.invoke()
            var freedBytes = 0L
            freedBytes += deleteDirContents(context.cacheDir)
            freedBytes += deleteDirContents(context.codeCacheDir)
            freedBytes += deleteDirContents(context.externalCacheDir)
            val kb = freedBytes / 1024L
            JSONObject().apply {
                put("freedKb", kb)
                put("clearedKb", kb)
                put("ok", true)
            }.toString()
        } catch (e: Throwable) {
            "{\"freedKb\":0,\"clearedKb\":0,\"ok\":false,\"error\":\"${e.message}\"}"
        }
    }

    @JavascriptInterface
    fun exportBackupJson(jsonPayload: String): String {
        return try {
            val targets = listOfNotNull(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS),
                context.filesDir
            )
            var savedPath = ""
            for (dir in targets) {
                try {
                    if (!dir.exists()) dir.mkdirs()
                    if (dir.canWrite()) {
                        val out = File(dir, "JoyOS_Backup.json")
                        out.writeText(jsonPayload, Charsets.UTF_8)
                        savedPath = out.absolutePath
                        break
                    }
                } catch (_: Throwable) {}
            }
            JSONObject().apply {
                put("ok", savedPath.isNotEmpty())
                put("path", savedPath)
            }.toString()
        } catch (e: Throwable) {
            "{\"ok\":false,\"path\":\"\",\"error\":\"${e.message}\"}"
        }
    }

    @JavascriptInterface
    fun importBackupJson(): String {
        return try {
            val candidates = listOfNotNull(
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "JoyOS_Backup.json"),
                context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)?.let { File(it, "JoyOS_Backup.json") },
                File(context.filesDir, "JoyOS_Backup.json")
            )
            for (f in candidates) {
                if (f.exists() && f.canRead() && f.length() > 10) {
                    val raw = f.readText(Charsets.UTF_8)
                    return JSONObject().apply {
                        put("ok", true)
                        put("path", f.absolutePath)
                        put("json", raw)
                    }.toString()
                }
            }
            "{\"ok\":false,\"path\":\"\",\"json\":\"\"}"
        } catch (_: Throwable) {
            "{\"ok\":false,\"path\":\"\",\"json\":\"\"}"
        }
    }

    private fun formatFileSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.1f GB", gb)
    }

    private fun categorizeApp(pkg: String): String {
        val lower = pkg.lowercase()
        return when {
            lower.contains("map") || lower.contains("waze") || lower.contains("navigation") || lower.contains("here") -> "nav"
            lower.contains("music") || lower.contains("spotify") || lower.contains("radio") || lower.contains("audio") || lower.contains("sound") -> "media"
            lower.contains("zlink") || lower.contains("auto") || lower.contains("carplay") || lower.contains("tlink") -> "link"
            lower.contains("torque") || lower.contains("obd") || lower.contains("tpms") || lower.contains("carscanner") -> "vehicle"
            lower.contains("setting") || lower.contains("config") -> "settings"
            else -> "tools"
        }
    }
}

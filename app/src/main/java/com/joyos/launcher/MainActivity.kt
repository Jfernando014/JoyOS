package com.joyos.launcher

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.location.LocationManager
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.telephony.TelephonyManager
import android.util.Log
import android.util.LruCache
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.joyos.launcher.bridge.AndroidBridge
import com.joyos.launcher.services.GpsTelemetryManager
import com.joyos.launcher.services.HcnRadioController
import com.joyos.launcher.services.JoyAudioDspEngine
import com.joyos.launcher.services.JoyHardwareOptimizer
import com.joyos.launcher.services.JoyMediaArtworkHelper
import com.joyos.launcher.services.JoyMediaNotificationListener
import com.joyos.launcher.services.ObdBleManager
import com.joyos.launcher.services.OemBluetoothRouter
import com.joyos.launcher.services.OtaUpdateManager
import com.joyos.launcher.services.PhoneTelemetryServer
import com.joyos.launcher.services.TpmsUsbReceiver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private lateinit var bridge: AndroidBridge
    private lateinit var dspEngine: JoyAudioDspEngine
    private lateinit var gpsManager: GpsTelemetryManager
    private lateinit var obdManager: ObdBleManager
    private lateinit var tpmsReceiver: TpmsUsbReceiver
    private lateinit var otaManager: OtaUpdateManager
    private lateinit var hardwareOptimizer: JoyHardwareOptimizer
    private lateinit var oemBtRouter: OemBluetoothRouter
    private lateinit var hcnRadioController: HcnRadioController
    private lateinit var phoneTelemetryServer: PhoneTelemetryServer

    @Volatile
    private var hotTempThresholdC: Int = 104

    @Volatile
    private var screenTimeoutMode: String = "never"

    private var baselineWebScale: Float = 0f
    private var softKeyboardWasOpen: Boolean = false
    @Volatile private var webViewCrashCount: Int = 0
    @Volatile private var lastWebViewCrashMs: Long = 0L
    @Volatile private var isRecoveringWebView: Boolean = false
    private val mapTileWriteCounter = AtomicInteger(0)
    private val mapTilePruneRunning = AtomicBoolean(false)
    private val imeVisibleRect = Rect()
    private val imeLayoutListener = ViewTreeObserver.OnGlobalLayoutListener {
        try {
            val decor = window?.decorView ?: return@OnGlobalLayoutListener
            val fullH = decor.rootView?.height ?: 0
            if (fullH <= 0) return@OnGlobalLayoutListener
            decor.getWindowVisibleDisplayFrame(imeVisibleRect)
            val visH = imeVisibleRect.height()
            val kbThreshold = (fullH * 0.18f).toInt().coerceAtLeast(100)
            val kbOpen = (fullH - visH) > kbThreshold
            if (softKeyboardWasOpen && !kbOpen) {
                softKeyboardWasOpen = false
                mediaPollHandler.postDelayed({
                    resetWebViewScaleAndScroll()
                    try {
                        if (::webView.isInitialized) {
                            webView.evaluateJavascript(
                                "if (typeof window.resetJoyViewportScale === 'function') window.resetJoyViewportScale(true);",
                                null
                            )
                        }
                    } catch (_: Throwable) {}
                }, 50L)
                mediaPollHandler.postDelayed({ resetWebViewScaleAndScroll() }, 240L)
            } else if (kbOpen) {
                softKeyboardWasOpen = true
            }
        } catch (_: Throwable) {}
    }

    private var mediaSessionManager: MediaSessionManager? = null
    private val controllerCallbacks = mutableMapOf<MediaController, MediaController.Callback>()
    private var activeControllers: List<MediaController> = emptyList()
    private var sessionsChangedListener: MediaSessionManager.OnActiveSessionsChangedListener? = null
    @Volatile private var lastSessionTrackKey: String = ""
    @Volatile private var lastSessionArt: JoyMediaArtworkHelper.ArtworkResult? = null
    @Volatile private var lastSessionArtHint: String? = null
    private val mediaPollHandler = Handler(Looper.getMainLooper())
    @Volatile private var lastAvrcpTrackKey: String = ""
    @Volatile private var lastAvrcpArt: JoyMediaArtworkHelper.ArtworkResult? = null
    @Volatile private var lastAvrcpArtHint: String? = null
    @Volatile private var lastAvrcpPausedSig: String = ""
    @Volatile private var lastMediaPollMs: Long = 0L

    private val mediaPollRunnable = object : Runnable {
        override fun run() {
            try { pollActiveBluetoothMedia(forceRefresh = false) } catch (_: Throwable) {}
            mediaPollHandler.postDelayed(this, 2500L)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Install uncaught exception guard to capture and prevent fatal launch crashes
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            Log.e("JoyOS", "Uncaught exception on thread ${thread.name}: ${throwable.message}", throwable)
            defaultHandler?.uncaughtException(thread, throwable)
        }

        try {
            val sysPrefs = getSharedPreferences("joyos_system_prefs", Context.MODE_PRIVATE)
            screenTimeoutMode = sysPrefs.getString("screen_timeout_mode", "never") ?: "never"
        } catch (_: Throwable) {}

        try {
            hideSystemUI()
            applyScreenTimeoutMode(screenTimeoutMode)
        } catch (e: Throwable) {
            Log.w("JoyOS", "System UI hide warning: ${e.message}")
        }

        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webView)
        dspEngine = JoyAudioDspEngine(this)
        otaManager = OtaUpdateManager(this)
        hardwareOptimizer = JoyHardwareOptimizer(this)

        gpsManager = GpsTelemetryManager(this) { data ->
            try {
                dspEngine.onSpeedUpdated(data.speedKmh)
            } catch (_: Throwable) {}
            val tripFormatted = String.format(Locale.US, "%.1f", data.tripKm)
            val latFormatted = String.format(Locale.US, "%.6f", data.latitude)
            val lonFormatted = String.format(Locale.US, "%.6f", data.longitude)
            val bearFormatted = String.format(Locale.US, "%.1f", data.bearing)
            val altFormatted = String.format(Locale.US, "%.1f", data.altitude)
            val accFormatted = String.format(Locale.US, "%.0f", data.accuracyM)
            val providerQuoted = JSONObject.quote(data.provider)
            runOnUiThread {
                try {
                    webView.evaluateJavascript(
                        "if (typeof window.onGpsUpdate === 'function') window.onGpsUpdate({ speed: ${data.speedKmh}, tripKm: $tripFormatted, lat: $latFormatted, lon: $lonFormatted, bearing: $bearFormatted, altitude: $altFormatted, hasFix: ${data.hasFix}, provider: $providerQuoted, accuracy: $accFormatted, gpsTimeMs: ${data.gpsTimeMs} });",
                        null
                    )
                    webView.evaluateJavascript(
                        "if (typeof window.onTelemetryUpdate === 'function') window.onTelemetryUpdate({ speed: ${data.speedKmh}, tripKm: $tripFormatted });",
                        null
                    )
                } catch (_: Throwable) {}
            }
        }

        bridge = AndroidBridge(
            context = this,
            dspEngine = dspEngine,
            otaManager = otaManager,
            hardwareOptimizer = hardwareOptimizer,
            getGpsData = { gpsManager.currentGpsData },
            getObdState = { obdManager.currentState },
            getTpmsState = { tpmsReceiver.currentState },
            onSetAlertThresholds = { lowPsi, hotTempC ->
                hotTempThresholdC = hotTempC.coerceIn(90, 125)
                tpmsReceiver.updateThresholds(lowPsi, 75)
            },
            onReconnectHardware = {
                try { obdManager.triggerReconnect() } catch (_: Throwable) {}
                try { tpmsReceiver.triggerReprobe() } catch (_: Throwable) {}
            },
            onSetGpsSource = { mode -> gpsManager.setSourceMode(mode) },
            onResetTrip = { gpsManager.resetTripOdometer() },
            onSetScreenTimeout = { mode -> runOnUiThread { applyScreenTimeoutMode(mode) } },
            onRequestPermissions = { runOnUiThread { ensureAutomotivePermissions() } },
            onClearWebCache = {
                try { tileRamCache.evictAll() } catch (_: Throwable) {}
                runOnUiThread { try { webView.clearCache(true) } catch (_: Throwable) {} }
            },
            onGetMapTileCacheStats = { getMapTileCacheStatsJson() },
            onClearMapTileCache = { clearMapTileCacheJson() },
            onResetWebViewZoom = { runOnUiThread { resetWebViewScaleAndScroll() } },
            onReloadUi = { runOnUiThread { loadJoyOS() } },
            onEvaluateJs = { script -> runOnUiThread { webView.evaluateJavascript(script, null) } },
            onMediaTransportAction = { action ->
                handleSessionTransportAction(action) || oemBtRouter.sendDirectTransport(action)
            },
            onSeekMediaPosition = { posMs -> seekSessionPosition(posMs) },
            onConnectBluetoothDevice = { address -> connectBtDeviceProxy(address) },
            onDisconnectBluetoothDevice = { address -> disconnectBtDeviceProxy(address) },
            onSwitchProfileBluetooth = { address -> switchProfileBluetoothProxy(address) },
            onFocusBtAudioSink = { focusA2dpSinkProxy() },
            onEnsureOemBtRouted = { manual -> oemBtRouter.ensureBtAudioRouted(manual) },
            onNotifyRadioOpened = { oemBtRouter.notifyRadioOpened() },
            onSyncBtMusicNow = { runOnUiThread { pollActiveBluetoothMedia(forceRefresh = true) } },
            onStartObdBtScan = { startInteractiveBtScan() },
            onStopObdBtScan = { stopInteractiveBtScan() },
            onConnectObdDevice = { addr, name, transport, pin -> connectObdTargetFromUi(addr, name, transport, pin) },
            onForgetObdDevice = {
                try { obdManager.clearSavedTarget() } catch (_: Throwable) {}
            },
            onGetObdSetupStatus = {
                try { obdManager.getSetupStatusJson().toString() } catch (_: Throwable) { "{}" }
            },
            onScanObdDtcsAsync = {
                lifecycleScope.launch(Dispatchers.IO) {
                    val res = try { obdManager.requestDtcScan() } catch (e: Throwable) {
                        JSONObject().put("ok", false).put("error", e.message ?: "Error DTC")
                    }
                    runOnUiThread {
                        try {
                            webView.evaluateJavascript("if (typeof window.onObdDtcScanResult === 'function') window.onObdDtcScanResult($res);", null)
                        } catch (_: Throwable) {}
                    }
                }
            },
            onClearObdDtcsAsync = {
                lifecycleScope.launch(Dispatchers.IO) {
                    val res = try { obdManager.requestClearDtcs() } catch (e: Throwable) {
                        JSONObject().put("ok", false).put("error", e.message ?: "Error al borrar")
                    }
                    runOnUiThread {
                        try {
                            webView.evaluateJavascript("if (typeof window.onObdDtcClearResult === 'function') window.onObdDtcClearResult($res);", null)
                        } catch (_: Throwable) {}
                    }
                }
            },
            onRunObdHealthCheckupAsync = {
                lifecycleScope.launch(Dispatchers.IO) {
                    val res = try { obdManager.requestFullHealthCheckup() } catch (e: Throwable) {
                        JSONObject().put("ok", false).put("error", e.message ?: "Error en chequeo pre-viaje")
                    }
                    runOnUiThread {
                        try {
                            if (::webView.isInitialized) {
                                webView.evaluateJavascript("if (typeof window.onObdHealthCheckupResult === 'function') window.onObdHealthCheckupResult($res);", null)
                            }
                        } catch (_: Throwable) {}
                    }
                }
            },
            onPairBluetoothDevice = { addr, pin -> pairClassicDeviceFromUi(addr, pin) },
            onResetBluetoothStack = { resetBluetoothStackFromUi() },
            onRecoverBtAudio = { recoverBtAudioRouteFromUi() },
            isHardwareRadioSupportedFn = { hcnRadioController.isSupported() },
            onActivateHardwareRadio = { freqMhz -> hcnRadioController.activateFm(freqMhz).toString() },
            onStopHardwareRadio = { hcnRadioController.deactivateFm() },
            onTuneHardwareRadio = { freqMhz -> hcnRadioController.tuneMhz(freqMhz) },
            onSeekHardwareRadio = { dir -> hcnRadioController.seek(dir) },
            onSetHardwareRadioMute = { muted -> hcnRadioController.setMute(muted) },
            onGetHardwareRadioStatus = { hcnRadioController.getStatusJson().toString() },
            getPhoneTelemetrySnapshot = { wifiConn -> phoneTelemetryServer.getSnapshot(wifiConn) },
            isPhoneTelemetryServerRunning = { phoneTelemetryServer.isRunning() },
            onAnswerCallAction = { answerBtOrTelecomCall() },
            onEndCallAction = { endBtOrTelecomCall() },
            onDialCallAction = { number -> dialBtHfpCall(number) },
            onStartVoiceNav = { startNativeVoiceRecognition() },
            onStopVoiceNav = { stopNativeVoiceRecognition(silent = false) }
        )

        hcnRadioController = HcnRadioController(applicationContext) { radioJson ->
            runOnUiThread {
                try {
                    if (::webView.isInitialized) {
                        webView.evaluateJavascript(
                            "if (typeof window.onHardwareRadioEvent === 'function') window.onHardwareRadioEvent($radioJson);",
                            null
                        )
                    }
                } catch (_: Throwable) {}
            }
        }

        phoneTelemetryServer = PhoneTelemetryServer { snap ->
            val payload = JSONObject().apply {
                put("exact", snap.exact)
                put("battery", snap.battery)
                put("charging", snap.charging)
                put("device", snap.deviceName)
                put("source", snap.source)
            }
            runOnUiThread {
                try {
                    if (::webView.isInitialized) {
                        webView.evaluateJavascript(
                            "if (typeof window.onPhoneBatteryTelemetry === 'function') window.onPhoneBatteryTelemetry($payload);",
                            null
                        )
                    }
                } catch (_: Throwable) {}
            }
        }
        phoneTelemetryServer.start()

        oemBtRouter = OemBluetoothRouter(
            activity = this,
            onMetadataUpdate = { title, artist, album, durSec, posSec, isPlaying, artBytes, sourcePkg ->
                val art = if (artBytes != null) JoyMediaArtworkHelper.processBytesToArtwork(artBytes) else null
                bridge.updateLiveBtMetadata(
                    title = title,
                    artist = artist,
                    album = album,
                    durationSec = durSec,
                    isPlaying = isPlaying,
                    sourceAction = sourcePkg,
                    positionSec = posSec,
                    coverDataUri = art?.dataUri,
                    color1 = art?.color1,
                    color2 = art?.color2,
                    sourceApp = sourcePkg
                )
            },
            isCallActive = {
                try {
                    JSONObject(bridge.getCallStatus()).optBoolean("active", false)
                } catch (_: Throwable) {
                    false
                }
            }
        )

        obdManager = ObdBleManager(
            context = this,
            onPrepareAutoPin = { addr, pin -> armAutoPinForAddress(addr, pin) },
            isA2dpAudioActive = { isA2dpSinkStreamingNow() }
        ) { obd ->
            try {
                if (!gpsManager.currentGpsData.hasFix && obd.connected && obd.speedKmh > 0) {
                    dspEngine.onSpeedUpdated(obd.speedKmh)
                }
            } catch (_: Throwable) {}
            val hot = obd.coolantTempC > -90 && obd.coolantTempC >= hotTempThresholdC
            val voltJson = if (obd.batteryVoltage > 5.0) String.format(Locale.US, "%.1f", obd.batteryVoltage) else "null"
            val consJson = if (obd.consumptionKmL > 0.5) String.format(Locale.US, "%.1f", obd.consumptionKmL) else "null"
            val payload = JSONObject().apply {
                put("rpm", obd.rpm)
                put("coolantTemp", if (obd.coolantTempC > -90) obd.coolantTempC else JSONObject.NULL)
                put("engineHot", hot)
                put("obdSpeed", obd.speedKmh)
                put("obdFreshSpeed", obd.hasFreshSpeed)
                put("loadPct", if (obd.engineLoadPct >= 0) obd.engineLoadPct else JSONObject.NULL)
                put("throttlePct", if (obd.throttlePct >= 0) obd.throttlePct else JSONObject.NULL)
                put("mapKpa", if (obd.mapKpa > 0) obd.mapKpa else JSONObject.NULL)
                put("intakeTempC", if (obd.intakeTempC > -90) obd.intakeTempC else JSONObject.NULL)
                put("timingDeg", if (!obd.timingAdvanceDeg.isNaN()) String.format(Locale.US, "%.1f", obd.timingAdvanceDeg).toDouble() else JSONObject.NULL)
                put("stftPct", if (!obd.stftPct.isNaN()) String.format(Locale.US, "%.1f", obd.stftPct).toDouble() else JSONObject.NULL)
                put("fuelLevelPct", if (obd.fuelLevelPct >= 0) obd.fuelLevelPct else JSONObject.NULL)
                put("milOn", obd.milOn)
                put("dtcCount", obd.dtcCount)
                put("obdConnected", obd.connected)
                put("obdTransport", obd.transport)
                put("obdDevice", obd.deviceName)
                put("obdLastError", obd.lastError)
            }
            runOnUiThread {
                try {
                    val script = "if (typeof window.onTelemetryUpdate === 'function') { var _d = $payload; _d.voltage = $voltJson; _d.consumptionKmL = $consJson; window.onTelemetryUpdate(_d); }"
                    webView.evaluateJavascript(script, null)
                } catch (_: Throwable) {}
            }
        }

        tpmsReceiver = TpmsUsbReceiver(this) { tpms ->
            val payload = JSONObject().apply {
                put("tireAlert", tpms.lowAlert)
                put("tpmsConnected", tpms.connected)
                put("tpmsSource", tpms.source)
                put("tpmsDevice", tpms.deviceLabel)
                put("psiFl", if (tpms.flPsi >= 0) tpms.flPsi else JSONObject.NULL)
                put("psiFr", if (tpms.frPsi >= 0) tpms.frPsi else JSONObject.NULL)
                put("psiRl", if (tpms.rlPsi >= 0) tpms.rlPsi else JSONObject.NULL)
                put("psiRr", if (tpms.rrPsi >= 0) tpms.rrPsi else JSONObject.NULL)
                put("tempFl", if (tpms.flTempC > -90) tpms.flTempC else JSONObject.NULL)
                put("tempFr", if (tpms.frTempC > -90) tpms.frTempC else JSONObject.NULL)
                put("tempRl", if (tpms.rlTempC > -90) tpms.rlTempC else JSONObject.NULL)
                put("tempRr", if (tpms.rrTempC > -90) tpms.rrTempC else JSONObject.NULL)
            }
            runOnUiThread {
                try {
                    webView.evaluateJavascript(
                        "if (typeof window.onTelemetryUpdate === 'function') window.onTelemetryUpdate($payload);",
                        null
                    )
                } catch (_: Throwable) {}
            }
        }
        tpmsReceiver.handleUsbAttachIntent(intent)

        configureWebView()
        try {
            window.decorView.viewTreeObserver.addOnGlobalLayoutListener(imeLayoutListener)
        } catch (_: Throwable) {}
        loadJoyOS()
        lifecycleScope.launch(Dispatchers.IO) {
            try { bridge.warmInstalledAppsCache() } catch (_: Throwable) {}
            try { pruneMapTileDiskCacheSafe() } catch (_: Throwable) {}
        }
        ensureAutomotivePermissions()
        registerAutomotiveMediaReceivers()
        registerConnectivityAndCallReceivers()
        registerBtScanAndPairingReceiver()
        initBluetoothProfiles()
        JoyMediaNotificationListener.setOnListenerReadyCallback {
            runOnUiThread { attachMediaSessionsIfAllowed() }
        }
        JoyMediaNotificationListener.setOnCallNotificationCallback { callInfo ->
            if (callInfo == null) {
                bridge.updateCallState("idle", source = "notification")
            } else {
                bridge.updateCallState(
                    state = callInfo.status,
                    name = callInfo.callerName,
                    number = callInfo.callerNumber,
                    avatar = callInfo.photoDataUri,
                    source = "notification"
                )
            }
        }
        attachMediaSessionsIfAllowed()
        oemBtRouter.start()
        try { gpsManager.startTracking() } catch (_: Throwable) {}
        try { obdManager.start(lifecycleScope) } catch (_: Throwable) {}
        try { tpmsReceiver.register() } catch (_: Throwable) {}
        scheduleBackgroundOtaCheck()

        // Handle back button: as a Home Launcher, navigate back to home view rather than exiting
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                try {
                    webView.evaluateJavascript("if (typeof switchTab === 'function') switchTab('home');", null)
                } catch (_: Throwable) {}
            }
        })
    }

    private val btMediaReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            try {
                val action = intent.action ?: ""
                val extras = intent.extras
                var title: String? = null
                var artist: String? = null
                var album: String? = null
                var durationMs: Long = 0L
                var isPlaying: Boolean? = null

                if (extras != null) {
                    val titleKeys = listOf("track", "title", "music_title", "song_name", "bt_music_title", "android.intent.extra.TITLE", "media_title")
                    val artistKeys = listOf("artist", "music_artist", "singer_name", "bt_music_artist", "android.intent.extra.ARTIST", "media_artist")
                    val albumKeys = listOf("album", "music_album", "album_name", "bt_music_album", "android.intent.extra.ALBUM", "media_album")
                    val durKeys = listOf("duration", "total_time", "music_duration", "time_total")
                    val playKeys = listOf("playing", "isPlaying", "playstate", "play_state", "bt_play_state")

                    for (k in titleKeys) {
                        val v = extras.getString(k)
                        if (!v.isNullOrBlank()) { title = v.trim(); break }
                    }
                    if (title.isNullOrBlank()) {
                        for (k in listOf("song", "musicName", "music_name", "name")) {
                            val v = extras.getString(k)
                            if (!v.isNullOrBlank()) { title = v.trim(); break }
                        }
                    }
                    for (k in artistKeys) {
                        val v = extras.getString(k)
                        if (!v.isNullOrBlank()) { artist = v.trim(); break }
                    }
                    if (artist.isNullOrBlank()) {
                        for (k in listOf("singer", "artist_name")) {
                            val v = extras.getString(k)
                            if (!v.isNullOrBlank()) { artist = v.trim(); break }
                        }
                    }
                    for (k in albumKeys) {
                        val v = extras.getString(k)
                        if (!v.isNullOrBlank()) { album = v.trim(); break }
                    }
                    for (k in durKeys) {
                        val v = extras.get(k)
                        when (v) {
                            is Number -> if (v.toLong() > 0) { durationMs = v.toLong(); break }
                            is String -> v.toLongOrNull()?.let { if (it > 0) durationMs = it }
                        }
                        if (durationMs > 0) break
                    }
                    for (k in playKeys) {
                        if (extras.containsKey(k)) {
                            val v = extras.get(k)
                            when (v) {
                                is Boolean -> isPlaying = v
                                is Number -> isPlaying = (v.toInt() == 1 || v.toInt() == 3 || v.toInt() == 10)
                                is String -> {
                                    val low = v.trim().lowercase(Locale.ROOT)
                                    if (low == "true" || low == "1" || low == "play" || low == "playing") isPlaying = true
                                    else if (low == "false" || low == "0" || low == "pause" || low == "paused" || low == "stop") isPlaying = false
                                }
                            }
                            if (isPlaying != null) break
                        }
                    }
                    if (isPlaying == null && extras.containsKey("android.bluetooth.profile.extra.STATE")) {
                        val ps = extras.getInt("android.bluetooth.profile.extra.STATE", -1)
                        if (ps == 10) isPlaying = true // BluetoothA2dpSink.STATE_PLAYING
                        else if (ps == 11) isPlaying = false // BluetoothA2dpSink.STATE_NOT_PLAYING
                    }

                    var artResult: JoyMediaArtworkHelper.ArtworkResult? = null
                    var artUrlHint: String? = null

                    // Check if a MediaMetadata parcelable was sent (AVRCP Controller standard)
                    try {
                        @Suppress("DEPRECATION")
                        val meta = extras.getParcelable<MediaMetadata>("android.bluetooth.avrcp-controller.profile.extra.METADATA")
                            ?: extras.getParcelable<MediaMetadata>("metadata")
                        if (meta != null) {
                            (meta.getString(MediaMetadata.METADATA_KEY_TITLE)
                                ?: meta.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE))
                                ?.let { if (it.isNotBlank()) title = it.trim() }
                            (meta.getString(MediaMetadata.METADATA_KEY_ARTIST)
                                ?: meta.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                                ?: meta.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE))
                                ?.let { if (it.isNotBlank()) artist = it.trim() }
                            (meta.getString(MediaMetadata.METADATA_KEY_ALBUM)
                                ?: meta.getString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION))
                                ?.let { if (it.isNotBlank()) album = it.trim() }
                            val d = meta.getLong(MediaMetadata.METADATA_KEY_DURATION)
                            if (d > 0) durationMs = d
                            val pair = JoyMediaArtworkHelper.processMetadataArtwork(this@MainActivity, meta)
                            artResult = pair.first
                            artUrlHint = pair.second
                        }
                    } catch (_: Throwable) {}

                    if (artResult == null) {
                        val artKeys = listOf(
                            "android.bluetooth.avrcp-controller.profile.extra.ARTWORK",
                            "artwork",
                            "cover",
                            "album_art",
                            "bitmap"
                        )
                        for (k in artKeys) {
                            if (!extras.containsKey(k)) continue
                            @Suppress("DEPRECATION")
                            val raw = extras.get(k)
                            when (raw) {
                                is Bitmap -> {
                                    artResult = JoyMediaArtworkHelper.processBitmapToArtwork(raw)
                                    if (artResult != null) break
                                }
                                is Uri -> {
                                    val bytes = try {
                                        contentResolver.openInputStream(raw)?.use { it.readBytes() }
                                    } catch (_: Throwable) { null }
                                    artResult = JoyMediaArtworkHelper.processBytesToArtwork(bytes)
                                    if (artResult != null) break
                                }
                                is String -> {
                                    val trimmed = raw.trim()
                                    if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                                        artUrlHint = trimmed
                                    }
                                }
                            }
                        }
                    }

                    var rawPositionVal: Long = -1L
                    var positionFromPlaybackState = false
                    try {
                        @Suppress("DEPRECATION")
                        val pb = extras.getParcelable<PlaybackState>("android.bluetooth.avrcp-controller.profile.extra.PLAYBACK")
                            ?: extras.getParcelable<PlaybackState>("android.bluetooth.avrcp-controller.profile.extra.PLAYBACK_STATE")
                            ?: extras.getParcelable<PlaybackState>("playback_state")
                        if (pb != null) {
                            isPlaying = (pb.state == PlaybackState.STATE_PLAYING || pb.state == PlaybackState.STATE_BUFFERING)
                            if (pb.position >= 0L) {
                                rawPositionVal = pb.position
                                positionFromPlaybackState = true
                            }
                        }
                    } catch (_: Throwable) {}

                    if (rawPositionVal < 0L) {
                        val posKeys = listOf("position", "play_position", "cur_time", "current_time", "music_pos", "time_current", "elapsed")
                        for (k in posKeys) {
                            if (!extras.containsKey(k)) continue
                            @Suppress("DEPRECATION")
                            val v = extras.get(k)
                            when (v) {
                                is Number -> if (v.toLong() >= 0L) { rawPositionVal = v.toLong(); break }
                                is String -> v.toLongOrNull()?.let { if (it >= 0L) rawPositionVal = it }
                            }
                            if (rawPositionVal >= 0L) break
                        }
                    }

                    val durSec = if (durationMs > 1000L) (durationMs / 1000L).toInt() else durationMs.toInt()
                    val posSec = if (rawPositionVal >= 0L) {
                        val sec = when {
                            positionFromPlaybackState -> rawPositionVal / 1000L
                            durationMs > 10000L -> rawPositionVal / 1000L
                            durationMs in 1L..3600L -> rawPositionVal
                            rawPositionVal > 3600L -> rawPositionVal / 1000L
                            else -> rawPositionVal
                        }
                        sec.toInt().coerceAtLeast(0)
                    } else {
                        -1
                    }

                    if (!title.isNullOrBlank() || isPlaying != null || posSec >= 0) {
                        bridge.updateLiveBtMetadata(
                            title = title,
                            artist = artist,
                            album = album,
                            durationSec = durSec,
                            isPlaying = isPlaying,
                            sourceAction = action,
                            positionSec = posSec,
                            coverDataUri = artResult?.dataUri,
                            color1 = artResult?.color1,
                            color2 = artResult?.color2,
                            artUrlHint = artUrlHint
                        )
                    }

                    // If an AVRCP track/complete event arrived without full title extras, query proxies immediately
                    val lowAction = action.lowercase(Locale.ROOT)
                    if (title.isNullOrBlank() && (
                        lowAction.contains("track_event") ||
                            lowAction.contains("track_changed") ||
                            lowAction.contains("playbackcomplete") ||
                            lowAction.contains("playback_state") ||
                            lowAction.contains("playing_state")
                        )
                    ) {
                        mediaPollHandler.postDelayed({
                            try { pollActiveBluetoothMedia(forceRefresh = true) } catch (_: Throwable) {}
                        }, 350L)
                    }
                } else {
                    // Nothing in extras
                }

                // Check radio frequency broadcasts from ZXDZ_01 / TS / XYAuto / AutoChips MCU
                if (action.contains("radio", true) || action.contains("fm", true)) {
                    val freqExtra = extras?.get("frequency") ?: extras?.get("freq") ?: extras?.get("cur_freq")
                    if (freqExtra is Number) {
                        val rawFreq = freqExtra.toDouble()
                        val mhz = if (rawFreq > 1000) rawFreq / 1000.0 else if (rawFreq > 200) rawFreq / 10.0 else rawFreq
                        if (mhz in 87.0..108.5) {
                            runOnUiThread {
                                webView.evaluateJavascript("if (typeof window.onMcuRadioUpdate === 'function') window.onMcuRadioUpdate($mhz);", null)
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                Log.w("JoyOS", "btMediaReceiver warning: ${e.message}")
            }
        }
    }

    private fun registerAutomotiveMediaReceivers() {
        try {
            val filter = IntentFilter().apply {
                // Standard Android & Music player intents
                addAction("com.android.music.metachanged")
                addAction("com.android.music.playstatechanged")
                addAction("com.android.music.playbackcomplete")
                addAction("com.android.music.queuechanged")
                // Android Bluetooth AVRCP Controller & A2DP Sink
                addAction("android.bluetooth.avrcp-controller.profile.action.TRACK_EVENT")
                addAction("android.bluetooth.avrcp-controller.profile.action.TRACK_CHANGED")
                addAction("android.bluetooth.avrcp-controller.profile.action.PLAYBACK_STATE_CHANGED")
                addAction("android.bluetooth.avrcp-controller.profile.action.CONNECTION_STATE_CHANGED")
                addAction("android.bluetooth.a2dp-sink.profile.action.PLAYING_STATE_CHANGED")
                addAction("android.bluetooth.a2dp-sink.profile.action.AUDIO_CONFIG_CHANGED")
                addAction("android.bluetooth.a2dp.profile.action.PLAYING_STATE_CHANGED")
                // Clinkway & Popular Music Player Broadcasts
                addAction("com.clw.btmusic.ACTION_META_CHANGED")
                addAction("com.clw.btmusic.metachanged")
                addAction("com.spotify.music.metadatachanged")
                addAction("com.spotify.music.playbackstatechanged")
                // MediaTek / AutoChips AC8227L / ZXDZ_01 / WJ / TS / XYAuto / Gocsdk OEM Broadcasts
                addAction("com.autochips.bluetooth.AvrcpControllerService.ACTION_TRACK_EVENT")
                addAction("com.autochips.bluetooth.btmusic.ACTION_META_CHANGED")
                addAction("com.autochips.bluetooth.a2dpsink.ACTION_PLAY_STATE")
                addAction("com.autochips.bluetooth.AVRCP_METADATA")
                addAction("com.autochips.bluetooth.PbapClientService.ACTION_EVENT")
                addAction("com.ts.bt.music.metachanged")
                addAction("com.ts.bt.playstatechanged")
                addAction("com.ts.bt.ACTION_MUSIC_INFO")
                addAction("com.xyauto.broadcast.bt.music.info")
                addAction("com.xyauto.broadcast.bt.playstate")
                addAction("com.xyauto.broadcast.bt.avrcp")
                addAction("com.xyauto.bt.music.info")
                addAction("com.xyauto.bt.playstate")
                addAction("com.goodocom.gocsdk.music_info")
                addAction("com.goodocom.gocsdk.play_status")
                addAction("com.gocsdk.bt.music")
                addAction("com.syu.bt.music")
                addAction("com.tw.bt.music")
                addAction("com.microntek.bt.report")
                addAction("com.fyt.bt.music")
                // OEM FM Radio & MCU state broadcasts
                addAction("com.ts.fmradio.FREQUENCY_CHANGED")
                addAction("com.xyauto.broadcast.radio.info")
                addAction("com.autochips.fmradio.intent.action.FREQ_CHANGED")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(btMediaReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(btMediaReceiver, filter)
            }
        } catch (e: Throwable) {
            Log.w("JoyOS", "Could not register media broadcast receiver: ${e.message}")
        }
    }

    // ─── Bluetooth Profiles (A2DP, HFP Client, A2DP Sink), Phone Battery & Calls ──────────────

    private var btAdapter: BluetoothAdapter? = null
    private val btProfileProxies = java.util.concurrent.ConcurrentHashMap<Int, BluetoothProfile>()
    private var lastKnownPhoneBattery: Int = -1
    private var lastKnownPhoneSignal: Int = -1

    // Interactive Classic + BLE 4.0 Scanner & Auto-PIN Pairing (for Vgate iCar Pro / ELM327 on AC8227L)
    private data class ScannedBtEntry(
        val address: String,
        val name: String,
        val rssi: Int,
        val hasBle: Boolean,
        val hasClassic: Boolean,
        val hasVgateUuid: Boolean,
        val bonded: Boolean,
        val isObd: Boolean
    )

    private val scannedBtDevices = java.util.concurrent.ConcurrentHashMap<String, ScannedBtEntry>()
    private var interactiveBleScanCallback: ScanCallback? = null
    @Volatile private var interactiveScanActive: Boolean = false
    @Volatile private var interactiveBleSupported: Boolean = false
    @Volatile private var interactiveClassicStarted: Boolean = false
    @Volatile private var lastScanPushMs: Long = 0L
    @Volatile private var pendingAutoPinMac: String = ""
    @Volatile private var pendingAutoPinCode: String = "1234"
    @Volatile private var pendingAutoPinExpiresAt: Long = 0L

    private val btScanStopRunnable = Runnable {
        stopInteractiveBtScan(resumeObdBg = true)
    }

    private fun armAutoPinForAddress(address: String, pin: String) {
        val cleanAddr = address.trim().uppercase(Locale.US)
        if (cleanAddr.isEmpty()) return
        pendingAutoPinMac = cleanAddr
        pendingAutoPinCode = pin.trim().ifEmpty { "1234" }
        pendingAutoPinExpiresAt = SystemClock.elapsedRealtime() + 30_000L
    }

    private val btScanAndPairingReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            try {
                when (intent.action) {
                    BluetoothDevice.ACTION_FOUND -> {
                        @Suppress("DEPRECATION")
                        val dev = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                        val addr = dev.address ?: return
                        val rawName = intent.getStringExtra(BluetoothDevice.EXTRA_NAME)?.trim()
                            ?: try { dev.name?.trim() } catch (_: Throwable) { null }
                            ?: ""
                        val rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, (-70).toShort()).toInt()
                        val devType = try { dev.type } catch (_: Throwable) { BluetoothDevice.DEVICE_TYPE_CLASSIC }
                        val isBle = devType == BluetoothDevice.DEVICE_TYPE_LE || devType == BluetoothDevice.DEVICE_TYPE_DUAL
                        val isClassic = devType != BluetoothDevice.DEVICE_TYPE_LE
                        upsertScannedBtDevice(
                            address = addr,
                            name = rawName,
                            rssi = rssi,
                            hasBle = isBle,
                            hasClassic = isClassic,
                            hasVgateUuid = false,
                            bonded = try { dev.bondState == BluetoothDevice.BOND_BONDED } catch (_: Throwable) { false }
                        )
                    }
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                        if (interactiveScanActive) {
                            pushScanResultsToJs(force = true)
                        }
                    }
                    BluetoothDevice.ACTION_PAIRING_REQUEST -> {
                        @Suppress("DEPRECATION")
                        val dev = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                        val addr = dev.address?.uppercase(Locale.US) ?: return
                        val now = SystemClock.elapsedRealtime()
                        val isTarget = addr == pendingAutoPinMac && now <= pendingAutoPinExpiresAt
                        val isKnownObd = ObdBleManager.matchesObdDeviceName(try { dev.name } catch (_: Throwable) { null })
                        if (isTarget || isKnownObd) {
                            val pin = if (isTarget) pendingAutoPinCode else obdManager.getSavedPin()
                            val variant = intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, BluetoothDevice.PAIRING_VARIANT_PIN)
                            try {
                                when (variant) {
                                    BluetoothDevice.PAIRING_VARIANT_PIN, 7 -> {
                                        dev.setPin(pin.toByteArray(Charsets.UTF_8))
                                        if (isOrderedBroadcast) abortBroadcast()
                                    }
                                    BluetoothDevice.PAIRING_VARIANT_PASSKEY_CONFIRMATION -> {
                                        dev.setPairingConfirmation(true)
                                        if (isOrderedBroadcast) abortBroadcast()
                                    }
                                }
                            } catch (e: Throwable) {
                                Log.w("JoyOS", "Auto-PIN pairing warning: ${e.message}")
                            }
                        }
                    }
                    BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                        @Suppress("DEPRECATION")
                        val dev = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                        val addr = dev.address ?: return
                        val bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
                        val name = try { dev.name ?: addr } catch (_: Throwable) { addr }
                        val prev = scannedBtDevices[addr.uppercase(Locale.US)]
                        if (prev != null) {
                            scannedBtDevices[addr.uppercase(Locale.US)] = prev.copy(bonded = bondState == BluetoothDevice.BOND_BONDED)
                            pushScanResultsToJs(force = true)
                        }
                        val stateLabel = when (bondState) {
                            BluetoothDevice.BOND_BONDED -> "bonded"
                            BluetoothDevice.BOND_BONDING -> "bonding"
                            else -> "none"
                        }
                        val ev = JSONObject().apply {
                            put("address", addr)
                            put("name", name)
                            put("state", stateLabel)
                        }
                        runOnUiThread {
                            try {
                                webView.evaluateJavascript(
                                    "if (typeof window.onBtBondStateChanged === 'function') window.onBtBondStateChanged($ev); if (typeof updateHardwareStatus === 'function') updateHardwareStatus();",
                                    null
                                )
                            } catch (_: Throwable) {}
                        }
                    }
                }
            } catch (e: Throwable) {
                Log.w("JoyOS", "btScanAndPairingReceiver warning: ${e.message}")
            }
        }
    }

    private fun registerBtScanAndPairingReceiver() {
        try {
            val filter = IntentFilter().apply {
                priority = IntentFilter.SYSTEM_HIGH_PRIORITY
                addAction(BluetoothDevice.ACTION_FOUND)
                addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
                addAction(BluetoothDevice.ACTION_PAIRING_REQUEST)
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(btScanAndPairingReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(btScanAndPairingReceiver, filter)
            }
        } catch (e: Throwable) {
            Log.w("JoyOS", "Could not register BT scan/pairing receiver: ${e.message}")
        }
    }

    private fun upsertScannedBtDevice(
        address: String,
        name: String,
        rssi: Int,
        hasBle: Boolean,
        hasClassic: Boolean,
        hasVgateUuid: Boolean,
        bonded: Boolean
    ) {
        val key = address.trim().uppercase(Locale.US)
        if (key.isEmpty()) return
        val prev = scannedBtDevices[key]
        val mergedName = when {
            name.isNotBlank() -> name
            prev != null && prev.name.isNotBlank() -> prev.name
            hasVgateUuid -> "Vgate BLE OBD2"
            else -> ""
        }
        val mergedVgate = hasVgateUuid || (prev?.hasVgateUuid == true)
        val isObd = mergedVgate || ObdBleManager.matchesObdDeviceName(mergedName)
        // Skip nameless non-OBD BLE beacons so the list stays clean and readable in a car
        if (mergedName.isEmpty() && !isObd) return
        val entry = ScannedBtEntry(
            address = key,
            name = mergedName.ifEmpty { key },
            rssi = if (rssi < 0) rssi else (prev?.rssi ?: -70),
            hasBle = hasBle || (prev?.hasBle == true) || ObdBleManager.isLikelyBleObdName(mergedName),
            hasClassic = hasClassic || (prev?.hasClassic == true),
            hasVgateUuid = mergedVgate,
            bonded = bonded || (prev?.bonded == true),
            isObd = isObd
        )
        scannedBtDevices[key] = entry
        pushScanResultsToJs(force = isObd && prev == null)
    }

    private fun buildScanResultsJson(): JSONObject {
        val list = scannedBtDevices.values.sortedWith(
            compareByDescending<ScannedBtEntry> { it.isObd }
                .thenByDescending { it.hasVgateUuid || ObdBleManager.isLikelyBleObdName(it.name) }
                .thenByDescending { it.bonded }
                .thenByDescending { it.rssi }
        )
        val arr = JSONArray()
        for (d in list) {
            val preferredTransport = when {
                d.hasVgateUuid || ObdBleManager.isLikelyBleObdName(d.name) -> "ble"
                d.hasBle && !d.hasClassic -> "ble"
                d.hasBle && d.hasClassic -> "dual"
                else -> "classic"
            }
            arr.put(JSONObject().apply {
                put("address", d.address)
                put("name", d.name)
                put("rssi", d.rssi)
                put("hasBle", d.hasBle)
                put("hasClassic", d.hasClassic)
                put("hasVgateUuid", d.hasVgateUuid)
                put("bonded", d.bonded)
                put("isObd", d.isObd)
                put("transport", preferredTransport)
            })
        }
        val lm = try { getSystemService(Context.LOCATION_SERVICE) as? LocationManager } catch (_: Throwable) { null }
        val locOn = try {
            lm == null || lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        } catch (_: Throwable) { true }
        return JSONObject().apply {
            put("ok", true)
            put("scanning", interactiveScanActive)
            put("bleSupported", interactiveBleSupported)
            put("classicStarted", interactiveClassicStarted)
            put("locationEnabled", locOn)
            put("devices", arr)
            put("obdStatus", obdManager.getSetupStatusJson())
        }
    }

    private fun pushScanResultsToJs(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastScanPushMs < 260L) return
        lastScanPushMs = now
        val payload = buildScanResultsJson()
        runOnUiThread {
            try {
                webView.evaluateJavascript(
                    "if (typeof window.onBtScanResults === 'function') window.onBtScanResults($payload);",
                    null
                )
            } catch (_: Throwable) {}
        }
    }

    @SuppressLint("MissingPermission")
    private fun startInteractiveBtScan(): String {
        val bm = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btAdapter ?: bm?.adapter ?: BluetoothAdapter.getDefaultAdapter()
        if (adapter == null) {
            return JSONObject().apply {
                put("ok", false)
                put("error", "Adaptador Bluetooth no disponible")
            }.toString()
        }
        btAdapter = adapter
        if (!adapter.isEnabled) {
            try { adapter.enable() } catch (_: Throwable) {}
            if (!adapter.isEnabled) {
                return JSONObject().apply {
                    put("ok", false)
                    put("error", "Bluetooth está apagado en la tablet")
                }.toString()
            }
        }

        stopInteractiveBtScan(resumeObdBg = false)
        obdManager.pauseBackgroundScan(true)
        scannedBtDevices.clear()
        interactiveScanActive = true
        interactiveBleSupported = false
        interactiveClassicStarted = false

        // Seed already-bonded OBD2 adapters immediately so they are selectable at 0ms
        try {
            val bonded = adapter.bondedDevices ?: emptySet()
            for (dev in bonded) {
                val nm = try { dev.name ?: "" } catch (_: Throwable) { "" }
                if (ObdBleManager.matchesObdDeviceName(nm)) {
                    val tp = try { dev.type } catch (_: Throwable) { BluetoothDevice.DEVICE_TYPE_CLASSIC }
                    upsertScannedBtDevice(
                        address = dev.address ?: continue,
                        name = nm,
                        rssi = -55,
                        hasBle = tp == BluetoothDevice.DEVICE_TYPE_LE || tp == BluetoothDevice.DEVICE_TYPE_DUAL,
                        hasClassic = tp != BluetoothDevice.DEVICE_TYPE_LE,
                        hasVgateUuid = false,
                        bonded = true
                    )
                }
            }
        } catch (_: Throwable) {}

        // 1. Start BLE 4.0 scan (discovers IOS-Vlink / Vgate 18F0 / FFE0 / FFF0 — ZERO PIN!)
        try {
            val scanner = adapter.bluetoothLeScanner
            if (scanner != null) {
                val vgateP = ParcelUuid.fromString("000018f0-0000-1000-8000-00805f9b34fb")
                val ffe0P = ParcelUuid.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
                val fff0P = ParcelUuid.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
                val cb = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult?) {
                        val dev = result?.device ?: return
                        val addr = dev.address ?: return
                        val recName = result.scanRecord?.deviceName?.trim()
                        val devName = if (!recName.isNullOrEmpty()) recName else (try { dev.name?.trim() } catch (_: Throwable) { null } ?: "")
                        val uuids = result.scanRecord?.serviceUuids
                        val hasVgate = uuids != null && (uuids.contains(vgateP) || uuids.contains(ffe0P) || uuids.contains(fff0P))
                        upsertScannedBtDevice(
                            address = addr,
                            name = devName,
                            rssi = result.rssi,
                            hasBle = true,
                            hasClassic = false,
                            hasVgateUuid = hasVgate,
                            bonded = try { dev.bondState == BluetoothDevice.BOND_BONDED } catch (_: Throwable) { false }
                        )
                    }
                }
                interactiveBleScanCallback = cb
                val settings = ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build()
                scanner.startScan(null, settings, cb)
                interactiveBleSupported = true
            }
        } catch (e: Throwable) {
            Log.w("JoyOS", "Interactive BLE scan warning: ${e.message}")
        }

        // 2. Start Classic Bluetooth discovery (discovers Android-Vlink / V-LINK / OBDII / phones)
        try {
            if (adapter.isDiscovering) adapter.cancelDiscovery()
            interactiveClassicStarted = adapter.startDiscovery()
        } catch (e: Throwable) {
            Log.w("JoyOS", "Interactive Classic discovery warning: ${e.message}")
        }

        mediaPollHandler.removeCallbacks(btScanStopRunnable)
        mediaPollHandler.postDelayed(btScanStopRunnable, 12_000L)
        val initialPayload = buildScanResultsJson()
        pushScanResultsToJs(force = true)
        return initialPayload.toString()
    }

    @SuppressLint("MissingPermission")
    private fun stopInteractiveBtScan(resumeObdBg: Boolean = true) {
        mediaPollHandler.removeCallbacks(btScanStopRunnable)
        val wasActive = interactiveScanActive
        interactiveScanActive = false
        try {
            interactiveBleScanCallback?.let { cb ->
                btAdapter?.bluetoothLeScanner?.stopScan(cb)
            }
        } catch (_: Throwable) {}
        interactiveBleScanCallback = null
        try {
            if (btAdapter?.isDiscovering == true) {
                btAdapter?.cancelDiscovery()
            }
        } catch (_: Throwable) {}
        if (resumeObdBg) {
            try { obdManager.pauseBackgroundScan(false) } catch (_: Throwable) {}
        }
        if (wasActive) {
            pushScanResultsToJs(force = true)
        }
    }

    private fun connectObdTargetFromUi(address: String, name: String, transport: String, pin: String): String {
        val cleanAddr = address.trim().uppercase(Locale.US)
        if (!BluetoothAdapter.checkBluetoothAddress(cleanAddr)) {
            return JSONObject().apply {
                put("ok", false)
                put("error", "Dirección MAC inválida")
            }.toString()
        }
        stopInteractiveBtScan(resumeObdBg = false)
        val cleanPin = pin.trim().ifEmpty { "1234" }
        armAutoPinForAddress(cleanAddr, cleanPin)
        val mode = when (transport.lowercase(Locale.ROOT)) {
            "ble", "le" -> "ble"
            "classic", "spp" -> "classic"
            else -> if (ObdBleManager.isLikelyBleObdName(name)) "ble" else "auto"
        }
        obdManager.connectToTarget(cleanAddr, name, mode, cleanPin)
        return JSONObject().apply {
            put("ok", true)
            put("address", cleanAddr)
            put("name", name)
            put("transport", mode)
            put("pin", cleanPin)
            put("message", if (mode == "ble") "Conectando por BLE 4.0 (sin PIN)..." else "Emparejando/conectando SPP (PIN $cleanPin)...")
        }.toString()
    }

    @SuppressLint("MissingPermission")
    private fun pairClassicDeviceFromUi(address: String, pin: String): Boolean {
        val cleanAddr = address.trim().uppercase(Locale.US)
        val adapter = btAdapter ?: BluetoothAdapter.getDefaultAdapter() ?: return false
        if (!BluetoothAdapter.checkBluetoothAddress(cleanAddr)) return false
        stopInteractiveBtScan(resumeObdBg = true)
        val cleanPin = pin.trim().ifEmpty { "1234" }
        armAutoPinForAddress(cleanAddr, cleanPin)
        return try {
            val dev = adapter.getRemoteDevice(cleanAddr)
            if (dev.bondState == BluetoothDevice.BOND_BONDED) return true
            try {
                val m = dev.javaClass.getMethod("createBond", Int::class.javaPrimitiveType)
                if ((m.invoke(dev, BluetoothDevice.TRANSPORT_BREDR) as? Boolean) == true) return true
            } catch (_: Throwable) {}
            dev.createBond()
        } catch (_: Throwable) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun isA2dpSinkStreamingNow(): Boolean {
        return try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am?.isMusicActive == true) return true
            if (::bridge.isInitialized && bridge.isBtMediaPlayingNow()) return true
            val activeCtrlState = try { selectPrimaryMediaController()?.playbackState?.state } catch (_: Throwable) { null }
            if (activeCtrlState == PlaybackState.STATE_PLAYING || activeCtrlState == PlaybackState.STATE_BUFFERING) return true
            val a2dpSink = btProfileProxies[11]
            if (a2dpSink != null) {
                val devs = try { a2dpSink.connectedDevices } catch (_: Throwable) { emptyList() }
                for (d in devs) {
                    if (isObdBluetoothDevice(try { d.name } catch (_: Throwable) { null }, d.address)) continue
                    val playing = try {
                        (a2dpSink.javaClass.getMethod("isA2dpPlaying", BluetoothDevice::class.java).invoke(a2dpSink, d) as? Boolean) == true
                    } catch (_: Throwable) { false }
                    if (playing) return true
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun focusA2dpSinkProxy() {
        val proxy = btProfileProxies[11] ?: return
        try {
            proxy.javaClass.getMethod("setAudioFocusState", Int::class.javaPrimitiveType)
                .invoke(proxy, AudioManager.AUDIOFOCUS_GAIN)
        } catch (_: Throwable) {}
    }

    private fun isObdBluetoothName(name: String?): Boolean {
        val low = (name ?: "").lowercase(Locale.ROOT)
        return low.contains("obd") || low.contains("elm") || low.contains("vgate") ||
            low.contains("vlink") || low.contains("v-link") || low.contains("icar") ||
            low.contains("veepeak") || low.contains("konnwei") || low.contains("carista")
    }

    private fun isObdBluetoothDevice(name: String?, address: String? = null): Boolean {
        if (isObdBluetoothName(name)) return true
        val cleanAddr = address?.trim()?.uppercase(Locale.US) ?: ""
        if (cleanAddr.isNotEmpty() && ::obdManager.isInitialized) {
            val savedMac = try { obdManager.getSavedMac().uppercase(Locale.US) } catch (_: Throwable) { "" }
            if (savedMac.isNotEmpty() && cleanAddr == savedMac) return true
        }
        return false
    }

    private val btProfileListener = object : BluetoothProfile.ServiceListener {
        @SuppressLint("MissingPermission")
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
            if (proxy != null) {
                btProfileProxies[profile] = proxy
                if (profile == 11) {
                    focusA2dpSinkProxy()
                } else if (profile == 12) {
                    mediaPollHandler.postDelayed({
                        try { pollAvrcpControllerProxy(forceRefresh = true) } catch (_: Throwable) {}
                    }, 600L)
                }
                // Auto-heal any paired phone previously stuck at PRIORITY_OFF (0) back to PRIORITY_ON (100)
                if (profile == 11 || profile == 16 || profile == BluetoothProfile.A2DP || profile == BluetoothProfile.HEADSET) {
                    healBondedPhonesPriorityOn(proxy)
                }
                refreshBtTelemetryFromProfiles()
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            btProfileProxies.remove(profile)
            refreshBtTelemetryFromProfiles()
        }
    }

    private fun initBluetoothProfiles() {
        try {
            val bm = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = bm?.adapter ?: BluetoothAdapter.getDefaultAdapter() ?: return
            btAdapter = adapter
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val profiles = intArrayOf(
                BluetoothProfile.A2DP,
                BluetoothProfile.HEADSET,
                11, // BluetoothProfile.A2DP_SINK (@hide on standard SDK, standard on automotive)
                12, // BluetoothProfile.AVRCP_CONTROLLER (@hide on standard SDK, AVRCP metadata/remote control)
                16  // BluetoothProfile.HEADSET_CLIENT (@hide on standard SDK, HFP Hands-Free Client)
            )
            for (profileId in profiles) {
                try {
                    adapter.getProfileProxy(this, btProfileListener, profileId)
                } catch (_: Throwable) {}
            }
        } catch (e: Throwable) {
            Log.w("JoyOS", "initBluetoothProfiles handled: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun refreshBtTelemetryFromProfiles() {
        try {
            var a2dpOk = false
            var hfpOk = false
            var activeAddr = ""
            var activeName = ""
            var bestExactBatt = -1
            var bestAgBatt = -1
            var bestAgSig = -1
            for ((profileId, proxy) in btProfileProxies) {
                val connected = try {
                    proxy.connectedDevices
                } catch (_: Throwable) {
                    emptyList()
                }
                if (connected.isNotEmpty()) {
                    val dev = connected.first()
                    val devName = try { dev.name ?: "" } catch (_: Throwable) { "" }
                    val isObd = isObdBluetoothDevice(devName, dev.address)
                    if (profileId == BluetoothProfile.A2DP || profileId == 11) a2dpOk = true
                    if (profileId == BluetoothProfile.HEADSET || profileId == 16) hfpOk = true
                    if (!isObd && activeAddr.isEmpty()) {
                        activeAddr = dev.address ?: ""
                        activeName = devName
                    }
                    if (!isObd) {
                        // Prefer direct BluetoothDevice.getBatteryLevel() (API 27+) when available
                        try {
                            val bLevel = (dev.javaClass.getMethod("getBatteryLevel").invoke(dev) as? Int) ?: -1
                            if (bLevel in 0..100) bestExactBatt = bLevel
                        } catch (_: Throwable) {}

                        // Query cached HFP AG indicators immediately on startup/resume (doesn't wait for new AG_EVENT)
                        if (profileId == 16) {
                            try {
                                val agBundle = proxy.javaClass
                                    .getMethod("getCurrentAgEvents", BluetoothDevice::class.java)
                                    .invoke(proxy, dev) as? Bundle
                                if (agBundle != null) {
                                    val rawBat = agBundle.getInt("android.bluetooth.headsetclient.extra.BATTERY_LEVEL", -1)
                                    if (rawBat >= 0) {
                                        bestAgBatt = if (rawBat <= 5) (rawBat * 20).coerceIn(0, 100) else rawBat.coerceIn(0, 100)
                                    }
                                    val netStatus = agBundle.getInt("android.bluetooth.headsetclient.extra.NETWORK_STATUS", -1)
                                    val rawSig = agBundle.getInt("android.bluetooth.headsetclient.extra.NETWORK_SIGNAL_STRENGTH", -1)
                                    if (rawSig >= 0) {
                                        bestAgSig = if (rawSig == 0) 0 else ((rawSig * 4 + 4) / 5).coerceIn(0, 4)
                                    } else if (netStatus == 0) {
                                        bestAgSig = 0
                                    }
                                }
                            } catch (_: Throwable) {}
                        }
                    }
                }
            }
            if (bestExactBatt in 0..100) {
                lastKnownPhoneBattery = bestExactBatt
            } else if (bestAgBatt in 0..100) {
                if (lastKnownPhoneBattery < 0 || kotlin.math.abs(bestAgBatt - lastKnownPhoneBattery) >= 20) {
                    lastKnownPhoneBattery = bestAgBatt
                }
            }
            if (bestAgSig in 0..4) {
                lastKnownPhoneSignal = bestAgSig
            }
            bridge.updateBluetoothTelemetry(
                battery = if (lastKnownPhoneBattery >= 0) lastKnownPhoneBattery else null,
                signal = if (lastKnownPhoneSignal >= 0) lastKnownPhoneSignal else null,
                deviceName = activeName.ifEmpty { null },
                deviceAddress = activeAddr.ifEmpty { null },
                a2dp = a2dpOk,
                hfp = hfpOk
            )
        } catch (_: Throwable) {}
    }

    @SuppressLint("MissingPermission")
    private fun healBondedPhonesPriorityOn(proxy: BluetoothProfile) {
        try {
            val adapter = btAdapter ?: BluetoothAdapter.getDefaultAdapter() ?: return
            val getPrio = try { proxy.javaClass.getMethod("getPriority", BluetoothDevice::class.java) } catch (_: Throwable) { null }
            val setPrio = try { proxy.javaClass.getMethod("setPriority", BluetoothDevice::class.java, Int::class.javaPrimitiveType) } catch (_: Throwable) { null }
            if (setPrio == null) return
            for (dev in adapter.bondedDevices ?: emptySet()) {
                if (isObdBluetoothName(try { dev.name } catch (_: Throwable) { null })) continue
                val cur = try { getPrio?.invoke(proxy, dev) as? Int ?: 100 } catch (_: Throwable) { 100 }
                if (cur <= 0) {
                    try { setPrio.invoke(proxy, dev, 100) } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {}
    }

    @SuppressLint("MissingPermission")
    private fun connectBtDeviceProxy(address: String): Boolean {
        return try {
            val adapter = btAdapter ?: BluetoothAdapter.getDefaultAdapter() ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
            ) {
                return false
            }
            val device = adapter.getRemoteDevice(address.trim().uppercase(Locale.US)) ?: return false
            var anyRequested = false
            val order = intArrayOf(16, 11, BluetoothProfile.A2DP, BluetoothProfile.HEADSET)
            for (profileId in order) {
                val proxy = btProfileProxies[profileId] ?: continue
                try {
                    try {
                        val sp = proxy.javaClass.getMethod("setPriority", BluetoothDevice::class.java, Int::class.javaPrimitiveType)
                        sp.invoke(proxy, device, 100) // PRIORITY_ON (safe, never permanently disables other devices)
                    } catch (_: Throwable) {}
                    val m = proxy.javaClass.getMethod("connect", BluetoothDevice::class.java)
                    val ok = m.invoke(proxy, device) as? Boolean ?: false
                    if (ok) anyRequested = true
                } catch (_: Throwable) {}
            }
            anyRequested
        } catch (_: Throwable) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun disconnectBtDeviceProxy(address: String, skipObd: Boolean = true): Boolean {
        return try {
            val adapter = btAdapter ?: BluetoothAdapter.getDefaultAdapter() ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
            ) {
                return false
            }
            val device = adapter.getRemoteDevice(address.trim().uppercase(Locale.US)) ?: return false
            if (skipObd && isObdBluetoothName(try { device.name } catch (_: Throwable) { null })) {
                return false
            }
            var anyRequested = false
            for ((_, proxy) in btProfileProxies) {
                try {
                    // NEVER call setPriority(device, 0) — PRIORITY_OFF permanently locks reconnection on Android 8.1!
                    val m = proxy.javaClass.getMethod("disconnect", BluetoothDevice::class.java)
                    val ok = m.invoke(proxy, device) as? Boolean ?: false
                    if (ok) anyRequested = true
                } catch (_: Throwable) {}
            }
            anyRequested
        } catch (_: Throwable) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun switchProfileBluetoothProxy(targetAddress: String): String {
        val adapter = btAdapter ?: BluetoothAdapter.getDefaultAdapter()
        val cleanTarget = targetAddress.trim().uppercase(Locale.US)
        if (adapter == null || !adapter.isEnabled || !BluetoothAdapter.checkBluetoothAddress(cleanTarget)) {
            return JSONObject().apply {
                put("ok", false)
                put("address", cleanTarget)
                put("message", "Bluetooth apagado o dirección inválida")
            }.toString()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return JSONObject().apply {
                put("ok", false)
                put("address", cleanTarget)
                put("message", "Falta permiso BLUETOOTH_CONNECT")
            }.toString()
        }
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                // Wait up to 3.2s during cold boot for HFP_CLIENT (16) / A2DP_SINK (11) proxies to bind
                var waited = 0
                while (btProfileProxies.isEmpty() && waited < 3200) {
                    delay(200)
                    waited += 200
                }
                val otherConnectedPhones = mutableSetOf<String>()
                var targetAlreadyConnected = false
                for ((profileId, proxy) in btProfileProxies) {
                    if (profileId != 11 && profileId != 16 && profileId != BluetoothProfile.A2DP && profileId != BluetoothProfile.HEADSET) {
                        continue
                    }
                    val list = try { proxy.connectedDevices } catch (_: Throwable) { emptyList() }
                    for (dev in list) {
                        val addr = dev.address?.uppercase(Locale.US) ?: continue
                        val name = try { dev.name } catch (_: Throwable) { null }
                        if (isObdBluetoothName(name)) continue
                        if (addr == cleanTarget) targetAlreadyConnected = true
                        else otherConnectedPhones.add(addr)
                    }
                }
                // Also inspect bonded devices via hidden isConnected() in case OEM stack hides connectedDevices
                try {
                    for (dev in adapter.bondedDevices ?: emptySet()) {
                        val addr = dev.address?.uppercase(Locale.US) ?: continue
                        if (isObdBluetoothName(try { dev.name } catch (_: Throwable) { null })) continue
                        val isConn = try { (dev.javaClass.getMethod("isConnected").invoke(dev) as? Boolean) == true } catch (_: Throwable) { false }
                        if (isConn) {
                            if (addr == cleanTarget) targetAlreadyConnected = true
                            else otherConnectedPhones.add(addr)
                        }
                    }
                } catch (_: Throwable) {}

                var anyDisconnOk = false
                for (otherAddr in otherConnectedPhones) {
                    if (disconnectBtDeviceProxy(otherAddr, skipObd = true)) anyDisconnOk = true
                }
                if (otherConnectedPhones.isNotEmpty()) {
                    delay(950)
                }

                var connectRequested = targetAlreadyConnected
                if (!targetAlreadyConnected || otherConnectedPhones.isNotEmpty()) {
                    connectRequested = connectBtDeviceProxy(cleanTarget)
                    delay(1400)
                    if (!connectRequested) {
                        connectRequested = connectBtDeviceProxy(cleanTarget)
                    }
                    focusA2dpSinkProxy()
                }
                refreshBtTelemetryFromProfiles()

                val feedback = JSONObject().apply {
                    put("ok", connectRequested || anyDisconnOk || targetAlreadyConnected)
                    put("restricted", !connectRequested && !targetAlreadyConnected)
                    put("address", cleanTarget)
                }
                runOnUiThread {
                    try {
                        webView.evaluateJavascript("if (typeof window.onProfileBtSwitchResult === 'function') window.onProfileBtSwitchResult($feedback);", null)
                    } catch (_: Throwable) {}
                }
            } catch (e: Throwable) {
                Log.w("JoyOS", "switchProfileBluetoothProxy handled: ${e.message}")
            }
        }
        return JSONObject().apply {
            put("ok", true)
            put("address", cleanTarget)
            put("message", "Cambiando conexión Bluetooth al teléfono del perfil...")
        }.toString()
    }

    @Volatile
    private var btResetInProgress: Boolean = false

    private fun emitBtResetProgress(stage: String, message: String, done: Boolean, ok: Boolean = true) {
        val payload = JSONObject().apply {
            put("stage", stage)
            put("message", message)
            put("done", done)
            put("ok", ok)
        }
        runOnUiThread {
            try {
                webView.evaluateJavascript(
                    "if (typeof window.onBtResetProgress === 'function') window.onBtResetProgress($payload);",
                    null
                )
            } catch (_: Throwable) {}
        }
    }

    @SuppressLint("MissingPermission")
    private fun findTargetPhoneForReconnect(adapter: BluetoothAdapter): String {
        // 1. Currently connected non-OBD phone from live profile proxies
        for ((profileId, proxy) in btProfileProxies) {
            if (profileId != 11 && profileId != 16 && profileId != BluetoothProfile.A2DP && profileId != BluetoothProfile.HEADSET) continue
            val list = try { proxy.connectedDevices } catch (_: Throwable) { emptyList() }
            for (dev in list) {
                val addr = dev.address?.uppercase(Locale.US) ?: continue
                if (!isObdBluetoothDevice(try { dev.name } catch (_: Throwable) { null }, addr)) {
                    return addr
                }
            }
        }
        // 2. Active bonded device via hidden isConnected()
        try {
            for (dev in adapter.bondedDevices ?: emptySet()) {
                val addr = dev.address?.uppercase(Locale.US) ?: continue
                if (isObdBluetoothDevice(try { dev.name } catch (_: Throwable) { null }, addr)) continue
                val isConn = try { (dev.javaClass.getMethod("isConnected").invoke(dev) as? Boolean) == true } catch (_: Throwable) { false }
                if (isConn) return addr
            }
        } catch (_: Throwable) {}
        // 3. First saved profile phone or first bonded non-OBD phone
        try {
            val prefs = getSharedPreferences("joyos_profile_bt_prefs", Context.MODE_PRIVATE)
            for ((k, v) in prefs.all) {
                if (k.startsWith("addr_") && v is String && BluetoothAdapter.checkBluetoothAddress(v.trim().uppercase(Locale.US))) {
                    return v.trim().uppercase(Locale.US)
                }
            }
        } catch (_: Throwable) {}
        return try {
            (adapter.bondedDevices ?: emptySet())
                .firstOrNull { !isObdBluetoothDevice(try { it.name } catch (_: Throwable) { null }, it.address) }
                ?.address?.uppercase(Locale.US) ?: ""
        } catch (_: Throwable) { "" }
    }

    @SuppressLint("MissingPermission")
    private fun recoverBtAudioRouteFromUi(): String {
        if (btResetInProgress) {
            return JSONObject().put("ok", false).put("message", "Recuperación Bluetooth ya en curso...").toString()
        }
        val adapter = btAdapter ?: (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            ?: BluetoothAdapter.getDefaultAdapter()
        if (adapter == null) {
            return JSONObject().put("ok", false).put("message", "Adaptador Bluetooth no disponible").toString()
        }
        btAdapter = adapter
        btResetInProgress = true
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                emitBtResetProgress("pause_obd", "Pausando OBD2 y limpiando canal de audio A2DP...", false)
                try { stopInteractiveBtScan(resumeObdBg = false) } catch (_: Throwable) {}
                try { obdManager.suspendForBtRecovery(8000L) } catch (_: Throwable) {}

                val targetMac = findTargetPhoneForReconnect(adapter)
                try {
                    val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    am?.let {
                        @Suppress("DEPRECATION")
                        it.abandonAudioFocus(null)
                        @Suppress("DEPRECATION")
                        it.setStreamMute(AudioManager.STREAM_MUSIC, false)
                        it.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                        if (it.mode != AudioManager.MODE_NORMAL) it.mode = AudioManager.MODE_NORMAL
                    }
                } catch (_: Throwable) {}

                val a2dpSink = btProfileProxies[11]
                if (a2dpSink != null && targetMac.isNotEmpty() && BluetoothAdapter.checkBluetoothAddress(targetMac)) {
                    try {
                        val dev = adapter.getRemoteDevice(targetMac)
                        a2dpSink.javaClass.getMethod("disconnect", BluetoothDevice::class.java).invoke(a2dpSink, dev)
                        delay(950)
                        try {
                            a2dpSink.javaClass.getMethod("setPriority", BluetoothDevice::class.java, Int::class.javaPrimitiveType)
                                .invoke(a2dpSink, dev, 100)
                        } catch (_: Throwable) {}
                        a2dpSink.javaClass.getMethod("connect", BluetoothDevice::class.java).invoke(a2dpSink, dev)
                        delay(700)
                    } catch (_: Throwable) {}
                }

                focusA2dpSinkProxy()
                bridge.activateBtAudioSink()
                runOnUiThread {
                    try { oemBtRouter.ensureBtAudioRouted(manualTrigger = true) } catch (_: Throwable) {}
                }
                delay(400)
                refreshBtTelemetryFromProfiles()
                emitBtResetProgress("done", "Canal de audio A2DP recuperado", true, true)
            } catch (e: Throwable) {
                emitBtResetProgress("error", e.message ?: "Error al recuperar audio BT", true, false)
            } finally {
                btResetInProgress = false
            }
        }
        return JSONObject().apply {
            put("ok", true)
            put("message", "Reparando canal de audio Bluetooth A2DP...")
        }.toString()
    }

    @SuppressLint("MissingPermission")
    private fun resetBluetoothStackFromUi(): String {
        if (btResetInProgress) {
            return JSONObject().put("ok", false).put("message", "Reinicio Bluetooth ya en progreso...").toString()
        }
        val adapter = btAdapter ?: (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            ?: BluetoothAdapter.getDefaultAdapter()
        if (adapter == null) {
            return JSONObject().put("ok", false).put("message", "Adaptador Bluetooth no disponible").toString()
        }
        btAdapter = adapter
        btResetInProgress = true

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                emitBtResetProgress("pause_obd", "Pausando OBD2 y liberando chip Bluetooth...", false)
                try { stopInteractiveBtScan(resumeObdBg = false) } catch (_: Throwable) {}
                try { obdManager.suspendForBtRecovery(20_000L) } catch (_: Throwable) {}

                val targetMac = findTargetPhoneForReconnect(adapter)

                // Release all cached profile proxies cleanly before cycling the BT controller
                for ((profileId, proxy) in btProfileProxies.toMap()) {
                    try { adapter.closeProfileProxy(profileId, proxy) } catch (_: Throwable) {}
                }
                btProfileProxies.clear()

                // Send OEM AC8227L BT power-reset broadcasts as an extra nudge
                listOf(
                    Intent("com.xyauto.broadcast.BT_RESET"),
                    Intent("com.ts.bt.ACTION_BT_RESET"),
                    Intent("com.autochips.bluetooth.RESET")
                ).forEach { i ->
                    try { sendBroadcast(i) } catch (_: Throwable) {}
                }

                emitBtResetProgress("power_off", "Apagando módulo Bluetooth (limpiando A2DP)...", false)
                @Suppress("DEPRECATION")
                val disabledReq = try {
                    if (adapter.isEnabled) adapter.disable() else true
                } catch (_: Throwable) { false }

                if (!disabledReq && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    // Android 13+ restricts adapter.disable(); fall back to soft A2DP audio recovery
                    btResetInProgress = false
                    recoverBtAudioRouteFromUi()
                    return@launch
                }

                // Wait for MT6625L Bluetooth chip to power down completely so wedged AudioTrack clears
                var waitedOff = 0
                while (adapter.state != BluetoothAdapter.STATE_OFF && waitedOff < 3800) {
                    delay(200)
                    waitedOff += 200
                }
                delay(1200)

                emitBtResetProgress("power_on", "Encendiendo Bluetooth y reconectando teléfono...", false)
                @Suppress("DEPRECATION")
                try { adapter.enable() } catch (_: Throwable) {}

                var waitedOn = 0
                while (adapter.state != BluetoothAdapter.STATE_ON && waitedOn < 5000) {
                    delay(250)
                    waitedOn += 250
                }
                delay(700)

                runOnUiThread {
                    try { initBluetoothProfiles() } catch (_: Throwable) {}
                }
                var waitedProxies = 0
                while (btProfileProxies.isEmpty() && waitedProxies < 3000) {
                    delay(200)
                    waitedProxies += 200
                }
                for ((profileId, proxy) in btProfileProxies) {
                    if (profileId == 11 || profileId == 16 || profileId == BluetoothProfile.A2DP || profileId == BluetoothProfile.HEADSET) {
                        healBondedPhonesPriorityOn(proxy)
                    }
                }

                // Reset Android audio routing and reconnect the active phone cleanly
                try {
                    val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    am?.let {
                        @Suppress("DEPRECATION")
                        it.abandonAudioFocus(null)
                        @Suppress("DEPRECATION")
                        it.setStreamMute(AudioManager.STREAM_MUSIC, false)
                        it.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                        if (it.mode != AudioManager.MODE_NORMAL) it.mode = AudioManager.MODE_NORMAL
                    }
                } catch (_: Throwable) {}

                if (targetMac.isNotEmpty() && BluetoothAdapter.checkBluetoothAddress(targetMac)) {
                    var req = connectBtDeviceProxy(targetMac)
                    delay(1500)
                    if (!req) {
                        connectBtDeviceProxy(targetMac)
                    }
                }
                focusA2dpSinkProxy()
                runOnUiThread {
                    try { oemBtRouter.ensureBtAudioRouted(manualTrigger = true) } catch (_: Throwable) {}
                }
                refreshBtTelemetryFromProfiles()
                emitBtResetProgress("done", "¡Chip Bluetooth reiniciado y reconectando audio!", true, true)
            } catch (e: Throwable) {
                emitBtResetProgress("error", e.message ?: "No se pudo reiniciar Bluetooth", true, false)
            } finally {
                btResetInProgress = false
            }
        }

        return JSONObject().apply {
            put("ok", true)
            put("message", "Reiniciando módulo Bluetooth (aprox. 6 segundos)...")
        }.toString()
    }

    @SuppressLint("MissingPermission")
    private fun answerBtOrTelecomCall(): Boolean {
        return try {
            val hfpClient = btProfileProxies[16] ?: return false
            val devices = try { hfpClient.connectedDevices } catch (_: Throwable) { emptyList() }
            val dev = devices.firstOrNull() ?: return false
            val acceptMethod = hfpClient.javaClass.getMethod("acceptCall", BluetoothDevice::class.java, Int::class.javaPrimitiveType)
            (acceptMethod.invoke(hfpClient, dev, 0) as? Boolean) == true
        } catch (_: Throwable) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun endBtOrTelecomCall(): Boolean {
        return try {
            val hfpClient = btProfileProxies[16] ?: return false
            val devices = try { hfpClient.connectedDevices } catch (_: Throwable) { emptyList() }
            val dev = devices.firstOrNull() ?: return false
            val currentCalls = try {
                @Suppress("UNCHECKED_CAST")
                hfpClient.javaClass.getMethod("getCurrentCalls", BluetoothDevice::class.java).invoke(hfpClient, dev) as? List<Any?>
            } catch (_: Throwable) { null }
            val firstCall = currentCalls?.firstOrNull()
            val terminateMethod = hfpClient.javaClass.methods.firstOrNull {
                it.name == "terminateCall" && it.parameterTypes.size == 2
            } ?: return false
            (terminateMethod.invoke(hfpClient, dev, firstCall) as? Boolean) == true
        } catch (_: Throwable) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun dialBtHfpCall(number: String): Boolean {
        return try {
            val hfpClient = btProfileProxies[16] ?: return false
            val devices = try { hfpClient.connectedDevices } catch (_: Throwable) { emptyList() }
            val dev = devices.firstOrNull() ?: return false
            val dialMethod = hfpClient.javaClass.getMethod("dial", BluetoothDevice::class.java, String::class.java)
            val result = dialMethod.invoke(hfpClient, dev, number)
            val ok = (result is Boolean && result) || (result != null && result !is Boolean)
            if (ok) {
                bridge.updateCallState(state = "dialing", number = number, source = "hfp")
            }
            ok
        } catch (_: Throwable) {
            false
        }
    }

    private val connectivityCallReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            try {
                when (intent.action) {
                    BluetoothDevice.ACTION_ACL_CONNECTED -> {
                        @Suppress("DEPRECATION")
                        val dev = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                        val addr = dev?.address ?: ""
                        val name = try { dev?.name ?: "" } catch (_: Throwable) { "" }
                        val isObd = isObdBluetoothDevice(name, addr)
                        if (!isObd) {
                            bridge.updateBluetoothTelemetry(
                                battery = lastKnownPhoneBattery,
                                signal = lastKnownPhoneSignal,
                                deviceName = name.ifEmpty { null },
                                deviceAddress = addr.ifEmpty { null }
                            )
                            oemBtRouter.onPhoneA2dpConnected(autoRouteEnabled = true)
                            refreshBtTelemetryFromProfiles()
                        }
                    }
                    BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                        @Suppress("DEPRECATION")
                        val dev = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                        val addr = dev?.address ?: ""
                        val name = try { dev?.name ?: "" } catch (_: Throwable) { "" }
                        val isObd = isObdBluetoothDevice(name, addr)
                        if (!isObd) {
                            lastKnownPhoneBattery = -1
                            lastKnownPhoneSignal = -1
                            bridge.updateBluetoothTelemetry(battery = -1, signal = -1, a2dp = false, hfp = false, forceClear = true)
                            refreshBtTelemetryFromProfiles()
                        }
                    }
                    "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED" -> {
                        val level = intent.getIntExtra("android.bluetooth.device.extra.BATTERY_LEVEL", -1)
                        if (level in 0..100) {
                            lastKnownPhoneBattery = level
                            bridge.updateBluetoothTelemetry(battery = level)
                        }
                    }
                    "android.bluetooth.headsetclient.profile.action.AG_EVENT" -> {
                        var bat = -1
                        var sig = -1
                        val rawBat = intent.getIntExtra("android.bluetooth.headsetclient.extra.BATTERY_LEVEL", -1)
                        if (rawBat >= 0) {
                            // HFP AG_EVENT reports 0..5 by spec, some ROMs emit 0..100
                            bat = if (rawBat <= 5) (rawBat * 20).coerceIn(0, 100) else rawBat.coerceIn(0, 100)
                            lastKnownPhoneBattery = bat
                        }
                        val netStatus = intent.getIntExtra("android.bluetooth.headsetclient.extra.NETWORK_STATUS", -1)
                        val rawSig = intent.getIntExtra("android.bluetooth.headsetclient.extra.NETWORK_SIGNAL_STRENGTH", -1)
                        if (rawSig >= 0) {
                            sig = if (rawSig == 0) 0 else ((rawSig * 4 + 4) / 5).coerceIn(0, 4)
                            lastKnownPhoneSignal = sig
                        } else if (netStatus == 0) {
                            sig = 0
                            lastKnownPhoneSignal = 0
                        }
                        bridge.updateBluetoothTelemetry(
                            battery = if (bat >= 0) bat else null,
                            signal = if (sig >= 0) sig else null,
                            hfp = true
                        )
                    }
                    "android.bluetooth.headsetclient.profile.action.AG_CALL_CHANGED" -> {
                        @Suppress("DEPRECATION")
                        val callObj = intent.getParcelableExtra<android.os.Parcelable>("android.bluetooth.headsetclient.extra.CALL")
                        if (callObj != null) {
                            val callStateInt = try { callObj.javaClass.getMethod("getState").invoke(callObj) as? Int ?: 7 } catch (_: Throwable) { 7 }
                            val callNumber = try { callObj.javaClass.getMethod("getNumber").invoke(callObj) as? String ?: "" } catch (_: Throwable) { "" }
                            val mapped = when (callStateInt) {
                                4, 5 -> "ringing"
                                2, 3 -> "dialing"
                                0, 1, 6 -> "active"
                                else -> "idle"
                            }
                            bridge.updateCallState(state = mapped, number = callNumber, source = "hfp")
                        }
                    }
                    "android.bluetooth.headsetclient.profile.action.CONNECTION_STATE_CHANGED",
                    "android.bluetooth.a2dp-sink.profile.action.CONNECTION_STATE_CHANGED" -> {
                        val st = intent.getIntExtra("android.bluetooth.profile.extra.STATE", -1)
                        focusA2dpSinkProxy()
                        if (st == BluetoothProfile.STATE_CONNECTED) {
                            oemBtRouter.onPhoneA2dpConnected(autoRouteEnabled = true)
                        }
                        refreshBtTelemetryFromProfiles()
                    }
                    TelephonyManager.ACTION_PHONE_STATE_CHANGED -> {
                        val telState = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: ""
                        @Suppress("DEPRECATION")
                        val num = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER) ?: ""
                        val mapped = when (telState) {
                            TelephonyManager.EXTRA_STATE_RINGING -> "ringing"
                            TelephonyManager.EXTRA_STATE_OFFHOOK -> "active"
                            TelephonyManager.EXTRA_STATE_IDLE -> "idle"
                            else -> ""
                        }
                        if (mapped.isNotEmpty()) {
                            bridge.updateCallState(state = mapped, number = num, source = "telephony")
                        }
                    }
                    "com.autochips.bluetooth.hf.BluetoothHfUtility.action.CALL_STATE",
                    "com.autochips.bluetooth.BtCallState",
                    "com.ts.bt.call.state",
                    "com.xyauto.broadcast.bt.call.state",
                    "com.fyt.bt.call" -> {
                        val extras = intent.extras
                        val rawNum = extras?.getString("number")
                            ?: extras?.getString("phone")
                            ?: extras?.getString("num")
                            ?: ""
                        val rawName = extras?.getString("name")
                            ?: extras?.getString("contact")
                            ?: ""
                        val intState = listOf("state", "call_state", "status", "callstate").firstNotNullOfOrNull { k ->
                            @Suppress("DEPRECATION")
                            val v = extras?.get(k)
                            when (v) {
                                is Int -> v
                                is String -> v.toIntOrNull()
                                else -> null
                            }
                        }
                        val strState = extras?.getString("state")?.lowercase(Locale.ROOT)
                            ?: extras?.getString("call_state")?.lowercase(Locale.ROOT)
                            ?: ""
                        val mapped = when {
                            strState.contains("ring") || strState.contains("incom") || intState == 1 || intState == 4 -> "ringing"
                            strState.contains("dial") || strState.contains("out") || intState == 2 || intState == 3 -> "dialing"
                            strState.contains("act") || strState.contains("talk") || strState.contains("offhook") || intState == 0 -> "active"
                            strState.contains("idle") || strState.contains("hang") || strState.contains("end") || intState == 7 -> "idle"
                            else -> ""
                        }
                        if (mapped.isNotEmpty()) {
                            bridge.updateCallState(state = mapped, name = rawName, number = rawNum, source = "oem")
                        }
                    }
                    BluetoothAdapter.ACTION_STATE_CHANGED,
                    WifiManager.WIFI_STATE_CHANGED_ACTION,
                    "android.net.wifi.WIFI_AP_STATE_CHANGED" -> {
                        runOnUiThread {
                            try {
                                webView.evaluateJavascript("if (typeof updateHardwareStatus === 'function') updateHardwareStatus();", null)
                            } catch (_: Throwable) {}
                        }
                    }
                    "android.media.VOLUME_CHANGED_ACTION",
                    "com.xyauto.broadcast.volume.change",
                    "com.ts.MainUI.volume",
                    "com.autochips.volume" -> {
                        val stream = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", AudioManager.STREAM_MUSIC)
                        if (stream == AudioManager.STREAM_MUSIC || stream == 6 || stream == 11) {
                            val vol = bridge.getMasterVolume()
                            runOnUiThread {
                                try {
                                    webView.evaluateJavascript("if (typeof window.onHardwareVolumeChanged === 'function') window.onHardwareVolumeChanged($vol);", null)
                                } catch (_: Throwable) {}
                            }
                        }
                    }
                    "com.autochips.backcar.action.START",
                    "android.intent.action.BACKCAR_START" -> {
                        runOnUiThread {
                            try {
                                webView.evaluateJavascript("if (typeof window.onReverseGearChanged === 'function') window.onReverseGearChanged(true);", null)
                            } catch (_: Throwable) {}
                        }
                    }
                    "com.autochips.backcar.action.STOP",
                    "android.intent.action.BACKCAR_STOP" -> {
                        runOnUiThread {
                            try {
                                webView.evaluateJavascript("if (typeof window.onReverseGearChanged === 'function') window.onReverseGearChanged(false);", null)
                            } catch (_: Throwable) {}
                        }
                    }
                    "com.xyauto.broadcast.backcar",
                    "com.ts.MainUI.BACKCAR",
                    "com.fyt.backcar",
                    "com.autochips.backcar.action.STATE" -> {
                        val extras = intent.extras
                        var isRev: Boolean? = null
                        if (extras != null) {
                            for (k in listOf("state", "status", "backcar", "reverse", "is_backcar", "back")) {
                                if (!extras.containsKey(k)) continue
                                @Suppress("DEPRECATION")
                                val v = extras.get(k)
                                isRev = when (v) {
                                    is Boolean -> v
                                    is Number -> v.toInt() != 0
                                    is String -> {
                                        val low = v.trim().lowercase(Locale.ROOT)
                                        low == "1" || low == "true" || low == "on" || low == "start" || low == "reverse"
                                    }
                                    else -> null
                                }
                                if (isRev != null) break
                            }
                        }
                        if (isRev != null) {
                            val flag = isRev
                            runOnUiThread {
                                try {
                                    webView.evaluateJavascript("if (typeof window.onReverseGearChanged === 'function') window.onReverseGearChanged($flag);", null)
                                } catch (_: Throwable) {}
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                Log.w("JoyOS", "Connectivity/call broadcast error: ${e.message}")
            }
        }
    }

    private fun registerConnectivityAndCallReceivers() {
        try {
            val filter = IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                addAction("android.bluetooth.device.action.BATTERY_LEVEL_CHANGED")
                addAction("android.bluetooth.headsetclient.profile.action.AG_EVENT")
                addAction("android.bluetooth.headsetclient.profile.action.AG_CALL_CHANGED")
                addAction("android.bluetooth.headsetclient.profile.action.CONNECTION_STATE_CHANGED")
                addAction("android.bluetooth.a2dp-sink.profile.action.CONNECTION_STATE_CHANGED")
                addAction(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
                addAction("com.autochips.bluetooth.hf.BluetoothHfUtility.action.CALL_STATE")
                addAction("com.autochips.bluetooth.BtCallState")
                addAction("com.ts.bt.call.state")
                addAction("com.xyauto.broadcast.bt.call.state")
                addAction("com.fyt.bt.call")
                addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
                addAction("android.net.wifi.WIFI_AP_STATE_CHANGED")
                addAction("android.media.VOLUME_CHANGED_ACTION")
                addAction("com.xyauto.broadcast.volume.change")
                addAction("com.ts.MainUI.volume")
                addAction("com.autochips.volume")
                addAction("com.autochips.backcar.action.START")
                addAction("com.autochips.backcar.action.STOP")
                addAction("com.autochips.backcar.action.STATE")
                addAction("android.intent.action.BACKCAR_START")
                addAction("android.intent.action.BACKCAR_STOP")
                addAction("com.xyauto.broadcast.backcar")
                addAction("com.ts.MainUI.BACKCAR")
                addAction("com.fyt.backcar")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(connectivityCallReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(connectivityCallReceiver, filter)
            }
        } catch (e: Throwable) {
            Log.w("JoyOS", "Could not register connectivity/call receiver: ${e.message}")
        }
    }

    private fun attachMediaSessionsIfAllowed() {
        if (!JoyMediaNotificationListener.isEnabled(this)) return
        try {
            val mgr = mediaSessionManager ?: (getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager)
                ?.also { mediaSessionManager = it } ?: return
            val listenerComp = ComponentName(this, JoyMediaNotificationListener::class.java)

            if (sessionsChangedListener == null) {
                sessionsChangedListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
                    runOnUiThread {
                        bindMediaControllers(controllers ?: emptyList())
                    }
                }
                mgr.addOnActiveSessionsChangedListener(sessionsChangedListener!!, listenerComp)
            }

            val current = mgr.getActiveSessions(listenerComp)
            bindMediaControllers(current)
        } catch (se: SecurityException) {
            Log.d("JoyOS", "MediaSession access pending user notification permission: ${se.message}")
        } catch (e: Throwable) {
            Log.w("JoyOS", "attachMediaSessions warning: ${e.message}")
        }
    }

    private fun unregisterMediaControllerCallbacks() {
        controllerCallbacks.forEach { (ctrl, cb) ->
            try { ctrl.unregisterCallback(cb) } catch (_: Throwable) {}
        }
        controllerCallbacks.clear()
    }

    private fun bindMediaControllers(controllers: List<MediaController>) {
        unregisterMediaControllerCallbacks()
        activeControllers = controllers.filter { it.packageName != packageName }

        activeControllers.forEach { ctrl ->
            val cb = object : MediaController.Callback() {
                override fun onMetadataChanged(metadata: MediaMetadata?) {
                    val primary = selectPrimaryMediaController()
                    if (primary == null || primary.sessionToken == ctrl.sessionToken) {
                        syncFromMediaController(ctrl)
                    }
                }

                override fun onPlaybackStateChanged(state: PlaybackState?) {
                    val primary = selectPrimaryMediaController()
                    if (primary == null || primary.sessionToken == ctrl.sessionToken || state?.state == PlaybackState.STATE_PLAYING) {
                        syncFromMediaController(ctrl)
                    }
                }

                override fun onQueueChanged(queue: MutableList<android.media.session.MediaSession.QueueItem>?) {
                    val primary = selectPrimaryMediaController()
                    if (primary == null || primary.sessionToken == ctrl.sessionToken) {
                        syncFromMediaController(ctrl)
                    }
                }
            }
            try {
                ctrl.registerCallback(cb)
                controllerCallbacks[ctrl] = cb
            } catch (_: Throwable) {}
        }

        selectPrimaryMediaController()?.let { syncFromMediaController(it) }
    }

    private fun selectPrimaryMediaController(): MediaController? {
        if (activeControllers.isEmpty()) return null
        return activeControllers.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: activeControllers.firstOrNull { it.playbackState?.state == PlaybackState.STATE_BUFFERING }
            ?: activeControllers.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PAUSED && it.metadata != null }
            ?: activeControllers.firstOrNull { it.metadata != null }
            ?: activeControllers.firstOrNull()
    }

    private fun extractQueueSliceJson(ctrl: MediaController, currentTitle: String?): String {
        return try {
            val rawQueue = ctrl.queue ?: return "[]"
            if (rawQueue.isEmpty()) return "[]"
            val activeId = ctrl.playbackState?.activeQueueItemId ?: -1L
            var activeIdx = if (activeId >= 0L) rawQueue.indexOfFirst { it.queueId == activeId } else -1
            if (activeIdx < 0 && !currentTitle.isNullOrBlank()) {
                activeIdx = rawQueue.indexOfFirst { item ->
                    val qt = AndroidBridge.cleanMediaField(item.description?.title?.toString())
                    qt.equals(currentTitle, ignoreCase = true)
                }
            }
            if (activeIdx < 0) activeIdx = 0
            val start = (activeIdx - 2).coerceAtLeast(0)
            val end = (activeIdx + 2).coerceAtMost(rawQueue.size - 1)
            val arr = JSONArray()
            for (idx in start..end) {
                val desc = rawQueue[idx].description ?: continue
                val qTitle = AndroidBridge.cleanMediaField(desc.title?.toString())
                if (qTitle.isEmpty()) continue
                val qArtist = AndroidBridge.cleanMediaField(desc.subtitle?.toString())
                val qAlbum = AndroidBridge.cleanMediaField(desc.description?.toString())
                arr.put(JSONObject().apply {
                    put("title", qTitle)
                    put("artist", qArtist)
                    put("album", qAlbum)
                    put("active", idx == activeIdx)
                    put("offset", idx - activeIdx)
                })
            }
            arr.toString()
        } catch (_: Throwable) {
            "[]"
        }
    }

    private fun syncFromMediaController(ctrl: MediaController) {
        try {
            val meta = ctrl.metadata
            val pb = ctrl.playbackState

            val title = AndroidBridge.cleanMediaField(
                meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
                    ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            )
            val artist = AndroidBridge.cleanMediaField(
                meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                    ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                    ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
            )
            val album = AndroidBridge.cleanMediaField(
                meta?.getString(MediaMetadata.METADATA_KEY_ALBUM)
                    ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION)
            )

            val rawDur = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
            val durSec = if (rawDur > 1000) (rawDur / 1000).toInt() else rawDur.toInt()
            val isPlaying: Boolean? = pb?.let {
                it.state == PlaybackState.STATE_PLAYING || it.state == PlaybackState.STATE_BUFFERING
            }
            val posSec = if (pb != null && pb.position >= 0L) {
                val rawPosMs = pb.position
                val extrapolatedMs = if (pb.state == PlaybackState.STATE_PLAYING && pb.playbackSpeed > 0f && pb.lastPositionUpdateTime > 0L) {
                    val deltaMs = (SystemClock.elapsedRealtime() - pb.lastPositionUpdateTime).coerceAtLeast(0L)
                    rawPosMs + (deltaMs * pb.playbackSpeed).toLong()
                } else {
                    rawPosMs
                }
                val cappedMs = if (rawDur > 1000L) extrapolatedMs.coerceAtMost(rawDur) else extrapolatedMs
                (cappedMs / 1000L).toInt().coerceAtLeast(0)
            } else {
                -1
            }
            val supportsSeek = pb != null && (pb.actions and PlaybackState.ACTION_SEEK_TO) != 0L

            if (title.isEmpty() && isPlaying == null) return

            val trackKey = "${ctrl.packageName}|$title|$artist|$album"
            if (trackKey != lastSessionTrackKey || lastSessionArt == null) {
                val (artRes, artHint) = JoyMediaArtworkHelper.processMetadataArtwork(this, meta)
                lastSessionTrackKey = trackKey
                lastSessionArt = artRes
                lastSessionArtHint = artHint
            }

            val queueJson = extractQueueSliceJson(ctrl, title)

            bridge.updateLiveBtMetadata(
                title = title,
                artist = artist,
                album = album,
                durationSec = durSec,
                isPlaying = isPlaying,
                sourceAction = "MediaSession",
                positionSec = posSec,
                coverDataUri = lastSessionArt?.dataUri,
                color1 = lastSessionArt?.color1,
                color2 = lastSessionArt?.color2,
                sourceApp = ctrl.packageName,
                artUrlHint = lastSessionArtHint,
                queueJson = queueJson,
                supportsSeek = supportsSeek
            )
        } catch (e: Throwable) {
            Log.w("JoyOS", "syncFromMediaController warning: ${e.message}")
        }
    }

    private fun handleSessionTransportAction(action: String): Boolean {
        val ctrl = selectPrimaryMediaController() ?: return false
        return try {
            val controls = ctrl.transportControls
            when (action) {
                "play" -> {
                    // AndroidBridge.sendMediaKeyEvent("play") already activates BT sink once; avoid double AudioFocus kick
                    controls.play()
                }
                "pause" -> controls.pause()
                "toggle" -> {
                    val state = ctrl.playbackState?.state
                    if (state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING) {
                        controls.pause()
                    } else {
                        bridge.activateBtAudioSink()
                        controls.play()
                    }
                }
                "next" -> controls.skipToNext()
                "prev" -> controls.skipToPrevious()
                else -> return false
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun seekSessionPosition(posMs: Long): Boolean {
        val ctrl = selectPrimaryMediaController() ?: return false
        val pb = ctrl.playbackState
        if (pb != null && (pb.actions and PlaybackState.ACTION_SEEK_TO) == 0L) {
            return false
        }
        return try {
            ctrl.transportControls.seekTo(posMs.coerceAtLeast(0L))
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        try { tpmsReceiver.handleUsbAttachIntent(intent) } catch (_: Throwable) {}
        if (intent.hasCategory(Intent.CATEGORY_HOME)) {
            runOnUiThread {
                try {
                    webView.evaluateJavascript(
                        "if (typeof switchTab === 'function' && typeof state !== 'undefined' && state.tab !== 'home') switchTab('home');",
                        null
                    )
                } catch (_: Throwable) {}
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            try { hideSystemUI() } catch (_: Throwable) {}
        }
    }

    @SuppressLint("MissingPermission")
    private fun pollAvrcpControllerProxy(forceRefresh: Boolean): Boolean {
        val proxy = btProfileProxies[12] ?: return false
        return try {
            val connected = try { proxy.connectedDevices } catch (_: Throwable) { emptyList() }
            val dev = connected.firstOrNull { !isObdBluetoothName(try { it.name } catch (_: Throwable) { null }) }
                ?: connected.firstOrNull()
                ?: return false

            val meta: MediaMetadata? = try {
                proxy.javaClass.getMethod("getMetadata", BluetoothDevice::class.java).invoke(proxy, dev) as? MediaMetadata
            } catch (_: Throwable) {
                try {
                    proxy.javaClass.getMethod("getCurrentMetadata", BluetoothDevice::class.java).invoke(proxy, dev) as? MediaMetadata
                } catch (_: Throwable) { null }
            }

            val pb: PlaybackState? = try {
                proxy.javaClass.getMethod("getPlaybackState", BluetoothDevice::class.java).invoke(proxy, dev) as? PlaybackState
            } catch (_: Throwable) {
                try {
                    proxy.javaClass.getMethod("getCurrentPlaybackState", BluetoothDevice::class.java).invoke(proxy, dev) as? PlaybackState
                } catch (_: Throwable) { null }
            }

            if (meta == null && pb == null) return false

            val title = AndroidBridge.cleanMediaField(
                meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
                    ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            )
            val artist = AndroidBridge.cleanMediaField(
                meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                    ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                    ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
            )
            val album = AndroidBridge.cleanMediaField(
                meta?.getString(MediaMetadata.METADATA_KEY_ALBUM)
                    ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION)
            )
            val rawDur = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
            val durSec = if (rawDur > 1000L) (rawDur / 1000L).toInt() else rawDur.toInt().coerceAtLeast(0)
            val isPlaying: Boolean? = pb?.let {
                it.state == PlaybackState.STATE_PLAYING || it.state == PlaybackState.STATE_BUFFERING
            }
            // Raw AVRCP position (not extrapolated) so stalled positions during phone video interruptions freeze cleanly
            val posSec = if (pb != null && pb.position >= 0L) (pb.position / 1000L).toInt().coerceAtLeast(0) else -1

            if (title.isEmpty() && isPlaying == null) return false

            val trackKey = "$title|$artist|$album"
            val pausedSig = "$trackKey|$isPlaying|$posSec|$durSec"
            if (!forceRefresh && isPlaying != true && pausedSig == lastAvrcpPausedSig) {
                return true
            }
            lastAvrcpPausedSig = pausedSig

            if (trackKey != lastAvrcpTrackKey || lastAvrcpArt == null) {
                val (artRes, artHint) = JoyMediaArtworkHelper.processMetadataArtwork(this, meta)
                lastAvrcpTrackKey = trackKey
                lastAvrcpArt = artRes
                lastAvrcpArtHint = artHint
            }

            bridge.updateLiveBtMetadata(
                title = title,
                artist = artist,
                album = album,
                durationSec = durSec,
                isPlaying = isPlaying,
                sourceAction = "AVRCP_POLL",
                positionSec = posSec,
                coverDataUri = lastAvrcpArt?.dataUri,
                color1 = lastAvrcpArt?.color1,
                color2 = lastAvrcpArt?.color2,
                sourceApp = "com.android.bluetooth",
                artUrlHint = lastAvrcpArtHint
            )
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun pollActiveBluetoothMedia(forceRefresh: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!forceRefresh && now - lastMediaPollMs < 1500L) return
        lastMediaPollMs = now

        try {
            if (JoyMediaNotificationListener.isEnabled(this)) {
                val mgr = mediaSessionManager ?: (getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager)
                    ?.also { mediaSessionManager = it }
                if (mgr != null && (forceRefresh || activeControllers.isEmpty())) {
                    val listenerComp = ComponentName(this, JoyMediaNotificationListener::class.java)
                    val fresh = try { mgr.getActiveSessions(listenerComp) } catch (_: Throwable) { emptyList() }
                    if (fresh.size != activeControllers.size ||
                        fresh.map { it.sessionToken } != activeControllers.map { it.sessionToken }
                    ) {
                        bindMediaControllers(fresh)
                    }
                }
                selectPrimaryMediaController()?.let { syncFromMediaController(it) }
            }
        } catch (_: Throwable) {}

        try { pollAvrcpControllerProxy(forceRefresh) } catch (_: Throwable) {}
        try { oemBtRouter.refreshNow() } catch (_: Throwable) {}
    }

    override fun onResume() {
        super.onResume()
        try { hideSystemUI() } catch (_: Throwable) {}
        // Keep OBD2 / GPS / TPMS idempotently alive across Home/Settings switches (zero 5s reconnect!)
        try { gpsManager.startTracking() } catch (_: Throwable) {}
        try { obdManager.start(lifecycleScope) } catch (_: Throwable) {}
        try { tpmsReceiver.register() } catch (_: Throwable) {}
        try { attachMediaSessionsIfAllowed() } catch (_: Throwable) {}
        try { refreshBtTelemetryFromProfiles() } catch (_: Throwable) {}
        try {
            if (::webView.isInitialized) {
                webView.evaluateJavascript(
                    "if (typeof window.onJoyUiVisibilityChanged === 'function') window.onJoyUiVisibilityChanged(true);",
                    null
                )
            }
        } catch (_: Throwable) {}
        try {
            mediaPollHandler.removeCallbacks(mediaPollRunnable)
            mediaPollHandler.postDelayed(mediaPollRunnable, 1500L)
        } catch (_: Throwable) {}
    }

    override fun onPause() {
        super.onPause()
        // Only stop interactive BT scan & UI poll on pause — NEVER tear down OBD2, GPS, TPMS, or music!
        try { stopInteractiveBtScan(resumeObdBg = true) } catch (_: Throwable) {}
        try { mediaPollHandler.removeCallbacks(mediaPollRunnable) } catch (_: Throwable) {}
        try {
            if (::webView.isInitialized) {
                webView.evaluateJavascript(
                    "if (typeof window.onJoyUiVisibilityChanged === 'function') window.onJoyUiVisibilityChanged(false);",
                    null
                )
            }
        } catch (_: Throwable) {}
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        try {
            if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
                tileRamCache.evictAll()
            } else if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
                tileRamCache.trimToSize(tileRamCache.maxSize() / 2)
            }
        } catch (_: Throwable) {}
    }

    override fun onLowMemory() {
        super.onLowMemory()
        try { tileRamCache.evictAll() } catch (_: Throwable) {}
    }

    /**
     * Non-intrusive hardware key / steering wheel control (SWC) observer.
     * NEVER traps or swallows volume/media keys so OEM MCU handling keeps working normally,
     * while syncing JoyOS UI state and displaying the floating Mini HUD immediately.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        try {
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_VOLUME_UP,
                    KeyEvent.KEYCODE_VOLUME_DOWN,
                    KeyEvent.KEYCODE_VOLUME_MUTE -> {
                        val act = when (event.keyCode) {
                            KeyEvent.KEYCODE_VOLUME_UP -> "up"
                            KeyEvent.KEYCODE_VOLUME_DOWN -> "down"
                            else -> "mute"
                        }
                        mediaPollHandler.postDelayed({
                            try {
                                val vol = bridge.getMasterVolume()
                                if (::webView.isInitialized) {
                                    val payload = JSONObject().apply {
                                        put("type", "volume")
                                        put("action", act)
                                        put("vol", vol)
                                        put("muted", vol == 0)
                                    }
                                    webView.evaluateJavascript(
                                        "if (typeof window.onHardwareKeyEvent === 'function') window.onHardwareKeyEvent($payload);",
                                        null
                                    )
                                }
                            } catch (_: Throwable) {}
                        }, 60L)
                    }
                    KeyEvent.KEYCODE_MEDIA_NEXT,
                    KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                    KeyEvent.KEYCODE_MEDIA_PLAY,
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                        val act = when (event.keyCode) {
                            KeyEvent.KEYCODE_MEDIA_NEXT -> "next"
                            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> "prev"
                            KeyEvent.KEYCODE_MEDIA_PLAY -> "play"
                            KeyEvent.KEYCODE_MEDIA_PAUSE -> "pause"
                            else -> "play_pause"
                        }
                        runOnUiThread {
                            try {
                                if (::webView.isInitialized) {
                                    val payload = JSONObject().apply {
                                        put("type", "media")
                                        put("action", act)
                                    }
                                    webView.evaluateJavascript(
                                        "if (typeof window.onHardwareKeyEvent === 'function') window.onHardwareKeyEvent($payload);",
                                        null
                                    )
                                }
                            } catch (_: Throwable) {}
                        }
                        mediaPollHandler.postDelayed({
                            try { pollActiveBluetoothMedia(forceRefresh = true) } catch (_: Throwable) {}
                        }, 450L)
                    }
                }
            }
        } catch (_: Throwable) {}
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        super.onDestroy()
        try { stopNativeVoiceRecognition(silent = true) } catch (_: Throwable) {}
        try { stopInteractiveBtScan(resumeObdBg = false) } catch (_: Throwable) {}
        try { window.decorView.viewTreeObserver.removeOnGlobalLayoutListener(imeLayoutListener) } catch (_: Throwable) {}
        try { mediaPollHandler.removeCallbacksAndMessages(null) } catch (_: Throwable) {}
        try { gpsManager.stopTracking() } catch (_: Throwable) {}
        try { obdManager.stop() } catch (_: Throwable) {}
        try { tpmsReceiver.unregister() } catch (_: Throwable) {}
        try { oemBtRouter.stop() } catch (_: Throwable) {}
        try { hcnRadioController.release() } catch (_: Throwable) {}
        try { phoneTelemetryServer.stop() } catch (_: Throwable) {}
        try { JoyMediaNotificationListener.setOnListenerReadyCallback(null) } catch (_: Throwable) {}
        try { JoyMediaNotificationListener.setOnCallNotificationCallback(null) } catch (_: Throwable) {}
        try { unregisterMediaControllerCallbacks() } catch (_: Throwable) {}
        try {
            sessionsChangedListener?.let { mediaSessionManager?.removeOnActiveSessionsChangedListener(it) }
        } catch (_: Throwable) {}
        try { unregisterReceiver(btMediaReceiver) } catch (_: Throwable) {}
        try { unregisterReceiver(connectivityCallReceiver) } catch (_: Throwable) {}
        try { unregisterReceiver(btScanAndPairingReceiver) } catch (_: Throwable) {}
        try {
            for ((profileId, proxy) in btProfileProxies) {
                try { btAdapter?.closeProfileProxy(profileId, proxy) } catch (_: Throwable) {}
            }
            btProfileProxies.clear()
        } catch (_: Throwable) {}
        try { dspEngine.release() } catch (_: Throwable) {}
    }

    private fun ensureAutomotivePermissions() {
        val permissionsNeeded = mutableListOf<String>()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            permissionsNeeded.add(Manifest.permission.ACCESS_FINE_LOCATION)
            permissionsNeeded.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED
            ) {
                permissionsNeeded.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN)
                != PackageManager.PERMISSION_GRANTED
            ) {
                permissionsNeeded.add(Manifest.permission.BLUETOOTH_SCAN)
            }
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            permissionsNeeded.add(Manifest.permission.READ_PHONE_STATE)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            permissionsNeeded.add(Manifest.permission.CALL_PHONE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            permissionsNeeded.add(Manifest.permission.ANSWER_PHONE_CALLS)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                permissionsNeeded.add(Manifest.permission.READ_MEDIA_AUDIO)
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                permissionsNeeded.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                permissionsNeeded.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }

        if (permissionsNeeded.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, permissionsNeeded.toTypedArray(), 1001)
        } else {
            try { gpsManager.startTracking() } catch (_: Throwable) {}
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1002) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (granted && pendingVoiceAfterPermission) {
                pendingVoiceAfterPermission = false
                runOnUiThread { startNativeVoiceRecognition() }
            } else {
                pendingVoiceAfterPermission = false
                emitNativeVoiceEvent(JSONObject().apply {
                    put("state", "error")
                    put("code", -2)
                    put("message", "Permiso de micrófono denegado. Actívalo en Ajustes de Android.")
                })
            }
            return
        }
        if (requestCode == 1001) {
            try { gpsManager.startTracking() } catch (_: Throwable) {}
            try { obdManager.start(lifecycleScope) } catch (_: Throwable) {}
            try { tpmsReceiver.register() } catch (_: Throwable) {}
            try { initBluetoothProfiles() } catch (_: Throwable) {}
            runOnUiThread {
                try {
                    webView.evaluateJavascript(
                        "if (typeof refreshMusicFromDevice === 'function') refreshMusicFromDevice(); if (typeof renderFilesManagerUI === 'function') renderFilesManagerUI(); if (typeof updateHardwareStatus === 'function') updateHardwareStatus();",
                        null
                    )
                } catch (_: Throwable) {}
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        webView.apply {
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            setBackgroundColor(0xFF0A0E17.toInt())

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                } catch (_: Throwable) {}
            }

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = true
                allowContentAccess = true
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = true
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = true
                mediaPlaybackRequiresUserGesture = false
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                useWideViewPort = true
                loadWithOverviewMode = true
                textZoom = 100
                setSupportZoom(false)
                displayZoomControls = false
                builtInZoomControls = false
                try {
                    val baseUa = userAgentString ?: "Mozilla/5.0"
                    if (!baseUa.contains("JoyOS")) {
                        userAgentString = "$baseUa JoyOS/1.1.27"
                    }
                } catch (_: Throwable) {}
            }
            setInitialScale(0)

            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val urlStr = request?.url?.toString() ?: return null
                    if (!isMapTileRequest(urlStr)) return null
                    return serveCachedMapTile(urlStr)
                }

                override fun onScaleChanged(view: WebView?, oldScale: Float, newScale: Float) {
                    super.onScaleChanged(view, oldScale, newScale)
                    if (newScale <= 0f) return
                    if (baselineWebScale <= 0f || (!softKeyboardWasOpen && newScale < baselineWebScale)) {
                        baselineWebScale = newScale
                    } else if (!softKeyboardWasOpen && newScale > baselineWebScale * 1.06f) {
                        mediaPollHandler.postDelayed({ resetWebViewScaleAndScroll() }, 60L)
                    }
                }

                override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                    val didCrash = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        detail?.didCrash() == true
                    } else {
                        false
                    }
                    Log.e("JoyOS", "WebView renderer process gone (didCrash=$didCrash). Triggering safe auto-recovery...")
                    return recoverWebViewAfterRenderProcessGone(view, didCrash)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    try {
                        @Suppress("DEPRECATION")
                        val initialScaleVal = view?.scale ?: 0f
                        if (initialScaleVal > 0f) baselineWebScale = initialScaleVal
                    } catch (_: Throwable) {}
                    try {
                        val initialVol = bridge.getMasterVolume()
                        evaluateJavascript(
                            "if (typeof state !== 'undefined') { state.vol = $initialVol; if (typeof renderAll === 'function') renderAll(); } if (typeof initNativeHardwareMode === 'function') initNativeHardwareMode();",
                            null
                        )
                    } catch (_: Throwable) {}
                }
            }

            addJavascriptInterface(bridge, "AndroidBridge")
        }
    }

    /**
     * Recovers cleanly if Android 8.1 LowMemoryKiller or a WebView renderer crash terminates the
     * Chromium 61 render process. Replaces only the WebView inside main_root without stopping
     * OBD2, GPS, TPMS, DSP, HCN Radio, or Bluetooth audio services.
     */
    private fun recoverWebViewAfterRenderProcessGone(deadView: WebView?, didCrash: Boolean): Boolean {
        if (isFinishing || isDestroyed) return true
        if (isRecoveringWebView) return true
        isRecoveringWebView = true

        // Relieve RAM pressure immediately (primary cause of renderer OOM on AC8227L)
        try { tileRamCache.evictAll() } catch (_: Throwable) {}

        val now = SystemClock.elapsedRealtime()
        if (now - lastWebViewCrashMs > 60_000L) {
            webViewCrashCount = 0
        }
        webViewCrashCount++
        lastWebViewCrashMs = now
        val retryDelayMs = when {
            webViewCrashCount <= 1 -> 180L
            webViewCrashCount == 2 -> 600L
            webViewCrashCount == 3 -> 1500L
            webViewCrashCount <= 5 -> 3000L
            else -> 6000L
        }

        mediaPollHandler.postDelayed({
            try {
                if (isFinishing || isDestroyed) return@postDelayed
                val rootContainer = findViewById<FrameLayout>(R.id.main_root)
                    ?: (deadView?.parent as? ViewGroup)
                    ?: (if (::webView.isInitialized) webView.parent as? ViewGroup else null)

                val viewsToDestroy = linkedSetOf<WebView>()
                if (deadView != null) viewsToDestroy.add(deadView)
                if (::webView.isInitialized) viewsToDestroy.add(webView)

                for (oldView in viewsToDestroy) {
                    try { (oldView.parent as? ViewGroup)?.removeView(oldView) } catch (_: Throwable) {}
                    try { oldView.stopLoading() } catch (_: Throwable) {}
                    try { oldView.clearHistory() } catch (_: Throwable) {}
                    try { oldView.removeAllViews() } catch (_: Throwable) {}
                    try { oldView.destroy() } catch (_: Throwable) {}
                }

                val freshWebView = WebView(this@MainActivity).apply {
                    id = R.id.webView
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    setBackgroundColor(0xFF0A0E17.toInt())
                }
                rootContainer?.addView(freshWebView, 0)
                webView = freshWebView
                baselineWebScale = 0f
                softKeyboardWasOpen = false
                configureWebView()
                loadJoyOS()
                Log.w("JoyOS", "WebView auto-recovered cleanly after render process gone (didCrash=$didCrash, count=$webViewCrashCount)")
            } catch (e: Throwable) {
                Log.e("JoyOS", "WebView auto-recovery error: ${e.message}", e)
            } finally {
                isRecoveringWebView = false
            }
        }, retryDelayMs)

        return true
    }

    /**
     * Resets WebView visual scale and scroll position back to JoyOS's exact 1040px overview baseline
     * after Chromium 61 input auto-zoom or soft-keyboard dismissal.
     */
    private fun resetWebViewScaleAndScroll() {
        if (!::webView.isInitialized) return
        try {
            webView.scrollTo(0, 0)
            try {
                webView.settings.setSupportZoom(true)
                var guard = 0
                while (webView.zoomOut() && guard < 12) {
                    guard++
                }
                if (baselineWebScale > 0f) {
                    @Suppress("DEPRECATION")
                    val curScale = webView.scale
                    if (curScale > baselineWebScale * 1.02f) {
                        val factor = (baselineWebScale / curScale).coerceIn(0.25f, 0.99f)
                        try { webView.zoomBy(factor) } catch (_: Throwable) {}
                    }
                }
            } catch (_: Throwable) {
            } finally {
                try { webView.settings.setSupportZoom(false) } catch (_: Throwable) {}
            }
            webView.scrollTo(0, 0)
            hideSystemUI()
        } catch (_: Throwable) {}
    }

    private val mapTileCacheDir: File by lazy {
        File(cacheDir, "joy_map_tiles").apply { if (!exists()) mkdirs() }
    }

    private fun isMapTileRequest(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        return (lower.startsWith("http://") || lower.startsWith("https://")) && (
            lower.contains("google.com/vt") ||
                lower.contains("tile.openstreetmap.fr/") ||
                lower.contains("tile.openstreetmap.org/") ||
                lower.contains("arcgisonline.com/arcgis/rest/services/")
            )
    }

    private fun detectImageMime(bytes: ByteArray): String {
        return if (bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
            "image/jpeg"
        } else {
            "image/png"
        }
    }

    private data class CachedTile(val bytes: ByteArray, val mime: String)

    private val tileRamCache = object : LruCache<String, CachedTile>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: CachedTile): Int = value.bytes.size.coerceAtLeast(1)
    }

    private val zxyTileRegex = Regex("/(\\d+)/(\\d+)/(\\d+)(\\.png|\\.jpg|\\.jpeg)?")
    private val googleTileRegex = Regex("[?&]x=(\\d+)&y=(\\d+)&z=(\\d+)")

    private fun fastTileKey(url: String): String {
        val provider = when {
            url.contains("lyrs=y", ignoreCase = true) || url.contains("lyrs=s", ignoreCase = true) -> "gsat"
            url.contains("google.com/vt", ignoreCase = true) -> "gmap"
            url.contains("World_Imagery", ignoreCase = true) -> "esat"
            url.contains("World_Dark_Gray_Reference", ignoreCase = true) -> "edarkref"
            url.contains("World_Dark_Gray", ignoreCase = true) -> "edark"
            url.contains("World_Street_Map", ignoreCase = true) -> "estreet"
            url.contains("openstreetmap.fr/hot", ignoreCase = true) -> "osmhot"
            url.contains("openstreetmap.fr", ignoreCase = true) -> "osmfr"
            url.contains("openstreetmap.org", ignoreCase = true) -> "osm"
            else -> "tile"
        }
        val gm = googleTileRegex.find(url)
        if (gm != null) {
            val (x, y, z) = gm.destructured
            return "${provider}_${z}_${x}_${y}"
        }
        val zm = zxyTileRegex.find(url)
        if (zm != null) {
            val (z, x, y) = zm.destructured
            return "${provider}_${z}_${x}_${y}"
        }
        var h = 1125899906842597L
        for (c in url) h = 31L * h + c.code
        return "${provider}_${java.lang.Long.toHexString(h)}"
    }

    private fun fetchTileBytes(tileUrl: String): Pair<ByteArray, String>? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(tileUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4500
                readTimeout = 5500
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "JoyOS-Launcher/1.1 (ChevroletJoy)")
                setRequestProperty("Accept", "image/png,image/jpeg,image/*,*/*")
            }
            val code = conn.responseCode
            if (code !in 200..299) return null
            val bytes = conn.inputStream.use { it.readBytes() }
            if (bytes.size < 64) return null
            val mime = conn.contentType?.substringBefore(';')?.trim()?.ifEmpty { detectImageMime(bytes) } ?: detectImageMime(bytes)
            bytes to mime
        } catch (_: Throwable) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun buildTileFallbacks(originalUrl: String): List<String> {
        val urls = mutableListOf(originalUrl)
        if (originalUrl.startsWith("https://", ignoreCase = true) && originalUrl.contains("google.com/vt", ignoreCase = true)) {
            urls.add("http://" + originalUrl.substring(8))
        }
        val gMatch = Regex("[?&]x=(\\d+)&y=(\\d+)&z=(\\d+)").find(originalUrl)
        if (gMatch != null) {
            val (x, y, z) = gMatch.destructured
            val isSat = originalUrl.contains("lyrs=y", ignoreCase = true) || originalUrl.contains("lyrs=s", ignoreCase = true)
            if (isSat) {
                urls.add("https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/$z/$y/$x")
            } else {
                urls.add("https://server.arcgisonline.com/ArcGIS/rest/services/World_Street_Map/MapServer/tile/$z/$y/$x")
                urls.add("https://a.tile.openstreetmap.fr/hot/$z/$x/$y.png")
            }
        }
        val zxyMatch = Regex("/(\\d+)/(\\d+)/(\\d+)\\.png").find(originalUrl)
        if (zxyMatch != null && (originalUrl.contains("tile.openstreetmap.org", ignoreCase = true) || originalUrl.contains("tile.openstreetmap.fr", ignoreCase = true))) {
            val (z, x, y) = zxyMatch.destructured
            urls.add("http://mt1.google.com/vt/lyrs=m&hl=es&x=$x&y=$y&z=$z")
        }
        return urls.distinct()
    }

    private val joyStyleParamRegex = Regex("[?&]joyStyle=(night|asphalt|silver|amber)(?:&|$)", RegexOption.IGNORE_CASE)

    private fun extractJoyStyleParam(url: String): String {
        val m = joyStyleParamRegex.find(url) ?: return ""
        return m.groupValues.getOrNull(1)?.lowercase(Locale.ROOT) ?: ""
    }

    private fun stripJoyStyleParam(url: String): String {
        val cleaned = url
            .replace(Regex("([?&])joyStyle=[a-zA-Z0-9_-]+&"), "$1")
            .replace(Regex("[?&]joyStyle=[a-zA-Z0-9_-]+$"), "")
        return cleaned
    }

    /**
     * Pre-tints map tile bytes ONCE on IO thread using Android ColorMatrix so Chrome 61 / Mali-450
     * renders Night, Asphalt, Silver, and Amber map styles with ZERO runtime CSS filter passes.
     */
    private fun tintMapTileBytes(rawBytes: ByteArray, style: String): Pair<ByteArray, String> {
        if (style.isEmpty()) return rawBytes to detectImageMime(rawBytes)
        var src: Bitmap? = null
        var out: Bitmap? = null
        return try {
            src = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return rawBytes to detectImageMime(rawBytes)
            val useAlpha = src.hasAlpha()
            val cfg = if (useAlpha) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
            out = Bitmap.createBitmap(src.width, src.height, cfg)
            val canvas = Canvas(out)

            val inv92 = ColorMatrix(
                floatArrayOf(
                    -0.84f, 0f, 0f, 0f, 234.6f,
                    0f, -0.84f, 0f, 0f, 234.6f,
                    0f, 0f, -0.84f, 0f, 234.6f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            val cm = ColorMatrix()
            when (style) {
                "night" -> {
                    // Exact W3C invert(92%) followed by hue-rotate(180deg)
                    cm.set(inv92)
                    val hue180 = ColorMatrix(
                        floatArrayOf(
                            -0.574f, 1.430f, 0.144f, 0f, 0f,
                            0.426f, 0.430f, 0.144f, 0f, 0f,
                            0.426f, 1.430f, -0.856f, 0f, 0f,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                    cm.postConcat(hue180)
                }
                "asphalt" -> {
                    cm.setSaturation(0f)
                    cm.postConcat(inv92)
                }
                "silver" -> {
                    cm.setSaturation(0f)
                }
                "amber" -> {
                    cm.set(inv92)
                    val sepia60 = ColorMatrix(
                        floatArrayOf(
                            0.636f, 0.461f, 0.113f, 0f, 0f,
                            0.209f, 0.812f, 0.101f, 0f, 0f,
                            0.163f, 0.320f, 0.479f, 0f, 0f,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                    cm.postConcat(sepia60)
                }
                else -> return rawBytes to detectImageMime(rawBytes)
            }

            val paint = Paint().apply {
                colorFilter = ColorMatrixColorFilter(cm)
                isFilterBitmap = false
            }
            canvas.drawBitmap(src, 0f, 0f, paint)

            val baos = ByteArrayOutputStream(16 * 1024)
            val mime = if (useAlpha) {
                out.compress(Bitmap.CompressFormat.PNG, 90, baos)
                "image/png"
            } else {
                out.compress(Bitmap.CompressFormat.JPEG, 86, baos)
                "image/jpeg"
            }
            val encoded = baos.toByteArray()
            if (encoded.size > 64) encoded to mime else rawBytes to detectImageMime(rawBytes)
        } catch (_: Throwable) {
            rawBytes to detectImageMime(rawBytes)
        } finally {
            try { src?.recycle() } catch (_: Throwable) {}
            try { out?.recycle() } catch (_: Throwable) {}
        }
    }

    private fun writeTileToDiskAtomic(cacheFile: File, bytes: ByteArray) {
        val tmp = File(mapTileCacheDir, "${cacheFile.nameWithoutExtension}.tmp")
        try {
            tmp.writeBytes(bytes)
            if (cacheFile.exists()) cacheFile.delete()
            if (tmp.renameTo(cacheFile)) {
                scheduleMapTilePruneIfNeeded()
            } else {
                try { tmp.delete() } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {
            try { if (tmp.exists()) tmp.delete() } catch (_: Throwable) {}
        }
    }

    private fun serveCachedMapTile(originalUrl: String): WebResourceResponse? {
        val joyStyle = extractJoyStyleParam(originalUrl)
        val cleanUrl = if (joyStyle.isNotEmpty()) stripJoyStyleParam(originalUrl) else originalUrl
        val rawKey = fastTileKey(cleanUrl)
        val key = if (joyStyle.isNotEmpty()) "${rawKey}_${joyStyle}" else rawKey
        val headers = mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "max-age=1209600")

        // 1. Instant RAM LruCache hit (0ms disk I/O, already pre-tinted for style)
        val ramHit = tileRamCache.get(key)
        if (ramHit != null) {
            return WebResourceResponse(ramHit.mime, null, 200, "OK", headers, ByteArrayInputStream(ramHit.bytes))
        }

        // 2. Persistent disk cache hit for exact style
        val cacheFile = File(mapTileCacheDir, "$key.tile")
        val maxAgeMs = 14L * 24L * 3600L * 1000L
        val now = System.currentTimeMillis()
        if (cacheFile.exists() && cacheFile.length() > 64 && (now - cacheFile.lastModified()) < maxAgeMs) {
            return try {
                val data = cacheFile.readBytes()
                val mime = detectImageMime(data)
                if ((now - cacheFile.lastModified()) > 24L * 3600L * 1000L) {
                    try { cacheFile.setLastModified(now) } catch (_: Throwable) {}
                }
                tileRamCache.put(key, CachedTile(data, mime))
                WebResourceResponse(mime, null, 200, "OK", headers, ByteArrayInputStream(data))
            } catch (_: Throwable) {
                null
            }
        }

        // 2b. Zero-network local style conversion if raw day tile is already cached on disk
        val rawFile = File(mapTileCacheDir, "$rawKey.tile")
        if (joyStyle.isNotEmpty() && rawFile.exists() && rawFile.length() > 64 && (now - rawFile.lastModified()) < maxAgeMs) {
            try {
                val rawData = rawFile.readBytes()
                val (tintedBytes, tintedMime) = tintMapTileBytes(rawData, joyStyle)
                tileRamCache.put(key, CachedTile(tintedBytes, tintedMime))
                writeTileToDiskAtomic(cacheFile, tintedBytes)
                return WebResourceResponse(tintedMime, null, 200, "OK", headers, ByteArrayInputStream(tintedBytes))
            } catch (_: Throwable) {}
        }

        // 3. Network fetch with automatic CDN fallback (using clean URL without joyStyle)
        for (candidate in buildTileFallbacks(cleanUrl)) {
            val fetched = fetchTileBytes(candidate)
            if (fetched != null) {
                val (rawBytes, rawMime) = fetched
                val (finalBytes, finalMime) = if (joyStyle.isNotEmpty()) {
                    tintMapTileBytes(rawBytes, joyStyle)
                } else {
                    rawBytes to rawMime
                }
                tileRamCache.put(key, CachedTile(finalBytes, finalMime))
                writeTileToDiskAtomic(cacheFile, finalBytes)
                return WebResourceResponse(finalMime, null, 200, "OK", headers, ByteArrayInputStream(finalBytes))
            }
        }

        // 4. Offline fallback: serve stale disk tile (or tint stale raw tile) so visited routes stay visible
        if (cacheFile.exists() && cacheFile.length() > 64) {
            return try {
                val data = cacheFile.readBytes()
                val mime = detectImageMime(data)
                tileRamCache.put(key, CachedTile(data, mime))
                WebResourceResponse(mime, null, 200, "OK", mapOf("Access-Control-Allow-Origin" to "*"), ByteArrayInputStream(data))
            } catch (_: Throwable) {
                null
            }
        }
        if (joyStyle.isNotEmpty() && rawFile.exists() && rawFile.length() > 64) {
            return try {
                val rawData = rawFile.readBytes()
                val (tintedBytes, tintedMime) = tintMapTileBytes(rawData, joyStyle)
                tileRamCache.put(key, CachedTile(tintedBytes, tintedMime))
                writeTileToDiskAtomic(cacheFile, tintedBytes)
                WebResourceResponse(tintedMime, null, 200, "OK", mapOf("Access-Control-Allow-Origin" to "*"), ByteArrayInputStream(tintedBytes))
            } catch (_: Throwable) {
                null
            }
        }
        return null
    }

    private fun pruneMapTileDiskCacheSafe(): Long {
        if (!mapTilePruneRunning.compareAndSet(false, true)) return 0L
        return try {
            val freed = JoyHardwareOptimizer.pruneMapTileDiskCache(mapTileCacheDir)
            if (freed > 0L) {
                Log.i("JoyOS", "Map tile disk cache pruned: freed ${freed / 1024L} KB (cap 150 MB LRU)")
            }
            freed
        } catch (e: Throwable) {
            Log.w("JoyOS", "Map tile disk cache prune warning: ${e.message}")
            0L
        } finally {
            mapTilePruneRunning.set(false)
        }
    }

    private fun scheduleMapTilePruneIfNeeded() {
        val count = mapTileWriteCounter.incrementAndGet()
        if (count % 64 == 0) {
            lifecycleScope.launch(Dispatchers.IO) {
                pruneMapTileDiskCacheSafe()
            }
        }
    }

    private fun getMapTileCacheStatsJson(): String {
        return try {
            var bytes = 0L
            var tileCount = 0
            val dir = mapTileCacheDir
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
            val ramTiles = try { tileRamCache.snapshot().size } catch (_: Throwable) { 0 }
            JSONObject().apply {
                put("ok", true)
                put("bytes", bytes)
                put("mb", mb)
                put("tileCount", tileCount)
                put("maxMb", maxMb)
                put("ramTiles", ramTiles)
            }.toString()
        } catch (_: Throwable) {
            "{\"ok\":false,\"bytes\":0,\"mb\":0,\"tileCount\":0,\"maxMb\":150,\"ramTiles\":0}"
        }
    }

    private fun clearMapTileCacheJson(): String {
        return try {
            try { tileRamCache.evictAll() } catch (_: Throwable) {}
            var freedBytes = 0L
            var deletedFiles = 0
            val dir = mapTileCacheDir
            if (dir.exists() && dir.isDirectory) {
                dir.listFiles()?.forEach { f ->
                    if (f.isFile) {
                        val len = f.length()
                        if (try { f.delete() } catch (_: Throwable) { false }) {
                            freedBytes += len
                            deletedFiles++
                        }
                    }
                }
            }
            val freedKb = freedBytes / 1024L
            val freedMb = String.format(Locale.US, "%.1f", freedBytes.toDouble() / (1024.0 * 1024.0)).toDouble()
            JSONObject().apply {
                put("ok", true)
                put("freedBytes", freedBytes)
                put("freedKb", freedKb)
                put("freedMb", freedMb)
                put("deletedFiles", deletedFiles)
            }.toString()
        } catch (e: Throwable) {
            "{\"ok\":false,\"freedBytes\":0,\"freedKb\":0,\"freedMb\":0,\"deletedFiles\":0,\"error\":\"${e.message}\"}"
        }
    }

    private fun isHotUpdateCompatible(htmlText: String): Boolean {
        if (!htmlText.contains("onBtMusicMetadata") || !htmlText.contains("inspectOemHardware")) return false
        val marker = Regex("JOYOS_PROD_VER=([0-9]+\\.[0-9]+\\.[0-9]+)").find(htmlText)?.groupValues?.getOrNull(1) ?: return false
        val installed = bridge.getAppVersion()
        return compareSemVer(marker, installed) >= 0
    }

    private fun compareSemVer(a: String, b: String): Int {
        val pa = a.split('.').map { it.toIntOrNull() ?: 0 }
        val pb = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    private fun loadJoyOS() {
        try {
            // Check if a verified, up-to-date hot-update exists in internal storage; otherwise load bundled production assets
            val liveUpdateFile = File(filesDir, "joy_os_live.html")
            if (liveUpdateFile.exists() && liveUpdateFile.length() > 1024) {
                val htmlText = liveUpdateFile.readText(Charsets.UTF_8)
                if (isHotUpdateCompatible(htmlText)) {
                    webView.loadDataWithBaseURL(
                        "file:///android_asset/www/",
                        htmlText,
                        "text/html",
                        "UTF-8",
                        null
                    )
                    return
                } else {
                    // Delete stale cached hot-update so newer bundled APK assets take precedence
                    try { liveUpdateFile.delete() } catch (_: Throwable) {}
                }
            }

            // Load bundled production assets from assets/www/index.html
            webView.loadUrl("file:///android_asset/www/index.html")
        } catch (e: Throwable) {
            Log.e("JoyOS", "Failed to load JoyOS webview content: ${e.message}")
            try { webView.loadUrl("file:///android_asset/www/index.html") } catch (_: Throwable) {}
        }
    }

    private fun applyScreenTimeoutMode(mode: String) {
        screenTimeoutMode = when (mode.lowercase()) {
            "1m", "1 min" -> "1m"
            "5m", "5 min" -> "5m"
            else -> "never"
        }
        try {
            getSharedPreferences("joyos_system_prefs", Context.MODE_PRIVATE)
                .edit()
                .putString("screen_timeout_mode", screenTimeoutMode)
                .apply()
            if (screenTimeoutMode == "never") {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            if (android.provider.Settings.System.canWrite(this)) {
                val timeoutMs = when (screenTimeoutMode) {
                    "1m" -> 60_000
                    "5m" -> 300_000
                    else -> 1_800_000
                }
                android.provider.Settings.System.putInt(
                    contentResolver,
                    android.provider.Settings.System.SCREEN_OFF_TIMEOUT,
                    timeoutMs
                )
            }
        } catch (e: Throwable) {
            Log.w("JoyOS", "applyScreenTimeoutMode handled: ${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUI() {
        if (screenTimeoutMode == "never") {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            )
        }
    }

    private fun scheduleBackgroundOtaCheck() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                delay(8000)
                val autoCheck = getSharedPreferences("joyos_system_prefs", Context.MODE_PRIVATE)
                    .getBoolean("ota_auto_wifi", true)
                if (!autoCheck) {
                    Log.i("JoyOS", "Background OTA check disabled by user setting")
                    return@launch
                }
                val res = otaManager.checkLatestRelease(bridge.getEffectiveInstalledVersion())
                if (res.isSuccess && res.getOrNull()?.isNewer == true) {
                    val info = res.getOrNull()!!
                    val json = JSONObject().apply {
                        put("status", "success")
                        put("isNewer", true)
                        put("version", info.version)
                        put("tagName", info.tagName)
                        put("changelog", info.changelog)
                        put("apkUrl", info.apkUrl ?: "")
                        put("liveHtmlUrl", info.liveHtmlUrl ?: "")
                    }
                    runOnUiThread {
                        webView.evaluateJavascript(
                            "if (typeof window.onOtaUpdateAvailable === 'function') window.onOtaUpdateAvailable($json);",
                            null
                        )
                    }
                }
            } catch (e: Throwable) {
                Log.w("JoyOS", "Silent background OTA check skipped: ${e.message}")
            }
        }
    }

    // ─── Native Android Voice Search (SpeechRecognizer Inline + RecognizerIntent Fallback) ────

    private var speechRecognizer: SpeechRecognizer? = null
    @Volatile private var voiceListeningActive: Boolean = false
    @Volatile private var voiceReceivedSpeech: Boolean = false
    @Volatile private var lastVoicePartialText: String = ""
    @Volatile private var pendingVoiceAfterPermission: Boolean = false
    private val voiceHandler = Handler(Looper.getMainLooper())
    private var voiceTimeoutRunnable: Runnable? = null

    private val voiceActivityLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        voiceListeningActive = false
        clearVoiceWatchdog()
        if (result.resultCode == Activity.RESULT_OK) {
            val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val best = matches?.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
            if (best.isNotEmpty()) {
                val alts = JSONArray()
                matches?.take(3)?.forEach { if (!it.isNullOrBlank()) alts.put(it.trim()) }
                emitNativeVoiceEvent(JSONObject().apply {
                    put("state", "result")
                    put("text", best)
                    put("alternatives", alts)
                    put("mode", "intent_activity")
                })
            } else {
                emitNativeVoiceEvent(JSONObject().apply {
                    put("state", "error")
                    put("code", SpeechRecognizer.ERROR_NO_MATCH)
                    put("message", "No se captó ningún destino — intenta de nuevo")
                })
            }
        } else {
            emitNativeVoiceEvent(JSONObject().apply {
                put("state", "cancelled")
            })
        }
    }

    private fun emitNativeVoiceEvent(payload: JSONObject) {
        runOnUiThread {
            try {
                if (::webView.isInitialized) {
                    webView.evaluateJavascript(
                        "if (typeof window.onNativeVoiceEvent === 'function') window.onNativeVoiceEvent($payload);",
                        null
                    )
                }
            } catch (_: Throwable) {}
        }
    }

    private fun clearVoiceWatchdog() {
        voiceTimeoutRunnable?.let { voiceHandler.removeCallbacks(it) }
        voiceTimeoutRunnable = null
    }

    private fun buildVoiceRecognizerIntent(): Intent {
        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-CO")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "es-CO")
            putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Di el destino (ej: Campanario, Terpel, Casa)")
        }
    }

    private fun canResolveVoiceActivity(): Boolean {
        return try {
            val intent = buildVoiceRecognizerIntent()
            packageManager.queryIntentActivities(intent, 0).isNotEmpty()
        } catch (_: Throwable) {
            false
        }
    }

    private fun destroySpeechRecognizerOnMain() {
        clearVoiceWatchdog()
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Throwable) {}
        speechRecognizer = null
        voiceListeningActive = false
        voiceReceivedSpeech = false
        lastVoicePartialText = ""
    }

    private fun launchVoiceRecognizerActivityOnMain(): Boolean {
        return try {
            if (!canResolveVoiceActivity()) return false
            voiceListeningActive = true
            emitNativeVoiceEvent(JSONObject().apply {
                put("state", "listening")
                put("mode", "intent_activity")
                put("message", "Escuchando destino...")
            })
            voiceActivityLauncher.launch(buildVoiceRecognizerIntent())
            true
        } catch (e: Throwable) {
            voiceListeningActive = false
            Log.w("JoyOS", "Voice activity fallback failed: ${e.message}")
            false
        }
    }

    private fun mapSpeechErrorToSpanish(errorCode: Int): String {
        return when (errorCode) {
            SpeechRecognizer.ERROR_NO_MATCH -> "No te entendí — intenta hablar más cerca del micrófono"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No se detectó voz — intenta hablar de nuevo"
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Sin internet para dictado por voz — escribe o toca el mapa"
            SpeechRecognizer.ERROR_AUDIO -> "No se pudo leer el micrófono de la radio"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Falta permiso de micrófono para buscar por voz"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Motor de voz ocupado — intenta en 2 segundos"
            else -> "No se pudo iniciar el dictado por voz (código $errorCode)"
        }
    }

    private fun startNativeVoiceRecognition(): String {
        val hasMicPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasMicPerm) {
            pendingVoiceAfterPermission = true
            runOnUiThread {
                try {
                    ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 1002)
                } catch (_: Throwable) {}
            }
            emitNativeVoiceEvent(JSONObject().apply {
                put("state", "permission_requested")
                put("message", "Acepta el permiso de micrófono para buscar por voz")
            })
            return JSONObject().apply {
                put("ok", true)
                put("mode", "requesting_permission")
            }.toString()
        }

        val serviceAvail = try { SpeechRecognizer.isRecognitionAvailable(this) } catch (_: Throwable) { false }
        val activityAvail = canResolveVoiceActivity()

        if (!serviceAvail && !activityAvail) {
            val msg = "Esta radio no tiene motor de voz instalado. Instala 'Google' o 'Servicios de voz de Google' desde Play Store (o usa el micrófono del teclado)."
            emitNativeVoiceEvent(JSONObject().apply {
                put("state", "unavailable")
                put("message", msg)
            })
            return JSONObject().apply {
                put("ok", false)
                put("mode", "unavailable")
                put("message", msg)
            }.toString()
        }

        runOnUiThread {
            if (voiceListeningActive) {
                stopNativeVoiceRecognition(silent = false)
                return@runOnUiThread
            }
            destroySpeechRecognizerOnMain()

            if (serviceAvail) {
                try {
                    val sr = SpeechRecognizer.createSpeechRecognizer(this)
                    speechRecognizer = sr
                    voiceListeningActive = true
                    voiceReceivedSpeech = false

                    sr.setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) {
                            emitNativeVoiceEvent(JSONObject().apply {
                                put("state", "listening")
                                put("mode", "speech_recognizer")
                                put("message", "Escuchando... di el destino ahora")
                            })
                        }

                        override fun onBeginningOfSpeech() {
                            voiceReceivedSpeech = true
                            emitNativeVoiceEvent(JSONObject().apply {
                                put("state", "speaking")
                                put("message", "Captando tu voz...")
                            })
                        }

                        override fun onRmsChanged(rmsdB: Float) {}
                        override fun onBufferReceived(buffer: ByteArray?) {}
                        override fun onEndOfSpeech() {
                            emitNativeVoiceEvent(JSONObject().apply {
                                put("state", "processing")
                                put("message", "Procesando destino...")
                            })
                        }

                        override fun onError(error: Int) {
                            val hadSpeech = voiceReceivedSpeech
                            val rescuedPartial = lastVoicePartialText.trim()
                            destroySpeechRecognizerOnMain()
                            // In noisy car cabins, engine sound can prevent EndOfSpeech and fire NO_MATCH/TIMEOUT
                            // even though partial speech already captured the destination — rescue it!
                            if (rescuedPartial.length >= 2 && (
                                error == SpeechRecognizer.ERROR_NO_MATCH ||
                                error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                            )) {
                                emitNativeVoiceEvent(JSONObject().apply {
                                    put("state", "result")
                                    put("text", rescuedPartial)
                                    put("mode", "speech_recognizer_partial_rescue")
                                })
                                return
                            }
                            val shouldFallback = !hadSpeech && activityAvail && (
                                error == SpeechRecognizer.ERROR_CLIENT ||
                                error == SpeechRecognizer.ERROR_SERVER ||
                                error == SpeechRecognizer.ERROR_AUDIO ||
                                error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                                error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ||
                                error == SpeechRecognizer.ERROR_NO_MATCH
                            )
                            if (shouldFallback && launchVoiceRecognizerActivityOnMain()) {
                                return
                            }
                            emitNativeVoiceEvent(JSONObject().apply {
                                put("state", "error")
                                put("code", error)
                                put("message", mapSpeechErrorToSpanish(error))
                            })
                        }

                        override fun onResults(results: Bundle?) {
                            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            val best = matches?.firstOrNull { !it.isNullOrBlank() }?.trim()
                                ?: lastVoicePartialText.trim()
                            destroySpeechRecognizerOnMain()
                            if (best.isNotEmpty()) {
                                val alts = JSONArray()
                                matches?.take(3)?.forEach { if (!it.isNullOrBlank()) alts.put(it.trim()) }
                                emitNativeVoiceEvent(JSONObject().apply {
                                    put("state", "result")
                                    put("text", best)
                                    put("alternatives", alts)
                                    put("mode", "speech_recognizer")
                                })
                            } else {
                                emitNativeVoiceEvent(JSONObject().apply {
                                    put("state", "error")
                                    put("code", SpeechRecognizer.ERROR_NO_MATCH)
                                    put("message", mapSpeechErrorToSpanish(SpeechRecognizer.ERROR_NO_MATCH))
                                })
                            }
                        }

                        override fun onPartialResults(partialResults: Bundle?) {
                            val partials = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            val text = partials?.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
                            if (text.isNotEmpty()) {
                                voiceReceivedSpeech = true
                                lastVoicePartialText = text
                                emitNativeVoiceEvent(JSONObject().apply {
                                    put("state", "partial")
                                    put("text", text)
                                })
                            }
                        }

                        override fun onEvent(eventType: Int, params: Bundle?) {}
                    })

                    val watchdog = Runnable {
                        if (voiceListeningActive) {
                            val rescued = lastVoicePartialText.trim()
                            destroySpeechRecognizerOnMain()
                            if (rescued.length >= 2) {
                                emitNativeVoiceEvent(JSONObject().apply {
                                    put("state", "result")
                                    put("text", rescued)
                                    put("mode", "speech_recognizer_timeout_rescue")
                                })
                            } else {
                                emitNativeVoiceEvent(JSONObject().apply {
                                    put("state", "error")
                                    put("code", SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                                    put("message", "Tiempo de escucha agotado — intenta de nuevo")
                                })
                            }
                        }
                    }
                    voiceTimeoutRunnable = watchdog
                    voiceHandler.postDelayed(watchdog, 12000L)

                    emitNativeVoiceEvent(JSONObject().apply {
                        put("state", "listening")
                        put("mode", "speech_recognizer")
                        put("message", "Escuchando... di el destino ahora")
                    })
                    sr.startListening(buildVoiceRecognizerIntent())
                    return@runOnUiThread
                } catch (e: Throwable) {
                    Log.w("JoyOS", "SpeechRecognizer init failed, trying activity fallback: ${e.message}")
                    destroySpeechRecognizerOnMain()
                }
            }

            if (!launchVoiceRecognizerActivityOnMain()) {
                emitNativeVoiceEvent(JSONObject().apply {
                    put("state", "unavailable")
                    put("message", "Motor de voz no disponible en esta radio — escribe o usa el micrófono del teclado")
                })
            }
        }

        return JSONObject().apply {
            put("ok", true)
            put("mode", if (serviceAvail) "speech_recognizer" else "intent_activity")
        }.toString()
    }

    private fun stopNativeVoiceRecognition(silent: Boolean): Boolean {
        val wasActive = voiceListeningActive || speechRecognizer != null
        runOnUiThread {
            destroySpeechRecognizerOnMain()
            if (!silent) {
                emitNativeVoiceEvent(JSONObject().apply {
                    put("state", "cancelled")
                })
            }
        }
        return wasActive
    }

    private fun scheduleBootHardwareOptimization() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                delay(4000)
                val report = hardwareOptimizer.runOptimization()
                runOnUiThread {
                    webView.evaluateJavascript(
                        "if (typeof window.onHardwareOptimizationComplete === 'function') window.onHardwareOptimizationComplete(${report.toJson()});",
                        null
                    )
                }
            } catch (e: Throwable) {
                Log.w("JoyOS", "Silent boot hardware optimization skipped: ${e.message}")
            }
        }
    }
}

package com.joyos.launcher.services

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Native hardware FM Radio controller for HCN / AutoChips AC8227L / MT8163 head units
 * (`com.hcn.autoradio.service.FMPlugService` + optional hidden `android.radio.RadioPlayer`).
 *
 * Design guarantees:
 * 1. Strictly LAZY-BOUND: never binds `FMPlugService` on launcher cold boot so Bluetooth A2DP
 *    startup is completely untouched.
 * 2. Auto-detects 25-transaction (MT8163 / AC8227L) vs 31-transaction (V31) `IRadioServiceAPI`
 *    contracts via read-only tx #26 probe using raw `IBinder.transact()` (zero AIDL stub drift).
 * 3. Auto-detects frequency unit scale (kHz vs 10 kHz) from the tuner's live `getCurrentFreq()`.
 * 4. NEVER invokes `gotoFreqIndex` (tx #16), guaranteeing factory FM presets are never corrupted.
 * 5. Cooldown-guards `requestPlayAudio()` and avoids double-binding so HCN `SourceService`
 *    never triggers `forceStopPackage` on JoyOS.
 */
class HcnRadioController(
    context: Context,
    private val onStateChanged: (JSONObject) -> Unit
) {

    companion object {
        private const val TAG = "HcnRadioCtrl"
        private const val HCN_PKG = "com.hcn.autoradio"
        private const val HCN_SVC_CLASS = "com.hcn.autoradio.service.FMPlugService"
        private const val HCN_ACTION_CLASSIC = "com.hcn.autoradio.FM_PLUG_SERVICE"
        private const val HCN_ACTION_ALT = "com.hcn.radio.FM_PLUG_SERVICE"
        private const val HCN_WAKE_BROADCAST = "com.hcn.autoradio.FMRADIO_START"

        private const val API_DESCRIPTOR = "com.hcn.autoradio.IRadioServiceAPI"
        private const val CALLBACK_DESCRIPTOR = "com.hcn.autoradio.IRadioCallBack"

        // Shared transactions (1..15) identical across 25-tx (AC8227L/MT8163) and 31-tx (V31)
        private const val TX_REGISTER_CLIENT_BINDER = 1
        private const val TX_UNREGISTER_CLIENT_BINDER = 2
        private const val TX_REGISTER_CALLBACK = 3
        private const val TX_UNREGISTER_CALLBACK = 4
        private const val TX_SEEK_DOWN = 9
        private const val TX_SEEK_UP = 10
        private const val TX_MANUAL_UP = 11
        private const val TX_MANUAL_DOWN = 12
        private const val TX_GOTO_FREQ = 14
        private const val TX_GOTO_FREQ_STR = 15
        // Intentionally NEVER invoke tx #16 (gotoFreqIndex) to keep factory preset slots untouched!

        // Probe tx #26 (IsSeek on V31; rejected on 25-tx MT8163/AC8227L)
        private const val TX_V31_PROBE_IS_SEEK = 26

        // IRadioCallBack.onEvent(int code, String data) event codes
        private const val EV_FREQ = 100
        private const val EV_BAND = 101
        private const val EV_STEREO = 102
        private const val EV_RDS_NAME = 103
        private const val EV_RDS_TEXT = 104
        private const val EV_RDS_PTY = 105
        private const val EV_DX_LOCAL = 106

        // Hidden android.radio.RadioPlayer event codes
        private const val RP_EVENT_PS = 0x26
        private const val RP_EVENT_RT = 0x29
        private const val RP_EVENT_PTY = 0x22

        private const val FM_MIN_MHZ = 87.5
        private const val FM_MAX_MHZ = 108.0
        private const val BIND_COOLDOWN_MS = 2500L
        private const val PLAY_AUDIO_COOLDOWN_MS = 1400L
    }

    private val appCtx = context.applicationContext
    private val audioManager = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateLock = Any()

    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null

    @Volatile private var supportedCached: Boolean? = null
    @Volatile private var hasFmPlugService: Boolean = false
    @Volatile private var hasHiddenRadioPlayerClass: Boolean = false

    @Volatile private var serviceBinder: IBinder? = null
    @Volatile private var isBound: Boolean = false
    @Volatile private var bindInFlight: Boolean = false
    @Volatile private var lastBindAttemptMs: Long = 0L
    @Volatile private var lastRequestPlayAudioMs: Long = 0L
    @Volatile private var isV31Contract: Boolean = false
    @Volatile private var freqScaleMultiplier: Int = 1000 // default kHz (98.5 MHz -> 98500)

    @Volatile private var isActive: Boolean = false
    @Volatile private var isMuted: Boolean = false
    @Volatile private var currentFreqMhz: Double = 98.5
    @Volatile private var pendingFreqMhz: Double = -1.0
    @Volatile private var isStereo: Boolean = false
    @Volatile private var isLocal: Boolean = false
    @Volatile private var rdsName: String = ""
    @Volatile private var rdsText: String = ""
    @Volatile private var rdsPty: String = ""
    @Volatile private var backendLabel: String = "standby"
    @Volatile private var lastError: String = ""

    // Optional hidden android.radio.RadioPlayer reflection state
    private var hiddenPlayerObj: Any? = null

    private val clientToken = Binder()
    private var pollTicksRemaining: Int = 0
    private var pollRunnable: Runnable? = null

    private val callbackStub = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == IBinder.FIRST_CALL_TRANSACTION) {
                return try {
                    data.enforceInterface(CALLBACK_DESCRIPTOR)
                    val evCode = data.readInt()
                    val evData = data.readString() ?: ""
                    reply?.writeNoException()
                    handleAidlEvent(evCode, evData)
                    true
                } catch (e: Throwable) {
                    Log.w(TAG, "IRadioCallBack onTransact handled: ${e.message}")
                    false
                }
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            bindInFlight = false
            if (service == null) return
            serviceBinder = service
            isBound = true
            ensureWorker().post {
                onBinderConnectedWorker(service)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bindInFlight = false
            serviceBinder = null
            isBound = false
            Log.w(TAG, "HCN FMPlugService disconnected: ${name?.flattenToShortString()}")
            emitStateAsync()
        }
    }

    /**
     * Checks once whether HCN FMPlugService or hidden android.radio.RadioPlayer is present on this unit.
     */
    fun isSupported(): Boolean {
        supportedCached?.let { return it }
        val pm = appCtx.packageManager
        val plugFound = try {
            val comp = ComponentName(HCN_PKG, HCN_SVC_CLASS)
            val resolved = pm.resolveService(Intent().setComponent(comp), 0)
            if (resolved?.serviceInfo != null) {
                true
            } else {
                @Suppress("DEPRECATION")
                val pi = pm.getPackageInfo(HCN_PKG, PackageManager.GET_SERVICES)
                pi.services?.any { it.name == HCN_SVC_CLASS && it.exported } == true
            }
        } catch (_: Throwable) {
            false
        }
        val hiddenFound = try {
            Class.forName("android.radio.RadioPlayer")
            true
        } catch (_: Throwable) {
            false
        }
        hasFmPlugService = plugFound
        hasHiddenRadioPlayerClass = hiddenFound
        val ok = plugFound || hiddenFound
        supportedCached = ok
        Log.i(TAG, "HCN FM hardware probe: fmPlugService=$plugFound, hiddenRadioPlayer=$hiddenFound")
        return ok
    }

    fun isRadioActive(): Boolean = isActive

    /**
     * Activates hardware FM Radio lazily, binding FMPlugService and switching audio mux to FM.
     * If `initialFreqMhz` is within 87.5..108.0, tunes to it once bound; otherwise reads the chip's live station.
     */
    fun activateFm(initialFreqMhz: Double = -1.0): JSONObject {
        if (!isSupported()) {
            lastError = "no_hcn_radio_service"
            return buildStatusJson(ok = false)
        }
        isActive = true
        isMuted = false
        lastError = ""
        if (initialFreqMhz in FM_MIN_MHZ..FM_MAX_MHZ) {
            val rounded = roundFreqMhz(initialFreqMhz)
            pendingFreqMhz = rounded
            currentFreqMhz = rounded
        }
        ensureWorker().post {
            initHiddenRadioPlayerIfAvailable()
            val b = serviceBinder
            if (isBound && b != null && b.isBinderAlive) {
                backendLabel = if (isV31Contract) "hcn-aidl-v31" else "hcn-aidl-25"
                requestPlayAudioSafe(b)
                applyHardwareMute(false)
                val target = pendingFreqMhz
                if (target in FM_MIN_MHZ..FM_MAX_MHZ) {
                    pendingFreqMhz = -1.0
                    sendGotoFreqWorker(b, target)
                } else {
                    syncLiveStatusFromBinder(b)
                }
                startShortFreqPolling(18)
                emitStateAsync()
            } else if (hasFmPlugService) {
                bindFmPlugServiceWorker()
                if (hiddenPlayerObj != null) {
                    applyHardwareMute(false)
                }
                emitStateAsync()
            } else if (hiddenPlayerObj != null) {
                backendLabel = "hcn-radioplayer-direct"
                applyHardwareMute(false)
                if (pendingFreqMhz in FM_MIN_MHZ..FM_MAX_MHZ) {
                    tuneViaHiddenPlayer(toRawFreq(pendingFreqMhz))
                    pendingFreqMhz = -1.0
                }
                emitStateAsync()
            }
        }
        return buildStatusJson(ok = true)
    }

    /**
     * Cleanly silences and releases the HCN FM tuner so Bluetooth A2DP can immediately reclaim the car speakers.
     * Returns true if hardware FM was active and has now been deactivated.
     */
    fun deactivateFm(): Boolean {
        val wasActive = isActive || isBound || hiddenPlayerObj != null
        isActive = false
        isMuted = true
        pendingFreqMhz = -1.0
        stopFreqPolling()
        ensureWorker().post {
            try {
                applyHardwareMute(true)
                try {
                    audioManager?.setParameters("fm_radio_on=0;fm_mute=1")
                } catch (_: Throwable) {}
                val b = serviceBinder
                if (b != null && b.isBinderAlive) {
                    if (isV31Contract) {
                        transactVoid(b, 31) // releaseAudioFocus
                    }
                    try {
                        transactWithBinderArg(b, TX_UNREGISTER_CALLBACK, callbackStub)
                    } catch (_: Throwable) {}
                    try {
                        transactVoid(b, TX_UNREGISTER_CLIENT_BINDER)
                    } catch (_: Throwable) {}
                }
                if (isBound) {
                    try {
                        appCtx.unbindService(serviceConnection)
                    } catch (_: Throwable) {}
                    isBound = false
                }
                serviceBinder = null
                bindInFlight = false
                releaseHiddenRadioPlayer()
                backendLabel = "standby"
            } catch (e: Throwable) {
                Log.w(TAG, "deactivateFm cleanup handled: ${e.message}")
            }
            emitStateAsync()
        }
        return wasActive
    }

    /**
     * Tunes the physical FM tuner chip directly to `freqMhz` (87.5..108.0 MHz).
     * Never writes to stock preset index slots.
     */
    fun tuneMhz(freqMhz: Double): Boolean {
        if (!isSupported()) return false
        val clamped = roundFreqMhz(freqMhz.coerceIn(FM_MIN_MHZ, FM_MAX_MHZ))
        currentFreqMhz = clamped
        rdsName = ""
        rdsText = ""
        rdsPty = ""
        if (!isActive) {
            activateFm(clamped)
            return true
        }
        ensureWorker().post {
            val b = serviceBinder
            if (isBound && b != null && b.isBinderAlive) {
                if (isMuted) {
                    isMuted = false
                    applyHardwareMute(false)
                }
                sendGotoFreqWorker(b, clamped)
                startShortFreqPolling(18)
            } else if (hasFmPlugService) {
                pendingFreqMhz = clamped
                bindFmPlugServiceWorker()
            } else if (hiddenPlayerObj != null) {
                tuneViaHiddenPlayer(toRawFreq(clamped))
            }
            emitStateAsync()
        }
        return true
    }

    /**
     * Seeks to the next strong FM station in `direction` (+1 up / -1 down).
     * Note: HCN MT8163/AC8227L firmware maps onSeekDownEvent -> seek UP in frequency and
     * onSeekUpEvent -> seek DOWN in frequency (verified in OpenRadioFM MT8163Engine).
     */
    fun seek(direction: Int): Boolean {
        if (!isSupported()) return false
        val seekUp = direction >= 0
        rdsName = ""
        rdsText = ""
        rdsPty = ""
        if (!isActive) {
            activateFm(-1.0)
        }
        ensureWorker().post {
            val b = serviceBinder
            if (isBound && b != null && b.isBinderAlive) {
                val txCode = if (seekUp) TX_SEEK_DOWN else TX_SEEK_UP
                if (transactVoid(b, txCode)) {
                    startShortFreqPolling(32)
                } else {
                    // Fallback: soft step if service rejected seek
                    val stepped = roundFreqMhz((currentFreqMhz + if (seekUp) 0.1 else -0.1).coerceIn(FM_MIN_MHZ, FM_MAX_MHZ))
                    sendGotoFreqWorker(b, stepped)
                }
            } else if (hiddenPlayerObj != null) {
                invokeHiddenNoArgOrBand(if (seekUp) "seekDown" else "seekUp")
                startShortFreqPolling(24)
            }
            emitStateAsync()
        }
        return true
    }

    /**
     * Hardware-mutes or unmutes FM output without unbinding the tuner.
     */
    fun setMute(mute: Boolean): Boolean {
        if (!isSupported()) return false
        isMuted = mute
        ensureWorker().post {
            applyHardwareMute(mute)
            if (!mute && isActive) {
                val b = serviceBinder
                if (b != null && b.isBinderAlive) {
                    requestPlayAudioSafe(b)
                }
            }
            emitStateAsync()
        }
        return true
    }

    fun getStatusJson(): JSONObject = buildStatusJson(ok = isSupported())

    fun release() {
        deactivateFm()
        synchronized(stateLock) {
            try {
                workerThread?.quitSafely()
            } catch (_: Throwable) {}
            workerThread = null
            workerHandler = null
        }
    }

    // ─── Internal Worker & Raw Parcel Binder Protocol ────────────────────────────────────────

    private fun ensureWorker(): Handler {
        synchronized(stateLock) {
            val existing = workerHandler
            if (existing != null && workerThread?.isAlive == true) return existing
            val ht = HandlerThread("JoyOS-HcnRadio").apply { start() }
            val h = Handler(ht.looper)
            workerThread = ht
            workerHandler = h
            return h
        }
    }

    private fun bindFmPlugServiceWorker() {
        val now = SystemClock.elapsedRealtime()
        if (bindInFlight && (now - lastBindAttemptMs) < 7000L) return
        if (isBound && serviceBinder?.isBinderAlive == true) return
        if ((now - lastBindAttemptMs) < BIND_COOLDOWN_MS) return

        lastBindAttemptMs = now
        bindInFlight = true
        try {
            val wake = Intent(HCN_WAKE_BROADCAST).setPackage(HCN_PKG)
            appCtx.sendBroadcast(wake)
        } catch (_: Throwable) {}

        val attempts = listOf(
            Intent(HCN_ACTION_CLASSIC).apply {
                setPackage(HCN_PKG)
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            },
            Intent(HCN_ACTION_ALT).apply {
                component = ComponentName(HCN_PKG, HCN_SVC_CLASS)
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            },
            Intent().apply {
                component = ComponentName(HCN_PKG, HCN_SVC_CLASS)
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            }
        )
        var boundOk = false
        for (intent in attempts) {
            try {
                if (appCtx.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)) {
                    boundOk = true
                    Log.i(TAG, "Bound to HCN FMPlugService via ${intent.action ?: intent.component?.shortClassName}")
                    break
                }
            } catch (e: Throwable) {
                Log.w(TAG, "bindService attempt failed: ${e.message}")
            }
        }
        if (!boundOk) {
            bindInFlight = false
            lastError = "bind_failed"
            Log.w(TAG, "Could not bind com.hcn.autoradio.service.FMPlugService")
        }
    }

    private fun onBinderConnectedWorker(binder: IBinder) {
        if (!isActive) {
            // User already switched away from Radio before bind completed
            try { appCtx.unbindService(serviceConnection) } catch (_: Throwable) {}
            isBound = false
            serviceBinder = null
            return
        }
        isV31Contract = probeIsV31(binder)
        backendLabel = if (isV31Contract) "hcn-aidl-v31" else "hcn-aidl-25"
        Log.i(TAG, "HCN FMPlugService ready (contract=$backendLabel)")

        try {
            transactWithBinderArg(binder, TX_REGISTER_CLIENT_BINDER, clientToken)
        } catch (_: Throwable) {}
        try {
            transactWithBinderArg(binder, TX_REGISTER_CALLBACK, callbackStub)
        } catch (_: Throwable) {}

        // Inspect live tuner frequency first to auto-calibrate kHz (98500) vs 10kHz (9850) scale
        val liveRaw = readCurrentFreqRaw(binder)
        if (liveRaw in 87500..108000) {
            freqScaleMultiplier = 1000
        } else if (liveRaw in 8750..10800) {
            freqScaleMultiplier = 100
        }
        if (liveRaw > 0 && pendingFreqMhz !in FM_MIN_MHZ..FM_MAX_MHZ) {
            normalizeRawFreqToMhz(liveRaw)?.let { currentFreqMhz = it }
        }

        requestPlayAudioSafe(binder)
        applyHardwareMute(isMuted)

        val target = pendingFreqMhz
        if (target in FM_MIN_MHZ..FM_MAX_MHZ) {
            pendingFreqMhz = -1.0
            sendGotoFreqWorker(binder, target)
        }
        syncLiveStatusFromBinder(binder)
        startShortFreqPolling(18)
        emitStateAsync()
    }

    private fun probeIsV31(binder: IBinder): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            if (binder.interfaceDescriptor != API_DESCRIPTOR) return false
            data.writeInterfaceToken(API_DESCRIPTOR)
            if (!binder.transact(TX_V31_PROBE_IS_SEEK, data, reply, 0)) return false
            reply.readException()
            reply.readInt()
            true
        } catch (_: Throwable) {
            false
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun requestPlayAudioSafe(binder: IBinder) {
        val now = SystemClock.elapsedRealtime()
        if ((now - lastRequestPlayAudioMs) < PLAY_AUDIO_COOLDOWN_MS) return
        lastRequestPlayAudioMs = now
        val txPlay = if (isV31Contract) 29 else 25
        transactInt(binder, txPlay)
        if (isV31Contract) {
            transactVoid(binder, 30) // requestAudioFocus
        }
    }

    private fun sendGotoFreqWorker(binder: IBinder, freqMhz: Double) {
        val raw = toRawFreq(freqMhz)
        val ok = transactWithIntArg(binder, TX_GOTO_FREQ, raw)
        if (!ok) {
            // Secondary string variant gotoFreq2("98.5")
            transactWithStringArg(binder, TX_GOTO_FREQ_STR, String.format(Locale.US, "%.1f", freqMhz))
        }
        Log.d(TAG, "gotoFreq($raw -> ${String.format(Locale.US, "%.1f", freqMhz)} MHz) ok=$ok")
    }

    private fun readCurrentFreqRaw(binder: IBinder): Int {
        val txFreq = if (isV31Contract) 19 else 18
        return transactInt(binder, txFreq) ?: -1
    }

    private fun syncLiveStatusFromBinder(binder: IBinder) {
        val raw = readCurrentFreqRaw(binder)
        normalizeRawFreqToMhz(raw)?.let { mhz ->
            if (abs(mhz - currentFreqMhz) >= 0.05) {
                currentFreqMhz = mhz
            }
        }
        val txStereo = if (isV31Contract) 27 else 23
        val stereoRes = transactInt(binder, txStereo)
        if (stereoRes != null) isStereo = stereoRes != 0
        val txDx = if (isV31Contract) 28 else 24
        val dxRes = transactInt(binder, txDx)
        if (dxRes != null) isLocal = dxRes != 0
    }

    private fun startShortFreqPolling(maxTicks: Int) {
        val h = ensureWorker()
        pollRunnable?.let { h.removeCallbacks(it) }
        pollTicksRemaining = maxTicks
        val r = object : Runnable {
            override fun run() {
                if (!isActive || pollTicksRemaining <= 0) return
                pollTicksRemaining--
                val b = serviceBinder
                var changed = false
                if (b != null && b.isBinderAlive) {
                    val prevFreq = currentFreqMhz
                    val prevStereo = isStereo
                    syncLiveStatusFromBinder(b)
                    if (abs(currentFreqMhz - prevFreq) >= 0.05 || isStereo != prevStereo) {
                        changed = true
                    }
                } else if (hiddenPlayerObj != null) {
                    val raw = readHiddenFreqKhz()
                    val norm = if (raw != null) normalizeRawFreqToMhz(raw) else null
                    if (norm != null && abs(norm - currentFreqMhz) >= 0.05) {
                        currentFreqMhz = norm
                        changed = true
                    }
                }
                if (changed) emitStateAsync()
                if (isActive && pollTicksRemaining > 0) {
                    h.postDelayed(this, 140L)
                }
            }
        }
        pollRunnable = r
        h.postDelayed(r, 140L)
    }

    private fun stopFreqPolling() {
        pollTicksRemaining = 0
        val r = pollRunnable ?: return
        workerHandler?.removeCallbacks(r)
    }

    private fun handleAidlEvent(evCode: Int, evData: String) {
        var changed = false
        when (evCode) {
            EV_FREQ -> {
                val parsed = evData.trim().toIntOrNull()
                if (parsed != null) {
                    if (parsed in 87500..108000) freqScaleMultiplier = 1000
                    else if (parsed in 8750..10800) freqScaleMultiplier = 100
                    val mhz = normalizeRawFreqToMhz(parsed)
                    if (mhz != null && abs(mhz - currentFreqMhz) >= 0.05) {
                        currentFreqMhz = mhz
                        changed = true
                    }
                }
            }
            EV_STEREO -> {
                val s = evData.trim() == "1"
                if (s != isStereo) { isStereo = s; changed = true }
            }
            EV_RDS_NAME -> {
                val clean = evData.trim()
                if (clean != rdsName) { rdsName = clean; changed = true }
            }
            EV_RDS_TEXT -> {
                val clean = evData.trim()
                if (clean != rdsText) { rdsText = clean; changed = true }
            }
            EV_RDS_PTY -> {
                val clean = evData.trim()
                if (clean != rdsPty) { rdsPty = clean; changed = true }
            }
            EV_DX_LOCAL -> {
                val l = evData.trim() == "1"
                if (l != isLocal) { isLocal = l; changed = true }
            }
            EV_BAND -> { /* FM1/FM2/FM3 band change */ }
        }
        if (changed) emitStateAsync()
    }

    // ─── Hardware Mute (RadioPlayer + McuManager reflection + AudioManager HAL) ──────────────

    private fun applyHardwareMute(mute: Boolean) {
        // 1. Hidden android.radio.RadioPlayer.setMute(boolean)
        try {
            val hp = hiddenPlayerObj
            if (hp != null) {
                hp.javaClass.getMethod("setMute", Boolean::class.javaPrimitiveType).invoke(hp, mute)
            }
        } catch (_: Throwable) {}

        // 2. HCN android.carsource.McuManager mute reflection (never KEYCODE_VOLUME_MUTE toggle!)
        tryHcnMcuMuteReflection(mute)

        // 3. MTK/HCN AudioManager HAL parameters
        val am = audioManager ?: return
        val v = if (mute) "1" else "0"
        val onFlag = if (isActive) "1" else "0"
        try { am.setParameters("fm_radio_on=$onFlag;fm_mute=$v") } catch (_: Throwable) {}
        try { am.setParameters("fm_mute=$v") } catch (_: Throwable) {}
        try { am.setParameters("hcn_fm_mute=$v") } catch (_: Throwable) {}
    }

    private fun tryHcnMcuMuteReflection(mute: Boolean) {
        try {
            val cls = Class.forName("android.carsource.McuManager")
            val inst = try {
                cls.getMethod("getsInstance").invoke(null)
            } catch (_: NoSuchMethodException) {
                cls.getMethod("getInstance").invoke(null)
            } ?: return
            for (m in cls.methods) {
                val n = m.name.lowercase(Locale.US)
                if (!n.contains("mute") && !n.contains("silen")) continue
                val pt = m.parameterTypes
                try {
                    if (pt.size == 1 && pt[0] == Boolean::class.javaPrimitiveType) {
                        m.invoke(inst, mute)
                        return
                    }
                    if (pt.size == 1 && pt[0] == Int::class.javaPrimitiveType) {
                        m.invoke(inst, if (mute) 1 else 0)
                        return
                    }
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    // ─── Optional Hidden android.radio.RadioPlayer Reflection ────────────────────────────────

    private fun initHiddenRadioPlayerIfAvailable() {
        if (!hasHiddenRadioPlayerClass || hiddenPlayerObj != null) return
        try {
            val rpCls = Class.forName("android.radio.RadioPlayer")
            val inst = try {
                rpCls.getMethod("getInstance").invoke(null)
            } catch (_: Throwable) {
                rpCls.getDeclaredConstructor().newInstance()
            } ?: return
            hiddenPlayerObj = inst
            val listenerCls = Class.forName("android.radio.RadioPlayer\$OnEventListener")
            val proxy = Proxy.newProxyInstance(
                javaClass.classLoader,
                arrayOf(listenerCls),
                InvocationHandler { p, method, args ->
                    when (method.name) {
                        "onEvent" -> {
                            handleHiddenRadioPlayerEvent(args)
                            null
                        }
                        "hashCode" -> System.identityHashCode(p)
                        "equals" -> args != null && args.isNotEmpty() && p === args[0]
                        "toString" -> "JoyOSHiddenRadioListener"
                        else -> null
                    }
                }
            )
            rpCls.getMethod("setOnEventListener", listenerCls).invoke(inst, proxy)
        } catch (_: Throwable) {
            hiddenPlayerObj = null
        }
    }

    private fun handleHiddenRadioPlayerEvent(args: Array<Any?>?) {
        if (args == null || args.size < 2) return
        val code = (args[0] as? Number)?.toInt() ?: return
        val strArg = (args.getOrNull(2) as? String) ?: (args.getOrNull(1) as? String)
        var changed = false
        when (code) {
            RP_EVENT_PS, 38 -> {
                val clean = strArg?.trim() ?: ""
                if (clean != rdsName) { rdsName = clean; changed = true }
            }
            RP_EVENT_RT, 41 -> {
                val clean = strArg?.trim() ?: ""
                if (clean != rdsText) { rdsText = clean; changed = true }
            }
            RP_EVENT_PTY, 34 -> {
                val clean = strArg?.trim() ?: ""
                if (clean != rdsPty) { rdsPty = clean; changed = true }
            }
        }
        if (changed) emitStateAsync()
    }

    private fun tuneViaHiddenPlayer(freqKhz: Int): Boolean {
        val hp = hiddenPlayerObj ?: return false
        return try {
            val band = hp.javaClass.getMethod("getUiband").invoke(hp) ?: return false
            val m = hp.javaClass.getMethod(
                "setUibandIndexFreq",
                band.javaClass,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            // index = -1 ensures we NEVER overwrite a factory preset slot
            m.invoke(hp, band, -1, freqKhz)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun invokeHiddenNoArgOrBand(methodName: String): Boolean {
        val hp = hiddenPlayerObj ?: return false
        return try {
            val band = hp.javaClass.getMethod("getUiband").invoke(hp) ?: return false
            hp.javaClass.getMethod(methodName, band.javaClass).invoke(hp, band)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun readHiddenFreqKhz(): Int? {
        val hp = hiddenPlayerObj ?: return null
        return try {
            val info = hp.javaClass.getMethod("getRadioInfo").invoke(hp) ?: return null
            val f = info.javaClass.getDeclaredField("mFreq")
            f.isAccessible = true
            (f.get(info) as? Number)?.toInt()
        } catch (_: Throwable) {
            null
        }
    }

    private fun releaseHiddenRadioPlayer() {
        val hp = hiddenPlayerObj ?: return
        hiddenPlayerObj = null
        try {
            val listenerCls = Class.forName("android.radio.RadioPlayer\$OnEventListener")
            val nullListener: Any? = null
            hp.javaClass.getMethod("setOnEventListener", listenerCls).invoke(hp, nullListener)
        } catch (_: Throwable) {}
    }

    // ─── Raw Parcel Helpers ──────────────────────────────────────────────────────────────────

    private fun transactVoid(binder: IBinder, code: Int): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(API_DESCRIPTOR)
            if (!binder.transact(code, data, reply, 0)) return false
            reply.readException()
            true
        } catch (_: Throwable) {
            false
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun transactInt(binder: IBinder, code: Int): Int? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(API_DESCRIPTOR)
            if (!binder.transact(code, data, reply, 0)) return null
            reply.readException()
            reply.readInt()
        } catch (_: Throwable) {
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun transactWithIntArg(binder: IBinder, code: Int, arg: Int): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(API_DESCRIPTOR)
            data.writeInt(arg)
            if (!binder.transact(code, data, reply, 0)) return false
            reply.readException()
            true
        } catch (_: Throwable) {
            false
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun transactWithStringArg(binder: IBinder, code: Int, arg: String): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(API_DESCRIPTOR)
            data.writeString(arg)
            if (!binder.transact(code, data, reply, 0)) return false
            reply.readException()
            true
        } catch (_: Throwable) {
            false
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun transactWithBinderArg(binder: IBinder, code: Int, arg: IBinder): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(API_DESCRIPTOR)
            data.writeStrongBinder(arg)
            if (!binder.transact(code, data, reply, 0)) return false
            reply.readException()
            true
        } catch (_: Throwable) {
            false
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    // ─── Frequency Normalization & State Payload ─────────────────────────────────────────────

    private fun toRawFreq(freqMhz: Double): Int {
        val rounded = roundFreqMhz(freqMhz.coerceIn(FM_MIN_MHZ, FM_MAX_MHZ))
        return (rounded * freqScaleMultiplier).roundToInt()
    }

    private fun normalizeRawFreqToMhz(raw: Int): Double? {
        val mhz = when {
            raw in 87500..108000 -> raw / 1000.0
            raw in 8750..10800 -> raw / 100.0
            raw in 875..1080 -> raw / 10.0
            else -> return null
        }
        return roundFreqMhz(mhz.coerceIn(FM_MIN_MHZ, FM_MAX_MHZ))
    }

    private fun roundFreqMhz(mhz: Double): Double = (mhz * 10.0).roundToInt() / 10.0

    private fun buildStatusJson(ok: Boolean): JSONObject {
        return JSONObject().apply {
            put("ok", ok)
            put("supported", isSupported())
            put("connected", isBound || hiddenPlayerObj != null)
            put("active", isActive)
            put("muted", isMuted)
            put("freqMhz", roundFreqMhz(currentFreqMhz))
            put("stereo", isStereo)
            put("local", isLocal)
            put("rdsName", rdsName)
            put("rdsText", rdsText)
            put("rdsPty", rdsPty)
            put("backend", backendLabel)
            put("error", lastError)
        }
    }

    private fun emitStateAsync() {
        val payload = buildStatusJson(ok = isSupported())
        mainHandler.post {
            try {
                onStateChanged(payload)
            } catch (_: Throwable) {}
        }
    }
}

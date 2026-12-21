package com.joyos.launcher.services

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.Locale

/**
 * Result report returned after running in-app automotive hardware optimizations.
 */
data class OptimizationReport(
    val isRooted: Boolean,
    val ramFreedMb: Long,
    val bloatwareFrozen: List<String>,
    val audioUnlocked: Boolean,
    val adbWifiPortOpened: Boolean,
    val animationsSpeedup: Boolean,
    val summary: String,
    val cacheFreedKb: Long = 0L,
    val processesCleaned: Int = 0,
    val oemProtectedCount: Int = 0
) {
    fun toJson(): JSONObject {
        val json = JSONObject()
        json.put("isRooted", isRooted)
        json.put("ramFreedMb", ramFreedMb)
        val arr = JSONArray()
        bloatwareFrozen.forEach { arr.put(it) }
        json.put("bloatwareFrozen", arr)
        json.put("audioUnlocked", audioUnlocked)
        json.put("adbWifiPortOpened", adbWifiPortOpened)
        json.put("animationsSpeedup", animationsSpeedup)
        json.put("cacheFreedKb", cacheFreedKb)
        json.put("processesCleaned", processesCleaned)
        json.put("oemProtectedCount", oemProtectedCount)
        json.put("summary", summary)
        return json
    }
}

/**
 * Native in-app hardware & system optimizer for automotive Android units (AC8227L / 8227L_demo).
 * Executes safe optimizations directly on the tablet without touching critical OEM MCU/BT/Radio services.
 */
class JoyHardwareOptimizer(private val context: Context) {

    companion object {
        private const val TAG = "JoyHardwareOptimizer"

        const val MAP_TILE_DISK_MAX_BYTES = 150L * 1024L * 1024L
        const val MAP_TILE_DISK_TARGET_BYTES = 120L * 1024L * 1024L
        const val MAP_TILE_DISK_MAX_AGE_MS = 30L * 24L * 3600L * 1000L
        const val MAP_TILE_TMP_MAX_AGE_MS = 10L * 60L * 1000L

        /**
         * Factory OEM & MCU packages verified on AC8227L (8227L_demo) + compatible head units.
         * SAFETY GUARANTEE: These must NEVER be disabled, frozen, or background-killed.
         */
        val PROTECTED_OEM_PACKAGES = listOf(
            "com.autochips.bluetooth",
            "com.autochips.quickbootmanager",
            "com.autochips.carplay",
            "com.hcn.autoradio",
            "com.hcn.mediaservice",
            "com.hcn.AutoMediaPlayer",
            "com.hcn.audioinputsource",
            "com.hcn.autosetting",
            "com.hcn.autoeq",
            "com.hcn.autofan",
            "com.hcn.autocan",
            "com.zjinnova.zlink",
            "com.android.launcher3",
            "com.fyt.launcher",
            "com.ts.main",
            "com.xyauto.launcher"
        )

        private val PROTECTED_PROCESS_PREFIXES = listOf(
            "com.joyos.",
            "com.hcn.",
            "com.autochips.",
            "com.zjinnova.",
            "com.xyauto.",
            "com.fyt.",
            "com.ts.",
            "com.clw.",
            "com.tw.",
            "com.syu.",
            "com.suding.",
            "com.carletter.",
            "com.speedplay.",
            "com.android.systemui",
            "com.android.bluetooth",
            "com.android.phone",
            "com.android.providers.",
            "com.android.inputmethod",
            "com.android.webview",
            "com.google.android.webview",
            "com.google.android.gms",
            "com.google.android.gsf",
            "com.google.android.apps.maps",
            "com.google.android.apps.youtube.music",
            "com.waze",
            "com.spotify.",
            "deezer.android.",
            "com.apple.android.music",
            "com.aspiro.tidal",
            "com.soundcloud.",
            "com.here.",
            "net.osmand"
        )

        private val PROTECTED_PROCESS_KEYWORDS = listOf(
            "bluetooth",
            "autoradio",
            "mediaservice",
            "audio",
            "sound",
            "spotify",
            "music",
            "carplay",
            "zlink",
            "canbus",
            "autocan",
            "autofan",
            "backcar",
            "mcu",
            "dsp",
            "equalizer",
            "waze",
            "navigation",
            "telephony",
            "telecom"
        )

        private val SAFE_CACHE_CLEANUP_PACKAGES = listOf(
            "com.google.android.youtube",
            "com.android.chrome",
            "com.android.vending"
        )

        private val KNOWN_SU_PATHS = listOf(
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/system/sd/xbin/su",
            "/vendor/bin/su"
        )

        /**
         * Single source of truth for process protection on AC8227L automotive head units.
         * Returns true if the given package or process name MUST NOT be killed or disabled.
         */
        fun isProtectedProcess(processOrPkg: String?, selfPackage: String = ""): Boolean {
            if (processOrPkg.isNullOrBlank()) return true
            val raw = processOrPkg.trim()
            val basePkg = raw.substringBefore(':')
            val lower = basePkg.lowercase(Locale.ROOT)
            if (selfPackage.isNotEmpty() && (lower == selfPackage.lowercase(Locale.ROOT) || lower.startsWith(selfPackage.lowercase(Locale.ROOT)))) {
                return true
            }
            if (lower == "android" || lower == "system") return true
            if (PROTECTED_OEM_PACKAGES.any { it.equals(basePkg, ignoreCase = true) }) return true
            if (PROTECTED_PROCESS_PREFIXES.any { lower.startsWith(it) }) return true
            if (PROTECTED_PROCESS_KEYWORDS.any { lower.contains(it) }) return true
            return false
        }

        /**
         * Enforces safe LRU cap + stale file cleanup on JoyOS offline map tile disk cache.
         * Deletes orphan .tmp files (>10 min), expired tiles (>30 days), and evicts oldest tiles
         * when total size exceeds 150 MB down to 120 MB.
         */
        fun pruneMapTileDiskCache(cacheDir: File): Long {
            if (!cacheDir.exists() || !cacheDir.isDirectory) return 0L
            val files = cacheDir.listFiles() ?: return 0L
            val now = System.currentTimeMillis()
            var freedBytes = 0L
            val liveTiles = ArrayList<File>(files.size)
            var totalLiveBytes = 0L

            for (f in files) {
                if (!f.isFile) continue
                val name = f.name
                val len = f.length()
                val ageMs = (now - f.lastModified()).coerceAtLeast(0L)
                if (name.endsWith(".tmp")) {
                    if (ageMs > MAP_TILE_TMP_MAX_AGE_MS || len == 0L) {
                        if (try { f.delete() } catch (_: Throwable) { false }) {
                            freedBytes += len
                        }
                    }
                    continue
                }
                if (len <= 64L || ageMs > MAP_TILE_DISK_MAX_AGE_MS) {
                    if (try { f.delete() } catch (_: Throwable) { false }) {
                        freedBytes += len
                    }
                } else {
                    liveTiles.add(f)
                    totalLiveBytes += len
                }
            }

            if (totalLiveBytes > MAP_TILE_DISK_MAX_BYTES) {
                liveTiles.sortBy { it.lastModified() }
                for (f in liveTiles) {
                    if (totalLiveBytes <= MAP_TILE_DISK_TARGET_BYTES) break
                    val len = f.length()
                    if (try { f.delete() } catch (_: Throwable) { false }) {
                        freedBytes += len
                        totalLiveBytes -= len
                    }
                }
            }
            return freedBytes
        }
    }

    private val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager

    /**
     * Checks if the device firmware is pre-rooted (common in automotive userdebug head units).
     */
    fun isDeviceRooted(): Boolean {
        for (path in KNOWN_SU_PATHS) {
            if (File(path).exists()) return true
        }
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("which", "su"))
            val reader = BufferedReader(InputStreamReader(process.inputStream))
            val line = reader.readLine()
            process.destroy()
            !line.isNullOrBlank()
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Safely trims non-critical background processes while strictly shielding all OEM MCU,
     * Bluetooth, Radio FM, CAN/Fan, CarPlay/ZLink, navigation, and active music apps.
     */
    fun killSafeBackgroundProcesses(): Pair<Int, Int> {
        var killed = 0
        var protectedCount = 0
        val am = activityManager ?: return 0 to 0

        try {
            val runningProcesses = am.runningAppProcesses ?: emptyList()
            for (proc in runningProcesses) {
                val pkg = proc.processName ?: continue
                val basePkg = pkg.substringBefore(':')
                if (isProtectedProcess(basePkg, context.packageName)) {
                    protectedCount++
                    continue
                }
                if (proc.importance < ActivityManager.RunningAppProcessInfo.IMPORTANCE_BACKGROUND) {
                    protectedCount++
                    continue
                }
                val pkgs = proc.pkgList
                if (pkgs != null && pkgs.isNotEmpty()) {
                    var anyProtected = false
                    for (p in pkgs) {
                        if (isProtectedProcess(p, context.packageName)) {
                            anyProtected = true
                            break
                        }
                    }
                    if (anyProtected) {
                        protectedCount++
                        continue
                    }
                    for (p in pkgs) {
                        try {
                            am.killBackgroundProcesses(p)
                            killed++
                        } catch (_: Throwable) {}
                    }
                } else {
                    try {
                        am.killBackgroundProcesses(basePkg)
                        killed++
                    } catch (_: Throwable) {}
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Safe background trim warning: ${e.message}")
        }

        // Also request cleanup on known heavy non-automotive cached apps
        SAFE_CACHE_CLEANUP_PACKAGES.forEach { pkg ->
            if (!isProtectedProcess(pkg, context.packageName)) {
                try {
                    am.killBackgroundProcesses(pkg)
                } catch (_: Throwable) {}
            }
        }
        return killed to protectedCount
    }

    private fun isAudioSafeVolumeUnlocked(): Boolean {
        return try {
            Settings.Global.getInt(context.contentResolver, "audio_safe_volume_state", -1) == 2
        } catch (_: Throwable) {
            false
        }
    }

    private fun areAnimationsAccelerated(): Boolean {
        return try {
            val w = Settings.Global.getFloat(context.contentResolver, Settings.Global.WINDOW_ANIMATION_SCALE, 1f)
            val t = Settings.Global.getFloat(context.contentResolver, Settings.Global.TRANSITION_ANIMATION_SCALE, 1f)
            val a = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
            w <= 0.55f && t <= 0.55f && a <= 0.55f
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Runs full hardware optimization across Layer 1 (Standard API) and Layer 2 (Root Shell),
     * verifying real settings state instead of assuming silent success.
     */
    suspend fun runOptimization(): OptimizationReport = withContext(Dispatchers.IO) {
        val memBefore = getAvailableMemoryMb()
        val isRooted = isDeviceRooted()
        val frozenList = mutableListOf<String>()
        var audioUnlocked = isAudioSafeVolumeUnlocked()
        var adbWifiOpened = false
        var animationsSpeedup = areAnimationsAccelerated()

        Log.i(TAG, "Starting safe hardware optimization. isRooted=$isRooted")

        // 1. Layer 1: Standard API Optimizations (Verify real write success — never spoof!)
        if (!audioUnlocked) {
            try {
                val ok = Settings.Global.putInt(context.contentResolver, "audio_safe_volume_state", 2)
                audioUnlocked = ok && isAudioSafeVolumeUnlocked()
            } catch (_: Throwable) {
                audioUnlocked = isAudioSafeVolumeUnlocked()
            }
        }

        if (!animationsSpeedup) {
            try {
                val okW = Settings.Global.putFloat(context.contentResolver, Settings.Global.WINDOW_ANIMATION_SCALE, 0.5f)
                val okT = Settings.Global.putFloat(context.contentResolver, Settings.Global.TRANSITION_ANIMATION_SCALE, 0.5f)
                val okA = Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0.5f)
                animationsSpeedup = (okW && okT && okA) || areAnimationsAccelerated()
            } catch (_: Throwable) {
                animationsSpeedup = areAnimationsAccelerated()
            }
        }

        // Safely trim non-essential background apps while protecting all OEM/BT/Radio/Nav/Music services
        val (processesCleaned, oemProtectedCount) = killSafeBackgroundProcesses()

        // Enforce safe 150 MB LRU disk cap + orphan .tmp cleanup on map tile cache
        val tileCacheDir = File(context.cacheDir, "joy_map_tiles")
        val cacheFreedBytes = try {
            pruneMapTileDiskCache(tileCacheDir)
        } catch (_: Throwable) {
            0L
        }
        val cacheFreedKb = cacheFreedBytes / 1024L

        // 2. Layer 2: Root Shell Super Mode (Only when firmware provides su)
        if (isRooted) {
            // SAFETY GUARANTEE: Ensure factory MCU / BT / Radio / CarPlay / Launcher packages remain ENABLED
            PROTECTED_OEM_PACKAGES.forEach { pkg ->
                try { executeRootCommand("pm enable $pkg") } catch (_: Throwable) {}
            }

            if (!audioUnlocked) {
                val ok = executeRootCommand("settings put global audio_safe_volume_state 2")
                audioUnlocked = ok || isAudioSafeVolumeUnlocked()
            }

            if (!animationsSpeedup) {
                val okW = executeRootCommand("settings put global window_animation_scale 0.5")
                val okT = executeRootCommand("settings put global transition_animation_scale 0.5")
                val okA = executeRootCommand("settings put global animator_duration_scale 0.5")
                animationsSpeedup = (okW && okT && okA) || areAnimationsAccelerated()
            }

            // Exemption from Doze battery optimizations
            executeRootCommand("dumpsys deviceidle whitelist +${context.packageName}")

            // Open TCP/IP port 5555 for seamless wireless ADB over Wi-Fi
            val adbSuccess = executeRootCommand("setprop service.adb.tcp.port 5555; stop adbd; start adbd")
            if (adbSuccess) {
                adbWifiOpened = true
            }
        }

        // Trigger memory garbage collection to reclaim RAM
        System.gc()
        val memAfter = getAvailableMemoryMb()
        val freedMb = (memAfter - memBefore).coerceAtLeast(0)

        val summary = buildString {
            if (isRooted) {
                append("Super-optimización segura aplicada: ")
                if (adbWifiOpened) append("ADB Wi-Fi 5555 activo. ")
            } else {
                append("Optimización segura completada: ")
            }
            if (processesCleaned > 0) {
                append("$processesCleaned procesos secundarios liberados. ")
            }
            if (cacheFreedKb > 0L) {
                append("Caché mapas podado (${cacheFreedKb} KB). ")
            }
            append("Servicios OEM/BT/Radio protegidos")
            if (audioUnlocked) append(", Audio DSP sin límite")
            if (animationsSpeedup) append(", animaciones 0.5x")
            append(".")
        }

        Log.i(
            TAG,
            "Hardware optimization finished: $summary (RAM freed: +${freedMb}MB, cacheFreed=${cacheFreedKb}KB, cleaned=$processesCleaned, protected=$oemProtectedCount)"
        )

        OptimizationReport(
            isRooted = isRooted,
            ramFreedMb = freedMb,
            bloatwareFrozen = frozenList,
            audioUnlocked = audioUnlocked,
            adbWifiPortOpened = adbWifiOpened,
            animationsSpeedup = animationsSpeedup,
            summary = summary,
            cacheFreedKb = cacheFreedKb,
            processesCleaned = processesCleaned,
            oemProtectedCount = oemProtectedCount
        )
    }

    /**
     * Executes a single command under root shell (`su -c`).
     */
    private fun executeRootCommand(command: String): Boolean {
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", command))
            val exitCode = process.waitFor()
            process.destroy()
            exitCode == 0
        } catch (e: Throwable) {
            Log.w(TAG, "Root command execution error ($command): ${e.message}")
            false
        }
    }

    /**
     * Measures currently available system RAM in megabytes.
     */
    private fun getAvailableMemoryMb(): Long {
        return try {
            val memInfo = ActivityManager.MemoryInfo()
            activityManager?.getMemoryInfo(memInfo)
            memInfo.availMem / (1024 * 1024)
        } catch (_: Throwable) {
            0L
        }
    }
}

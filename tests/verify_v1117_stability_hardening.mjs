import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const html = fs.readFileSync('joy_os_v1_production.html', 'utf8');
const assetHtml = fs.readFileSync('app/src/main/assets/www/index.html', 'utf8');
const gradle = fs.readFileSync('app/build.gradle.kts', 'utf8');
const otaKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/OtaUpdateManager.kt', 'utf8');
const mainKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/MainActivity.kt', 'utf8');
const bridgeKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/bridge/AndroidBridge.kt', 'utf8');
const optKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/JoyHardwareOptimizer.kt', 'utf8');
const batScript = fs.readFileSync('scripts/optimize_joy_tablet.bat', 'utf8');
const shScript = fs.readFileSync('scripts/optimize_joy_tablet.sh', 'utf8');

// 0. Byte-identical HTML mirror & 6-file version sync (>= v1.1.17 / code 30)
assert.equal(html, assetHtml, 'joy_os_v1_production.html and assets/www/index.html must be byte-identical');
const vcMatch = gradle.match(/versionCode\s*=\s*(\d+)/);
const vnMatch = gradle.match(/versionName\s*=\s*"([^"]+)"/);
assert.ok(vcMatch && Number(vcMatch[1]) >= 30, 'Gradle versionCode must be >= 30');
const ver = vnMatch ? vnMatch[1] : '';
assert.ok(ver && html.includes(`JOYOS_PROD_VER=${ver}`) && html.includes(`const JOYOS_VERSION = '${ver}';`), 'HTML version must match Gradle');
assert.ok(otaKt.includes(`JoyOS-Automotive-Launcher/${ver}`), 'OtaUpdateManager UA must match Gradle');
assert.ok(mainKt.includes(`JoyOS/${ver}`), 'MainActivity UA must match Gradle');
assert.ok(bridgeKt.includes(`?: "${ver}"`), 'AndroidBridge fallback version must match Gradle');

// 1. Pillar 1: OEM / BT / Radio / ZLink / Nav / Music whitelist in RAM optimizer
assert.ok(optKt.includes('fun isProtectedProcess('), 'JoyHardwareOptimizer must expose isProtectedProcess()');
assert.ok(optKt.includes('fun killSafeBackgroundProcesses('), 'JoyHardwareOptimizer must expose killSafeBackgroundProcesses()');
for (const oemPkg of [
  'com.autochips.bluetooth',
  'com.hcn.autoradio',
  'com.hcn.mediaservice',
  'com.hcn.AutoMediaPlayer',
  'com.hcn.autocan',
  'com.hcn.autofan',
  'com.zjinnova.zlink',
]) {
  assert.ok(optKt.includes(oemPkg), `JoyHardwareOptimizer must protect OEM package ${oemPkg}`);
}
for (const safePrefix of ['com.waze', 'com.google.android.apps.maps', 'com.spotify.', 'com.google.android.apps.youtube.music']) {
  assert.ok(optKt.includes(safePrefix), `JoyHardwareOptimizer must protect active driving/music prefix ${safePrefix}`);
}
assert.ok(optKt.includes('IMPORTANCE_BACKGROUND'), 'killSafeBackgroundProcesses must never kill foreground/visible/service processes');
assert.ok(!optKt.includes('getSystemService(Context.AUDIO_SERVICE)'), 'Dead AUDIO_SERVICE lookup must be removed from JoyHardwareOptimizer');

const optRamMatch = bridgeKt.match(/fun optimizeSystemRam\(\): String \{([\s\S]*?)\n    \}/);
assert.ok(optRamMatch, 'AndroidBridge must define optimizeSystemRam()');
assert.ok(
  optRamMatch[1].includes('killSafeBackgroundProcesses') && optRamMatch[1].includes('isProtectedProcess'),
  'AndroidBridge.optimizeSystemRam() must enforce JoyHardwareOptimizer protected process policy'
);
assert.ok(
  !optRamMatch[1].includes('!pkg.contains("spotify") && !pkg.contains("audio")'),
  'Legacy unsafe RAM kill filter must be removed from optimizeSystemRam()'
);

// 2. Pillar 2: WebView OOM / RenderProcessGone auto-recovery without stopping telemetry
assert.ok(mainKt.includes('import android.webkit.RenderProcessGoneDetail'), 'MainActivity must import RenderProcessGoneDetail');
assert.ok(mainKt.includes('override fun onRenderProcessGone('), 'MainActivity WebViewClient must override onRenderProcessGone()');
assert.ok(mainKt.includes('private fun recoverWebViewAfterRenderProcessGone('), 'MainActivity must implement recoverWebViewAfterRenderProcessGone()');
assert.ok(mainKt.includes('override fun onLowMemory()'), 'MainActivity must implement onLowMemory() to evict tileRamCache');

const recoverMatch = mainKt.match(/private fun recoverWebViewAfterRenderProcessGone\([\s\S]*?\n    \}/);
assert.ok(recoverMatch, 'recoverWebViewAfterRenderProcessGone body must be parseable');
assert.ok(recoverMatch[0].includes('tileRamCache.evictAll()'), 'WebView OOM recovery must evict tileRamCache immediately');
assert.ok(recoverMatch[0].includes('configureWebView()') && recoverMatch[0].includes('loadJoyOS()'), 'WebView OOM recovery must reconfigure and reload JoyOS');
assert.ok(recoverMatch[0].includes('webViewCrashCount') && recoverMatch[0].includes('isRecoveringWebView'), 'WebView OOM recovery must throttle & guard re-entrancy');
assert.ok(
  !recoverMatch[0].includes('obdManager.stop()') && !recoverMatch[0].includes('gpsManager.stopTracking()') && !recoverMatch[0].includes('tpmsReceiver.unregister()'),
  'WebView OOM recovery must NEVER tear down OBD2, GPS, or TPMS services'
);

// 3. Pillar 3: Map tile disk cache 150 MB LRU cap + orphan .tmp cleanup + bridge stats/clear
assert.ok(optKt.includes('MAP_TILE_DISK_MAX_BYTES = 150L * 1024L * 1024L'), 'Map tile disk cache hard cap must be 150 MB');
assert.ok(optKt.includes('MAP_TILE_DISK_TARGET_BYTES = 120L * 1024L * 1024L'), 'Map tile disk cache prune target must be 120 MB');
assert.ok(optKt.includes('fun pruneMapTileDiskCache(cacheDir: File): Long'), 'JoyHardwareOptimizer must implement pruneMapTileDiskCache()');
assert.ok(optKt.includes('name.endsWith(".tmp")') && optKt.includes('liveTiles.sortBy { it.lastModified() }'), 'Pruner must remove orphan .tmp and evict oldest LRU tiles');

assert.ok(mainKt.includes('pruneMapTileDiskCacheSafe()'), 'MainActivity must prune map tile disk cache on boot and periodically');
assert.ok(mainKt.includes('scheduleMapTilePruneIfNeeded()'), 'MainActivity must schedule periodic map tile disk pruning after writes');
assert.ok(mainKt.includes('getMapTileCacheStatsJson()') && mainKt.includes('clearMapTileCacheJson()'), 'MainActivity must wire map tile cache stats and clear callbacks');
assert.ok(mainKt.includes('cacheFile.setLastModified(now)'), 'MainActivity must refresh LRU timestamp sparingly on tile hit');
assert.ok(bridgeKt.includes('fun getMapTileCacheStats(): String') && bridgeKt.includes('fun clearMapTileCache(): String'), 'AndroidBridge must expose getMapTileCacheStats() and clearMapTileCache()');

// 4. Pillar 4: Honest optimizer settings verification & safe ADB scripts (zero pm disable-user on OEM)
assert.ok(optKt.includes('private fun isAudioSafeVolumeUnlocked(): Boolean'), 'JoyHardwareOptimizer must verify real audio_safe_volume_state');
assert.ok(optKt.includes('private fun areAnimationsAccelerated(): Boolean'), 'JoyHardwareOptimizer must verify real animation scale values');
assert.ok(optKt.includes('cacheFreedKb') && optKt.includes('processesCleaned') && optKt.includes('oemProtectedCount'), 'OptimizationReport must expose cacheFreedKb, processesCleaned, oemProtectedCount');

for (const [label, script] of [['optimize_joy_tablet.bat', batScript], ['optimize_joy_tablet.sh', shScript]]) {
  assert.ok(!/pm\s+disable-user/i.test(script), `${label} must NEVER run pm disable-user on factory OEM packages`);
  assert.ok(script.includes('com.autochips.bluetooth') && script.includes('com.hcn.autoradio') && script.includes('com.zjinnova.zlink'),
    `${label} must explicitly protect real AC8227L OEM packages`);
  assert.ok(script.includes('android.permission.READ_PHONE_STATE') && script.includes('android.permission.ANSWER_PHONE_CALLS'),
    `${label} must grant hands-free phone permissions`);
  assert.ok(!script.includes('v1.1.0'), `${label} must no longer carry stale v1.1.0 branding`);
}

// 5. Runtime VM test: map tile cache readout, selective cleanup, and optimizer report with cacheFreedKb
const scriptMatches = [...html.matchAll(/<script>([\s\S]*?)<\/script>/g)];
const mainJs = scriptMatches[scriptMatches.length - 1][1];

function makeClassList(initial = []) {
  const s = new Set(initial);
  return {
    add(...c) { c.forEach(x => s.add(x)); },
    remove(...c) { c.forEach(x => s.delete(x)); },
    toggle(c, force) {
      if (typeof force === 'boolean') { force ? s.add(c) : s.delete(c); return force; }
      if (s.has(c)) { s.delete(c); return false; }
      s.add(c); return true;
    },
    contains(c) { return s.has(c); },
    toString() { return [...s].join(' '); }
  };
}
const els = new Map();
function makeEl(id) {
  if (id && els.has(id)) return els.get(id);
  const el = {
    id: id || '',
    className: '',
    classList: makeClassList(id === 'profile-selector-overlay' ? ['hidden'] : []),
    style: { setProperty(k, v) { this[k] = v; }, removeProperty(k) { delete this[k]; } },
    dataset: {},
    attrs: {},
    textContent: '',
    innerHTML: '',
    value: '',
    checked: false,
    children: [],
    setAttribute(k, v) { this.attrs[k] = String(v); },
    getAttribute(k) { return this.attrs[k] ?? null; },
    removeAttribute(k) { delete this.attrs[k]; },
    addEventListener() {},
    removeEventListener() {},
    appendChild(c) { this.children.push(c); return c; },
    remove() {},
    querySelector() { return makeEl(''); },
    querySelectorAll() { return []; },
    closest() { return null; },
    focus() {},
    blur() {},
    getBoundingClientRect() { return { left: 0, top: 0, width: 300, height: 40, right: 300, bottom: 40 }; },
    getContext() { return null; }
  };
  if (id) els.set(id, el);
  return el;
}

let mapStatsCalls = 0;
let mapClearCalls = 0;
let tileCacheMb = 24.6;
let tileCacheCount = 1320;
const store = new Map();
const sandbox = {
  console, Math, Date, JSON, Number, String, Boolean, Array, Object, RegExp, Error, Promise, Map, Set,
  parseInt, parseFloat, isNaN, isFinite, encodeURIComponent, decodeURIComponent,
  setTimeout: () => 1,
  clearTimeout: () => {},
  setInterval: () => 1,
  clearInterval: () => {},
  requestAnimationFrame: () => 1,
  cancelAnimationFrame: () => {},
  localStorage: {
    getItem(k) { return store.has(k) ? store.get(k) : null; },
    setItem(k, v) { store.set(k, String(v)); },
    removeItem(k) { store.delete(k); },
    clear() { store.clear(); },
    key(i) { return [...store.keys()][i] ?? null; },
    get length() { return store.size; }
  },
  innerWidth: 1024,
  innerHeight: 600,
  devicePixelRatio: 1,
  addEventListener() {},
  removeEventListener() {},
  matchMedia: () => ({ matches: false, addListener() {}, removeListener() {} }),
  navigator: { userAgent: 'Mozilla/5.0 Chrome/61.0.3163.98 JoyOS/1.1.17', onLine: true, platform: 'Linux armv7l' },
  location: { href: 'file:///android_asset/www/index.html', reload() {} },
  document: {
    documentElement: makeEl('html'),
    body: makeEl('body'),
    head: makeEl('head'),
    getElementById: (id) => makeEl(id),
    querySelector: () => makeEl(''),
    querySelectorAll: () => [],
    createElement: (tag) => Object.assign(makeEl(''), { tagName: tag.toUpperCase() }),
    addEventListener() {},
    removeEventListener() {}
  },
  Audio: function () { return { addEventListener() {}, pause() {}, play() { return Promise.resolve(); }, removeAttribute() {}, src: '', paused: true }; },
  Image: function () { return {}; },
  fetch: () => Promise.resolve({ ok: true, json: () => Promise.resolve({}) }),
  AndroidBridge: {
    getAppVersion: () => '1.1.17',
    getMasterVolume: () => 15,
    getWifiStatus: () => JSON.stringify({ enabled: true, connected: true, ssid: 'JF5RCHO', ip: '192.168.43.100' }),
    getBluetoothStatus: () => JSON.stringify({ enabled: true, connected: true, phoneConnected: true, device: 'JF5RCHO' }),
    getBluetoothBondedDevices: () => '[]',
    getCallStatus: () => JSON.stringify({ active: false, state: 'idle' }),
    getBatteryStatus: () => JSON.stringify({ voltage: '14.1' }),
    getCpuTemperature: () => 52,
    getSystemRamInfo: () => JSON.stringify({ usedGb: '0,95', totalGb: '2,0', availMb: 1075 }),
    getStorageStats: () => JSON.stringify({ mounted: true, freeGb: '24,1', totalGb: '32,0', usedPercent: 25 }),
    getMapTileCacheStats: () => {
      mapStatsCalls++;
      return JSON.stringify({ ok: true, bytes: Math.round(tileCacheMb * 1024 * 1024), mb: tileCacheMb, tileCount: tileCacheCount, maxMb: 150, ramTiles: 12 });
    },
    clearMapTileCache: () => {
      mapClearCalls++;
      const freedMb = tileCacheMb;
      const freedKb = Math.round(freedMb * 1024);
      tileCacheMb = 0;
      tileCacheCount = 0;
      return JSON.stringify({ ok: true, freedBytes: freedKb * 1024, freedKb, freedMb, deletedFiles: 1320 });
    },
    getInstalledApps: () => '[]',
    getBtMusicMetadata: () => '{}'
  }
};
sandbox.window = sandbox;
sandbox.self = sandbox;
sandbox.globalThis = sandbox;
vm.createContext(sandbox);
vm.runInContext(mainJs, sandbox);

// 5a. Map tile cache readout updates info_hw item cleanly
vm.runInContext('refreshMapTileCacheReadout();', sandbox);
assert.ok(mapStatsCalls >= 1, 'refreshMapTileCacheReadout must query AndroidBridge.getMapTileCacheStats()');
const cacheItemVal = vm.runInContext("ajData.find(c => c.id === 'info_hw').it.find(i => i.l === 'Caché de mapas offline').v", sandbox);
assert.equal(cacheItemVal, '24,6 MB / 150 MB (1320 tiles)', 'Map tile cache info row must render formatted MB / 150 MB + tile count');

// 5b. Map tile selective cleanup item exists in info_hw
const hasClearMapAct = vm.runInContext("!!ajData.find(c => c.id === 'info_hw').it.find(i => i.l === 'Limpiar caché de mapas')", sandbox);
assert.equal(hasClearMapAct, true, 'Settings info_hw must include selective Limpiar caché de mapas action');

// 5c. Optimizer report with cacheFreedKb refreshes map tile readout and enqueues honest summary
const callsBeforeReport = mapStatsCalls;
vm.runInContext("window.onHardwareOptimizationComplete({ isRooted: false, ramFreedMb: 42, cacheFreedKb: 512, summary: 'Optimización segura completada: Servicios OEM/BT/Radio protegidos.' });", sandbox);
assert.ok(mapStatsCalls > callsBeforeReport, 'onHardwareOptimizationComplete must refresh map tile cache readout');
const lastNotifTag = vm.runInContext('notifQueue[0] ? notifQueue[0].tag : ""', sandbox);
assert.ok(lastNotifTag.includes('Caché podado: 512 KB') && lastNotifTag.includes('RAM liberada: 42 MB'),
  `Optimizer notification must include both RAM freed and cacheFreedKb (got: ${lastNotifTag})`);

console.log('ALL V1.1.17 STABILITY HARDENING TESTS PASSED (100%)!');

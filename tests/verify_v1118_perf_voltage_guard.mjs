import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const html = fs.readFileSync('joy_os_v1_production.html', 'utf8');
const assetHtml = fs.readFileSync('app/src/main/assets/www/index.html', 'utf8');
const gradle = fs.readFileSync('app/build.gradle.kts', 'utf8');
const otaKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/OtaUpdateManager.kt', 'utf8');
const mainKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/MainActivity.kt', 'utf8');
const bridgeKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/bridge/AndroidBridge.kt', 'utf8');

// 0. Byte-identical HTML mirror & 6-file version sync (>= v1.1.18 / code 31)
assert.equal(html, assetHtml, 'joy_os_v1_production.html and assets/www/index.html must be byte-identical');
const vcMatch = gradle.match(/versionCode\s*=\s*(\d+)/);
const vnMatch = gradle.match(/versionName\s*=\s*"([^"]+)"/);
assert.ok(vcMatch && Number(vcMatch[1]) >= 31, 'Gradle versionCode must be >= 31');
const ver = vnMatch ? vnMatch[1] : '';
assert.ok(ver && html.includes(`JOYOS_PROD_VER=${ver}`) && html.includes(`const JOYOS_VERSION = '${ver}';`), 'HTML version must match Gradle');
assert.ok(otaKt.includes(`JoyOS-Automotive-Launcher/${ver}`), 'OtaUpdateManager UA must match Gradle');
assert.ok(mainKt.includes(`JoyOS/${ver}`), 'MainActivity UA must match Gradle');
assert.ok(bridgeKt.includes(`?: "${ver}"`), 'AndroidBridge fallback version must match Gradle');

// 1. Pillar 5 (Kotlin + HTML): Smart background / screensaver polling pause WITHOUT tearing down telemetry
assert.ok(mainKt.includes('window.onJoyUiVisibilityChanged(true)'), 'MainActivity.onResume() must notify JS visibility true');
assert.ok(mainKt.includes('window.onJoyUiVisibilityChanged(false)'), 'MainActivity.onPause() must notify JS visibility false');
const onPauseMatch = mainKt.match(/override fun onPause\(\)\s*\{([\s\S]*?)\n    \}/);
assert.ok(onPauseMatch, 'MainActivity must define onPause()');
assert.ok(
  !onPauseMatch[1].includes('obdManager.stop()') &&
  !onPauseMatch[1].includes('gpsManager.stopTracking()') &&
  !onPauseMatch[1].includes('tpmsReceiver.unregister()'),
  'onPause() must NEVER stop OBD2, GPS, or TPMS telemetry'
);
assert.ok(html.includes('html.joy-bg-paused *') && html.includes('html.joy-screensaver-active .view *'),
  'CSS must pause decorative animations while backgrounded or in screensaver');

// 2. Pillar 6: AC8227L GPU Lite CSS rules (Chrome 61 safe)
assert.ok(html.includes('html.perf-lite .glass') && html.includes('backdrop-filter: none !important;'),
  'CSS must define perf-lite GPU Lite overrides disabling backdrop-filter');
assert.ok(html.includes('Modo Fluidez AC8227L (GPU Lite)'),
  'Settings must include reversible Modo Fluidez AC8227L (GPU Lite) toggle');

// 3. Pillar 8: Alternator & Battery Guard declaration
assert.ok(html.includes('function evaluateAlternatorBatteryGuard('),
  'HTML must define evaluateAlternatorBatteryGuard()');
assert.ok(html.includes('Guardián de alternador y batería'),
  'Settings Vehículo must include Guardián de alternador y batería toggle');

// 4. Runtime VM Verification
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

let wifiCalls = 0;
let ramCalls = 0;
const store = new Map();
const fakeDoc = {
  hidden: false,
  documentElement: makeEl('html'),
  body: makeEl('body'),
  head: makeEl('head'),
  getElementById: (id) => makeEl(id),
  querySelector: () => makeEl(''),
  querySelectorAll: () => [],
  createElement: (tag) => Object.assign(makeEl(''), { tagName: tag.toUpperCase() }),
  addEventListener() {},
  removeEventListener() {}
};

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
  navigator: { userAgent: 'Mozilla/5.0 Chrome/61.0.3163.98 JoyOS/1.1.18', onLine: true, platform: 'Linux armv7l' },
  location: { href: 'file:///android_asset/www/index.html', reload() {} },
  document: fakeDoc,
  Audio: function () { return { addEventListener() {}, pause() {}, play() { return Promise.resolve(); }, removeAttribute() {}, src: '', paused: true }; },
  Image: function () { return {}; },
  fetch: () => Promise.resolve({ ok: true, json: () => Promise.resolve({}) }),
  AndroidBridge: {
    getAppVersion: () => '1.1.18',
    getMasterVolume: () => 15,
    getWifiStatus: () => {
      wifiCalls++;
      return JSON.stringify({ enabled: true, connected: true, ssid: 'JF5RCHO', ip: '192.168.43.100' });
    },
    getBluetoothStatus: () => JSON.stringify({ enabled: true, connected: true, phoneConnected: true, device: 'JF5RCHO' }),
    getBluetoothBondedDevices: () => '[]',
    getCallStatus: () => JSON.stringify({ active: false, state: 'idle' }),
    getBatteryStatus: () => JSON.stringify({ voltage: '14.1' }),
    getCpuTemperature: () => 50,
    getSystemRamInfo: () => {
      ramCalls++;
      return JSON.stringify({ usedGb: '0,92', totalGb: '2,0', availMb: 1100 });
    },
    getStorageStats: () => JSON.stringify({ mounted: true, freeGb: '24,1', totalGb: '32,0', usedPercent: 25 }),
    getMapTileCacheStats: () => JSON.stringify({ ok: true, bytes: 0, mb: 0, tileCount: 0, maxMb: 150, ramTiles: 0 }),
    getInstalledApps: () => '[]',
    getBtMusicMetadata: () => '{}'
  }
};
sandbox.window = sandbox;
sandbox.self = sandbox;
sandbox.globalThis = sandbox;
vm.createContext(sandbox);
vm.runInContext(mainJs, sandbox);

// 4a. Background visibility pause stops redundant 5s IPC polls and resumes cleanly
const callsAtBoot = wifiCalls;
vm.runInContext('updateHardwareStatus(false);', sandbox);
assert.equal(wifiCalls, callsAtBoot + 1, 'Foreground tick must query hardware status normally');

vm.runInContext('window.onJoyUiVisibilityChanged(false);', sandbox);
assert.equal(fakeDoc.documentElement.classList.contains('joy-bg-paused'), true, 'Backgrounded state must add joy-bg-paused class');
const callsWhenPaused = wifiCalls;
for (let i = 0; i < 5; i++) {
  vm.runInContext('updateHardwareStatus(false);', sandbox);
}
assert.equal(wifiCalls, callsWhenPaused, 'Backgrounded JoyOS must skip 5s synchronous AndroidBridge polling ticks');

vm.runInContext('window.onJoyUiVisibilityChanged(true);', sandbox);
assert.equal(fakeDoc.documentElement.classList.contains('joy-bg-paused'), false, 'Returning to foreground must remove joy-bg-paused');
assert.equal(wifiCalls, callsWhenPaused + 1, 'Returning to foreground must immediately refresh hardware status once');

// 4b. Screensaver throttles polling to 1-in-5 ticks (25s) and skips heavy RAM/storage IPC
vm.runInContext('openScreensaver();', sandbox);
assert.equal(fakeDoc.documentElement.classList.contains('joy-screensaver-active'), true, 'openScreensaver must add joy-screensaver-active');
const wifiBeforeSs = wifiCalls;
const ramBeforeSs = ramCalls;
for (let i = 0; i < 5; i++) {
  vm.runInContext('updateHardwareStatus(false);', sandbox);
}
assert.equal(wifiCalls - wifiBeforeSs, 1, 'Screensaver must run only 1 lightweight hardware poll per 5 ticks (25s)');
assert.equal(ramCalls, ramBeforeSs, 'Screensaver must skip heavy RAM/CPU/storage polls');
vm.runInContext('closeScreensaver();', sandbox);
assert.equal(fakeDoc.documentElement.classList.contains('joy-screensaver-active'), false, 'closeScreensaver must clear joy-screensaver-active');
assert.ok(wifiCalls > wifiBeforeSs + 1, 'closeScreensaver must trigger immediate status refresh');

// 4c. GPU Lite AC8227L toggle applies classes and persists across reloads
assert.equal(vm.runInContext('state.perfLiteMode', sandbox), false, 'perfLiteMode must default to false (opt-in)');
assert.equal(fakeDoc.documentElement.classList.contains('perf-lite'), false, 'perf-lite class must be OFF by default');
vm.runInContext('state.perfLiteMode = true; applySystemPreferences(); saveMoreSettingsPrefs();', sandbox);
assert.equal(fakeDoc.documentElement.classList.contains('perf-lite'), true, 'Enabling perfLiteMode must add perf-lite to html');
assert.equal(fakeDoc.body.classList.contains('perf-lite'), true, 'Enabling perfLiteMode must add perf-lite to body');
vm.runInContext('state.perfLiteMode = false; loadMoreSettingsPrefs();', sandbox);
assert.equal(vm.runInContext('state.perfLiteMode', sandbox), true, 'loadMoreSettingsPrefs must restore persisted perfLiteMode=true');
assert.equal(fakeDoc.documentElement.classList.contains('perf-lite'), true, 'Restored perfLiteMode must re-apply perf-lite class');

// 4d. Live OBD2 Alternator & Battery Guard (GM RVC calibrated: debounce, alerts, visual badges, hysteresis, toggle)
const t0 = 1_700_000_000_000;
vm.runInContext('state.obdConnected = true; state.voltageGuardEnabled = true; state.rpm = 1800; state.voltage = 12.7; state.tab = "cockpit";', sandbox);
// Normal GM RVC Eco cruising (12.5V–13.3V) must NEVER alert!
assert.equal(vm.runInContext(`evaluateAlternatorBatteryGuard(${t0})`, sandbox), '', 'GM RVC Eco 12.7V must NOT alert');
assert.equal(vm.runInContext(`evaluateAlternatorBatteryGuard(${t0 + 60000})`, sandbox), '', 'Sustained GM RVC Eco 12.7V must remain silent');
vm.runInContext('updateCockpitProTelemetryUI();', sandbox);
assert.equal(els.get('ck-fs-batt-state').textContent, 'RVC Eco', 'GM RVC Eco 12.7V while running must show RVC Eco badge');

// Real alternator failure: <12.2V sustained >=35s
vm.runInContext('state.voltage = 11.9;', sandbox);
assert.equal(vm.runInContext(`evaluateAlternatorBatteryGuard(${t0 + 70000})`, sandbox), '', 'Initial low-voltage tick must start 35s debounce');
assert.equal(vm.runInContext(`evaluateAlternatorBatteryGuard(${t0 + 95000})`, sandbox), '', '25s dip (<35s) must NOT trigger alternator alert');
assert.equal(vm.runInContext(`evaluateAlternatorBatteryGuard(${t0 + 106000})`, sandbox), 'alt_low', 'Sustained <12.2V while running (>=35s) must trigger alt_low');
vm.runInContext('renderFastTelemetryTick(); updateCockpitProTelemetryUI();', sandbox);
assert.ok(els.get('home-batt-text').className.includes('text-rose-400'), 'alt_low must tint Home battery readout rose');
assert.equal(els.get('ck-fs-batt-state').textContent, 'Alt. FALLO!', 'alt_low must show Alt. FALLO! in Cockpit');
const altLowNotif = vm.runInContext('notifQueue.find(n => n.dedupKey === "obd_voltage_guard")', sandbox);
assert.ok(altLowNotif && altLowNotif.title.includes('Alerta Alternador'), 'alt_low must enqueue Alerta Alternador notification');

// Healthy recovery clears alert
vm.runInContext('state.voltage = 14.1;', sandbox);
assert.equal(vm.runInContext(`evaluateAlternatorBatteryGuard(${t0 + 115000})`, sandbox), '', 'Healthy 14.1V must clear alt_low immediately');
vm.runInContext('renderFastTelemetryTick(); updateCockpitProTelemetryUI();', sandbox);
assert.equal(els.get('ck-fs-batt-state').textContent, 'Alt. OK', 'Healthy 14.1V must restore Alt. OK badge');

// Overvoltage >15.2V sustained >=15s -> alt_high
vm.runInContext('state.rpm = 2400; state.voltage = 15.5;', sandbox);
assert.equal(vm.runInContext(`evaluateAlternatorBatteryGuard(${t0 + 800000})`, sandbox), '', 'Initial overvoltage tick starts 15s debounce');
assert.equal(vm.runInContext(`evaluateAlternatorBatteryGuard(${t0 + 816000})`, sandbox), 'alt_high', 'Sustained >15.2V (>=15s) must trigger alt_high');
vm.runInContext('updateCockpitProTelemetryUI();', sandbox);
assert.equal(els.get('ck-fs-batt-state').textContent, 'Sobretensión!', 'alt_high must show Sobretensión! in Cockpit');

// Low battery KOEO (engine off, <11.7V sustained >=15s) -> batt_low
vm.runInContext('state.rpm = 0; state.voltage = 11.4;', sandbox);
assert.equal(vm.runInContext(`evaluateAlternatorBatteryGuard(${t0 + 1500000})`, sandbox), '', 'Transition to engine-off clears running alert and starts 15s batt_low debounce');
assert.equal(vm.runInContext(`evaluateAlternatorBatteryGuard(${t0 + 1516000})`, sandbox), 'batt_low', 'Sustained <11.7V KOEO (>=15s) must trigger batt_low');
vm.runInContext('renderFastTelemetryTick(); updateCockpitProTelemetryUI();', sandbox);
assert.ok(els.get('home-batt-text').className.includes('text-amber-400'), 'batt_low must tint Home battery readout amber');
assert.equal(els.get('ck-fs-batt-state').textContent, 'Bat. Baja!', 'batt_low must show Bat. Baja! in Cockpit');

// Disabling guard clears active voltageAlert cleanly
vm.runInContext('state.voltageGuardEnabled = false;', sandbox);
assert.equal(vm.runInContext(`evaluateAlternatorBatteryGuard(${t0 + 1525000})`, sandbox), '', 'Disabling voltageGuardEnabled must immediately clear voltageAlert');

console.log('ALL V1.1.18 PERF, GPU LITE & ALTERNATOR GUARD TESTS PASSED (100%)!');

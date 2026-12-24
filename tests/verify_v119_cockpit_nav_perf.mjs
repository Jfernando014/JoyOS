import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const html = fs.readFileSync('joy_os_v1_production.html', 'utf8');
const assetHtml = fs.readFileSync('app/src/main/assets/www/index.html', 'utf8');
const gradle = fs.readFileSync('app/build.gradle.kts', 'utf8');
const obdKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/ObdBleManager.kt', 'utf8');
const mainKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/MainActivity.kt', 'utf8');
const bridgeKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/bridge/AndroidBridge.kt', 'utf8');

// 1. Version & asset sync
assert.equal(html, assetHtml, 'joy_os_v1_production.html and index.html must be byte-identical');
const vcMatch = gradle.match(/versionCode\s*=\s*(\d+)/);
const vnMatch = gradle.match(/versionName\s*=\s*"([^"]+)"/);
assert.ok(vcMatch && Number(vcMatch[1]) >= 22, 'Gradle versionCode must be >= 22');
assert.ok(vnMatch && html.includes(`JOYOS_PROD_VER=${vnMatch[1]}`) && html.includes(`const JOYOS_VERSION = '${vnMatch[1]}';`),
  'HTML version must match Gradle versionName');

// 2. Kotlin contracts for extended ECU telemetry, Check Engine DTC scanner & native profile BT persistence
assert.ok(obdKt.includes('parseDtcResponse') && obdKt.includes('requestDtcScan') && obdKt.includes('requestClearDtcs'),
  'ObdBleManager must support Check Engine DTC scan (Mode 03/07) and clear (Mode 04)');
assert.ok(obdKt.includes('sendCmd("0111")') && obdKt.includes('sendCmd("010B")') && obdKt.includes('sendCmd("010E")') && obdKt.includes('sendCmd("0106")') && obdKt.includes('sendCmd("012F")'),
  'ObdBleManager must poll Throttle, MAP, Timing, STFT, and Fuel Level PIDs');
assert.ok(bridgeKt.includes('fun saveProfileBluetooth(') && bridgeKt.includes('fun getProfileBluetoothMap(): String') &&
  bridgeKt.includes('fun scanObdDtcsAsync(): Boolean') && bridgeKt.includes('fun clearObdDtcsAsync(): Boolean'),
  'AndroidBridge must expose native profile BT persistence and DTC scanner bridges');
assert.ok(mainKt.includes('onProfileBtSwitchResult') && mainKt.includes('onObdDtcScanResult') && mainKt.includes('setPriority'),
  'MainActivity must wire profile BT switch priority/feedback and DTC callbacks');

// 3. Runtime VM verification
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
let ajListInnerWrites = 0;
function makeEl(id) {
  if (id && els.has(id)) return els.get(id);
  let _inner = '';
  const el = {
    id: id || '',
    className: '',
    classList: makeClassList(id === 'profile-selector-overlay' ? ['hidden'] : (id === 'map-dest-picker-overlay' ? ['is-hidden'] : [])),
    style: { setProperty(k, v) { this[k] = v; }, removeProperty(k) { delete this[k]; } },
    dataset: {},
    attrs: {},
    textContent: '',
    get innerHTML() { return _inner; },
    set innerHTML(v) {
      if (id === 'aj-list') ajListInnerWrites++;
      _inner = String(v);
    },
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

const scheduledTimers = [];
let inspectCalls = 0;
let zlinkCalls = 0;
const savedNativeProfileBt = {};
let dtcScanCalls = 0;
const polylineLatLngUpdates = [];

const mockLeaflet = {
  map() {
    return { setView() { return this; }, on() { return this; }, invalidateSize() {}, setMaxZoom() {}, getZoom() { return 15; }, setZoom() {}, getCenter() { return { lat: 2.4448, lng: -76.6147 }; }, panTo() {}, stop() {}, removeLayer() {}, fitBounds() {}, remove() {} };
  },
  GridLayer: { extend(proto) { return function () { return Object.assign({ addTo() { return this; }, redraw() {} }, proto); }; } },
  tileLayer() { return { addTo() { return this; }, on() { return this; } }; },
  divIcon(o) { return o; },
  marker() { return { addTo() { return this; }, setLatLng() {} }; },
  latLngBounds(pts) { return { pts }; },
  polyline(latlngs, opts) {
    return {
      addTo() { return this; },
      setStyle() {},
      setLatLngs(next) { polylineLatLngUpdates.push(next); }
    };
  }
};

const store = new Map();
const sandbox = {
  console, Math, Date, JSON, Number, String, Boolean, Array, Object, RegExp, Error, Promise, Map, Set,
  parseInt, parseFloat, isNaN, isFinite, encodeURIComponent, decodeURIComponent,
  setTimeout: (fn, ms) => { scheduledTimers.push({ fn, ms }); return scheduledTimers.length; },
  clearTimeout: () => {},
  setInterval: () => 1,
  clearInterval: () => {},
  requestAnimationFrame: () => 1,
  cancelAnimationFrame: () => {},
  navigator: { onLine: true, userAgent: 'JoyOS/1.1.9' },
  L: mockLeaflet,
  localStorage: {
    getItem: k => (store.has(k) ? store.get(k) : null),
    setItem: (k, v) => store.set(k, String(v)),
    removeItem: k => store.delete(k)
  },
  document: {
    documentElement: makeEl('html'),
    body: makeEl('body'),
    activeElement: null,
    getElementById: id => makeEl(id),
    querySelector: () => makeEl(''),
    querySelectorAll: () => [],
    createElement: () => makeEl(''),
    addEventListener() {},
    removeEventListener() {}
  },
  Audio: class { constructor() { this.paused = true; this.src = ''; } pause() {} play() { return Promise.resolve(); } removeAttribute() {} addEventListener() {} },
  Image: class {},
  AndroidBridge: {
    getAppVersion: () => '1.1.9',
    getEffectiveInstalledVersion: () => '1.1.9',
    getMasterVolume: () => 50,
    getBtMusicMetadata: () => '{}',
    getDeviceMusicFiles: () => '[]',
    getInstalledApps: () => '[]',
    getBluetoothBondedDevices: () => JSON.stringify([
      { name: 'JF5RCHO', address: 'AA:BB:CC:11:22:33', connected: true, type: 'phone' },
      { name: 'S23 Ultra', address: 'AA:BB:CC:44:55:66', connected: false, type: 'phone' }
    ]),
    getBluetoothTelemetry: () => JSON.stringify({ enabled: true, connected: true, phoneConnected: true, device: 'JF5RCHO', deviceAddress: 'AA:BB:CC:11:22:33' }),
    getWifiStatus: () => '{}',
    getBatteryStatus: () => '{"voltage":"14.2"}',
    getCpuTemperature: () => 54,
    getSystemRamInfo: () => '{"usedGb":"1.1","totalGb":"2.0","availMb":"850"}',
    getStorageStats: () => '{"mounted":true,"freeGb":"18.2","totalGb":"32.0","usedPercent":43}',
    getSystemPermissionsStatus: () => '{}',
    getGpsLocation: () => '{}',
    getCallStatus: () => '{"active":false,"state":"idle"}',
    isOtaAutoCheckEnabled: () => false,
    isZlinkInstalled: () => { zlinkCalls++; return true; },
    inspectOemHardware: () => { inspectCalls++; return '{"oemPackages":[]}'; },
    saveProfileBluetooth: (id, addr, name) => { savedNativeProfileBt[id] = { address: addr, name }; return true; },
    getProfileBluetoothMap: () => JSON.stringify({ fernando: { address: 'AA:BB:CC:11:22:33', name: 'JF5RCHO' } }),
    scanObdDtcsAsync: () => { dtcScanCalls++; return true; },
    clearObdDtcsAsync: () => true
  }
};
sandbox.window = sandbox;
sandbox.self = sandbox;
sandbox.window.addEventListener = () => {};

vm.createContext(sandbox);
vm.runInContext(mainJs, sandbox, { filename: 'joy_os_v1_production.html' });
const refs = () => vm.runInContext('({ state, profiles, navState, btDevices })', sandbox);

// === TEST 1: Authoritative OBD2 ECU speed NEVER gets overwritten by GPS 0 km/h ===
sandbox.window.onTelemetryUpdate({
  obdConnected: true,
  obdTransport: 'ble-gatt',
  obdDevice: 'IOS-Vlink',
  obdSpeed: 42,
  obdFreshSpeed: true,
  rpm: 2150,
  coolantTemp: 89,
  voltage: 14.2,
  throttlePct: 28,
  loadPct: 41,
  mapKpa: 54,
  intakeTempC: 34,
  timingDeg: 16.5,
  stftPct: -1.6,
  fuelLevelPct: 68,
  milOn: false,
  dtcCount: 0
});
assert.equal(refs().state.speed, 42, 'OBD2 speed must set state.speed to 42');
// Now GPS fires 0 km/h (indoor/tunnel/low-fix) -> MUST NOT wipe speed to 0!
sandbox.window.onTelemetryUpdate({ speed: 0, tripKm: 1.4 });
assert.equal(refs().state.speed, 42, 'GPS 0 km/h must NOT overwrite live OBD2 speed 42 km/h');
sandbox.window.onGpsUpdate({ speed: 0, lat: 2.4448, lon: -76.6147, hasFix: false });
assert.equal(makeEl('map-speed-val').textContent, '42', 'Map speed badge must keep OBD2 42 km/h when GPS reports 0');

// === TEST 2: Real Chevrolet Joy 5-speed manual gear ratio (RPM / km/h) ===
// 42 km/h @ 2150 rpm => ratio ~51.2 => 3rd gear (after 2 debounce ticks)
sandbox.window.onTelemetryUpdate({ obdConnected: true, obdSpeed: 42, obdFreshSpeed: true, rpm: 2150 });
assert.equal(refs().state.gear, 3, '2150 rpm at 42 km/h (ratio 51.2) must resolve to 3rd gear');
// 80 km/h @ 2500 rpm => ratio 31.25 => 5th gear
sandbox.window.onTelemetryUpdate({ obdConnected: true, obdSpeed: 80, obdFreshSpeed: true, rpm: 2500 });
sandbox.window.onTelemetryUpdate({ obdConnected: true, obdSpeed: 80, obdFreshSpeed: true, rpm: 2500 });
assert.equal(refs().state.gear, 5, '2500 rpm at 80 km/h (ratio 31.25) must resolve to 5th gear');
// Stopped (0 km/h @ 800 rpm) => Neutral 'N'
sandbox.window.onTelemetryUpdate({ obdConnected: true, obdSpeed: 0, obdFreshSpeed: true, rpm: 800 });
assert.equal(refs().state.gear, 'N', 'Stopped at 0 km/h must display Neutral N');

// === TEST 3: Cockpit Pro ECU widgets & Check Engine DTC Scanner ===
refs().state.tab = 'cockpit';
sandbox.updateCockpitProTelemetryUI();
assert.equal(makeEl('ck-fs-thr-val').textContent, '28 %', 'Cockpit Pro must render live Throttle %');
assert.equal(makeEl('ck-fs-load-val').textContent, '41 %', 'Cockpit Pro must render live Engine Load %');
assert.equal(makeEl('ck-fs-map').textContent, '54 kPa', 'Cockpit Pro must render Intake MAP kPa');
assert.equal(makeEl('ck-fs-fuel').textContent, '68%', 'Cockpit Pro must render Fuel Level %');
assert.equal(makeEl('ck-fs-batt-state').textContent, 'Alt. OK', '14.2V must show Alt. OK status');

sandbox.runObdDtcScan();
assert.equal(dtcScanCalls, 1, 'runObdDtcScan must invoke AndroidBridge.scanObdDtcsAsync()');
sandbox.window.onObdDtcScanResult({
  ok: true,
  milOn: true,
  dtcCount: 1,
  stored: [{ code: 'P0420', desc: 'Eficiencia catalizador por debajo del umbral (Banco 1)' }],
  pending: []
});
assert.ok(makeEl('obd-dtc-results-box').innerHTML.includes('P0420'), 'DTC modal must display decoded fault code');
assert.ok(makeEl('ck-fs-mil-badge').textContent.includes('1 falla'), 'Cockpit MIL badge must reflect active DTC');

// === TEST 4: Native Profile BT persistence survives reload ===
assert.equal(refs().profiles[0].btDeviceAddress, 'AA:BB:CC:11:22:33', 'Profile 0 must hydrate pinned phone MAC from native SharedPreferences');
sandbox.ensureNativeBtBondedLoaded();
sandbox.toggleProfileDefaultBtDevice(1); // Pin S23 Ultra
assert.equal(savedNativeProfileBt['fernando'].address, 'AA:BB:CC:44:55:66', 'Pinning phone base must commit to AndroidBridge.saveProfileBluetooth()');

// === TEST 5: Settings 5s polling does NOT call inspectOemHardware or rebuild #aj-list innerHTML ===
refs().state.tab = 'settings';
refs().state.settingsSubView = 'more';
inspectCalls = 0;
zlinkCalls = 0;
ajListInnerWrites = 0;
sandbox.updateHardwareStatus(true);
assert.equal(ajListInnerWrites, 0, 'updateHardwareStatus in Settings must patch in-place and NEVER destroy #aj-list innerHTML');
assert.equal(zlinkCalls, 0, 'isZlinkInstalled must stay cached (0 redundant PackageManager scans)');
assert.equal(inspectCalls, 0, 'inspectOemHardware must NOT run synchronously on non-info_hw periodic ticks');

// === TEST 6: Google Maps nav live trimming + automatic arrival cleanup ===
sandbox.initJoyMap();
refs().navState.activeDest = { name: 'Parque Caldas', lat: 2.4419, lon: -76.6063 };
refs().navState.routeCoords = [[2.4448, -76.6147], [2.4435, -76.6120], [2.4425, -76.6090], [2.4419, -76.6063]];
refs().navState.routeSteps = [
  { type: 'depart', text: 'Inicia ruta', dir: 'straight', distM: 100, lat: 2.4448, lon: -76.6147 },
  { type: 'turn', text: 'Gira a la derecha en Calle 5', dir: 'right', distM: 320, lat: 2.4435, lon: -76.6120 },
  { type: 'turn', text: 'Gira a la izquierda en Cra 6', dir: 'left', distM: 280, lat: 2.4425, lon: -76.6090 },
  { type: 'arrive', text: 'Has llegado a tu destino', dir: 'arrive', distM: 0, lat: 2.4419, lon: -76.6063 }
];
refs().navState.usingOfflineFallback = false;
refs().navState.totalDistM = 1200;
refs().navState.totalDurS = 180;
sandbox.drawRouteOnJoyMap(refs().navState.routeCoords, false);

// Move mid-route (within 25m of vertex 1 -> trims consumed road behind car & previews following turn)
sandbox.syncNavTelemetryToHUD(2.4436, -76.6122);
assert.ok(makeEl('map-next-turn-preview').textContent.includes('Luego:'), 'Google Maps HUD must show next maneuver preview');
assert.ok(makeEl('map-gnav-sub').textContent.includes('Llegada'), 'Bottom Google Maps ETA bar must display arrival clock');
assert.ok(polylineLatLngUpdates.length >= 1, 'Active route polyline must trim consumed road behind car');

// Arrive (<45m from destination) -> schedules automatic route cleanup timer (~8s)
scheduledTimers.length = 0;
sandbox.syncNavTelemetryToHUD(2.44192, -76.60632);
const arrivalTimer = scheduledTimers.find(t => t.ms === 8000);
assert.ok(arrivalTimer, 'Arriving at destination must schedule automatic 8s route clear timer');
arrivalTimer.fn();
assert.equal(refs().navState.activeDest, null, 'Auto-clear arrival timer must clean up activeDest automatically');

console.log('ALL_V119_COCKPIT_NAV_PERF_TESTS_PASSED');

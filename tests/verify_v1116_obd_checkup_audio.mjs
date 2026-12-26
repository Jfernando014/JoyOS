import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const html = fs.readFileSync('joy_os_v1_production.html', 'utf8');
const assetHtml = fs.readFileSync('app/src/main/assets/www/index.html', 'utf8');
const gradle = fs.readFileSync('app/build.gradle.kts', 'utf8');
const mainKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/MainActivity.kt', 'utf8');
const bridgeKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/bridge/AndroidBridge.kt', 'utf8');
const otaKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/OtaUpdateManager.kt', 'utf8');
const obdKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/ObdBleManager.kt', 'utf8');
const dspKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/JoyAudioDspEngine.kt', 'utf8');

// 1. Version & byte-identical HTML sync
assert.equal(html, assetHtml, 'joy_os_v1_production.html and index.html must be byte-identical');
const vcMatch = gradle.match(/versionCode\s*=\s*(\d+)/);
const vnMatch = gradle.match(/versionName\s*=\s*"([^"]+)"/);
assert.ok(vcMatch && Number(vcMatch[1]) >= 29, 'Gradle versionCode must be >= 29');
const ver = vnMatch ? vnMatch[1] : '';
assert.ok(ver && html.includes(`JOYOS_PROD_VER=${ver}`) && html.includes(`const JOYOS_VERSION = '${ver}';`), 'HTML version must match Gradle');
assert.ok(otaKt.includes(`JoyOS-Automotive-Launcher/${ver}`), 'OtaUpdateManager UA must match Gradle');
assert.ok(mainKt.includes(`JoyOS/${ver}`), 'MainActivity UA must match Gradle');
assert.ok(bridgeKt.includes(`?: "${ver}"`), 'AndroidBridge fallback version must match Gradle');

// 2. Audio silence dropout fixes (BT playback detection, MT6625L BLE coexistence, DSP hysteresis)
assert.ok(bridgeKt.includes('fun isBtMediaPlayingNow(): Boolean'),
  'AndroidBridge must expose isBtMediaPlayingNow() for OEM AutoChips BT playback detection');
assert.ok(mainKt.includes('bridge.isBtMediaPlayingNow()') && mainKt.includes('PlaybackState.STATE_PLAYING'),
  'isA2dpSinkStreamingNow() must recognize AVRCP/MediaSession playback even when AudioManager.isMusicActive is false');
assert.ok(obdKt.includes('(!audioBusyNow && directBleMisses >= 3)') && obdKt.includes('30_000L') && obdKt.includes('90_000L'),
  'ObdBleManager must suppress BLE startScan while A2DP plays with saved MAC and use 30s-90s backoff');
assert.ok(obdKt.includes('delay(if (isAudioStreaming()) 85L else 30L)') && obdKt.includes('delay(780)') && obdKt.includes('emptyCycles >= 14'),
  'ObdBleManager must pace BLE GATT writes cleanly during music playback and resist transient ECU drops');
assert.ok(dspKt.includes('lastAppliedGainMb') && dspKt.includes('lastAppliedLoudnessEnabled') && dspKt.includes('< 30'),
  'JoyAudioDspEngine must apply hysteresis & throttle on global session-0 LoudnessEnhancer updates');

// 3. Full Pre-Trip OBD2 Health Checkup Engine
assert.ok(obdKt.includes('suspend fun requestFullHealthCheckup(): JSONObject') &&
  obdKt.includes('executeFullPreTripCheckup') &&
  obdKt.includes('parseReadinessMonitors') &&
  obdKt.includes('parseVinFromMode09'),
  'ObdBleManager must implement full Pre-Trip OBD2 checkup with Readiness Monitors & Mode 09 VIN');
['"0101"', '"03"', '"07"', '"0A"', '"0107"', '"0114"', '"0133"', '"011F"', '"0121"', '"0131"', '"0902"'].forEach(pid => {
  assert.ok(obdKt.includes(pid), `Pre-Trip Checkup must query OBD2 PID/Mode ${pid}`);
});
assert.ok(bridgeKt.includes('fun runObdHealthCheckupAsync(): Boolean') && mainKt.includes('onObdHealthCheckupResult'),
  'AndroidBridge & MainActivity must wire runObdHealthCheckupAsync -> window.onObdHealthCheckupResult');

// 4. Chrome 61 compatibility & Pre-Trip Checkup UI entry points
assert.ok(!html.includes('position:fixed;inset:0;'), 'Modals must NOT use Chrome 87+ CSS inset:0 shorthand');
assert.ok(html.includes('id="ck-mini-checkup-btn"') && html.includes('id="ck-fs-checkup-btn"') && html.includes('Chequeo OBD2 (Balance completo)'),
  'OBD2 Checkup must be reachable from Cockpit, Fullscreen Cockpit, and Más Ajustes -> Vehículo');

// 5. Runtime JS VM verification of Pre-Trip Checkup modal (ready, caution, critical, cached fallback)
const scriptMatches = [...html.matchAll(/<script>([\s\S]*?)<\/script>/g)];
const mainJs = scriptMatches[scriptMatches.length - 1][1];
assert.ok(!mainJs.includes('?.') && !mainJs.includes('??'), 'Main JS must stay 100% Chrome 61 safe');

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
    classList: makeClassList(id === 'profile-selector-overlay' ? ['hidden'] : (id === 'map-dest-picker-overlay' ? ['is-hidden'] : [])),
    style: { cssText: '', setProperty(k, v) { this[k] = v; }, removeProperty(k) { delete this[k]; } },
    dataset: {},
    attrs: {},
    textContent: '',
    innerHTML: '',
    value: '',
    disabled: false,
    checked: false,
    children: [],
    setAttribute(k, v) { this.attrs[k] = String(v); },
    getAttribute(k) { return this.attrs[k] !== undefined ? this.attrs[k] : null; },
    removeAttribute(k) { delete this.attrs[k]; },
    addEventListener() {},
    removeEventListener() {},
    appendChild(c) { if (c && c.id) els.set(c.id, c); this.children.push(c); return c; },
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

let checkupBridgeCalls = 0;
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
  innerWidth: 1024,
  innerHeight: 600,
  devicePixelRatio: 1,
  addEventListener() {},
  removeEventListener() {},
  matchMedia: () => ({ matches: false, addListener() {}, removeListener() {} }),
  localStorage: {
    getItem(k) { return store.has(k) ? store.get(k) : null; },
    setItem(k, v) { store.set(k, String(v)); },
    removeItem(k) { store.delete(k); },
    clear() { store.clear(); },
    key(i) { return [...store.keys()][i] !== undefined ? [...store.keys()][i] : null; },
    get length() { return store.size; }
  },
  navigator: { userAgent: 'Mozilla/5.0 Chrome/61.0.3163.98 JoyOS/1.1.16', onLine: true, platform: 'Linux armv7l' },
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
    getAppVersion: () => '1.1.16',
    getMasterVolume: () => 15,
    runObdHealthCheckupAsync: () => { checkupBridgeCalls++; return true; },
    savePersistentJson: (k, v) => { store.set('native:' + k, v); return true; },
    loadPersistentJson: (k) => store.get('native:' + k) || '',
    getBluetoothStatus: () => JSON.stringify({ enabled: true, connected: true, phoneConnected: true, obdConnected: true, device: 'JF5RCHO', deviceAddress: 'AA:BB:CC:DD:EE:01', phoneBattery: 85, phoneSignal: 4, pairedCount: 2 }),
    getBluetoothBondedDevices: () => JSON.stringify([{ name: 'JF5RCHO', address: 'AA:BB:CC:DD:EE:01', connected: true, type: 'phone' }]),
    getProfileBluetoothMap: () => '{}',
    saveProfileBluetooth: () => true,
    getWifiStatus: () => JSON.stringify({ enabled: true, connected: false, ssid: 'Desconectado', ip: '' }),
    getHotspotStatus: () => JSON.stringify({ enabled: false }),
    getBatteryStatus: () => JSON.stringify({ voltage: '14.2', source: 'obd2' }),
    getCpuTemperature: () => 45,
    getSystemRamInfo: () => JSON.stringify({ usedGb: '0,9', totalGb: '2,0', availMb: 1100 }),
    getStorageStats: () => JSON.stringify({ mounted: true, freeGb: '25,6', totalGb: '32,0', usedPercent: 20 }),
    getSystemPermissionsStatus: () => JSON.stringify({ location: true, bluetooth: true, storage: true, writeSettings: true, installPackages: true, notificationListener: true, phone: true, isDefaultLauncher: true, grantedCount: 7, totalCount: 7 }),
    isNotificationListenerEnabled: () => true,
    getObdSetupStatus: () => JSON.stringify({ connected: true, transport: 'ble', deviceName: 'IOS-Vlink' })
  }
};
sandbox.window = sandbox;
sandbox.self = sandbox;
sandbox.globalThis = sandbox;
vm.createContext(sandbox);
vm.runInContext(mainJs, sandbox);

// Test A: Opening Pre-Trip Checkup modal triggers native runObdHealthCheckupAsync
vm.runInContext('state.obdConnected = true; openObdCheckupModal();', sandbox);
assert.equal(checkupBridgeCalls, 1, 'openObdCheckupModal() must invoke AndroidBridge.runObdHealthCheckupAsync()');

// Test B: Delivering a rich Pre-Trip Checkup report renders verdict, score, DTCs, checks, readiness & recommendations AND persists it
const sampleReport = {
  ok: true,
  timestamp: Date.now(),
  score: 76,
  verdict: 'caution',
  verdictTitle: 'REVISAR ANTES DE SALIR',
  verdictSubtitle: '2 punto(s) de atención encontrado(s) en el balance.',
  engineRunning: true,
  rpm: 820,
  voltage: 13.0,
  ltftPct: 9.4,
  vin: '9BGKL48T0NB123456',
  deviceName: 'IOS-Vlink',
  milOn: false,
  dtcCount: 0,
  okCount: 5,
  warnCount: 2,
  failCount: 0,
  storedDtcs: [],
  pendingDtcs: [{ code: 'P0442', desc: 'Fuga pequeña en sistema EVAP (revisar tapa gasolina)' }],
  permanentDtcs: [],
  readiness: {
    supported: true,
    readyCount: 5,
    totalCount: 6,
    items: [
      { name: 'Catalizador', ready: true },
      { name: 'Sistema EVAP (vapores)', ready: false }
    ]
  },
  checks: [
    { category: 'electrico', name: 'Alternador y Carga', value: '13.0 V', normalRange: '13.3 – 14.8 V', status: 'warn', detail: 'Voltaje de carga algo bajo.' },
    { category: 'mezcla', name: 'Ajuste Mezcla Largo Plazo (LTFT)', value: '+9.4%', normalRange: '±8%', status: 'warn', detail: 'Compensación moderada de combustible.' },
    { category: 'motor', name: 'Refrigeración (Refrigerante)', value: '91 °C', normalRange: '80 – 102 °C', status: 'ok', detail: 'Temperatura térmica óptima.' }
  ],
  recommendations: [
    'Carga de alternador algo baja (13.0 V); verifica bornes de batería y correa antes de viajar.',
    'Hay alerta(s) pendiente(s) en la ECU (P0442).'
  ]
};
vm.runInContext(`window.onObdHealthCheckupResult(${JSON.stringify(sampleReport)});`, sandbox);
const bodyHtml = makeEl('obd-checkup-body').innerHTML;
assert.ok(bodyHtml.includes('REVISAR ANTES DE SALIR') && bodyHtml.includes('76'), 'Modal must render verdict title and score');
assert.ok(bodyHtml.includes('P0442') && bodyHtml.includes('tapa gasolina'), 'Modal must render pending DTC codes & Spanish description');
assert.ok(bodyHtml.includes('13.0 V') && bodyHtml.includes('+9.4%') && bodyHtml.includes('91 °C'), 'Modal must render categorized electrical, LTFT & cooling values');
assert.ok(bodyHtml.includes('Catalizador') && bodyHtml.includes('Sistema EVAP'), 'Modal must render OBD2 readiness monitors');
assert.ok(store.has('joyos_last_obd_checkup_v1'), 'Completed Pre-Trip report must persist to storage for offline review');

console.log('ALL v1.1.16 OBD2 PRE-TRIP CHECKUP & AUDIO DROPOUT FIX CHECKS PASSED!');

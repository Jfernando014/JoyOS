import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const html = fs.readFileSync('joy_os_v1_production.html', 'utf8');
const assetHtml = fs.readFileSync('app/src/main/assets/www/index.html', 'utf8');
const gradle = fs.readFileSync('app/build.gradle.kts', 'utf8');
const mainKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/MainActivity.kt', 'utf8');
const obdKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/ObdBleManager.kt', 'utf8');
const bridgeKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/bridge/AndroidBridge.kt', 'utf8');
const otaKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/OtaUpdateManager.kt', 'utf8');

// 1. Version & byte-identical asset sync
assert.equal(html, assetHtml, 'joy_os_v1_production.html and index.html must be byte-identical');
const vcMatch = gradle.match(/versionCode\s*=\s*(\d+)/);
const vnMatch = gradle.match(/versionName\s*=\s*"([^"]+)"/);
assert.ok(vcMatch && Number(vcMatch[1]) >= 24, 'Gradle versionCode must be >= 24');
const ver = vnMatch ? vnMatch[1] : '';
assert.ok(ver && html.includes(`JOYOS_PROD_VER=${ver}`) && html.includes(`const JOYOS_VERSION = '${ver}';`), 'HTML must match Gradle version');
assert.ok(otaKt.includes(`JoyOS-Automotive-Launcher/${ver}`), 'OtaUpdateManager UA must match Gradle');
assert.ok(mainKt.includes(`JoyOS/${ver}`), 'MainActivity WebView UA must match Gradle');
assert.ok(bridgeKt.includes(`?: "${ver}"`), 'AndroidBridge fallback version must match Gradle');

// 2. Vlink / iCar OBD2 ACL filter & A2DP kick prevention
assert.ok(!mainKt.includes('"vlinker"'), 'MainActivity must NOT have stale "vlinker"-only checks that miss IOS-Vlink / Android-Vlink');
assert.ok(mainKt.includes('private fun isObdBluetoothDevice(name: String?, address: String? = null): Boolean'),
  'MainActivity must use unified isObdBluetoothDevice(name, address)');
assert.ok(mainKt.includes('val isObd = isObdBluetoothDevice(name, addr)'),
  'ACL_CONNECTED / ACL_DISCONNECTED must filter IOS-Vlink / saved OBD MAC cleanly');
const onSvcConnMatch = mainKt.match(/override fun onServiceConnected\(profile: Int, proxy: BluetoothProfile\?\) \{([\s\S]*?)\n        \}/);
assert.ok(onSvcConnMatch && !onSvcConnMatch[1].includes('activateBtAudioSink()'),
  'btProfileListener.onServiceConnected must NOT kick A2DP with activateBtAudioSink()');
const activateSinkMatch = bridgeKt.match(/fun activateBtAudioSink\(\): Boolean \{([\s\S]*?)\n    \}/);
assert.ok(activateSinkMatch && !activateSinkMatch[1].includes('getMethod("connect"'),
  'activateBtAudioSink must NOT re-call proxy.connect() on already-connected A2DP Sink devices');

// 3. OBD2 BLE LOW_POWER connection priority & A2DP-aware coexistence
assert.ok(obdKt.includes('CONNECTION_PRIORITY_LOW_POWER'),
  'ObdBleManager must request BLE CONNECTION_PRIORITY_LOW_POWER for MT6625L A2DP coexistence');
assert.ok(obdKt.includes('SCAN_MODE_LOW_POWER'),
  'ObdBleManager must use SCAN_MODE_LOW_POWER when A2DP audio is streaming');
assert.ok(obdKt.includes('fun suspendForBtRecovery(durationMs: Long)'),
  'ObdBleManager must support suspendForBtRecovery() to free BT radio during recovery');
assert.ok(obdKt.includes('coldStartSettled') && obdKt.includes('delay(6000L)'),
  'ObdBleManager must allow 6s cold-boot settle grace for phone A2DP/HFP handshake');
assert.ok(obdKt.includes('if (!sessionRan && !preferBleOnly)'),
  'ObdBleManager must NOT trigger Classic BR/EDR SPP paging storms when BLE target is saved');
assert.ok(/delay\((640|780)\)/.test(obdKt) && /if \(isAudioStreaming\(\)\) (55L|85L) else 30L/.test(obdKt),
  'ObdBleManager must use relaxed A2DP-safe polling cadence while music plays');
assert.ok(mainKt.includes('isA2dpAudioActive = { isA2dpSinkStreamingNow() }'),
  'MainActivity must wire isA2dpSinkStreamingNow() into ObdBleManager');

// 4. One-tap Bluetooth stack reset & soft A2DP audio recovery bridges
assert.ok(bridgeKt.includes('fun resetBluetoothStack(): String') && bridgeKt.includes('fun recoverBtAudioRoute(): String') &&
  bridgeKt.includes('fun openCarVehicleSettings(): Boolean'),
  'AndroidBridge must expose resetBluetoothStack, recoverBtAudioRoute, and openCarVehicleSettings');
assert.ok(mainKt.includes('private fun resetBluetoothStackFromUi(): String') &&
  mainKt.includes('adapter.disable()') && mainKt.includes('adapter.enable()') &&
  mainKt.includes('obdManager.suspendForBtRecovery(20_000L)') &&
  mainKt.includes('window.onBtResetProgress'),
  'MainActivity must implement full BT power-cycle stack reset with OBD2 pause & JS progress');
assert.ok(mainKt.includes('private fun recoverBtAudioRouteFromUi(): String'),
  'MainActivity must implement soft A2DP Sink audio recovery');

// 5. Invisible horizontal bounds on long song titles (Home, Music Hero, Cockpit Pill)
const heroTitleTag = html.match(/<div id="music-hero-title"[\s\S]*?>/);
assert.ok(heroTitleTag && heroTitleTag[0].includes('text-overflow: ellipsis') && heroTitleTag[0].includes('white-space: nowrap') &&
  heroTitleTag[0].includes('max-width: 100%'),
  '#music-hero-title must enforce strict single-line ellipsis bounds');
assert.ok(html.includes('max-width: 560px; overflow: hidden;'),
  '#music-hero-title wrapper must constrain horizontal width inside invisible bounds on Chrome 61 flex column');
const homeTitleTag = html.match(/<div id="home-song-title"[\s\S]*?>/);
assert.ok(homeTitleTag && homeTitleTag[0].includes('text-overflow: ellipsis') && homeTitleTag[0].includes('max-width: 100%'),
  '#home-song-title must enforce strict single-line ellipsis bounds');
const pillTitleTag = html.match(/<div id="cockpit-pill-title"[\s\S]*?>/);
assert.ok(pillTitleTag && pillTitleTag[0].includes('text-overflow: ellipsis') && pillTitleTag[0].includes('max-width: 100%'),
  '#cockpit-pill-title must enforce strict single-line ellipsis bounds');

// 6. Runtime VM verification of BT reset, A2DP audio recovery & More Settings actions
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
    classList: makeClassList(id === 'profile-selector-overlay' ? ['hidden'] : (id === 'map-dest-picker-overlay' ? ['is-hidden'] : [])),
    style: { setProperty(k, v) { this[k] = v; }, removeProperty(k) { delete this[k]; } },
    dataset: {},
    attrs: {},
    textContent: '',
    innerHTML: '',
    value: '',
    disabled: false,
    checked: false,
    children: [],
    listeners: {},
    setAttribute(k, v) { this.attrs[k] = String(v); },
    getAttribute(k) { return this.attrs[k] ?? null; },
    removeAttribute(k) { delete this.attrs[k]; },
    addEventListener(ev, fn) { (this.listeners[ev] = this.listeners[ev] || []).push(fn); },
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

let btResetCalls = 0;
let btRecoverCalls = 0;
let carSettingsCalls = 0;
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
    key(i) { return [...store.keys()][i] ?? null; },
    get length() { return store.size; }
  },
  navigator: { userAgent: 'Mozilla/5.0 Chrome/61.0.3163.98 JoyOS/1.1.11', onLine: true, platform: 'Linux armv7l' },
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
    getAppVersion: () => '1.1.11',
    getMasterVolume: () => 60,
    getBluetoothStatus: () => JSON.stringify({ enabled: true, connected: true, phoneConnected: true, obdConnected: true, device: 'JF5RCHO', deviceAddress: 'AA:BB:CC:DD:EE:01', phoneBattery: 85, phoneSignal: 4, pairedCount: 2 }),
    getBluetoothBondedDevices: () => JSON.stringify([{ name: 'JF5RCHO', address: 'AA:BB:CC:DD:EE:01', connected: true, type: 'phone' }]),
    getProfileBluetoothMap: () => '{}',
    saveProfileBluetooth: () => true,
    getWifiStatus: () => JSON.stringify({ enabled: true, connected: true, ssid: 'JoyWiFi' }),
    getHotspotStatus: () => JSON.stringify({ enabled: false }),
    getBatteryStatus: () => JSON.stringify({ voltage: '14.2', source: 'obd2' }),
    getCpuTemperature: () => 46,
    getSystemRamInfo: () => JSON.stringify({ usedGb: '0,9', totalGb: '2,0', availMb: 1100 }),
    getStorageStats: () => JSON.stringify({ mounted: true, freeGb: '25,6', totalGb: '32,0', usedPercent: 20 }),
    getSystemPermissionsStatus: () => JSON.stringify({ location: true, bluetooth: true, storage: true, writeSettings: true, installPackages: true, notificationListener: true, phone: true, isDefaultLauncher: true, grantedCount: 7, totalCount: 7 }),
    getObdSetupStatus: () => JSON.stringify({ connected: true, transport: 'ble', deviceName: 'IOS-Vlink' }),
    inspectOemHardware: () => JSON.stringify({ model: 'ZXDZ_01', board: 'AC8227L', oemBtApp: 'com.xyauto.bt/.BtActivity', oemPackages: [] }),
    resetBluetoothStack: () => { btResetCalls++; return JSON.stringify({ ok: true, message: 'Reiniciando módulo Bluetooth...' }); },
    recoverBtAudioRoute: () => { btRecoverCalls++; return JSON.stringify({ ok: true, message: 'Reparando canal A2DP...' }); },
    openCarVehicleSettings: () => { carSettingsCalls++; return true; },
    isZLinkInstalled: () => false,
    getBtMusicMetadata: () => '{}',
    getInstalledApps: () => '[]',
    scanAudioFiles: () => '[]',
    listFiles: () => '[]',
    getCallStatus: () => JSON.stringify({ state: 'idle', active: false }),
    isOtaAutoCheckEnabled: () => true
  }
};
sandbox.window = sandbox;
sandbox.self = sandbox;
sandbox.globalThis = sandbox;
vm.createContext(sandbox);
vm.runInContext(mainJs, sandbox);

// 6a. One-tap Bluetooth chip reset disables buttons while busy, then onBtResetProgress(done:true) re-enables them
const musicResetBtn = makeEl('music-reset-bt-btn');
const btChipBtn = makeEl('btn-bt-reset-chip');
vm.runInContext('triggerBtStackReset(document.getElementById("music-reset-bt-btn"))', sandbox);
assert.equal(btResetCalls, 1, 'triggerBtStackReset must invoke AndroidBridge.resetBluetoothStack()');
assert.equal(musicResetBtn.disabled, true, 'music-reset-bt-btn must disable while reset runs');
assert.equal(btChipBtn.disabled, true, 'btn-bt-reset-chip must disable while reset runs');
sandbox.window.onBtResetProgress({ stage: 'done', message: 'Bluetooth reiniciado', done: true, ok: true });
assert.equal(musicResetBtn.disabled, false, 'onBtResetProgress(done:true) must re-enable music-reset-bt-btn');
assert.equal(btChipBtn.disabled, false, 'onBtResetProgress(done:true) must re-enable btn-bt-reset-chip');

// 6b. Soft A2DP audio recovery invokes recoverBtAudioRoute()
vm.runInContext('triggerBtAudioRecovery(document.getElementById("btn-bt-recover-audio"))', sandbox);
assert.equal(btRecoverCalls, 1, 'triggerBtAudioRecovery must invoke AndroidBridge.recoverBtAudioRoute()');
sandbox.window.onBtResetProgress({ stage: 'done', message: 'A2DP listo', done: true, ok: true });

// 6c. More Settings actions dispatch BT reset, A2DP repair, and Car Vehicle Settings
const ajListEl = els.get('aj-list');
const clickHandler = ajListEl.listeners.click[0];
function clickAjLabel(substr) {
  const idx = vm.runInContext(`ajFlat.findIndex(x => x && x.l && x.l.includes(${JSON.stringify(substr)}))`, sandbox);
  assert.ok(idx >= 0, `ajFlat must contain "${substr}"`);
  const fakeBtn = {
    dataset: { a: 'b' },
    textContent: 'Btn',
    closest(sel) {
      if (sel === '[data-a]') return fakeBtn;
      if (sel === '.aj-row') return { dataset: { k: String(idx) } };
      return null;
    }
  };
  clickHandler({ target: fakeBtn });
}
clickAjLabel('Reiniciar chip Bluetooth');
assert.equal(btResetCalls, 2, 'More Settings Reiniciar chip Bluetooth must invoke resetBluetoothStack()');
clickAjLabel('Reparar audio Bluetooth');
assert.equal(btRecoverCalls, 2, 'More Settings Reparar audio Bluetooth must invoke recoverBtAudioRoute()');
clickAjLabel('Ajustes del Vehículo');
assert.equal(carSettingsCalls, 1, 'More Settings Ajustes del Vehículo must invoke openCarVehicleSettings()');

console.log('ALL v1.1.11 BT COEXISTENCE, STACK RESET, A2DP RECOVERY & SONG TITLE BOUNDS TESTS PASSED!');

import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const html = fs.readFileSync('joy_os_v1_production.html', 'utf8');
const assetHtml = fs.readFileSync('app/src/main/assets/www/index.html', 'utf8');
const gradle = fs.readFileSync('app/build.gradle.kts', 'utf8');
const obdKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/ObdBleManager.kt', 'utf8');
const mainKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/MainActivity.kt', 'utf8');
const bridgeKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/bridge/AndroidBridge.kt', 'utf8');

// 1. Version & byte-sync invariants
assert.equal(html, assetHtml, 'joy_os_v1_production.html and index.html must be byte-identical');
const vcM = gradle.match(/versionCode\s*=\s*(\d+)/);
const vnM = gradle.match(/versionName\s*=\s*"([^"]+)"/);
assert.ok(vcM && Number(vcM[1]) >= 21, 'Gradle versionCode must be >= 21');
assert.ok(vnM && html.includes(`JOYOS_PROD_VER=${vnM[1]}`) && html.includes(`const JOYOS_VERSION = '${vnM[1]}';`), 'HTML must match Gradle version');

// 2. Kotlin OBD2 + Dual Scanner + Auto-PIN invariants
assert.ok(obdKt.includes('isLikelyBleObdName') && obdKt.includes('IOS-VLINK'),
  'ObdBleManager must prioritize IOS-Vlink / BLE 4.0 candidates over Android-Vlink in BLE scan');
assert.ok(obdKt.includes('createInsecureRfcommSocketToServiceRecord') && obdKt.includes('createRfcommSocket'),
  'ObdBleManager must support 3-way RFCOMM fallback (Secure -> Insecure -> Channel 1)');
assert.ok(obdKt.includes('TRANSPORT_BREDR') && obdKt.includes('ensureClassicBonded') && obdKt.includes('onPrepareAutoPin'),
  'ObdBleManager must support Classic BR/EDR Auto-PIN bonding');
assert.ok(obdKt.includes('GENERIC_SKIP_SERVICES') && obdKt.includes('ENABLE_INDICATION_VALUE'),
  'ObdBleManager must support generic GATT Notify/Indicate+Write fallback');
assert.ok(obdKt.includes('connectToTarget') && obdKt.includes('joyos_obd_prefs'),
  'ObdBleManager must persist and directly target selected OBD2 MAC/transport/PIN');

assert.ok(mainKt.includes('BluetoothDevice.ACTION_PAIRING_REQUEST') && mainKt.includes('dev.setPin('),
  'MainActivity must intercept ACTION_PAIRING_REQUEST and inject Auto-PIN via setPin()');
assert.ok(mainKt.includes('BluetoothDevice.ACTION_FOUND') && mainKt.includes('bluetoothLeScanner') && mainKt.includes('adapter.startDiscovery()'),
  'MainActivity must run simultaneous BLE 4.0 + Classic Bluetooth discovery');
assert.ok(mainKt.includes('startInteractiveBtScan') && mainKt.includes('connectObdTargetFromUi'),
  'MainActivity must wire interactive BT scan and OBD target connection');

assert.ok(bridgeKt.includes('fun startObdBluetoothScan(): String') &&
  bridgeKt.includes('fun stopObdBluetoothScan(): Boolean') &&
  bridgeKt.includes('fun connectObdDevice(') &&
  bridgeKt.includes('fun forgetObdDevice(): Boolean') &&
  bridgeKt.includes('fun getObdSetupStatus(): String') &&
  bridgeKt.includes('fun pairBluetoothDevice(') &&
  bridgeKt.includes('fun openOemBluetoothApp(): Boolean'),
  'AndroidBridge must expose all OBD2/BT scanner and OEM BT @JavascriptInterface methods');

// 3. Runtime VM verification of embedded OBD2 scanner UI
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
    value: id === 'obd-pin-input' ? '1234' : '',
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

const scanCalls = [];
const connectCalls = [];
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
  navigator: { onLine: true, userAgent: 'JoyOS/1.1.8' },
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
    getAppVersion: () => '1.1.8',
    getEffectiveInstalledVersion: () => '1.1.8',
    getMasterVolume: () => 50,
    getBtMusicMetadata: () => '{}',
    getDeviceMusicFiles: () => '[]',
    getInstalledApps: () => '[]',
    getBluetoothBondedDevices: () => '[]',
    getBluetoothTelemetry: () => '{"enabled":true}',
    getSystemPermissionsStatus: () => '{}',
    getGpsLocation: () => '{}',
    getCallStatus: () => '{"active":false,"state":"idle"}',
    isOtaAutoCheckEnabled: () => false,
    getObdSetupStatus: () => JSON.stringify({
      connected: false,
      transport: 'ble-idle',
      savedMac: '',
      savedPin: '1234',
      bleAvailable: true,
      locationEnabled: true
    }),
    startObdBluetoothScan: () => {
      scanCalls.push('start');
      return JSON.stringify({ ok: true, scanning: true, bleSupported: true, locationEnabled: true, devices: [] });
    },
    stopObdBluetoothScan: () => { scanCalls.push('stop'); return true; },
    connectObdDevice: (addr, name, transport, pin) => {
      connectCalls.push({ addr, name, transport, pin });
      return JSON.stringify({ ok: true, message: 'Conectando...' });
    },
    forgetObdDevice: () => true,
    pairBluetoothDevice: () => true,
    openOemBluetoothApp: () => true
  }
};
sandbox.window = sandbox;
sandbox.self = sandbox;
sandbox.window.addEventListener = () => {};

vm.createContext(sandbox);
vm.runInContext(mainJs, sandbox, { filename: 'joy_os_v1_production.html' });
const getState = () => vm.runInContext('state', sandbox);

// Enter BT settings -> click "Buscar OBD2 / BT"
getState().tab = 'settings';
getState().settingsSubView = 'bt';
sandbox.scanBtDevices();

assert.equal(getState().btRightTab, 'obd', 'scanBtDevices must switch directly to embedded OBD2 scanner tab');
assert.equal(scanCalls[0], 'start', 'scanBtDevices must invoke AndroidBridge.startObdBluetoothScan()');

// Native scanner discovers both IOS-Vlink (BLE 4.0) and Android-Vlink (Classic SPP)
sandbox.window.onBtScanResults({
  ok: true,
  scanning: true,
  bleSupported: true,
  locationEnabled: true,
  devices: [
    { address: '66:1E:11:00:4A:01', name: 'IOS-Vlink', rssi: -50, hasBle: true, hasClassic: false, hasVgateUuid: true, bonded: false, isObd: true, transport: 'ble' },
    { address: '66:1E:11:00:4A:02', name: 'Android-Vlink', rssi: -54, hasBle: false, hasClassic: true, hasVgateUuid: false, bonded: false, isObd: true, transport: 'classic' }
  ]
});

const listHtml = makeEl('bt-obd-scan-list').innerHTML;
assert.ok(listHtml.includes('IOS-Vlink') && listHtml.includes('BLE 4.0'), 'Scanner UI must render IOS-Vlink with BLE 4.0 zero-PIN badge');
assert.ok(listHtml.includes('Android-Vlink') && listHtml.includes('PIN 1234'), 'Scanner UI must render Android-Vlink with Classic SPP PIN 1234 badge');

// Connect to IOS-Vlink (BLE) and Android-Vlink (Classic with PIN 1234)
sandbox.connectScannedObdDevice(0);
assert.deepEqual(connectCalls[0], { addr: '66:1E:11:00:4A:01', name: 'IOS-Vlink', transport: 'ble', pin: '1234' });

sandbox.setObdAutoPin('1234');
sandbox.connectScannedObdDevice(1);
assert.deepEqual(connectCalls[1], { addr: '66:1E:11:00:4A:02', name: 'Android-Vlink', transport: 'classic', pin: '1234' });

// Verify live OBD telemetry updates scanner status banner cleanly
sandbox.window.onTelemetryUpdate({
  obdConnected: true,
  obdTransport: 'ble-gatt',
  obdDevice: 'IOS-Vlink',
  rpm: 820,
  voltage: 14.2,
  obdLastError: ''
});
assert.ok(makeEl('obd-scan-status-title').textContent.includes('Conectado (BLE-GATT)'), 'OBD banner must reflect live BLE-GATT connection');
assert.ok(makeEl('obd-scan-status-sub').textContent.includes('820 RPM') && makeEl('obd-scan-status-sub').textContent.includes('14.2 V'), 'OBD banner must display live RPM and voltage');

console.log('ALL_V118_OBD_SCANNER_TESTS_PASSED');

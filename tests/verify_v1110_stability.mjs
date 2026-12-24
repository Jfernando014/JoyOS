import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const html = fs.readFileSync('joy_os_v1_production.html', 'utf8');
const assetHtml = fs.readFileSync('app/src/main/assets/www/index.html', 'utf8');
const gradle = fs.readFileSync('app/build.gradle.kts', 'utf8');
const manifest = fs.readFileSync('app/src/main/AndroidManifest.xml', 'utf8');
const mainKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/MainActivity.kt', 'utf8');
const obdKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/ObdBleManager.kt', 'utf8');
const routerKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/OemBluetoothRouter.kt', 'utf8');
const bridgeKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/bridge/AndroidBridge.kt', 'utf8');
const otaKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/OtaUpdateManager.kt', 'utf8');

// 1. Version & byte-identical asset sync
assert.equal(html, assetHtml, 'joy_os_v1_production.html and index.html must be byte-identical');
const vcMatch = gradle.match(/versionCode\s*=\s*(\d+)/);
const vnMatch = gradle.match(/versionName\s*=\s*"([^"]+)"/);
assert.ok(vcMatch && Number(vcMatch[1]) >= 23, 'Gradle versionCode must be >= 23');
const ver = vnMatch ? vnMatch[1] : '';
assert.ok(ver && html.includes(`JOYOS_PROD_VER=${ver}`) && html.includes(`const JOYOS_VERSION = '${ver}';`), 'HTML version must match Gradle');
assert.ok(otaKt.includes(`JoyOS-Automotive-Launcher/${ver}`), 'OtaUpdateManager UA must match Gradle');
assert.ok(mainKt.includes(`JoyOS/${ver}`), 'MainActivity WebView UA must match Gradle');
assert.ok(bridgeKt.includes(`?: "${ver}"`), 'AndroidBridge fallback version must match Gradle');

// 2. CRITICAL: Bluetooth PRIORITY_OFF lockout eliminated + auto-heal implemented
const mainKtCode = mainKt.replace(/\/\/[^\n]*/g, '');
assert.ok(!/setPriority\s*\([^)]*,\s*0\s*\)/.test(mainKtCode) && !/invoke\s*\(\s*proxy\s*,\s*device\s*,\s*0\s*\)/.test(mainKtCode),
  'MainActivity must NEVER set Bluetooth priority to 0 (PRIORITY_OFF permanently bricks reconnection on Android 8.1)');
assert.ok(mainKt.includes('private fun healBondedPhonesPriorityOn(proxy: BluetoothProfile)'),
  'MainActivity must include healBondedPhonesPriorityOn auto-healer');
assert.ok(mainKt.includes('healBondedPhonesPriorityOn(proxy)'),
  'btProfileListener must auto-heal bonded phones stuck at priority <= 0');
assert.ok(mainKt.includes('sp.invoke(proxy, device, 100)'),
  'connectBtDeviceProxy must use PRIORITY_ON (100)');

// 3. Lifecycle: Home button & background switch must NOT restart OBD2 or tear down GPS/TPMS
assert.ok(!manifest.includes('clearTaskOnLaunch="true"'), 'AndroidManifest must NOT set clearTaskOnLaunch="true"');
const onPauseMatch = mainKt.match(/override fun onPause\(\)\s*\{([\s\S]*?)\n    \}/);
assert.ok(onPauseMatch, 'MainActivity must define onPause()');
assert.ok(!onPauseMatch[1].includes('obdManager.stop()'), 'onPause() must NOT stop obdManager');
assert.ok(!onPauseMatch[1].includes('gpsManager.stopTracking()'), 'onPause() must NOT stop gpsManager');
assert.ok(!onPauseMatch[1].includes('tpmsReceiver.unregister()'), 'onPause() must NOT unregister tpmsReceiver');
const onDestroyMatch = mainKt.match(/override fun onDestroy\(\)\s*\{([\s\S]*?)\n    \}/);
assert.ok(onDestroyMatch && onDestroyMatch[1].includes('obdManager.stop()') && onDestroyMatch[1].includes('gpsManager.stopTracking()'),
  'onDestroy() must clean up obdManager and gpsManager');
assert.ok(mainKt.includes('intent.hasCategory(Intent.CATEGORY_HOME)'), 'onNewIntent must handle CATEGORY_HOME without reload');

// 4. OemBluetoothRouter exponential fork bomb eliminated + background focus safety
const periodicMatch = routerKt.match(/private val periodicCheck = object : Runnable\s*\{([\s\S]*?)\n    \}/);
assert.ok(periodicMatch, 'OemBluetoothRouter must define periodicCheck');
const periodicPosts = (periodicMatch[1].match(/postDelayed\s*\(/g) || []).length;
assert.equal(periodicPosts, 1, `periodicCheck must schedule itself ONCE, found ${periodicPosts} postDelayed calls`);
const startMatch = routerKt.match(/fun start\(\)\s*\{([\s\S]*?)\n    \}/);
assert.ok(startMatch, 'OemBluetoothRouter must define start()');
const startPosts = (startMatch[1].match(/postDelayed\s*\(/g) || []).length;
assert.equal(startPosts, 1, `OemBluetoothRouter.start() must schedule periodicCheck ONCE, found ${startPosts} postDelayed calls`);
assert.ok(routerKt.includes('clwPollInFlight'), 'OemBluetoothRouter must guard concurrent Clinkway binder polls');
assert.ok(routerKt.includes('!manualTrigger && topPkg != appCtx.packageName'),
  'OemBluetoothRouter must not yank foreground while user is in Settings or another app');

// 5. OBD2 A2DP coexistence & anti-freeze fixes
assert.ok(!obdKt.includes('SCAN_MODE_LOW_LATENCY'), 'ObdBleManager must NOT use SCAN_MODE_LOW_LATENCY (starves A2DP music)');
assert.ok(obdKt.includes('SCAN_MODE_BALANCED'), 'ObdBleManager must use A2DP-friendly SCAN_MODE_BALANCED');
assert.ok(obdKt.includes('scanBackoffMs'), 'ObdBleManager must apply idle BLE scan backoff');
assert.ok(obdKt.includes('speedMissCycles'), 'ObdBleManager must track missed 010D speed ticks to decay ghost 3 km/h');
assert.ok(/emptyCycles >= (8|14)/.test(obdKt), 'ObdBleManager must trigger bounded reconnect after consecutive empty cycles');
assert.ok(obdKt.includes('delay(340)'), 'ObdBleManager GATT loop must space ticks to 340ms for smooth A2DP');

// 6. OEM Bluetooth launcher, Reboot JSON feedback, and Reverse Gear MCU broadcasts
assert.ok(bridgeKt.includes('fun openBluetoothSettings(): Boolean {\n        return openOemBluetoothApp()\n    }') ||
  bridgeKt.includes('fun openBluetoothSettings(): Boolean {\r\n        return openOemBluetoothApp()\r\n    }'),
  'openBluetoothSettings() must delegate to openOemBluetoothApp()');
assert.ok(bridgeKt.includes('private fun findOemBluetoothComponent()') && bridgeKt.includes('result.put("oemBtApp"'),
  'AndroidBridge must detect OEM Bluetooth app and expose it in inspectOemHardware()');
assert.ok(bridgeKt.includes('fun rebootDevice(): String') && bridgeKt.includes('com.xyauto.broadcast.REBOOT'),
  'rebootDevice() must try OEM MCU broadcasts and return JSON status');
assert.ok(mainKt.includes('com.autochips.backcar.action.START') && mainKt.includes('window.onReverseGearChanged'),
  'MainActivity must listen for AC8227L BACKCAR reverse broadcasts and notify JS');

// 7. Runtime VM verification (ghost 3 km/h fix, real gear ratios, Reverse gear R, non-rooted Reboot fallback)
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
    checked: false,
    children: [],
    setAttribute(k, v) { this.attrs[k] = String(v); },
    getAttribute(k) { return this.attrs[k] ?? null; },
    removeAttribute(k) { delete this.attrs[k]; },
    listeners: {},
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

let reloadUiCalled = 0;
let rebootCalled = 0;
let oemBtOpened = 0;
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
  navigator: { userAgent: 'Mozilla/5.0 Chrome/61.0.3163.98 JoyOS/1.1.10', onLine: true, platform: 'Linux armv7l' },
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
    getAppVersion: () => '1.1.10',
    getMasterVolume: () => 60,
    getBluetoothStatus: () => JSON.stringify({ enabled: true, connected: true, phoneConnected: true, obdConnected: true, device: 'JF5RCHO', deviceAddress: 'AA:BB:CC:DD:EE:01', phoneBattery: 80, phoneSignal: 4, pairedCount: 2 }),
    getBluetoothBondedDevices: () => JSON.stringify([{ name: 'JF5RCHO', address: 'AA:BB:CC:DD:EE:01', connected: true, type: 'phone' }]),
    getProfileBluetoothMap: () => '{}',
    saveProfileBluetooth: () => true,
    getWifiStatus: () => JSON.stringify({ enabled: true, connected: true, ssid: 'JoyWiFi' }),
    getHotspotStatus: () => JSON.stringify({ enabled: false }),
    getBatteryStatus: () => JSON.stringify({ voltage: '14.2', source: 'obd2' }),
    getCpuTemperature: () => 48,
    getSystemRamInfo: () => JSON.stringify({ usedGb: '0,9', totalGb: '2,0', availMb: 1100 }),
    getStorageStats: () => JSON.stringify({ mounted: true, freeGb: '25,6', totalGb: '32,0', usedPercent: 20 }),
    getSystemPermissionsStatus: () => JSON.stringify({ location: true, bluetooth: true, storage: true, writeSettings: true, installPackages: true, notificationListener: true, phone: true, isDefaultLauncher: true, grantedCount: 7, totalCount: 7 }),
    getObdSetupStatus: () => JSON.stringify({ connected: true, transport: 'ble', deviceName: 'IOS-Vlink' }),
    inspectOemHardware: () => JSON.stringify({ model: 'ZXDZ_01', board: 'AC8227L', oemBtApp: 'com.xyauto.bt/.BtActivity', oemPackages: [] }),
    openOemBluetoothApp: () => { oemBtOpened++; return true; },
    openBluetoothSettings: () => { oemBtOpened++; return true; },
    rebootDevice: () => { rebootCalled++; return JSON.stringify({ ok: false, message: 'Esta pantalla no tiene permisos root.' }); },
    reloadUi: () => { reloadUiCalled++; },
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

// 7a. Ghost 3 km/h at idle MUST NOT latch Gear 1!
sandbox.window.onTelemetryUpdate({ obdConnected: true, obdSpeed: 3, obdFreshSpeed: true, rpm: 800, coolantTemp: 89 });
sandbox.window.onTelemetryUpdate({ obdConnected: true, obdSpeed: 3, obdFreshSpeed: true, rpm: 820, coolantTemp: 89 });
assert.equal(vm.runInContext('state.gear', sandbox), 'N', '3 km/h @ 820 RPM must stay in Neutral N, NOT Gear 1!');

// 7b. When ObdBleManager decays stale speed (obdFreshSpeed: false, obdSpeed: 0), state.speed clears immediately to 0!
sandbox.window.onTelemetryUpdate({ obdConnected: true, obdSpeed: 0, obdFreshSpeed: false, rpm: 800 });
assert.equal(vm.runInContext('state.speed', sandbox), 0, 'Decayed obdSpeed=0 with obdFreshSpeed=false must zero state.speed');

// 7c. Real forward gears on Chevrolet Joy 1.4L 5-speed still work accurately
for (let i = 0; i < 3; i++) {
  sandbox.window.onTelemetryUpdate({ obdConnected: true, obdSpeed: 12, obdFreshSpeed: true, rpm: 1650 });
}
assert.equal(vm.runInContext('state.gear', sandbox), 1, '12 km/h @ 1650 RPM must resolve to Gear 1');

for (let i = 0; i < 3; i++) {
  sandbox.window.onTelemetryUpdate({ obdConnected: true, obdSpeed: 42, obdFreshSpeed: true, rpm: 2150 });
}
assert.equal(vm.runInContext('state.gear', sandbox), 3, '42 km/h @ 2150 RPM must resolve to Gear 3');

for (let i = 0; i < 3; i++) {
  sandbox.window.onTelemetryUpdate({ obdConnected: true, obdSpeed: 95, obdFreshSpeed: true, rpm: 2750 });
}
assert.equal(vm.runInContext('state.gear', sandbox), 5, '95 km/h @ 2750 RPM must resolve to Gear 5');

// 7d. Reverse Gear (R) from MCU BACKCAR broadcast overrides telemetry & tints UI, then cleanly returns to N
sandbox.window.onReverseGearChanged(true);
assert.equal(vm.runInContext('state.gear', sandbox), 'R', 'onReverseGearChanged(true) must set gear to R');
assert.equal(els.get('ck-nfs-gear').textContent, 'R', 'Cockpit NFS gear must show R');
assert.equal(els.get('ck-sport-gear').textContent, 'REVERSA · R', 'Cockpit Sport gear must show REVERSA · R');
assert.equal(els.get('ck-nfs-gear').style.fill, '#fb7185', 'Reverse gear SVG text must tint rose');
// Even when backing up slowly with OBD2 packets arriving, gear stays R!
sandbox.window.onTelemetryUpdate({ obdConnected: true, obdSpeed: 8, obdFreshSpeed: true, rpm: 1400 });
assert.equal(vm.runInContext('state.gear', sandbox), 'R', 'Reverse gear R must hold while reverseGear is active');
sandbox.window.onReverseGearChanged(false);
assert.equal(vm.runInContext('state.gear', sandbox), 'N', 'onReverseGearChanged(false) must clear R back to N');
assert.equal(els.get('ck-nfs-gear').style.fill, '', 'Clearing Reverse must clear inline rose tint');

// 7e. OEM Bluetooth shortcut routes to openOemBluetoothApp
vm.runInContext('openOemBluetoothDirect()', sandbox);
assert.equal(oemBtOpened, 1, 'openOemBluetoothDirect must invoke AndroidBridge.openOemBluetoothApp()');

// 7f. REA hardware inspector populates detected OEM BT app row
vm.runInContext(`applyNativeHardwareJsonToInfo({ oemBtApp: 'com.xyauto.bt/.BtActivity', oemPackages: [] })`, sandbox);
const btRowVal = vm.runInContext(`ajData.find(c => c.id === 'info_hw').it.find(x => x.l === 'App Bluetooth OEM detectada').v`, sandbox);
assert.equal(btRowVal, 'com.xyauto.bt/.BtActivity', 'REA inspector must display detected OEM Bluetooth app');

// 7g. Real More Settings "Reiniciar sistema" click handler -> non-rooted fallback dialog -> AndroidBridge.reloadUi()
const dialogs = [];
vm.runInContext('showJoySysDialog = function(opts) { globalThis.__dialogs.push(opts); };', Object.assign(sandbox, { __dialogs: dialogs }));
const rebootIdx = vm.runInContext(`ajFlat.findIndex(x => x && x.l === 'Reiniciar sistema')`, sandbox);
assert.ok(rebootIdx >= 0, 'ajFlat must contain Reiniciar sistema');
const ajListEl = els.get('aj-list');
const clickHandlers = (ajListEl && ajListEl.listeners && ajListEl.listeners.click) || [];
assert.ok(clickHandlers.length > 0, 'aj-list must register click handler');
const fakeBtn = {
  dataset: { a: 'b' },
  textContent: 'Reiniciar',
  closest(sel) {
    if (sel === '[data-a]') return fakeBtn;
    if (sel === '.aj-row') return { dataset: { k: String(rebootIdx) } };
    return null;
  }
};
clickHandlers[0]({ target: fakeBtn });
assert.equal(dialogs.length, 1, 'Clicking Reiniciar sistema must open confirmation dialog');
dialogs[0].onConfirm();
assert.equal(rebootCalled, 1, 'Confirming reboot must invoke AndroidBridge.rebootDevice()');
assert.equal(dialogs.length, 2, 'Non-rooted rebootDevice({ok:false}) must open fallback dialog');
assert.equal(dialogs[1].confirmLabel, 'Reiniciar JoyOS', 'Fallback dialog must offer Reiniciar JoyOS');
dialogs[1].onConfirm();
assert.equal(reloadUiCalled, 1, 'Confirming fallback dialog must invoke AndroidBridge.reloadUi()');

console.log('ALL v1.1.10 STABILITY, BT PRIORITY, LIFECYCLE, ROUTER, OBD2 & REVERSE TESTS PASSED!');

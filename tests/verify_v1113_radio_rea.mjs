import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const html = fs.readFileSync('joy_os_v1_production.html', 'utf8');
const assetHtml = fs.readFileSync('app/src/main/assets/www/index.html', 'utf8');
const gradle = fs.readFileSync('app/build.gradle.kts', 'utf8');
const mainKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/MainActivity.kt', 'utf8');
const bridgeKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/bridge/AndroidBridge.kt', 'utf8');
const otaKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/OtaUpdateManager.kt', 'utf8');

// 1. Version & byte-identical sync
assert.equal(html, assetHtml, 'joy_os_v1_production.html and index.html must be byte-identical');
const codeMatch = gradle.match(/versionCode\s*=\s*(\d+)/);
assert.ok(codeMatch && Number(codeMatch[1]) >= 26, 'Gradle versionCode must be >= 26');
const verMatch = gradle.match(/versionName\s*=\s*"([^"]+)"/);
assert.ok(verMatch, 'Gradle versionName must exist');
const curVer = verMatch[1];
assert.ok(html.includes(`JOYOS_PROD_VER=${curVer}`) && html.includes(`const JOYOS_VERSION = '${curVer}';`), 'HTML version must match Gradle');
assert.ok(otaKt.includes(`JoyOS-Automotive-Launcher/${curVer}`), 'OtaUpdateManager UA must match Gradle');
assert.ok(mainKt.includes(`JoyOS/${curVer}`), 'MainActivity UA must match Gradle');
assert.ok(bridgeKt.includes(`?: "${curVer}"`), 'AndroidBridge fallback version must match Gradle');

// 2. Safe Radio: ZERO blind kHz broadcasts that corrupt OEM stock FM presets
assert.ok(!bridgeKt.includes('com.android.fmradio.ACTION_TUNE') && !bridgeKt.includes('xyauto.radio.tune'),
  'AndroidBridge must NOT spray blind generic FM tune intents that corrupt factory radio presets');
assert.ok(!bridgeKt.includes('com.android.fmradio.ACTION_SEEK_UP') && !bridgeKt.includes('xyauto.radio.seek'),
  'AndroidBridge must NOT spray blind generic FM seek intents');
const openRadioMatch = bridgeKt.match(/fun openNativeRadio\(\): Boolean \{([\s\S]*?)\n    \}/);
assert.ok(openRadioMatch && openRadioMatch[1].includes('sendMediaKeyEvent("pause")') && openRadioMatch[1].includes('findOemRadioComponent()'),
  'openNativeRadio() must pause BT media and use findOemRadioComponent()');

// 3. Deep OEM Radio/MCU REA probe & share bridge
assert.ok(bridgeKt.includes('result.put("oemRadioApp"') && bridgeKt.includes('result.put("radioProbe", radioProbe)'),
  'inspectOemHardware() must include oemRadioApp and radioProbe component listing');
assert.ok(bridgeKt.includes('fun shareReaReportFile(): Boolean') && bridgeKt.includes('FileProvider.getUriForFile'),
  'AndroidBridge must expose shareReaReportFile() via FileProvider');

// 4. Runtime VM tests: setAudioMode('radio', true) pauses BT & opens stock Radio; REA viewer displays probe & shares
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

const mediaKeys = [];
let openRadioCalls = 0;
let shareReaCalls = 0;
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
  navigator: { userAgent: 'Mozilla/5.0 Chrome/61.0.3163.98 JoyOS/1.1.13', onLine: true, platform: 'Linux armv7l' },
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
    getAppVersion: () => '1.1.13',
    getMasterVolume: () => 60,
    sendMediaKeyEvent: (k) => { mediaKeys.push(k); },
    openNativeRadio: () => { openRadioCalls++; return true; },
    shareReaReportFile: () => { shareReaCalls++; return true; },
    getBluetoothStatus: () => JSON.stringify({ enabled: true, connected: true, phoneConnected: true, obdConnected: true, device: 'JF5RCHO', deviceAddress: 'AA:BB:CC:DD:EE:01', phoneBattery: 85, phoneSignal: 4, pairedCount: 2 }),
    getBluetoothBondedDevices: () => JSON.stringify([{ name: 'JF5RCHO', address: 'AA:BB:CC:DD:EE:01', connected: true, type: 'phone' }]),
    getProfileBluetoothMap: () => '{}',
    saveProfileBluetooth: () => true,
    getWifiStatus: () => JSON.stringify({ enabled: true, connected: true, ssid: 'JoyWiFi' }),
    getHotspotStatus: () => JSON.stringify({ enabled: false }),
    getBatteryStatus: () => JSON.stringify({ voltage: '14.2', source: 'obd2' }),
    getCpuTemperature: () => 45,
    getSystemRamInfo: () => JSON.stringify({ usedGb: '0,9', totalGb: '2,0', availMb: 1100 }),
    getStorageStats: () => JSON.stringify({ mounted: true, freeGb: '25,6', totalGb: '32,0', usedPercent: 20 }),
    getSystemPermissionsStatus: () => JSON.stringify({ location: true, bluetooth: true, storage: true, writeSettings: true, installPackages: true, notificationListener: true, phone: true, isDefaultLauncher: true, grantedCount: 7, totalCount: 7 }),
    isNotificationListenerEnabled: () => true,
    getObdSetupStatus: () => JSON.stringify({ connected: true, transport: 'ble', deviceName: 'IOS-Vlink' }),
    inspectOemHardware: () => JSON.stringify({
      model: 'ZXDZ_01',
      board: 'AC8227L',
      display: 'WJ_2024.03.12',
      oemRadioApp: 'com.clw.fmam/.RadioActivity',
      oemBtApp: 'com.clw.bt/.BtActivity',
      oemPackages: [{ package: 'com.clw.fmam', label: 'Radio', enabled: true }],
      hardwareNodes: [{ path: '/dev/ttyMT1', readable: true, writable: true }],
      radioProbe: [{
        package: 'com.clw.fmam',
        apkPath: '/system/priv-app/CLW_FMAM/CLW_FMAM.apk',
        sharedUserId: 'android.uid.system',
        services: ['com.clw.fmam.RadioService[exp]'],
        receivers: ['com.clw.fmam.RadioReceiver[exp]'],
        activities: ['com.clw.fmam.RadioActivity[exp]']
      }],
      runningServices: [{ package: 'com.clw.fmam', service: 'com.clw.fmam.RadioService' }]
    }),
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

// 4a. Switching to Radio FM from button pauses BT immediately AND launches stock FM Radio
vm.runInContext("state.playing = true; setAudioMode('radio', true);", sandbox);
assert.equal(vm.runInContext('state.playing', sandbox), false, 'Switching to Radio FM must stop state.playing');
assert.ok(mediaKeys.includes('pause'), 'Switching to Radio FM must send Bluetooth media pause');
assert.equal(openRadioCalls, 1, 'Tapping Radio FM button on car must launch stock FM Radio');

// 4b. Calling setAudioMode('radio') without launch flag still pauses BT without auto-launching
mediaKeys.length = 0;
vm.runInContext("setAudioMode('radio');", sandbox);
assert.ok(mediaKeys.includes('pause'), 'setAudioMode("radio") must always pause BT');
assert.equal(openRadioCalls, 1, 'setAudioMode("radio") without flag must not auto-launch external app');

// 4c. openRadioOemInspector() opens REA dialog with radioProbe services/receivers and share callback
let lastDlg = null;
vm.runInContext('showJoySysDialog = function(o) { globalThis.__lastDlg = o; };', sandbox);
vm.runInContext('openRadioOemInspector();', sandbox);
lastDlg = sandbox.__lastDlg;
assert.ok(lastDlg && lastDlg.preText.includes('RADIO OEM: com.clw.fmam/.RadioActivity'), 'REA dialog must show detected OEM Radio app');
assert.ok(lastDlg.preText.includes('com.clw.fmam.RadioService[exp]'), 'REA dialog must list Radio OEM services');
assert.equal(lastDlg.extraLabel, 'Compartir JSON ↗', 'REA dialog must offer Share JSON button');
lastDlg.onExtra();
assert.equal(shareReaCalls, 1, 'Clicking Share JSON must invoke AndroidBridge.shareReaReportFile()');
const radioRowVal = vm.runInContext(`ajData.find(c => c.id === 'info_hw').it.find(x => x.l === 'App Radio OEM detectada').v`, sandbox);
assert.equal(radioRowVal, 'com.clw.fmam/.RadioActivity', 'info_hw must populate App Radio OEM detectada');

console.log('ALL v1.1.13 SAFE RADIO & DEEP REA INSPECTOR TESTS PASSED!');

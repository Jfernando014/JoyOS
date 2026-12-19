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
const vcMatch = gradle.match(/versionCode\s*=\s*(\d+)/);
const vnMatch = gradle.match(/versionName\s*=\s*"([^"]+)"/);
assert.ok(vcMatch && Number(vcMatch[1]) >= 25, 'Gradle versionCode must be >= 25');
const ver = vnMatch ? vnMatch[1] : '';
assert.ok(ver && html.includes(`JOYOS_PROD_VER=${ver}`) && html.includes(`const JOYOS_VERSION = '${ver}';`), 'HTML must match Gradle version');
assert.ok(otaKt.includes(`JoyOS-Automotive-Launcher/${ver}`), 'OtaUpdateManager UA must match Gradle');
assert.ok(mainKt.includes(`JoyOS/${ver}`), 'MainActivity UA must match Gradle');
assert.ok(bridgeKt.includes(`?: "${ver}"`), 'AndroidBridge fallback version must match Gradle');

// 2. Static DOM structure: Music top pill holds ONLY Bluetooth, Radio FM, and More (...) button,
//    while USB, Canal BT, Reparar Audio, Reiniciar BT, and Lectura BT live cleanly inside #music-more-menu!
const menuStart = html.indexOf('id="music-more-menu"');
assert.ok(menuStart > 0, '#music-more-menu must exist');
const menuBlock = html.slice(menuStart, html.indexOf('<!-- STAGE 1: BLUETOOTH HERO', menuStart));
assert.ok(menuBlock.includes('id="music-tab-usb"'), 'USB item must live inside #music-more-menu');
assert.ok(menuBlock.includes('id="music-native-bt-btn"'), 'Canal BT item must live inside #music-more-menu');
assert.ok(menuBlock.includes('id="music-recover-bt-btn"'), 'Reparar Audio item must live inside #music-more-menu');
assert.ok(menuBlock.includes('id="music-reset-bt-btn"'), 'Reiniciar BT item must live inside #music-more-menu');
assert.ok(menuBlock.includes('id="music-notif-perm-btn"'), 'Activar Lectura BT item must live inside #music-more-menu');

const pillBeforeMenu = html.slice(html.indexOf('id="music-tab-bt"'), menuStart);
assert.ok(pillBeforeMenu.includes('id="music-tab-radio"') && pillBeforeMenu.includes('id="music-more-btn"'),
  'Top pill must contain Bluetooth, Radio FM, and #music-more-btn');
assert.ok(!pillBeforeMenu.includes('id="music-tab-usb"') && !pillBeforeMenu.includes('id="music-reset-bt-btn"') && !pillBeforeMenu.includes('id="music-native-bt-btn"'),
  'Top pill must NOT be cluttered with USB, Canal BT, or Reiniciar BT directly');

// 3. Runtime VM verification of popover toggle, close on tab switch, busy state, and notif badge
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

let notifPermEnabled = false;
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
  navigator: { userAgent: 'Mozilla/5.0 Chrome/61.0.3163.98 JoyOS/1.1.12', onLine: true, platform: 'Linux armv7l' },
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
    getAppVersion: () => '1.1.12',
    getMasterVolume: () => 60,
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
    getSystemPermissionsStatus: () => JSON.stringify({ location: true, bluetooth: true, storage: true, writeSettings: true, installPackages: true, notificationListener: notifPermEnabled, phone: true, isDefaultLauncher: true, grantedCount: 7, totalCount: 7 }),
    isNotificationListenerEnabled: () => notifPermEnabled,
    getObdSetupStatus: () => JSON.stringify({ connected: true, transport: 'ble', deviceName: 'IOS-Vlink' }),
    inspectOemHardware: () => JSON.stringify({ model: 'ZXDZ_01', board: 'AC8227L', oemBtApp: 'com.xyauto.bt/.BtActivity', oemPackages: [] }),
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

const menu = makeEl('music-more-menu');
const btn = makeEl('music-more-btn');
const backdrop = makeEl('music-more-backdrop');
const badge = makeEl('music-more-badge');
const notifBtn = makeEl('music-notif-perm-btn');
const recBtn = makeEl('music-recover-bt-btn');
const rstBtn = makeEl('music-reset-bt-btn');

// Toggle open -> closed
vm.runInContext('toggleMusicMoreMenu()', sandbox);
assert.equal(menu.classList.contains('is-open'), true, 'toggleMusicMoreMenu must open popover');
assert.equal(backdrop.classList.contains('is-open'), true, 'toggleMusicMoreMenu must activate click-away backdrop');
assert.equal(btn.getAttribute('aria-expanded'), 'true', 'aria-expanded must become true');

// Switching tab auto-closes popover
vm.runInContext("switchTab('home')", sandbox);
assert.equal(menu.classList.contains('is-open'), false, 'switchTab must auto-close music popover');
assert.equal(backdrop.classList.contains('is-open'), false, 'switchTab must hide backdrop');
assert.equal(btn.getAttribute('aria-expanded'), 'false', 'aria-expanded must reset to false');

// Busy state disables both recovery buttons in popover
vm.runInContext('setBtResetButtonsBusy(true)', sandbox);
assert.equal(recBtn.disabled, true, 'music-recover-bt-btn must disable when busy');
assert.equal(rstBtn.disabled, true, 'music-reset-bt-btn must disable when busy');
vm.runInContext('setBtResetButtonsBusy(false)', sandbox);
assert.equal(recBtn.disabled, false, 'music-recover-bt-btn must re-enable');
assert.equal(rstBtn.disabled, false, 'music-reset-bt-btn must re-enable');

// Notification listener indicator dot on More button
notifPermEnabled = false;
vm.runInContext('updateHardwareStatus(true)', sandbox);
assert.equal(badge.style.display, 'block', 'Amber badge dot must show on More button when notification permission is missing');
assert.equal(notifBtn.classList.contains('hidden'), false, 'Activar Lectura BT must be visible in submenu when permission is missing');

notifPermEnabled = true;
vm.runInContext('updateHardwareStatus(true)', sandbox);
assert.equal(badge.style.display, 'none', 'Amber badge dot must hide once notification permission is granted');
assert.equal(notifBtn.classList.contains('hidden'), true, 'Activar Lectura BT must hide once permission is granted');

console.log('ALL v1.1.12 MUSIC OVERFLOW SUBMENU TESTS PASSED!');

import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const html = fs.readFileSync('joy_os_v1_production.html', 'utf8');
const assetHtml = fs.readFileSync('app/src/main/assets/www/index.html', 'utf8');
const gradle = fs.readFileSync('app/build.gradle.kts', 'utf8');
const otaKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/OtaUpdateManager.kt', 'utf8');
const mainKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/MainActivity.kt', 'utf8');
const bridgeKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/bridge/AndroidBridge.kt', 'utf8');

// 0. Byte-identical HTML mirror & 6-file version sync (>= v1.1.20 / code 33)
assert.equal(html, assetHtml, 'joy_os_v1_production.html and assets/www/index.html must be byte-identical');
const vcMatch = gradle.match(/versionCode\s*=\s*(\d+)/);
const vnMatch = gradle.match(/versionName\s*=\s*"([^"]+)"/);
assert.ok(vcMatch && Number(vcMatch[1]) >= 33, 'Gradle versionCode must be >= 33');
const ver = vnMatch ? vnMatch[1] : '';
assert.ok(ver && html.includes(`JOYOS_PROD_VER=${ver}`) && html.includes(`const JOYOS_VERSION = '${ver}';`), 'HTML version must match Gradle');
assert.ok(otaKt.includes(`JoyOS-Automotive-Launcher/${ver}`), 'OtaUpdateManager UA must match Gradle');
assert.ok(mainKt.includes(`JoyOS/${ver}`), 'MainActivity UA must match Gradle');
assert.ok(bridgeKt.includes(`?: "${ver}"`), 'AndroidBridge fallback version must match Gradle');

// 1. Static checks for timed Pico y Placa schedule helpers
assert.ok(html.includes('function getPicoYPlacaSchedule('), 'HTML must define getPicoYPlacaSchedule()');
assert.ok(html.includes('function buildTimedPicoResult('), 'HTML must define buildTimedPicoResult()');
assert.ok(html.includes('function buildHomeLegalNoticePayload('), 'HTML must define buildHomeLegalNoticePayload()');
assert.ok(html.includes('window._joyLastPicoSig'), 'handleClockOrDateSync must track Pico y Placa time-window boundary transitions');

// 2. Runtime VM Verification (Popayán 7:00 AM - 8:00 PM & Bogotá 6:00 AM - 9:00 PM + live boundary flip)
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

// Helper to create local-time Date on Tuesday 2026-11-24 (in Popayán, Tuesday restricts digits 1 and 2!)
const RealDate = Date;
function makeLocalTue(hour, min) {
  return new RealDate(2026, 10, 24, hour, min, 0);
}
let fakeNowMs = makeLocalTue(6, 30).getTime(); // Start at 6:30 AM Tuesday!
class MockDate extends RealDate {
  constructor(...args) {
    if (args.length === 0) super(fakeNowMs);
    else super(...args);
  }
  static now() { return fakeNowMs; }
}

const store = new Map([
  ['joyos_v8_r5_vehicle', JSON.stringify({
    plate: 'LCR042',
    city: 'Popayán',
    cityAutoGps: false,
    soatDays: 180,
    rtmDays: 180
  })]
]);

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
  console, Math, Date: MockDate, JSON, Number, String, Boolean, Array, Object, RegExp, Error, Promise, Map, Set,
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
  navigator: { userAgent: 'Mozilla/5.0 Chrome/61.0.3163.98 JoyOS/1.1.20', onLine: true, platform: 'Linux armv7l' },
  location: { href: 'file:///android_asset/www/index.html', reload() {} },
  document: fakeDoc,
  Audio: function () { return { addEventListener() {}, pause() {}, play() { return Promise.resolve(); }, removeAttribute() {}, src: '', paused: true }; },
  Image: function () { return {}; },
  fetch: () => Promise.resolve({ ok: true, json: () => Promise.resolve({}) }),
  AndroidBridge: {
    getAppVersion: () => '1.1.20',
    getMasterVolume: () => 15,
    getWifiStatus: () => JSON.stringify({ enabled: true, connected: true, ssid: 'JF5RCHO', ip: '192.168.43.100' }),
    getBluetoothStatus: () => JSON.stringify({ enabled: true, connected: true, phoneConnected: true, device: 'JF5RCHO' }),
    getBluetoothBondedDevices: () => '[]',
    getCallStatus: () => JSON.stringify({ active: false, state: 'idle' }),
    getBatteryStatus: () => JSON.stringify({ voltage: '14.1' }),
    getCpuTemperature: () => 49,
    getSystemRamInfo: () => JSON.stringify({ usedGb: '0,90', totalGb: '2,0', availMb: 1120 }),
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

// 2a. Popayán Tuesday (digits 1 & 2 restricted 7:00 AM - 8:00 PM) for LCR042:
// Before 7:00 AM (6:30 AM & 6:59 AM) -> FREE (before_window)
const r630 = vm.runInContext(`computeRealPicoYPlaca('LCR042', 'Popayán', new Date(2026, 10, 24, 6, 30, 0))`, sandbox);
assert.equal(r630.restricted, false, 'At 6:30 AM in Popayán, LCR042 must NOT be restricted yet');
assert.equal(r630.phase, 'before_window', 'At 6:30 AM on restricted day, phase must be before_window');
assert.ok(r630.label.includes('7:00 a. m.'), `6:30 AM label should mention 7:00 a. m. (got: ${r630.label})`);

const r659 = vm.runInContext(`computeRealPicoYPlaca('LCR042', 'Popayán', new Date(2026, 10, 24, 6, 59, 0))`, sandbox);
assert.equal(r659.restricted, false, 'At 6:59 AM in Popayán, LCR042 must still be free');

// At 7:00 AM through 7:59 PM -> RESTRICTED (active)
const r700 = vm.runInContext(`computeRealPicoYPlaca('LCR042', 'Popayán', new Date(2026, 10, 24, 7, 0, 0))`, sandbox);
assert.equal(r700.restricted, true, 'At 7:00 AM in Popayán, LCR042 must become restricted');
assert.equal(r700.phase, 'active', 'At 7:00 AM, phase must be active');
assert.ok(r700.label.includes('8:00 p. m.'), `Active Popayán label should mention 8:00 p. m. (got: ${r700.label})`);

const r1959 = vm.runInContext(`computeRealPicoYPlaca('LCR042', 'Popayán', new Date(2026, 10, 24, 19, 59, 0))`, sandbox);
assert.equal(r1959.restricted, true, 'At 7:59 PM in Popayán, LCR042 must still be restricted');

// At 8:00 PM onwards (20:00 & 22:15) -> FREE (after_window)
const r2000 = vm.runInContext(`computeRealPicoYPlaca('LCR042', 'Popayán', new Date(2026, 10, 24, 20, 0, 0))`, sandbox);
assert.equal(r2000.restricted, false, 'At 8:00 PM in Popayán, Pico y Placa has ended -> must be free');
assert.equal(r2000.phase, 'after_window', 'At 8:00 PM, phase must be after_window');
assert.ok(r2000.label.includes('Terminó') && r2000.label.includes('8:00 p. m.'), `8:00 PM label should state Terminó a las 8:00 p. m. (got: ${r2000.label})`);

const r2215 = vm.runInContext(`computeRealPicoYPlaca('LCR042', 'Popayán', new Date(2026, 10, 24, 22, 15, 0))`, sandbox);
assert.equal(r2215.restricted, false, 'At 10:15 PM in Popayán, Pico y Placa must be free');

// Non-restricted digit on Tuesday (e.g. LCR048) -> free all day
const rOther = vm.runInContext(`computeRealPicoYPlaca('LCR048', 'Popayán', new Date(2026, 10, 24, 14, 0, 0))`, sandbox);
assert.equal(rOther.restricted, false, 'Non-restricted digit must remain free during 7am-8pm');
assert.equal(rOther.phase, 'free', 'Non-restricted digit phase must be free');

// 2b. Bogotá uses 6:00 AM - 9:00 PM (even day 24 restricts 1..5, so LCR042 is restricted 6am-9pm)
const bog550 = vm.runInContext(`computeRealPicoYPlaca('LCR042', 'Bogotá', new Date(2026, 10, 24, 5, 50, 0))`, sandbox);
assert.equal(bog550.restricted, false, 'Bogotá at 5:50 AM must be free (before 6:00 AM)');
const bog610 = vm.runInContext(`computeRealPicoYPlaca('LCR042', 'Bogotá', new Date(2026, 10, 24, 6, 10, 0))`, sandbox);
assert.equal(bog610.restricted, true, 'Bogotá at 6:10 AM must be restricted');
const bog2030 = vm.runInContext(`computeRealPicoYPlaca('LCR042', 'Bogotá', new Date(2026, 10, 24, 20, 30, 0))`, sandbox);
assert.equal(bog2030.restricted, true, 'Bogotá at 8:30 PM must still be restricted until 9:00 PM');
const bog2100 = vm.runInContext(`computeRealPicoYPlaca('LCR042', 'Bogotá', new Date(2026, 10, 24, 21, 0, 0))`, sandbox);
assert.equal(bog2100.restricted, false, 'Bogotá at 9:00 PM must be free');

// 2c. Live automatic boundary transitions inside handleClockOrDateSync() at 6:30 -> 7:00 AM -> 8:00 PM!
vm.runInContext('window._joyBootInProgress = false; state.tab = "home"; recomputeR5LegalStatus(); showHomeFloatingNotice(true);', sandbox);
let banner = vm.runInContext('notifQueue.find(n => n.dedupKey === "home_legal_notice")', sandbox);
assert.equal(banner.title, 'Puedes salir ahora', 'At 6:30 AM, Home banner must say Puedes salir ahora');
assert.ok(banner.tag.includes('7:00 a. m.'), 'At 6:30 AM, Home banner tag must warn Pico y Placa starts 7:00 a. m.');

// Advance live clock to 7:00 AM -> must flip automatically to restricted!
fakeNowMs = makeLocalTue(7, 0).getTime();
vm.runInContext('handleClockOrDateSync();', sandbox);
assert.equal(vm.runInContext('r5State.picoRestricted', sandbox), true, 'Crossing 7:00 AM must flip r5State.picoRestricted to true automatically');
banner = vm.runInContext('notifQueue.find(n => n.dedupKey === "home_legal_notice")', sandbox);
assert.ok(banner.title.includes('No puedes salir · Pico y Placa (Popayán)'), 'Crossing 7:00 AM must update Home banner in place to No puedes salir');
assert.ok(banner.tag.includes('8:00 p. m.'), 'Active banner tag must state Vigente hasta las 8:00 p. m.');

// Advance live clock to 8:00 PM -> must flip automatically back to free (Ya puedes salir)!
fakeNowMs = makeLocalTue(20, 0).getTime();
vm.runInContext('handleClockOrDateSync();', sandbox);
assert.equal(vm.runInContext('r5State.picoRestricted', sandbox), false, 'Crossing 8:00 PM must flip r5State.picoRestricted to false automatically');
banner = vm.runInContext('notifQueue.find(n => n.dedupKey === "home_legal_notice")', sandbox);
assert.equal(banner.title, 'Ya puedes salir', 'Crossing 8:00 PM must update Home banner in place to Ya puedes salir');
assert.ok(banner.tag.includes('8:00 p. m.'), 'After 8:00 PM banner tag must indicate Pico y Placa terminó 8:00 p. m.');

console.log('ALL V1.1.20 PICO Y PLACA TIME-WINDOW SCHEDULE TESTS PASSED (100%)!');

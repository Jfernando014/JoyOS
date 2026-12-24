import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const html = fs.readFileSync('joy_os_v1_production.html', 'utf8');
const assetHtml = fs.readFileSync('app/src/main/assets/www/index.html', 'utf8');
const gradle = fs.readFileSync('app/build.gradle.kts', 'utf8');
const otaKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/OtaUpdateManager.kt', 'utf8');
const mainKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/MainActivity.kt', 'utf8');
const bridgeKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/bridge/AndroidBridge.kt', 'utf8');

// 0. Byte-identical HTML mirror & 6-file version sync (>= v1.1.21 / code 34)
assert.equal(html, assetHtml, 'joy_os_v1_production.html and assets/www/index.html must be byte-identical');
const vcMatch = gradle.match(/versionCode\s*=\s*(\d+)/);
const vnMatch = gradle.match(/versionName\s*=\s*"([^"]+)"/);
assert.ok(vcMatch && Number(vcMatch[1]) >= 34, 'Gradle versionCode must be >= 34');
const ver = vnMatch ? vnMatch[1] : '';
assert.ok(ver && html.includes(`JOYOS_PROD_VER=${ver}`) && html.includes(`const JOYOS_VERSION = '${ver}';`), 'HTML version must match Gradle');
assert.ok(otaKt.includes(`JoyOS-Automotive-Launcher/${ver}`), 'OtaUpdateManager UA must match Gradle');
assert.ok(mainKt.includes(`JoyOS/${ver}`), 'MainActivity UA must match Gradle');
assert.ok(bridgeKt.includes(`?: "${ver}"`), 'AndroidBridge fallback version must match Gradle');

// 1. Static presence of offline Colombia holiday engine
assert.ok(html.includes('function getGregorianEasterSunday('), 'HTML must implement offline Gregorian Easter calculator');
assert.ok(html.includes('function getColombiaHolidaysForYear('), 'HTML must implement getColombiaHolidaysForYear()');
assert.ok(html.includes('function getColombiaHolidayName('), 'HTML must implement getColombiaHolidayName()');

// 2. Runtime VM Verification (all 18 Colombian holidays for 2026 & 2027 + Home banner)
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

// Start clock on Christmas Day 2026: Friday Dec 25, 2026 at 10:30 AM (normally Friday restricts 7 & 8 in Popayán!)
const RealDate = Date;
let fakeNowMs = new RealDate(2026, 11, 25, 10, 30, 0).getTime();
class MockDate extends RealDate {
  constructor(...args) {
    if (args.length === 0) super(fakeNowMs);
    else super(...args);
  }
  static now() { return fakeNowMs; }
}

const store = new Map([
  ['joyos_v8_r5_vehicle', JSON.stringify({
    plate: 'JOY048', // ends in 8 -> normally restricted Fridays in Popayán!
    city: 'Popayán',
    cityAutoGps: false,
    soatDays: 200,
    rtmDays: 200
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
  navigator: { userAgent: 'Mozilla/5.0 Chrome/61.0.3163.98 JoyOS/1.1.21', onLine: true, platform: 'Linux armv7l' },
  location: { href: 'file:///android_asset/www/index.html', reload() {} },
  document: fakeDoc,
  Audio: function () { return { addEventListener() {}, pause() {}, play() { return Promise.resolve(); }, removeAttribute() {}, src: '', paused: true }; },
  Image: function () { return {}; },
  fetch: () => Promise.resolve({ ok: true, json: () => Promise.resolve({}) }),
  AndroidBridge: {
    getAppVersion: () => '1.1.21',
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

// 2a. Verify all 18 Colombian holidays exist for 2026 & key dates match Ley Emiliani + Easter
const h2026 = vm.runInContext('getColombiaHolidaysForYear(2026)', sandbox);
assert.equal(Object.keys(h2026).length, 18, `Colombia 2026 must have exactly 18 holidays (got ${Object.keys(h2026).length})`);
assert.equal(h2026['01-01'], 'Año Nuevo');
assert.equal(h2026['01-12'], 'Reyes Magos'); // Jan 6 Tue -> Mon Jan 12
assert.equal(h2026['03-23'], 'San José');    // Mar 19 Thu -> Mon Mar 23
assert.equal(h2026['04-02'], 'Jueves Santo');
assert.equal(h2026['04-03'], 'Viernes Santo');
assert.equal(h2026['05-01'], 'Día del Trabajo');
assert.equal(h2026['05-18'], 'Ascensión del Señor');
assert.equal(h2026['06-08'], 'Corpus Christi');
assert.equal(h2026['06-15'], 'Sagrado Corazón');
assert.equal(h2026['06-29'], 'San Pedro y San Pablo');
assert.equal(h2026['07-20'], 'Independencia');
assert.equal(h2026['08-07'], 'Batalla de Boyacá');
assert.equal(h2026['08-17'], 'Asunción de la Virgen'); // Aug 15 Sat -> Mon Aug 17
assert.equal(h2026['10-12'], 'Día de la Raza');
assert.equal(h2026['11-02'], 'Todos los Santos');      // Nov 1 Sun -> Mon Nov 2
assert.equal(h2026['11-16'], 'Independencia de Cartagena'); // Nov 11 Wed -> Mon Nov 16
assert.equal(h2026['12-08'], 'Inmaculada Concepción');
assert.equal(h2026['12-25'], 'Navidad');

// Also sanity-check 2027 Easter (March 28, 2027 -> Jueves Santo Mar 25, Viernes Santo Mar 26)
const h2027 = vm.runInContext('getColombiaHolidaysForYear(2027)', sandbox);
assert.equal(Object.keys(h2027).length, 18, 'Colombia 2027 must have 18 holidays');
assert.equal(h2027['03-25'], 'Jueves Santo');
assert.equal(h2027['03-26'], 'Viernes Santo');

// 2b. Christmas Day 2026 (Friday 10:30 AM) -> JOY048 is FREE despite Friday 7/8 rule in Popayán AND Bogotá!
const popXmas = vm.runInContext(`computeRealPicoYPlaca('JOY048', 'Popayán', new Date(2026, 11, 25, 10, 30, 0))`, sandbox);
assert.equal(popXmas.restricted, false, 'Dec 25 Navidad must be free of Pico y Placa in Popayán');
assert.equal(popXmas.phase, 'holiday', 'Holiday phase must be holiday');
assert.equal(popXmas.holidayName, 'Navidad');
assert.ok(popXmas.label.includes('Festivo') && popXmas.label.includes('Navidad'), `Holiday label should include Festivo + Navidad (got: ${popXmas.label})`);

const bogXmas = vm.runInContext(`computeRealPicoYPlaca('JOY048', 'Bogotá', new Date(2026, 11, 25, 10, 30, 0))`, sandbox);
assert.equal(bogXmas.restricted, false, 'Dec 25 Navidad must also be free in Bogotá');
assert.equal(bogXmas.phase, 'holiday');

// 2c. Non-holiday weekday (Thursday Dec 24, 2026 10:30 AM -> digits 5 & 6 restricted in Popayán) still works!
const dec24 = vm.runInContext(`computeRealPicoYPlaca('JOY046', 'Popayán', new Date(2026, 11, 24, 10, 30, 0))`, sandbox);
assert.equal(dec24.restricted, true, 'Non-holiday Dec 24 10:30 AM must still restrict digit 6 in Popayán');

// 2d. Home banner on Christmas Day shows Festivo · Hoy puedes salir
vm.runInContext('window._joyBootInProgress = false; state.tab = "home"; recomputeR5LegalStatus(); showHomeFloatingNotice(true);', sandbox);
const banner = vm.runInContext('notifQueue.find(n => n.dedupKey === "home_legal_notice")', sandbox);
assert.equal(banner.title, 'Festivo · Hoy puedes salir', 'Holiday Home banner must show Festivo · Hoy puedes salir');
assert.ok(banner.tag.includes('Navidad') && banner.tag.includes('Sin Pico y Placa'), `Holiday banner tag must mention Navidad · Sin Pico y Placa (got: ${banner.tag})`);

console.log('ALL V1.1.21 COLOMBIA HOLIDAYS PICO Y PLACA TESTS PASSED (100%)!');

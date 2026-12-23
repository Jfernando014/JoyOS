import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const html = fs.readFileSync('joy_os_v1_production.html', 'utf8');
const assetHtml = fs.readFileSync('app/src/main/assets/www/index.html', 'utf8');
const gradle = fs.readFileSync('app/build.gradle.kts', 'utf8');
const otaKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/OtaUpdateManager.kt', 'utf8');
const mainKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/MainActivity.kt', 'utf8');
const bridgeKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/bridge/AndroidBridge.kt', 'utf8');

// 0. Byte-identical HTML mirror & 6-file version sync (>= v1.1.19 / code 32)
assert.equal(html, assetHtml, 'joy_os_v1_production.html and assets/www/index.html must be byte-identical');
const vcMatch = gradle.match(/versionCode\s*=\s*(\d+)/);
const vnMatch = gradle.match(/versionName\s*=\s*"([^"]+)"/);
assert.ok(vcMatch && Number(vcMatch[1]) >= 32, 'Gradle versionCode must be >= 32');
const ver = vnMatch ? vnMatch[1] : '';
assert.ok(ver && html.includes(`JOYOS_PROD_VER=${ver}`) && html.includes(`const JOYOS_VERSION = '${ver}';`), 'HTML version must match Gradle');
assert.ok(otaKt.includes(`JoyOS-Automotive-Launcher/${ver}`), 'OtaUpdateManager UA must match Gradle');
assert.ok(mainKt.includes(`JoyOS/${ver}`), 'MainActivity UA must match Gradle');
assert.ok(bridgeKt.includes(`?: "${ver}"`), 'AndroidBridge fallback version must match Gradle');

// 1. Pillar 10: Non-intrusive SWC / physical key observer in MainActivity + Mini HUD in HTML
assert.ok(mainKt.includes('import android.view.KeyEvent'), 'MainActivity must import android.view.KeyEvent');
assert.ok(mainKt.includes('override fun dispatchKeyEvent(event: KeyEvent): Boolean'), 'MainActivity must override dispatchKeyEvent()');
const dkeMatch = mainKt.match(/override fun dispatchKeyEvent\(event: KeyEvent\): Boolean \{([\s\S]*?)\n    \}/);
assert.ok(dkeMatch, 'dispatchKeyEvent body must be parseable');
assert.ok(
  dkeMatch[1].includes('KEYCODE_VOLUME_UP') &&
  dkeMatch[1].includes('KEYCODE_VOLUME_DOWN') &&
  dkeMatch[1].includes('KEYCODE_VOLUME_MUTE') &&
  dkeMatch[1].includes('KEYCODE_MEDIA_NEXT') &&
  dkeMatch[1].includes('KEYCODE_MEDIA_PREVIOUS') &&
  dkeMatch[1].includes('KEYCODE_MEDIA_PLAY_PAUSE'),
  'dispatchKeyEvent must observe hardware volume and media SWC keys'
);
assert.ok(dkeMatch[1].includes('return super.dispatchKeyEvent(event)'), 'dispatchKeyEvent must NEVER swallow hardware keys');
assert.ok(dkeMatch[1].includes('window.onHardwareKeyEvent'), 'dispatchKeyEvent must notify window.onHardwareKeyEvent');
assert.ok(html.includes('id="joy-hw-hud"') && html.includes('window.onHardwareKeyEvent = function'), 'HTML must define #joy-hw-hud and window.onHardwareKeyEvent');

// 2. Pillar 9: Offline Trip Log + COP Fuel Cost + Backup Integration
assert.ok(html.includes('id="trip-history-overlay"') && html.includes('function trackActiveTripSample(') && html.includes('function finalizeActiveTrip('),
  'HTML must define Trip History modal and Trip Log engine');
assert.ok(html.includes("'joyos_v1_trip_history'"), 'Trip history storage key must be included in JOYOS_BACKUP_KEYS');
assert.ok(html.includes('Historial de viajes (Trip Log)') && html.includes('Precio gasolina (COP / gal)'),
  'Settings Vehículo must expose Trip Log action and COP fuel price slider');

// 3. Pillar 11: Clean repo hygiene (archived prototypes, zero clutter in root)
assert.ok(fs.existsSync('archive/prototype_v7_joy.html') && !fs.existsSync('prototype_v7_joy.html'), 'prototype_v7_joy.html must be archived in archive/');
assert.ok(fs.existsSync('archive/prototype_v8_joy.html') && !fs.existsSync('prototype_v8_joy.html'), 'prototype_v8_joy.html must be archived in archive/');
assert.ok(fs.existsSync('archive/tailwindcss.min.js') && !fs.existsSync('js/tailwindcss.min.js'), 'Unused tailwindcss.min.js must be archived in archive/');

// 4. Runtime VM Verification (Cold boot lazy Settings DOM + SWC Mini HUD + Trip Log COP calculation)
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
let ajListWrites = 0;
function makeEl(id) {
  if (id && els.has(id)) return els.get(id);
  let _inner = '';
  const el = {
    id: id || '',
    className: '',
    classList: makeClassList(id === 'profile-selector-overlay' || id === 'trip-history-overlay' ? ['hidden'] : []),
    style: { setProperty(k, v) { this[k] = v; }, removeProperty(k) { delete this[k]; } },
    dataset: {},
    attrs: {},
    textContent: '',
    get innerHTML() { return _inner; },
    set innerHTML(v) {
      if (id === 'aj-list') ajListWrites++;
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
  navigator: { userAgent: 'Mozilla/5.0 Chrome/61.0.3163.98 JoyOS/1.1.19', onLine: true, platform: 'Linux armv7l' },
  location: { href: 'file:///android_asset/www/index.html', reload() {} },
  document: fakeDoc,
  Audio: function () { return { addEventListener() {}, pause() {}, play() { return Promise.resolve(); }, removeAttribute() {}, src: '', paused: true }; },
  Image: function () { return {}; },
  fetch: () => Promise.resolve({ ok: true, json: () => Promise.resolve({}) }),
  AndroidBridge: {
    getAppVersion: () => '1.1.19',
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

// 4a. Pillar 7 Cold Boot: Heavy #aj-list DOM must stay lazy (0 builds at cold start on Home tab)
assert.equal(ajListWrites, 0, 'Cold boot on Home tab must skip synchronous #aj-list DOM construction');
vm.runInContext("openSettingsSubView('more');", sandbox);
assert.ok(ajListWrites >= 1, 'Opening Settings -> Más Ajustes must lazily build #aj-list on demand');

// 4b. Pillar 10 SWC Mini HUD: hardware volume & media events sync state and show non-blocking HUD
vm.runInContext("window.onHardwareKeyEvent({ type: 'volume', action: 'up', vol: 21, muted: false });", sandbox);
assert.equal(vm.runInContext('state.vol', sandbox), 21, 'Hardware volume key must sync state.vol to 21');
assert.equal(els.get('joy-hw-hud').classList.contains('show'), true, 'Hardware volume key must show #joy-hw-hud');
assert.equal(els.get('joy-hw-hud-label').textContent, 'Volumen 21 / 30', 'Mini HUD must display exact volume ratio');
assert.equal(els.get('joy-hw-hud-fill').style.width, '70%', 'Mini HUD bar width must match 21/30 = 70%');

vm.runInContext("window.onHardwareKeyEvent({ type: 'media', action: 'next' });", sandbox);
assert.equal(els.get('joy-hw-hud-label').textContent, 'Siguiente pista', 'Media NEXT SWC key must display Siguiente pista in Mini HUD');
assert.equal(els.get('joy-hw-hud-bar').classList.contains('hidden'), true, 'Media SWC HUD must hide volume progress bar');

// 4c. Pillar 9 Automatic Offline Trip Log + COP cost
const t0 = 1_735_000_000_000;
vm.runInContext('state.obdConnected = true; state.fuelPriceCopGal = 16000; state.tripKm = 0; state.speed = 40; state.rpm = 2100; state.obdTemp = 88; state.voltage = 14.1; state.fuelCons = 13.0;', sandbox);
vm.runInContext(`trackActiveTripSample(${t0});`, sandbox);
// Drive 12.4 km with peak 74 km/h and 93C coolant
vm.runInContext('state.tripKm = 6.2; state.speed = 74; state.obdTemp = 93; state.voltage = 13.8;', sandbox);
vm.runInContext(`trackActiveTripSample(${t0 + 600000});`, sandbox);
vm.runInContext('state.tripKm = 12.4; state.speed = 46; state.obdTemp = 91; state.voltage = 14.3;', sandbox);
vm.runInContext(`trackActiveTripSample(${t0 + 1200000});`, sandbox);
// Stop & turn engine off for >= 15s -> auto-finalize trip!
vm.runInContext('state.speed = 0; state.rpm = 0;', sandbox);
vm.runInContext(`trackActiveTripSample(${t0 + 1205000});`, sandbox);
assert.equal(vm.runInContext('tripHistoryList.length', sandbox), 0, 'Trip must not finalize before 15s engine-off debounce');
vm.runInContext(`trackActiveTripSample(${t0 + 1222000});`, sandbox);
assert.equal(vm.runInContext('tripHistoryList.length', sandbox), 1, 'Sustained engine-off stop after >=0.5 km must auto-save trip');

const savedTrip = vm.runInContext('tripHistoryList[0]', sandbox);
assert.equal(savedTrip.distanceKm, 12.4, 'Saved trip distance must be 12.4 km');
assert.equal(savedTrip.maxSpeedKmh, 74, 'Saved trip peak speed must be 74 km/h');
assert.equal(savedTrip.maxCoolantC, 93, 'Saved trip peak coolant must be 93 C');
assert.equal(savedTrip.minVolt, 13.8, 'Saved trip min voltage must be 13.8V');
assert.equal(savedTrip.maxVolt, 14.3, 'Saved trip max voltage must be 14.3V');
assert.ok(savedTrip.estCostCop > 3000 && savedTrip.estCostCop < 5000, `Estimated COP cost for 12.4km @ 13km/L & $16k/gal must be ~4000 COP (got ${savedTrip.estCostCop})`);

// Modal renders summary + list cleanly
vm.runInContext('openTripHistoryModal();', sandbox);
assert.equal(els.get('trip-history-overlay').classList.contains('hidden'), false, 'openTripHistoryModal must open overlay');
assert.ok(els.get('trip-log-summary').innerHTML.includes('12,4 km') && els.get('trip-log-list').innerHTML.includes('COP'),
  'Trip history modal must display formatted distance and COP cost');

// Micro-movement < 0.5 km must NOT pollute Trip Log
vm.runInContext('state.tripKm = 12.6; state.speed = 12; state.rpm = 1200;', sandbox);
vm.runInContext(`trackActiveTripSample(${t0 + 1300000});`, sandbox);
assert.equal(vm.runInContext(`finalizeActiveTrip('manual', ${t0 + 1310000})`, sandbox), null, 'Trips shorter than 0.5 km must not be persisted');
assert.equal(vm.runInContext('tripHistoryList.length', sandbox), 1, 'Short <0.5 km movement must not add noise entry');

console.log('ALL V1.1.19 TRIP LOG, SWC HUD, COLD BOOT & REPO HYGIENE TESTS PASSED (100%)!');

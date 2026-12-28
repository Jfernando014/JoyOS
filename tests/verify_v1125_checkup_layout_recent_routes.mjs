import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const html = fs.readFileSync('joy_os_v1_production.html', 'utf8');
const assetHtml = fs.readFileSync('app/src/main/assets/www/index.html', 'utf8');
const obdKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/ObdBleManager.kt', 'utf8');
const gradle = fs.readFileSync('app/build.gradle.kts', 'utf8');

// 1. Byte-identical HTML mirror & Gradle sanity
assert.equal(html, assetHtml, 'joy_os_v1_production.html and app/src/main/assets/www/index.html must be byte-identical');
const vcMatch = gradle.match(/versionCode\s*=\s*(\d+)/);
assert.ok(vcMatch && Number(vcMatch[1]) >= 37, 'versionCode must be >= 37');

// 2. No "Pre-Viaje" user-facing labels anywhere in HTML or ObdBleManager report strings
assert.ok(!/pre-viaje/i.test(html), 'HTML must not contain any "Pre-Viaje" label');
assert.ok(!/pre-viaje/i.test(obdKt), 'ObdBleManager.kt must not emit "pre-viaje" text in checkup output');
assert.ok(html.includes('id="ck-fs-checkup-btn"') && html.includes('id="ck-mini-checkup-btn"'),
  'Cockpit Checkup buttons must exist');
assert.ok(html.includes('Chequeo · Balance Completo OBD-II'), 'Checkup modal title must say Chequeo');
assert.ok(html.includes('Chequeo OBD2 (Balance completo)'), 'Settings -> Vehículo must say Chequeo OBD2 (Balance completo)');
assert.ok(html.includes('Balance y Recomendaciones<'), 'Recommendations heading must say Balance y Recomendaciones');

// 3. Chrome 61 overlap-proof Checkup modal CSS & mount invariants
assert.ok(html.includes('.obd-ck-body {\n      display: block;') || html.includes('.obd-ck-body {\r\n      display: block;'),
  '.obd-ck-body must use display: block so Chrome 61 never crushes/overlaps flex-column children');
assert.ok(html.includes('.obd-ck-grid {\n      display: grid;') || html.includes('.obd-ck-grid {\r\n      display: grid;'),
  '.obd-ck-grid must exist');
assert.ok(html.includes('grid-gap: 10px;') && html.includes('.obd-ck-grid.is-single'),
  '.obd-ck-grid must use Chrome 61 grid-gap and handle single-item full-width rows');
assert.ok(html.includes("(document.getElementById('tablet-viewport') || document.body).appendChild(ov);"),
  'OBD2 modals must mount inside #tablet-viewport to inherit --accent/--ink/--mute and light/dark themes');
assert.ok(!html.includes('grid-template-columns:repeat(2,minmax(0,1fr));gap:8px;'),
  'Inline Chrome 66+ unprefixed grid gap must be removed from Checkup modal');

// 4. Map "DESTINO Y RUTA · IR A" has ZERO Waze/Maps buttons and uses dynamic #map-quick-dests-grid
const mapRightStart = html.indexOf('id="map-right-col"');
const mapMusicStart = html.indexOf('id="map-media-glow"', mapRightStart);
assert.ok(mapRightStart > 0 && mapMusicStart > mapRightStart, 'Must locate #map-right-col Destino y Ruta section');
const destCardHtml = html.slice(mapRightStart, mapMusicStart);
assert.ok(destCardHtml.includes('id="map-quick-dests-grid"'), 'Destino y Ruta card must contain #map-quick-dests-grid');
assert.ok(!destCardHtml.includes("launchNavAppWithActiveDest('waze')") && !destCardHtml.includes("launchNavAppWithActiveDest('maps')"),
  'Destino y Ruta card must NOT contain Waze or Maps buttons');
assert.ok(!destCardHtml.includes('id="home-dest-0"') && !destCardHtml.includes('id="home-dest-1"'),
  'Legacy Waze/Maps chip IDs must be removed from Destino y Ruta');

// 5. Runtime JS VM verification (Checkup layout + Destino y Ruta 0/1/2/3+ recents & Casa fallback)
const scriptMatches = [...html.matchAll(/<script>([\s\S]*?)<\/script>/g)];
const mainJs = scriptMatches[scriptMatches.length - 1][1];
assert.ok(!mainJs.includes('?.') && !mainJs.includes('??'), 'Main JS must stay 100% Chrome 61 ES2017 compatible');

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
    scrollTop: 0,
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
  navigator: { userAgent: 'Mozilla/5.0 Chrome/61.0.3163.98 JoyOS/1.1.25', onLine: true, platform: 'Linux armv7l' },
  location: { href: 'file:///android_asset/www/index.html', reload() {} },
  document: {
    documentElement: makeEl('html'),
    body: makeEl('body'),
    head: makeEl('head'),
    getElementById: (id) => {
      if ((id === 'obd-checkup-overlay' || id === 'obd-dtc-modal-overlay') && !els.has(id)) return null;
      return makeEl(id);
    },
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
    getAppVersion: () => '1.1.25',
    getMasterVolume: () => 15,
    runObdHealthCheckupAsync: () => true,
    savePersistentJson: (k, v) => { store.set('native:' + k, v); return true; },
    loadPersistentJson: (k) => store.get('native:' + k) || '',
    getBluetoothStatus: () => JSON.stringify({ enabled: true, connected: false, phoneConnected: false, obdConnected: true }),
    getBluetoothBondedDevices: () => '[]',
    getProfileBluetoothMap: () => '{}',
    saveProfileBluetooth: () => true,
    getWifiStatus: () => JSON.stringify({ enabled: true, connected: false, ssid: 'Desconectado', ip: '' }),
    getHotspotStatus: () => JSON.stringify({ enabled: false }),
    getBatteryStatus: () => JSON.stringify({ voltage: '14.2', source: 'obd2' }),
    getCpuTemperature: () => 44,
    getSystemRamInfo: () => JSON.stringify({ usedGb: '0,9', totalGb: '2,0', availMb: 1100 }),
    getStorageStats: () => JSON.stringify({ mounted: true, freeGb: '25,6', totalGb: '32,0', usedPercent: 20 }),
    getSystemPermissionsStatus: () => JSON.stringify({ grantedCount: 7, totalCount: 7, isDefaultLauncher: true }),
    isNotificationListenerEnabled: () => true,
    getObdSetupStatus: () => JSON.stringify({ connected: true, transport: 'ble', deviceName: 'IOS-Vlink' })
  }
};
sandbox.window = sandbox;
sandbox.self = sandbox;
sandbox.globalThis = sandbox;
vm.createContext(sandbox);
vm.runInContext(mainJs, sandbox);

// Test A: 0 recents & Casa unconfigured -> ONLY Casa full-width card with FIJAR; clicking opens dest picker
vm.runInContext(`
  navState.recents = [];
  navState.home = null;
  navState.activeDest = null;
  _lastMapQuickDestSig = '';
  renderMapQuickDestinations(2.4419, -76.6063);
`, sandbox);
const gridEl = makeEl('map-quick-dests-grid');
assert.equal(gridEl.className, 'map-quick-dests-grid tabular-nums', '0 recents must use 1-column full-width grid');
assert.ok(gridEl.innerHTML.includes('id="map-quick-home-btn"') && gridEl.innerHTML.includes('Casa') && gridEl.innerHTML.includes('FIJAR'),
  '0 recents without Casa must show Casa-only card with FIJAR');
assert.ok(!/waze|google maps/i.test(gridEl.innerHTML), 'Destino y Ruta must never render Waze or Maps');

vm.runInContext('triggerMapQuickHome();', sandbox);
assert.equal(makeEl('map-dest-picker-overlay').classList.contains('is-hidden'), false,
  'Clicking unconfigured Casa must open the destination picker');
assert.ok(makeEl('map-dest-search-status').textContent.includes('Casa'),
  'Clicking unconfigured Casa must guide user to save Casa');

// Test B: 0 recents & Casa configured -> ONLY Casa full-width card with distance & IR; clicking routes to Casa
vm.runInContext(`
  navState.recents = [];
  navState.home = { name: 'Mi Casa', subtitle: 'Barrio Modelo', lat: 2.4520, lon: -76.6010 };
  navState.activeDest = null;
  _lastMapQuickDestSig = '';
  renderMapQuickDestinations(2.4419, -76.6063);
`, sandbox);
assert.ok(gridEl.innerHTML.includes('Casa · Mi Casa') && gridEl.innerHTML.includes('km') && gridEl.innerHTML.includes('>IR<'),
  '0 recents with Casa saved must display Casa name, live distance and IR badge');
vm.runInContext('triggerMapQuickHome();', sandbox);
assert.equal(vm.runInContext('navState.activeDest && navState.activeDest.name', sandbox), 'Mi Casa',
  'Clicking configured Casa must start routing to Casa');

// Test C: 1 recent -> full-width 1-col card, active highlight when routing
vm.runInContext(`
  navState.recents = [{ name: 'Parque Caldas', subtitle: 'Centro Popayán', lat: 2.4419, lon: -76.6063 }];
  navState.activeDest = navState.recents[0];
  _lastMapQuickDestSig = '';
  renderMapQuickDestinations(2.4500, -76.6100);
`, sandbox);
assert.equal(gridEl.className, 'map-quick-dests-grid tabular-nums', '1 recent must fill full width');
assert.ok(gridEl.innerHTML.includes('id="map-quick-recent-0"') && gridEl.innerHTML.includes('Parque Caldas') && gridEl.innerHTML.includes('is-active') && gridEl.innerHTML.includes('ACTIVA'),
  '1 active recent must render highlighted with ACTIVA badge');

// Test D: 2 recents -> balanced 2-column grid
vm.runInContext(`
  navState.recents = [
    { name: 'Campanario', subtitle: 'CC Popayán', lat: 2.4565, lon: -76.5975 },
    { name: 'Terminal', subtitle: 'Transporte', lat: 2.4490, lon: -76.6140 }
  ];
  navState.activeDest = null;
  _lastMapQuickDestSig = '';
  renderMapQuickDestinations(2.4419, -76.6063);
`, sandbox);
assert.ok(gridEl.className.includes('is-cols-2'), '2 recents must use 2-column balanced grid');
assert.ok(gridEl.innerHTML.includes('map-quick-recent-0') && gridEl.innerHTML.includes('map-quick-recent-1'),
  '2 recents must render both recent destinations');

// Test E: 4 recents -> top 3 in balanced 3-column grid; fixed Casa header shortcut visible; selecting #2 promotes it
vm.runInContext(`
  navState.recents = [
    { name: 'Campanario', subtitle: 'CC', lat: 2.4565, lon: -76.5975 },
    { name: 'Terminal', subtitle: 'Transporte', lat: 2.4490, lon: -76.6140 },
    { name: 'Aeropuerto', subtitle: 'Guillermo León Valencia', lat: 2.4544, lon: -76.6093 },
    { name: 'Cali', subtitle: 'Valle', lat: 3.4516, lon: -76.5320 }
  ];
  navState.activeDest = null;
  _lastMapQuickDestSig = '';
  renderMapQuickDestinations(2.4419, -76.6063);
`, sandbox);
assert.ok(gridEl.className.includes('is-cols-3'), '3+ recents must use 3-column balanced grid');
assert.equal(makeEl('map-header-home-btn').classList.contains('hidden'), false,
  'Fixed Casa header pill must be visible whenever recent routes are displayed');
assert.ok(gridEl.innerHTML.includes('Campanario') && gridEl.innerHTML.includes('Terminal') && gridEl.innerHTML.includes('Aeropuerto'),
  'Top 3 recents must be rendered');
assert.ok(!gridEl.innerHTML.includes('Cali'), '4th older recent must not overflow the 3-slot bar');
vm.runInContext('selectMapQuickRecent(1);', sandbox);
assert.equal(vm.runInContext('navState.activeDest && navState.activeDest.name', sandbox), 'Terminal',
  'Clicking recent chip #1 must set Terminal as active destination');

// Test E2: Removing individual recent & clearing all recents restores Casa-only full-width card and hides header Casa pill
vm.runInContext('openMapDestPicker();', sandbox);
assert.ok(makeEl('map-dest-results-list').innerHTML.includes('removeNavRecent(') && makeEl('map-dest-results-list').innerHTML.includes('clearAllNavRecents('),
  'Destination picker default view must expose individual remove and clear-all recent controls');
vm.runInContext('removeNavRecent(0);', sandbox);
assert.equal(vm.runInContext('navState.recents.length', sandbox), 3, 'removeNavRecent(0) must delete exactly one recent');
vm.runInContext('clearAllNavRecents();', sandbox);
assert.equal(vm.runInContext('navState.recents.length', sandbox), 0, 'clearAllNavRecents() must empty recents');
assert.ok(gridEl.innerHTML.includes('id="map-quick-home-btn"'), 'Clearing all recents must restore Casa-only card');
assert.equal(makeEl('map-header-home-btn').classList.contains('hidden'), true,
  'Fixed Casa header pill must hide when 0 recents (Casa card is already shown full-width)');

// Test F: Checkup modal mounts inside #tablet-viewport & renders overlap-proof classes cleanly
vm.runInContext(`
  state.obdConnected = true;
  openObdCheckupModal();
  window.onObdHealthCheckupResult({
    ok: true,
    timestamp: Date.now(),
    score: 96,
    verdict: 'ready',
    verdictTitle: 'APTO PARA VIAJAR',
    verdictSubtitle: 'Todo óptimo',
    engineRunning: true,
    rpm: 840,
    okCount: 3,
    warnCount: 0,
    failCount: 0,
    storedDtcs: [],
    pendingDtcs: [],
    permanentDtcs: [],
    readiness: { supported: true, readyCount: 2, totalCount: 2, items: [{ name: 'Catalizador', ready: true }, { name: 'Sensor O2', ready: true }] },
    checks: [
      { category: 'electrico', name: 'Alternador y Carga', value: '14.2 V', normalRange: '13.3 - 14.8 V', status: 'ok', detail: 'OK' },
      { category: 'motor', name: 'Códigos de falla ECU', value: '0 fallas', normalRange: '0 fallas', status: 'ok', detail: 'OK' },
      { category: 'motor', name: 'Refrigerante', value: '90 °C', normalRange: '80 - 102 °C', status: 'ok', detail: 'OK' }
    ],
    recommendations: ['Todo en orden']
  });
`, sandbox);
assert.ok(makeEl('tablet-viewport').children.some(c => c.id === 'obd-checkup-overlay'),
  '#obd-checkup-overlay must be appended inside #tablet-viewport');
const ckBody = makeEl('obd-checkup-body').innerHTML;
assert.ok(ckBody.includes('obd-ck-hero') && ckBody.includes('obd-ck-grid is-single') && ckBody.includes('class="obd-ck-grid"') && ckBody.includes('obd-ck-pill'),
  'Checkup report must render Chrome 61-safe hero, single/dual grids, and readiness pills');
assert.ok(!/pre-viaje/i.test(ckBody), 'Rendered Checkup report must not contain "Pre-Viaje"');

console.log('ALL v1.1.25 CHECKUP CHROME 61 LAYOUT & DESTINO Y RUTA RECENT ROUTES CHECKS PASSED!');

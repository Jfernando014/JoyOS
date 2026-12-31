import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const html = fs.readFileSync('joy_os_v1_production.html', 'utf8');
const assetHtml = fs.readFileSync('app/src/main/assets/www/index.html', 'utf8');
const manifest = fs.readFileSync('app/src/main/AndroidManifest.xml', 'utf8');
const bridgeKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/bridge/AndroidBridge.kt', 'utf8');
const mainKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/MainActivity.kt', 'utf8');
const gradle = fs.readFileSync('app/build.gradle.kts', 'utf8');

// 1. HTML mirror & Gradle sanity
assert.equal(html, assetHtml, 'joy_os_v1_production.html and app/src/main/assets/www/index.html must be byte-identical');
const vcMatch = gradle.match(/versionCode\s*=\s*(\d+)/);
assert.ok(vcMatch && Number(vcMatch[1]) >= 39, 'versionCode must be >= 39');

// 2. AndroidManifest permissions & speech queries
assert.ok(manifest.includes('android.permission.RECORD_AUDIO'), 'Manifest must declare RECORD_AUDIO permission');
assert.ok(manifest.includes('android.speech.RecognitionService') && manifest.includes('android.speech.action.RECOGNIZE_SPEECH'),
  'Manifest must declare <queries> for SpeechRecognizer and RECOGNIZE_SPEECH');

// 3. Native Kotlin multi-engine nearby search & voice bridge
assert.ok(bridgeKt.includes('fun searchMapPlacesAsync(reqId: Int, query: String, lat: Double, lon: Double)'),
  'AndroidBridge must expose searchMapPlacesAsync');
assert.ok(bridgeKt.includes('geocode.arcgis.com') && bridgeKt.includes('photon.komoot.io') && bridgeKt.includes('nominatim.openstreetmap.org'),
  'Native place search must combine ArcGIS, Photon, and Nominatim');
assert.ok(!bridgeKt.includes('photon.komoot.io/api/?q=%s&lat=%.5f&lon=%.5f&lang=es') && !html.includes('photon.komoot.io/api/?q=\' + encodeURIComponent(trimmed) +\n          \'&lat=\' + biasLat.toFixed(5) + \'&lon=\' + biasLon.toFixed(5) + \'&lang=es'),
  'Photon URLs must NOT send unsupported lang=es (causes HTTP 400)');
assert.ok(bridgeKt.includes('bbox=%.4f') && html.includes('&bbox='),
  'Photon queries must use local GPS bbox to eliminate distant international noise');
assert.ok(bridgeKt.includes('computePlaceRelevanceScoreKt') && bridgeKt.includes('computeProximityScoreKt') && bridgeKt.includes('enrichStreetAddressQuery'),
  'Native place search must combine relevance+proximity hybrid scoring and city-context enrichment for Colombian street addresses');
assert.ok(mainKt.includes('lastVoicePartialText') && html.includes('openMapDestPicker(null, { noFocus: true })'),
  'Voice recognition must rescue partial transcripts in noisy cabins and avoid popping up keyboard over voice');
assert.ok(bridgeKt.includes('resolveArcGisCategoryForSpanishQuery') && bridgeKt.includes('"Gas Station"') && bridgeKt.includes('"Pharmacy"'),
  'Native place search must map Spanish categories (gasolina, farmacia, etc.) to nearby ArcGIS POI categories');
assert.ok(bridgeKt.includes('d < 65.0 || (d < 220.0 && normalizePlaceText(ex.name) == normName)'),
  'Native deduplication must only merge same physical location, never distinct branches of a chain');
assert.ok(bridgeKt.includes('fun startVoiceNav(): String') && bridgeKt.includes('fun stopVoiceNav(): Boolean'),
  'AndroidBridge must expose startVoiceNav() and stopVoiceNav()');

// 4. MainActivity native voice recognition (SpeechRecognizer + RecognizerIntent fallback + on-demand permission + cleanup)
assert.ok(mainKt.includes('SpeechRecognizer.createSpeechRecognizer') && mainKt.includes('RecognizerIntent.ACTION_RECOGNIZE_SPEECH'),
  'MainActivity must implement SpeechRecognizer inline with RecognizerIntent Activity fallback');
assert.ok(mainKt.includes('ActivityResultContracts.StartActivityForResult()') && mainKt.includes('Manifest.permission.RECORD_AUDIO'),
  'MainActivity must wire ActivityResultLauncher and on-demand RECORD_AUDIO permission');
assert.ok(mainKt.includes('stopNativeVoiceRecognition(silent = true)'),
  'MainActivity.onDestroy must clean up active SpeechRecognizer cleanly');
assert.ok(mainKt.includes('window.onNativeVoiceEvent'),
  'MainActivity must dispatch native voice lifecycle events to window.onNativeVoiceEvent');

// 5. Chrome 61 scroll safety on .map-dest-results, full-width Cockpit music progress track, & zero ES2020+ syntax
assert.ok(html.includes('.map-dest-results {\n      display: block;') || html.includes('.map-dest-results {\r\n      display: block;'),
  '.map-dest-results must use display: block so Chrome 61 never squashes 14 nearby search results');
const ckTrackMatch = html.match(/<div id="cockpit-pill-track"[\s\S]*?>/);
assert.ok(ckTrackMatch && !ckTrackMatch[0].includes('max-w-md') && ckTrackMatch[0].includes('w-full'),
  'Cockpit now-playing progress bar track (#cockpit-pill-track) must span 100% of card width without max-w-md cutoff');
const scriptMatches = [...html.matchAll(/<script>([\s\S]*?)<\/script>/g)];
const mainJs = scriptMatches[scriptMatches.length - 1][1];
assert.ok(!mainJs.includes('?.') && !mainJs.includes('??'), 'Main JS must stay 100% Chrome 61 ES2017 compatible');

// 6. Runtime JS VM verification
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

const nativeSearchCalls = [];
let nativeVoiceStarts = 0;
let nativeVoiceStops = 0;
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
  navigator: { userAgent: 'Mozilla/5.0 Chrome/61.0.3163.98 JoyOS/1.1.27', onLine: true, platform: 'Linux armv7l' },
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
    getAppVersion: () => '1.1.27',
    getMasterVolume: () => 15,
    searchMapPlacesAsync: (reqId, query, lat, lon) => {
      nativeSearchCalls.push({ reqId, query, lat, lon });
      // Deliver unsorted results (far first, close second) to test strict proximity ranking
      sandbox.window.onNativeMapSearchResults({
        ok: true,
        reqId,
        results: [
          { name: 'EDS Terpel', subtitle: 'Norte Popayán', lat: 2.4630, lon: -76.5960, source: 'arcgis_cat' },
          { name: 'EDS Terpel', subtitle: 'Calle 5 Centro', lat: 2.4440, lon: -76.6050, source: 'arcgis_cat' },
          { name: 'EDS Terpel', subtitle: 'Bogotá', lat: 4.7110, lon: -74.0721, source: 'arcgis_col' }
        ]
      });
    },
    startVoiceNav: () => {
      nativeVoiceStarts++;
      return JSON.stringify({ ok: true, mode: 'speech_recognizer' });
    },
    stopVoiceNav: () => {
      nativeVoiceStops++;
      return true;
    },
    savePersistentJson: (k, v) => { store.set('native:' + k, v); return true; },
    loadPersistentJson: (k) => store.get('native:' + k) || '',
    getBluetoothStatus: () => JSON.stringify({ enabled: true, connected: false }),
    getBluetoothBondedDevices: () => '[]',
    getProfileBluetoothMap: () => '{}',
    saveProfileBluetooth: () => true,
    getWifiStatus: () => JSON.stringify({ enabled: true, connected: true, ssid: 'Test', ip: '192.168.1.2' }),
    getHotspotStatus: () => JSON.stringify({ enabled: false }),
    getBatteryStatus: () => JSON.stringify({ voltage: '14.2', source: 'obd2' }),
    getCpuTemperature: () => 45,
    getSystemRamInfo: () => JSON.stringify({ usedGb: '0,9', totalGb: '2,0', availMb: 1100 }),
    getStorageStats: () => JSON.stringify({ mounted: true, freeGb: '25,6', totalGb: '32,0', usedPercent: 20 }),
    getSystemPermissionsStatus: () => JSON.stringify({ grantedCount: 7, totalCount: 7, isDefaultLauncher: true }),
    isNotificationListenerEnabled: () => true,
    getObdSetupStatus: () => JSON.stringify({ connected: false })
  }
};
sandbox.window = sandbox;
sandbox.self = sandbox;
sandbox.globalThis = sandbox;
vm.createContext(sandbox);
vm.runInContext(mainJs, sandbox);

// Test A: Proximity ranking & fixed deduplication (never drop distinct same-name branches; drop physical dup <65m)
const rankedTerpel = vm.runInContext(`
  mergeAndRankNearbyPlaces('Terpel', [], [
    { name: 'Terpel', subtitle: 'Bogotá', lat: 4.7110, lon: -74.0721 },
    { name: 'Terpel', subtitle: 'Cali', lat: 3.4516, lon: -76.5320 },
    { name: 'Terpel', subtitle: 'Popayán Norte', lat: 2.4630, lon: -76.5960 },
    { name: 'Terpel', subtitle: 'Popayán Centro', lat: 2.4435, lon: -76.6055 },
    { name: 'Terpel', subtitle: 'Popayán Centro (dup)', lat: 2.4436, lon: -76.6056 }
  ], 2.4419, -76.6063)
`, sandbox);
assert.equal(rankedTerpel.length, 4, 'All 4 distinct Terpel branches must survive; only <65m physical dup removed');
assert.equal(rankedTerpel[0].subtitle, 'Popayán Centro', 'Closest branch (~200m) must be ranked #1');
assert.equal(rankedTerpel[1].subtitle, 'Popayán Norte', 'Second closest branch (~2.6km) must be ranked #2');
assert.equal(rankedTerpel[2].subtitle, 'Cali', 'Regional branch must follow local branches');
assert.equal(rankedTerpel[3].subtitle, 'Bogotá', 'Farthest branch must be last');

// Test B: Exact distant city promotion ("Cali") beats local neighborhood "Santiago de Cali"
const rankedCali = vm.runInContext(`
  mergeAndRankNearbyPlaces('Cali', [], [
    { name: 'Santiago de Cali', subtitle: 'Popayán, Cauca', category: 'Neighborhood', lat: 2.4550, lon: -76.6040 },
    { name: 'Cali', subtitle: 'Valle del Cauca', category: 'City', isMajorAdmin: true, lat: 3.4516, lon: -76.5320 }
  ], 2.4419, -76.6063)
`, sandbox);
assert.equal(rankedCali[0].name, 'Cali', 'Exact major city match must be ranked #1 above local neighborhood');
assert.equal(rankedCali[1].name, 'Santiago de Cali', 'Local partial match must follow right below');

// Test B2: Hybrid relevance demotes auxiliary "Parqueadero Exito" below real "Éxito" even when slightly closer
const rankedExito = vm.runInContext(`
  mergeAndRankNearbyPlaces('Exito', [], [
    { name: 'Parqueadero Exito', subtitle: 'Popayán', category: 'parking', lat: 2.4450, lon: -76.6050 },
    { name: 'Éxito', subtitle: 'Carrera 5, El Centro', category: 'department_store', lat: 2.4465, lon: -76.6045 }
  ], 2.4419, -76.6063)
`, sandbox);
assert.equal(rankedExito[0].name, 'Éxito', 'Main destination Éxito must outrank its closer auxiliary parking node');

// Test B3: Street address enrichment appends nearest Colombian city when omitted
assert.equal(vm.runInContext("enrichStreetAddressQueryJs('Calle 5 # 4-20', 2.4419, -76.6063)", sandbox), 'Calle 5 # 4-20, Popayán',
  'Bare Colombian street address near Popayán must be enriched with city context');

// Test C: Native Kotlin bridge search returns results strictly sorted closest-first
const nativeResults = await vm.runInContext(`
  lastGpsCoords = [2.4419, -76.6063];
  searchMapDestinations('gasolina');
`, sandbox);
assert.equal(nativeSearchCalls.length, 1, 'searchMapDestinations must invoke AndroidBridge.searchMapPlacesAsync');
assert.equal(nativeResults.length, 3, 'All 3 distinct native Terpel branches must be returned');
assert.equal(nativeResults[0].subtitle, 'Calle 5 Centro', 'Nearest native result must be #1');
assert.equal(nativeResults[1].subtitle, 'Norte Popayán', '2nd nearest native result must be #2');

// Test D: Native voice search lifecycle + Spanish command cleaning + Casa voice shortcut
assert.equal(vm.runInContext("cleanSpokenDestinationQuery('llévame a la Terpel más cercana')", sandbox), 'Terpel',
  'Spanish command prefix and proximity suffix must be stripped cleanly');
assert.equal(vm.runInContext("cleanSpokenDestinationQuery('ir a Campanario')", sandbox), 'Campanario');

vm.runInContext('triggerVoiceNav(false);', sandbox);
assert.equal(nativeVoiceStarts, 1, 'triggerVoiceNav must call AndroidBridge.startVoiceNav()');
assert.equal(makeEl('home-voice-label').textContent, 'Escuchando...', 'Voice button must show active listening state');
assert.equal(makeEl('map-dest-picker-overlay').classList.contains('is-hidden'), false, 'Voice button must open destination picker');

vm.runInContext("window.onNativeVoiceEvent({ state: 'partial', text: 'ir a terpel' });", sandbox);
assert.equal(makeEl('map-dest-search-input').value, 'ir a terpel', 'Partial speech must update search input live');

vm.runInContext("window.onNativeVoiceEvent({ state: 'result', text: 'buscar gasolinera más cercana' });", sandbox);
assert.equal(makeEl('home-voice-label').textContent, 'Por voz', 'Voice button must reset after final result');
assert.equal(makeEl('map-dest-search-input').value, 'gasolinera', 'Final speech must populate cleaned destination query');

// Voice direct shortcut to Casa
vm.runInContext(`
  navState.home = { name: 'Mi Casa', subtitle: 'Popayán', lat: 2.4520, lon: -76.6010 };
  navState.activeDest = null;
  window.onNativeVoiceEvent({ state: 'result', text: 'llévame a mi casa' });
`, sandbox);
assert.equal(vm.runInContext('navState.activeDest && navState.activeDest.name', sandbox), 'Mi Casa',
  'Saying "llévame a mi casa" must start routing straight to Casa');

// Test E: Picker default view renders 1-tap nearby category chips
vm.runInContext('renderPickerDefaultView();', sandbox);
const defaultHtml = makeEl('map-dest-results-list').innerHTML;
assert.ok(defaultHtml.includes("triggerQuickNearbySearch('Gasolina'") && defaultHtml.includes("triggerQuickNearbySearch('Farmacia'"),
  'Picker default view must render 1-tap nearby category chips');

// Test F: Toggle stop when already listening & clean reset on unavailable
vm.runInContext('triggerVoiceNav(true); triggerVoiceNav(true);', sandbox);
assert.equal(nativeVoiceStops, 1, 'Tapping voice button while listening must call AndroidBridge.stopVoiceNav()');

vm.runInContext("window.onNativeVoiceEvent({ state: 'unavailable', message: 'Sin motor de voz' });", sandbox);
assert.equal(makeEl('home-voice-label').textContent, 'Por voz', 'Unavailable voice engine must reset button cleanly');
assert.equal(makeEl('map-dest-search-status').textContent, 'Sin motor de voz', 'Unavailable message must be shown clearly to user');

console.log('ALL v1.1.27 NEARBY MAP SEARCH & NATIVE VOICE RECOGNITION CHECKS PASSED!');

import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const html = fs.readFileSync('joy_os_v1_production.html', 'utf8');
const assetHtml = fs.readFileSync('app/src/main/assets/www/index.html', 'utf8');
const gradle = fs.readFileSync('app/build.gradle.kts', 'utf8');
const otaKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/OtaUpdateManager.kt', 'utf8');
const mainKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/MainActivity.kt', 'utf8');
const bridgeKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/bridge/AndroidBridge.kt', 'utf8');

// 0. Byte-identical HTML mirror & 6-file version sync (>= v1.1.24 / code 37)
assert.equal(html, assetHtml, 'joy_os_v1_production.html and assets/www/index.html must be byte-identical');
const vcMatch = gradle.match(/versionCode\s*=\s*(\d+)/);
const vnMatch = gradle.match(/versionName\s*=\s*"([^"]+)"/);
assert.ok(vcMatch && Number(vcMatch[1]) >= 37, 'Gradle versionCode must be >= 37');
const ver = vnMatch ? vnMatch[1] : '';
assert.ok(ver && html.includes(`JOYOS_PROD_VER=${ver}`) && html.includes(`const JOYOS_VERSION = '${ver}';`), 'HTML version must match Gradle');
assert.ok(otaKt.includes(`JoyOS-Automotive-Launcher/${ver}`), 'OtaUpdateManager UA must match Gradle');
assert.ok(mainKt.includes(`JoyOS/${ver}`), 'MainActivity UA must match Gradle');
assert.ok(bridgeKt.includes(`?: "${ver}"`), 'AndroidBridge fallback version must match Gradle');

// 1. Kotlin ColorMatrix tile pre-tinting pipeline in MainActivity.kt
assert.ok(mainKt.includes('import android.graphics.ColorMatrix') && mainKt.includes('import android.graphics.ColorMatrixColorFilter'),
  'MainActivity must import ColorMatrix and ColorMatrixColorFilter');
assert.ok(mainKt.includes('private fun extractJoyStyleParam(url: String): String'), 'MainActivity must parse joyStyle tile param');
assert.ok(mainKt.includes('private fun stripJoyStyleParam(url: String): String'), 'MainActivity must strip joyStyle before CDN request');
assert.ok(mainKt.includes('private fun tintMapTileBytes(rawBytes: ByteArray, style: String)'), 'MainActivity must pre-tint tiles once via ColorMatrix');
for (const style of ['"night"', '"asphalt"', '"silver"', '"amber"']) {
  assert.ok(mainKt.includes(`${style} ->`), `tintMapTileBytes must support ${style} pre-tinting`);
}
assert.ok(mainKt.includes('Bitmap.Config.RGB_565') && mainKt.includes('src?.recycle()') && mainKt.includes('out?.recycle()'),
  'tintMapTileBytes must use lean RGB_565 for opaque tiles and always recycle bitmaps');

// 2. HTML/CSS Mali-450 zero-filter + zero-blur-over-map + lazy offline grid + smart GPS pan
assert.ok(html.includes('html.is-native-car.native-tile-pretint [data-map-style="night"] .joy-map-tiles') &&
  html.includes('html.is-native-car #view-map .map-dest-picker'),
  'CSS must disable live CSS tile filters when .native-tile-pretint is active and disable backdrop-filter over #view-map');
assert.ok(html.includes('function ensureOfflineGridLayerVisible()') && html.includes('function hideOfflineGridLayerIfNative()'),
  'HTML must lazily toggle offline tactical grid layer to eliminate double-canvas overdraw');
assert.ok(html.includes('zoomSnap: isNativeCar ? 1 : 0.5'),
  'Native Leaflet map must snap integer zooms to avoid fractional subpixel scaling on Mali-450');
assert.ok(html.includes('const minDriftM = effSpd <= 2 ? 14.0 : 8.0;'),
  'Native GPS map recenter must suppress traffic-light jitter repaints');

// 3. Runtime VM Verification: native head unit sets .native-tile-pretint, appends &joyStyle=night, and skips eager offline grid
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
    getBoundingClientRect() { return { left: 0, top: 0, width: 600, height: 400, right: 600, bottom: 400 }; },
    getContext() { return null; }
  };
  if (id) els.set(id, el);
  return el;
}

const tileUrlsMounted = [];
const addedLayers = new Set();
let gridLayerCreated = 0;
let panCalls = 0;

const fakeLeaflet = {
  GridLayer: {
    extend(proto) {
      return function FakeGrid(opts) {
        gridLayerCreated++;
        this._isGrid = true;
        this.addTo = (m) => { addedLayers.add(this); return this; };
        this.redraw = () => {};
      };
    }
  },
  tileLayer(url, opts) {
    tileUrlsMounted.push(url);
    const listeners = {};
    return {
      url,
      opts,
      on(ev, fn) { listeners[ev] = fn; return this; },
      fire(ev) { if (listeners[ev]) listeners[ev](); },
      addTo(m) { addedLayers.add(this); return this; }
    };
  },
  divIcon(o) { return o; },
  marker(coords, o) {
    return {
      addTo() { return this; },
      setLatLng() { return this; }
    };
  },
  map(id, opts) {
    let center = { lat: 2.4448, lng: -76.6147 };
    let zoom = 15;
    return {
      _opts: opts,
      setView(c, z) { center = { lat: c[0], lng: c[1] }; if (typeof z === 'number') zoom = z; return this; },
      setMaxZoom() {},
      getZoom() { return zoom; },
      setZoom(z) { zoom = z; },
      getCenter() { return center; },
      panTo(c) { panCalls++; center = { lat: c[0], lng: c[1] }; },
      invalidateSize() {},
      on() {},
      hasLayer(l) { return addedLayers.has(l); },
      removeLayer(l) { addedLayers.delete(l); }
    };
  }
};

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
  L: fakeLeaflet,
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
  navigator: { userAgent: 'Mozilla/5.0 Chrome/61.0.3163.98 JoyOS/1.1.24', onLine: true, platform: 'Linux armv7l' },
  location: { href: 'file:///android_asset/www/index.html', reload() {} },
  document: fakeDoc,
  Audio: function () { return { addEventListener() {}, pause() {}, play() { return Promise.resolve(); }, removeAttribute() {}, src: '', paused: true }; },
  Image: function () { return {}; },
  fetch: () => Promise.resolve({ ok: true, json: () => Promise.resolve({}) }),
  AndroidBridge: {
    getAppVersion: () => '1.1.24',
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

// 3a. Native AndroidBridge sets both is-native-car and native-tile-pretint
assert.equal(fakeDoc.documentElement.classList.contains('is-native-car'), true);
assert.equal(fakeDoc.documentElement.classList.contains('native-tile-pretint'), true,
  'Native head unit with AndroidBridge must enable .native-tile-pretint for zero-CSS-filter maps');

// 3b. initJoyMap on native car skips eager offline canvas grid & requests pre-tinted &joyStyle=night tiles
vm.runInContext('state.theme = "dark"; navState.mapStyle = "night"; initJoyMap();', sandbox);
assert.equal(gridLayerCreated, 0, 'Native head unit must NOT eagerly mount double-canvas offline grid layer');
assert.ok(tileUrlsMounted.some(u => u.includes('&joyStyle=night')),
  `Night map style on native tablet must request pre-tinted &joyStyle=night tiles (got: ${tileUrlsMounted.join(', ')})`);

// 3c. Switching to Day style mounts raw tiles without joyStyle
vm.runInContext('selectJoyMapStyle("day");', sandbox);
assert.ok(tileUrlsMounted[tileUrlsMounted.length - 1].includes('google.com/vt/lyrs=m') &&
  !tileUrlsMounted[tileUrlsMounted.length - 1].includes('joyStyle='),
  'Day map style must request raw untinted tiles');

// 3d. Switching to Asphalt mounts &joyStyle=asphalt
vm.runInContext('selectJoyMapStyle("asphalt");', sandbox);
assert.ok(tileUrlsMounted[tileUrlsMounted.length - 1].includes('&joyStyle=asphalt'),
  'Asphalt map style must request pre-tinted &joyStyle=asphalt tiles');

// 3e. Stopped GPS jitter (7m drift at 0 km/h) must NOT pan the map on native AC8227L!
vm.runInContext('state.tab = "map"; mapFollowCar = true; window._lastMapPanMs = 0;', sandbox);
const pansBefore = panCalls;
vm.runInContext('window.onGpsUpdate({ lat: 2.44486, lon: -76.61470, speed: 0, hasFix: true });', sandbox); // ~6.7m drift
assert.equal(panCalls, pansBefore, 'Small GPS jitter (<14m) while stopped must NOT trigger map repaint');

console.log('ALL V1.1.24 AC8227L MAP GPU TURBO TESTS PASSED (100%)!');

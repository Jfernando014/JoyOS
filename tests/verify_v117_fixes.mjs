import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const html = fs.readFileSync('joy_os_v1_production.html', 'utf8');
const assetHtml = fs.readFileSync('app/src/main/assets/www/index.html', 'utf8');
const gradle = fs.readFileSync('app/build.gradle.kts', 'utf8');
const manifestXml = fs.readFileSync('app/src/main/AndroidManifest.xml', 'utf8');
const mainKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/MainActivity.kt', 'utf8');
const bridgeKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/bridge/AndroidBridge.kt', 'utf8');
const routerKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/OemBluetoothRouter.kt', 'utf8');
const otaKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/OtaUpdateManager.kt', 'utf8');

// 1. Version & sync invariants
assert.equal(html, assetHtml, 'joy_os_v1_production.html and app/src/main/assets/www/index.html must be byte-identical');
const vcMatch = gradle.match(/versionCode\s*=\s*(\d+)/);
const vnMatch = gradle.match(/versionName\s*=\s*"([^"]+)"/);
assert.ok(vcMatch && Number(vcMatch[1]) >= 20, 'Gradle versionCode must be >= 20');
assert.ok(vnMatch && html.includes(`JOYOS_PROD_VER=${vnMatch[1]}`) && html.includes(`const JOYOS_VERSION = '${vnMatch[1]}';`), 'HTML version markers must match Gradle');
assert.ok(otaKt.includes(`JoyOS-Automotive-Launcher/${vnMatch[1]}`), 'OtaUpdateManager UA must match Gradle version');
assert.ok(mainKt.includes(`JoyOS/${vnMatch[1]}`), 'MainActivity WebView UA must match Gradle version');
assert.ok(manifestXml.includes('android:usesCleartextTraffic="true"'), 'Manifest must enable cleartext traffic for HTTP routing fallback');

// 2. Kotlin contracts for all 3 fixes
assert.ok(mainKt.includes('android.bluetooth.avrcp-controller.profile.action.TRACK_EVENT'),
  'MainActivity must listen to AOSP Android 8.1 AVRCP ACTION_TRACK_EVENT');
assert.ok(mainKt.includes('fun pollAvrcpControllerProxy') && mainKt.includes('btProfileProxies[12]'),
  'MainActivity must actively poll btProfileProxies[12] (AVRCP_CONTROLLER)');
assert.ok(mainKt.includes('fun pollActiveBluetoothMedia') && mainKt.includes('onSyncBtMusicNow'),
  'MainActivity must schedule periodic Bluetooth media polling and wire onSyncBtMusicNow');
assert.ok(mainKt.includes('pb.position >= 0L') && mainKt.includes('positionSec = posSec'),
  'MainActivity btMediaReceiver must extract and forward real positionSec');
assert.ok(routerKt.includes('fun refreshNow()'), 'OemBluetoothRouter must expose refreshNow()');

assert.ok(bridgeKt.includes('btPositionStalled') && bridgeKt.includes('put("positionStalled", btPositionStalled)'),
  'AndroidBridge must detect stalled BT playback positions and emit positionStalled');
assert.ok(bridgeKt.includes('fun syncBtMusicNow(): String'), 'AndroidBridge must expose @JavascriptInterface syncBtMusicNow()');
assert.ok(bridgeKt.includes('fun fetchDrivingRouteAsync(') &&
  bridgeKt.includes('https://routing.openstreetmap.de/routed-car/route/v1/driving/') &&
  bridgeKt.includes('https://router.project-osrm.org/route/v1/driving/') &&
  bridgeKt.includes('http://router.project-osrm.org/route/v1/driving/'),
  'AndroidBridge.fetchDrivingRouteAsync must support OSM-DE HTTPS + OSRM HTTPS + OSRM HTTP fallback');

// 3. Runtime VM verification of all 3 fixes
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
    scrollTop: 0,
    scrollHeight: 600,
    clientHeight: 300,
    offsetWidth: 1024,
    offsetHeight: 600,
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

const intervals = [];
const timeouts = [];
let fakeNow = 1_780_000_000_000;
let syncBtNowCalls = 0;
const routeRequests = [];
const drawnPolylines = [];

const RealDate = Date;
class MockDate extends RealDate {
  constructor(...args) {
    super(...(args.length === 0 ? [fakeNow] : args));
  }
  static now() { return fakeNow; }
}

const mockLeaflet = {
  map() {
    return {
      setView() { return this; },
      on() { return this; },
      invalidateSize() {},
      setMaxZoom() {},
      getZoom() { return 15; },
      setZoom() {},
      getCenter() { return { lat: 2.4448, lng: -76.6147 }; },
      panTo() {},
      stop() {},
      removeLayer() {},
      fitBounds() {},
      remove() {}
    };
  },
  GridLayer: { extend(proto) { return function () { return Object.assign({ addTo() { return this; }, redraw() {} }, proto); }; } },
  tileLayer() { return { addTo() { return this; }, on() { return this; } }; },
  divIcon(opts) { return opts; },
  marker() { return { addTo() { return this; }, setLatLng() {} }; },
  latLngBounds(pts) { return { pts }; },
  polyline(latlngs, opts) {
    const rec = { latlngs, opts };
    drawnPolylines.push(rec);
    return {
      addTo() { return this; },
      setStyle(s) { Object.assign(rec.opts, s); }
    };
  }
};

const store = new Map();
const sandbox = {
  console,
  Math,
  Date: MockDate,
  JSON,
  Number,
  String,
  Boolean,
  Array,
  Object,
  RegExp,
  Error,
  Promise,
  Map,
  Set,
  parseInt,
  parseFloat,
  isNaN,
  isFinite,
  encodeURIComponent,
  decodeURIComponent,
  setTimeout: (fn, ms) => { timeouts.push({ fn, ms }); return timeouts.length; },
  clearTimeout: () => {},
  setInterval: (fn, ms) => { intervals.push({ fn, ms }); return intervals.length; },
  clearInterval: () => {},
  requestAnimationFrame: () => 1,
  cancelAnimationFrame: () => {},
  navigator: { onLine: true, userAgent: 'JoyOS/1.1.7' },
  L: mockLeaflet,
  localStorage: {
    getItem: k => (store.has(k) ? store.get(k) : null),
    setItem: (k, v) => store.set(k, String(v)),
    removeItem: k => store.delete(k)
  },
  document: {
    documentElement: makeEl('html'),
    body: makeEl('body'),
    getElementById: id => makeEl(id),
    querySelector: () => makeEl(''),
    querySelectorAll: () => [],
    createElement: tag => makeEl(''),
    addEventListener() {},
    removeEventListener() {}
  },
  Audio: class {
    constructor() { this.paused = true; this.src = ''; }
    pause() { this.paused = true; }
    play() { this.paused = false; return Promise.resolve(); }
    removeAttribute(k) { if (k === 'src') this.src = ''; }
    addEventListener() {}
  },
  Image: class {},
  AndroidBridge: {
    getAppVersion: () => '1.1.7',
    getEffectiveInstalledVersion: () => '1.1.7',
    getMasterVolume: () => 50,
    getBtMusicMetadata: () => '{}',
    syncBtMusicNow: () => { syncBtNowCalls++; return '{}'; },
    fetchDrivingRouteAsync: (reqId, fLat, fLon, tLat, tLon) => {
      routeRequests.push({ reqId, fLat, fLon, tLat, tLon });
    },
    getDeviceMusicFiles: () => '[]',
    getInstalledApps: () => '[]',
    getBluetoothBondedDevices: () => '[]',
    getBluetoothTelemetry: () => '{}',
    getSystemPermissionsStatus: () => '{}',
    getGpsLocation: () => JSON.stringify({ lat: 2.4448, lon: -76.6147, speed: 0, hasFix: true }),
    getCallStatus: () => '{"active":false,"state":"idle"}',
    isOtaAutoCheckEnabled: () => false
  }
};
sandbox.window = sandbox;
sandbox.self = sandbox;
sandbox.window.addEventListener = () => {};

vm.createContext(sandbox);
vm.runInContext(mainJs, sandbox, { filename: 'joy_os_v1_production.html' });
const getRefs = () => vm.runInContext('({ state, songs, navState })', sandbox);

// Find the 500ms audio progress interval
const audioTick = intervals.find(it => it.ms === 500);
assert.ok(audioTick, '500ms audio progress interval must exist');

// === TEST BUG 1: Stalled BT clock during phone video interruption ===
sandbox.window.onBtMusicMetadata({
  title: 'El Solitario',
  artist: 'Alfredo Gutierrez',
  durationSec: 216,
  positionSec: 72,
  playing: true,
  positionStalled: false
});
assert.equal(getRefs().state._btClockFrozen, false, 'Normal playing track must NOT be frozen');
assert.equal(Math.round((getRefs().state.songProgressPct / 100) * 216), 72, 'Initial position must be 72s');

// Advance 2s normally -> should tick to 74s
fakeNow += 2000;
audioTick.fn();
assert.equal(Math.round((getRefs().state.songProgressPct / 100) * 216), 74, 'Active BT playback must advance smoothly to 74s');

// Now phone starts a video: native polls again 2.5s after initial 72s and reports frozen positionSec = 72
fakeNow += 500; // total 2500ms since lastRawPosAt
sandbox.window.onBtMusicMetadata({
  title: 'El Solitario',
  artist: 'Alfredo Gutierrez',
  durationSec: 216,
  positionSec: 72,
  playing: true
});
assert.equal(getRefs().state._btClockFrozen, true, 'Repeated identical positionSec >= 1.8s apart must freeze BT clock');
assert.equal(Math.round((getRefs().state.songProgressPct / 100) * 216), 72, 'Clock must snap once back to 72s');

// Simulate 12 seconds of video playback on phone -> timer must STAY frozen at 72s (NO 3-second bounce loop!)
for (let step = 0; step < 24; step++) {
  fakeNow += 500;
  audioTick.fn();
}
assert.equal(Math.round((getRefs().state.songProgressPct / 100) * 216), 72, 'While video plays, song timer must remain frozen at 72s without advancing/bouncing');

// Phone video ends -> Spotify resumes at 73s
sandbox.window.onBtMusicMetadata({
  title: 'El Solitario',
  artist: 'Alfredo Gutierrez',
  durationSec: 216,
  positionSec: 73,
  playing: true,
  positionStalled: false
});
assert.equal(getRefs().state._btClockFrozen, false, 'Advancing positionSec must immediately unfreeze BT clock');
fakeNow += 2000;
audioTick.fn();
assert.equal(Math.round((getRefs().state.songProgressPct / 100) * 216), 75, 'After unfreezing at 73s, +2s must tick cleanly to 75s');

// === TEST BUG 2: Natural end-of-track auto-advance triggers syncBtMusicNow & updates metadata ===
sandbox.window.onBtMusicMetadata({
  title: 'El Solitario',
  artist: 'Alfredo Gutierrez',
  durationSec: 216,
  positionSec: 215,
  playing: true,
  positionStalled: false
});
const prevSyncCalls = syncBtNowCalls;
fakeNow += 2000; // elapsed > dur - 2 -> nearTrackEnd = true
audioTick.fn();
assert.ok(syncBtNowCalls > prevSyncCalls, 'Near end-of-track BT timer must proactively call AndroidBridge.syncBtMusicNow()');

// Native poll delivers the auto-advanced next song
sandbox.window.onBtMusicMetadata({
  title: 'La Isla Bonita',
  artist: 'Madonna',
  album: 'True Blue',
  durationSec: 244,
  positionSec: 1,
  playing: true,
  positionStalled: false
});
assert.equal(getRefs().songs[0].title, 'La Isla Bonita', 'Auto-advanced next song title must replace previous track');
assert.equal(getRefs().songs[0].artist, 'Madonna', 'Auto-advanced next song artist must replace previous track');
assert.equal(getRefs().songs[0].durationSec, 244, 'Auto-advanced next song duration must update');
assert.equal(getRefs().state._btClockFrozen, false, 'New song must start unfrozen');
assert.equal(Math.round((getRefs().state.songProgressPct / 100) * 244), 1, 'New song position must reset to 1s');

// === TEST BUG 3: Native driving route draws SOLID road polyline + turn-by-turn HUD ===
sandbox.initJoyMap();
drawnPolylines.length = 0;
routeRequests.length = 0;

sandbox.setJoyDestination({ name: 'Parque Caldas', lat: 2.4419, lon: -76.6063 }, { silent: true });
assert.equal(routeRequests.length, 1, 'setJoyDestination must immediately invoke AndroidBridge.fetchDrivingRouteAsync');
const req = routeRequests[0];

const sampleRoadCoords = [
  [2.4448, -76.6147],
  [2.4445, -76.6138],
  [2.4441, -76.6129],
  [2.4435, -76.6120],
  [2.4430, -76.6108],
  [2.4426, -76.6095],
  [2.4423, -76.6082],
  [2.4421, -76.6072],
  [2.4419, -76.6063]
];
sandbox.window.onNativeDrivingRoute({
  ok: true,
  reqId: req.reqId,
  provider: 'osrm-http',
  distance: 2772.5,
  duration: 398,
  coords: sampleRoadCoords,
  steps: [
    { type: 'depart', modifier: 'right', name: 'Carrera 9', distance: 120, lat: 2.4448, lon: -76.6147 },
    { type: 'turn', modifier: 'right', name: 'Calle 5', distance: 450, lat: 2.4435, lon: -76.6120 },
    { type: 'arrive', modifier: '', name: 'Parque Caldas', distance: 0, lat: 2.4419, lon: -76.6063 }
  ]
});

assert.equal(getRefs().navState.usingOfflineFallback, false, 'Native road route must clear usingOfflineFallback');
assert.equal(getRefs().navState.routeCoords.length, sampleRoadCoords.length, 'navState.routeCoords must hold full road polyline');
const lastDrawn = drawnPolylines[drawnPolylines.length - 1];
assert.ok(lastDrawn, 'Road polyline must be drawn on Leaflet map');
assert.equal(lastDrawn.latlngs.length, sampleRoadCoords.length, 'Drawn Leaflet polyline must follow full road geometry');
assert.equal(lastDrawn.opts.dashArray, null, 'Resolved road route must be SOLID (dashArray === null), not dashed straight line');

const streetText = makeEl('map-turn-street').textContent;
const etaText = makeEl('map-eta-badge').textContent;
assert.equal(streetText, 'Gira a la derecha en Calle 5', 'Turn-by-turn HUD must skip depart and show the upcoming real turn');
assert.ok(etaText.includes('min') && etaText.includes('km'), `ETA badge must show duration & road distance (got: "${etaText}")`);

console.log('ALL_V117_FIXES_VERIFIED');

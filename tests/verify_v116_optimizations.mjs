import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const html = fs.readFileSync('joy_os_v1_production.html', 'utf8');
const gradle = fs.readFileSync('app/build.gradle.kts', 'utf8');
const themesXml = fs.readFileSync('app/src/main/res/values/themes.xml', 'utf8');
const manifestXml = fs.readFileSync('app/src/main/AndroidManifest.xml', 'utf8');
const proguard = fs.readFileSync('app/proguard-rules.pro', 'utf8');
const workflow = fs.readFileSync('.github/workflows/build-apk.yml', 'utf8');
const mainKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/MainActivity.kt', 'utf8');
const artKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/JoyMediaArtworkHelper.kt', 'utf8');
const routerKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/OemBluetoothRouter.kt', 'utf8');

// 1. Size & dead-asset optimizations
const htmlBytes = Buffer.byteLength(html, 'utf8');
assert.ok(htmlBytes < 1_200_000, `HTML size must stay < 1.20 MB after base64 dedup (actual: ${htmlBytes})`);
const giantBase64 = html.match(/data:image\/png;base64,[A-Za-z0-9+/=]{20000,}/g) || [];
assert.equal(giantBase64.length, 0, 'HTML must contain zero >20KB inline PNG base64 blobs');
assert.ok(!fs.existsSync('app/src/main/assets/www/js/tailwindcss.min.js'), 'Dead tailwindcss.min.js must be removed from APK assets');
assert.ok(fs.existsSync('img/joy_bowtie.png'), 'Root img/joy_bowtie.png must exist');
assert.ok(fs.existsSync('app/src/main/assets/www/img/joy_bowtie.png'), 'APK asset img/joy_bowtie.png must exist');
const pngSize = fs.statSync('app/src/main/assets/www/img/joy_bowtie.png').size;
assert.ok(pngSize > 1000 && pngSize < 25000, `Resized bowtie PNG must be compact (<25KB, actual: ${pngSize})`);

// 2. Gradle, R8, Theme & OTA signature invariants
const vCodeMatch = gradle.match(/versionCode\s*=\s*(\d+)/);
const vNameMatch = gradle.match(/versionName\s*=\s*"([^"]+)"/);
assert.ok(vCodeMatch && Number(vCodeMatch[1]) >= 19, 'Version code must be >= 19');
assert.ok(vNameMatch && html.includes(`JOYOS_PROD_VER=${vNameMatch[1]}`), 'HTML JOYOS_PROD_VER must match Gradle versionName');
assert.ok(!gradle.includes('appcompat') && !gradle.includes('com.google.android.material') && !gradle.includes('androidx.webkit'),
  'Heavy AppCompat, Material, and WebKit dependencies must be removed');
assert.ok(/release\s*\{[\s\S]*?applicationIdSuffix\s*=\s*"\.debug"[\s\S]*?isMinifyEnabled\s*=\s*true[\s\S]*?isShrinkResources\s*=\s*true/.test(gradle),
  'Release build must enable R8 + ShrinkResources while preserving applicationIdSuffix & debug keystore for OTA');
assert.ok(workflow.includes('assembleRelease'), 'GitHub Actions workflow must build assembleRelease');
assert.ok(themesXml.includes('Theme.DeviceDefault.NoActionBar.Fullscreen'), 'Theme must use lightweight platform DeviceDefault');
assert.ok(proguard.includes('-keep class com.joyos.launcher.**'), 'ProGuard must preserve JoyOS bridge & reflection targets');

// 3. StradaOS-inspired Kotlin optimizations
assert.ok(manifestXml.includes('android.permission.REORDER_TASKS'), 'Manifest must include REORDER_TASKS for BT handoff return');
assert.ok(routerKt.includes('com.clw.btmusic.IBTPlaybackService'), 'OemBluetoothRouter must support Clinkway BT Binder');
assert.ok(routerKt.includes('android.sourceservice.SourceInfo'), 'OemBluetoothRouter must support HCN SourceInfo reflection');
assert.ok(routerKt.includes('moveTaskToFront'), 'OemBluetoothRouter must return JoyOS to front via moveTaskToFront');
assert.ok(mainKt.includes('class MainActivity : ComponentActivity()'), 'MainActivity must inherit lightweight ComponentActivity');
assert.ok(mainKt.includes('tileRamCache') && mainKt.includes('fastTileKey') && mainKt.includes('onTrimMemory'),
  'MainActivity must use 12MB RAM LruCache + fastTileKey + onTrimMemory');
assert.ok(artKt.includes('fetchFromDeezer') && artKt.includes('.none'), 'JoyMediaArtworkHelper must check Deezer + 7-day .none negative cache');

// 4. Runtime VM test: fast telemetry path does NOT rebuild Apps or Profiles grids!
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
let appsInnerWrites = 0;
function makeEl(id) {
  if (id && els.has(id)) return els.get(id);
  let _inner = '';
  const el = {
    id: id || '',
    className: '',
    classList: makeClassList(id === 'profile-selector-overlay' ? ['hidden'] : []),
    style: { setProperty(k, v) { this[k] = v; }, removeProperty(k) { delete this[k]; } },
    dataset: {},
    attrs: {},
    textContent: '',
    get innerHTML() { return _inner; },
    set innerHTML(v) {
      if (id === 'os-apps-grid') appsInnerWrites++;
      _inner = String(v);
    },
    value: '',
    offsetWidth: 1040,
    setAttribute(k, v) { this.attrs[k] = String(v); },
    getAttribute(k) { return this.attrs[k] ?? null; },
    removeAttribute(k) { delete this.attrs[k]; },
    addEventListener() {},
    removeEventListener() {},
    appendChild(c) { return c; },
    removeChild(c) { return c; },
    contains() { return false; },
    closest() { return null; },
    getBoundingClientRect() { return { left: 0, top: 0, width: 400, height: 200 }; },
    querySelectorAll() { return []; },
    querySelector() { return null; }
  };
  if (id) els.set(id, el);
  return el;
}
const docEl = makeEl('html');
docEl.classList.add('is-native-car');
const bodyEl = makeEl('body');
bodyEl.classList.add('is-native-car');
const fakeDoc = {
  documentElement: docEl,
  body: bodyEl,
  getElementById(id) { return makeEl(id); },
  querySelectorAll() { return []; },
  querySelector() { return null; },
  addEventListener() {},
  createElement(tag) { return makeEl(null); }
};
const timers = [];
const sandbox = {
  console, Math, Date, JSON, Array, Object, Number, String, Boolean, RegExp, Error, Set, Map, Promise,
  parseInt, parseFloat, isNaN, isFinite, encodeURIComponent, decodeURIComponent,
  document: fakeDoc,
  navigator: { userAgent: 'Chrome/61.0', onLine: true },
  location: { search: '?prod=1', href: 'file:///index.html' },
  localStorage: { getItem: () => null, setItem() {}, removeItem() {} },
  performance: { now: () => Date.now() },
  requestAnimationFrame(fn) { fn(Date.now()); return 1; },
  cancelAnimationFrame() {},
  setTimeout(fn, ms) { timers.push({ fn, ms }); return timers.length; },
  clearTimeout() {},
  setInterval() { return 1; },
  clearInterval() {},
  addEventListener() {},
  removeEventListener() {},
  Audio: function () { return { pause() {}, play() { return Promise.resolve(); }, addEventListener() {}, removeAttribute() {} }; },
  AndroidBridge: {
    getAppVersion: () => '1.1.6',
    getInstalledApps: () => '[]',
    getWifiStatus: () => '{"enabled":false,"connected":false}',
    getBluetoothStatus: () => '{"enabled":true,"connected":true,"phoneConnected":true,"device":"POCO F5 Pro"}',
    getBluetoothBondedDevices: () => '[]',
    getCallStatus: () => '{"active":false,"state":"idle"}',
    getBatteryStatus: () => '{"voltage":13.8}',
    getMasterVolume: () => 15,
    getBtMusicMetadata: () => '{}'
  }
};
sandbox.window = sandbox;
vm.createContext(sandbox);
vm.runInContext(mainJs, sandbox);

// Initial render populated os-apps-grid once:
const writesBefore = appsInnerWrites;
assert.equal(writesBefore, 1, 'os-apps-grid should render exactly once at startup');

// Connect OBD2 once, then fire 20 consecutive GPS/OBD telemetry ticks + 5 full renderAll() calls!
vm.runInContext('window.onTelemetryUpdate({ obdConnected: true, tpmsConnected: true, speed: 5, rpm: 900, coolantTemp: 82 });', sandbox);
for (let s = 10; s <= 100; s += 5) {
  vm.runInContext(`window.onTelemetryUpdate({ obdConnected: true, tpmsConnected: true, speed: ${s}, rpm: ${1500 + s * 20}, coolantTemp: 88, voltage: 14.1, psiFl: 32, psiFr: 32, psiRl: 31, psiRr: 31 });`, sandbox);
}
for (let i = 0; i < 5; i++) {
  vm.runInContext('renderAll();', sandbox);
}
assert.equal(appsInnerWrites, writesBefore, 'Neither telemetry ticks nor unchanged renderAll() may rebuild os-apps-grid innerHTML!');
assert.equal(String(fakeDoc.getElementById('home-nfs-speed').textContent), '100', 'Fast telemetry tick must still update live speedometer to 100');
assert.equal(fakeDoc.getElementById('home-ecu-status').textContent, '88 °C', 'Fast telemetry tick must update temperature readout');

// Verify Leaflet suspend teardown after leaving Map tab for 15s
let mapRemoved = false;
vm.runInContext('state.tab = "map";', sandbox);
sandbox.joyMap = { stop() {}, remove() { mapRemoved = true; } };
vm.runInContext('joyMap = window.joyMap; completeSwitchTab("home");', sandbox);
timers.filter(t => t.ms === 15000).forEach(t => t.fn());
assert.equal(mapRemoved, true, 'Leaving map tab on native head unit must suspend/remove Leaflet instance after 15s');
assert.equal(vm.runInContext('joyMap', sandbox), null, 'joyMap reference must be cleared on teardown');

console.log('ALL V1.1.6 PHASE 1 OPTIMIZATION & PERFORMANCE TESTS PASSED (100%)!');

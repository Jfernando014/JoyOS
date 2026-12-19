import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const html = fs.readFileSync('joy_os_v1_production.html', 'utf8');

// 1. Verify #ota-update-pill is inside .side.right (not a 4th visible child of header.bar)
const barMatch = html.match(/<header[^>]*class="bar[^"]*"[^>]*>([\s\S]*?)<\/header>/);
assert.ok(barMatch, 'header.bar must exist');
const barHtml = barMatch[1];
const sideRightIdx = barHtml.indexOf('<div class="side right"');
const otaPillIdx = barHtml.indexOf('id="ota-update-pill"');
assert.ok(sideRightIdx > 0 && otaPillIdx > sideRightIdx, '#ota-update-pill must live inside .side.right');

// 2. Verify native Mali-450 GPU rules exist in CSS
assert.ok(/html\.is-native-car #tablet-viewport[\s\S]*?filter:\s*none\s*!important/.test(html), 'Native car must disable root #tablet-viewport filter');
assert.ok(/html\.is-native-car #music-cover-blur-img[\s\S]*?display:\s*none\s*!important/.test(html), 'Native car must hide #music-cover-blur-img');
assert.ok(/html\.is-native-car \.boot-stage[\s\S]*?border-radius:\s*0\s*!important/.test(html), 'Native car must remove .boot-stage border-radius');
assert.ok(/html\.is-native-car \[data-map-style="day"\] \.joy-map-tiles[\s\S]*?filter:\s*none\s*!important/.test(html), 'Native car day map must have zero tile CSS filter');

// 3. Verify no hardcoded #0284c7 remains in JS renderAll / EQ / Music accent blocks
const scriptMatches = [...html.matchAll(/<script>([\s\S]*?)<\/script>/g)];
const mainJs = scriptMatches[scriptMatches.length - 1][1];
assert.ok(!mainJs.includes("bg-[#0284c7]"), 'JS must not hardcode bg-[#0284c7]');
assert.ok(!mainJs.includes("isLight ? '#0284c7'"), 'EQ JS must not hardcode #0284c7');
assert.ok(!mainJs.includes("isLightMode ? '#0284c7'"), 'renderAll EQ JS must not hardcode #0284c7');

// 4. Verify Kotlin fixes exist
const bridgeKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/bridge/AndroidBridge.kt', 'utf8');
const mainKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/MainActivity.kt', 'utf8');
const artKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/JoyMediaArtworkHelper.kt', 'utf8');
assert.ok(bridgeKt.includes('fun openNativeEqualizer(): Boolean'), 'AndroidBridge must expose openNativeEqualizer');
assert.ok(bridgeKt.includes('fun warmInstalledAppsCache()'), 'AndroidBridge must expose warmInstalledAppsCache');
assert.ok(bridgeKt.includes('lastBtPositionUpdatedMs'), 'AndroidBridge must extrapolate monotonic playback position');
assert.ok(mainKt.includes('getCurrentAgEvents'), 'MainActivity must query HFP getCurrentAgEvents on startup/resume');
assert.ok(mainKt.includes('lastPositionUpdateTime'), 'MainActivity must extrapolate PlaybackState.position');
assert.ok(artKt.includes('joy_art_cache'), 'JoyMediaArtworkHelper must persist covers in offline disk cache');

// 5. Execute main JS in sandbox to test live runtime behavior of all fixes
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
  if (els.has(id)) return els.get(id);
  const el = {
    id,
    className: '',
    classList: makeClassList(),
    style: { setProperty(k, v) { this[k] = v; }, removeProperty(k) { delete this[k]; } },
    dataset: {},
    attrs: {},
    textContent: '',
    innerHTML: '',
    value: '',
    scrollTop: 0,
    scrollHeight: 800,
    clientHeight: 200,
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
    focus() {},
    blur() {},
    getBoundingClientRect() { return { left: 0, top: 0, width: 400, height: 200 }; },
    querySelectorAll() { return []; },
    querySelector() { return null; }
  };
  els.set(id, el);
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
  createElement(tag) { return makeEl('dyn_' + tag); }
};
const calls = { eqOpened: 0, seeks: [] };
const timers = [];
const sandbox = {
  console,
  Math,
  Date,
  JSON,
  Array,
  Object,
  Number,
  String,
  Boolean,
  RegExp,
  Error,
  Set,
  Map,
  Promise,
  parseInt,
  parseFloat,
  isNaN,
  isFinite,
  encodeURIComponent,
  decodeURIComponent,
  document: fakeDoc,
  navigator: { userAgent: 'Chrome/61.0' },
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
    getAppVersion: () => '1.1.4',
    getInstalledApps: () => '[]',
    getWifiStatus: () => '{"enabled":false,"connected":false}',
    getBluetoothStatus: () => '{"enabled":true,"connected":true,"phoneConnected":true,"device":"POCO F5 Pro","phoneBattery":60,"phoneSignal":3}',
    getBluetoothBondedDevices: () => '[]',
    getCallStatus: () => '{"active":false,"state":"idle"}',
    getBatteryStatus: () => '{"voltage":12.6}',
    getMasterVolume: () => 15,
    getBtMusicMetadata: () => '{}',
    seekActiveMedia(sec) { calls.seeks.push(sec); return false; },
    openNativeEqualizer() { calls.eqOpened++; return true; }
  }
};
sandbox.window = sandbox;
vm.createContext(sandbox);
vm.runInContext(mainJs, sandbox);

// Test A: Light Mode + Rose (Red) accent colors
vm.runInContext("state.theme = 'light'; state.accent = 'rose'; state.audioMode = 'bt'; renderAll();", sandbox);
assert.equal(vm.runInContext('getActiveAccentHex()', sandbox), '#e11d48', 'Rose Light accent must be #e11d48');
assert.ok(fakeDoc.getElementById('music-tab-bt').className.includes('bg-[var(--accent)]'), 'music-tab-bt must use var(--accent)');
assert.ok(fakeDoc.getElementById('music-hero-play-btn').className.includes('bg-[var(--accent)]'), 'music-hero-play-btn must use var(--accent)');
assert.ok(fakeDoc.getElementById('eq-sub-btn-bass').className.includes('bg-[var(--accent)]'), 'eq-sub-btn must use var(--accent)');
assert.equal(fakeDoc.getElementById('eq-fill-0').style.backgroundColor, '#e11d48', 'EQ fill must follow Rose Light accent #e11d48');

// Test B: Monotonic clock anti-jitter (stale -2s position must NOT roll clock backward)
vm.runInContext(`
  window.onBtMusicMetadata({ title: 'My Moon My Man', artist: 'Feist', durationSec: 228, positionSec: 40, playing: true, supportsSeek: false });
  state._posAnchorTs = Date.now() - 2000; // simulate 2s elapsed -> est 42s
  window.onBtMusicMetadata({ title: 'My Moon My Man', artist: 'Feist', durationSec: 228, positionSec: 40, playing: true, supportsSeek: false });
`, sandbox);
assert.equal(vm.runInContext('state._posAnchorSec', sandbox), 40, 'Stale 2s-old positionSec must not reset anchor');
assert.ok(vm.runInContext('Date.now() - state._posAnchorTs >= 1800', sandbox), 'Anchor timestamp preserved against 2s backward jitter');

// Test C: Non-seekable BT stream refuses fake drag animation
const pctBefore = vm.runInContext('state.songProgressPct', sandbox);
vm.runInContext("startSeekAudio({ clientX: 350, stopPropagation(){} }, { getBoundingClientRect(){ return { left: 0, width: 400 }; } });", sandbox);
assert.equal(vm.runInContext('window._isSeekingAudio', sandbox), undefined, 'Non-seekable BT track must not enter fake seek drag');
assert.equal(vm.runInContext('state.songProgressPct', sandbox), pctBefore, 'Non-seekable BT track must not fake-move progress bar');
assert.equal(calls.seeks.length, 0, 'Must not call seekActiveMedia when btSupportsSeek === false');

// Test D: Native MCU Equalizer shortcut
vm.runInContext('openNativeEqualizerUI();', sandbox);
assert.equal(calls.eqOpened, 1, 'openNativeEqualizerUI must invoke AndroidBridge.openNativeEqualizer()');

// Test E: Cold boot finishes into Profile Selector
vm.runInContext('triggerBootCeremony(false, true); skipBootCeremony();', sandbox);
// Fire the 350ms fade timeout inside skipBootCeremony
timers.filter(t => t.ms === 350).forEach(t => t.fn());
assert.ok(!fakeDoc.getElementById('profile-selector-overlay').classList.contains('hidden'), 'Cold boot must open Profile Selector on finish');

// Test F: App Drawer custom scrollbar moves proportionally on scroll
const scroller = fakeDoc.getElementById('os-apps-scroll');
scroller.scrollHeight = 800;
scroller.clientHeight = 200;
scroller.scrollTop = 300; // 50%
vm.runInContext('syncAppsDrawerScrollbar();', sandbox);
assert.equal(fakeDoc.getElementById('os-apps-scrollbar-thumb').style.height, '50px', 'Thumb height should be 25% of 200px track');
assert.equal(fakeDoc.getElementById('os-apps-scrollbar-thumb').style.transform, 'translateY(75px)', 'Thumb transform should be at 50% of 150px travel');

console.log('ALL V1.1.4 REGRESSION & NEW-FEATURE TESTS PASSED!');

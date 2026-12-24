import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const html = fs.readFileSync('joy_os_v1_production.html', 'utf8');
const assetHtml = fs.readFileSync('app/src/main/assets/www/index.html', 'utf8');
const gradle = fs.readFileSync('app/build.gradle.kts', 'utf8');
const otaKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/OtaUpdateManager.kt', 'utf8');
const mainKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/MainActivity.kt', 'utf8');
const bridgeKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/bridge/AndroidBridge.kt', 'utf8');
const obdKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/ObdBleManager.kt', 'utf8');

// 0. Byte-identical HTML mirror & 6-file version sync (>= v1.1.22 / code 35)
assert.equal(html, assetHtml, 'joy_os_v1_production.html and assets/www/index.html must be byte-identical');
const vcMatch = gradle.match(/versionCode\s*=\s*(\d+)/);
const vnMatch = gradle.match(/versionName\s*=\s*"([^"]+)"/);
assert.ok(vcMatch && Number(vcMatch[1]) >= 35, 'Gradle versionCode must be >= 35');
const ver = vnMatch ? vnMatch[1] : '';
assert.ok(ver && html.includes(`JOYOS_PROD_VER=${ver}`) && html.includes(`const JOYOS_VERSION = '${ver}';`), 'HTML version must match Gradle');
assert.ok(otaKt.includes(`JoyOS-Automotive-Launcher/${ver}`), 'OtaUpdateManager UA must match Gradle');
assert.ok(mainKt.includes(`JoyOS/${ver}`), 'MainActivity UA must match Gradle');
assert.ok(bridgeKt.includes(`?: "${ver}"`), 'AndroidBridge fallback version must match Gradle');

// 1. Native AndroidBridge audio shield: STREAM_NOTIFICATION only, never STREAM_MUSIC, strictly skips BT/FM/calls
assert.ok(bridgeKt.includes('import android.media.ToneGenerator'), 'AndroidBridge must import ToneGenerator');
assert.ok(bridgeKt.includes('fun playNonIntrusiveAlertTone(kind: String): Boolean'), 'AndroidBridge must expose playNonIntrusiveAlertTone()');
const toneMatch = bridgeKt.match(/fun playNonIntrusiveAlertTone\(kind: String\): Boolean \{([\s\S]*?)\n    \}/);
assert.ok(toneMatch, 'playNonIntrusiveAlertTone body must be parseable');
assert.ok(
  toneMatch[1].includes('isBtMediaPlayingNow() || hfpA2dpConnected') &&
  toneMatch[1].includes('audioManager?.isMusicActive == true') &&
  toneMatch[1].includes('AudioManager.STREAM_NOTIFICATION') &&
  toneMatch[1].includes('tg.release()'),
  'playNonIntrusiveAlertTone must shield BT/music/radio, use STREAM_NOTIFICATION, and release ToneGenerator'
);
assert.ok(!toneMatch[1].includes('STREAM_MUSIC') && !toneMatch[1].includes('requestAudioFocus'),
  'playNonIntrusiveAlertTone must NEVER use STREAM_MUSIC or requestAudioFocus');

// 2. ObdBleManager Pre-Trip Checkup recognizes GM RVC Eco (12.5V–13.3V) on Chevrolet Joy 1.4L
assert.ok(obdKt.includes('primaryVolt < 12.2') && obdKt.includes('RVC Eco') && obdKt.includes('primaryVolt > 15.2'),
  'ObdBleManager Pre-Trip Checkup must treat 12.5–13.3V as normal GM RVC Eco and only fail <12.2V or >15.2V');

// 3. Runtime VM Verification: WebView NEVER opens AudioContext on native head unit & never cuts BT music!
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

let webAudioCtxCreated = 0;
let nativeToneCalls = 0;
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
  navigator: { userAgent: 'Mozilla/5.0 Chrome/61.0.3163.98 JoyOS/1.1.22', onLine: true, platform: 'Linux armv7l' },
  location: { href: 'file:///android_asset/www/index.html', reload() {} },
  document: fakeDoc,
  AudioContext: function () { webAudioCtxCreated++; },
  webkitAudioContext: function () { webAudioCtxCreated++; },
  Audio: function () { return { addEventListener() {}, pause() {}, play() { return Promise.resolve(); }, removeAttribute() {}, src: '', paused: true }; },
  Image: function () { return {}; },
  fetch: () => Promise.resolve({ ok: true, json: () => Promise.resolve({}) }),
  AndroidBridge: {
    getAppVersion: () => '1.1.22',
    getMasterVolume: () => 15,
    playNonIntrusiveAlertTone: () => { nativeToneCalls++; return true; },
    getWifiStatus: () => JSON.stringify({ enabled: true, connected: true, ssid: 'JF5RCHO', ip: '192.168.43.100' }),
    getBluetoothStatus: () => JSON.stringify({ enabled: true, connected: true, phoneConnected: true, device: 'JF5RCHO' }),
    getBluetoothBondedDevices: () => '[]',
    getCallStatus: () => JSON.stringify({ active: false, state: 'idle' }),
    getBatteryStatus: () => JSON.stringify({ voltage: '12.8' }),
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

// 3a. With BT phone connected / music playing, playAlertChime must NEVER touch WebAudio OR native tone!
vm.runInContext('state.alertChimeEnabled = true; state.btConnected = true; state.phoneConnected = true; state.playing = true;', sandbox);
vm.runInContext("playAlertChime('danger'); playAlertChime('warn'); playAlertChime('ok');", sandbox);
assert.equal(webAudioCtxCreated, 0, 'Native head unit must NEVER create WebView AudioContext (prevents STREAM_MUSIC BT A2DP hijack)');
assert.equal(nativeToneCalls, 0, 'Alerts while BT phone / music is active must stay visual-only (0 audio stream interruptions)');

// 3b. With Radio FM active, playAlertChime must also stay silent
vm.runInContext('state.btConnected = false; state.phoneConnected = false; state.playing = false; state.audioMode = "radio";', sandbox);
vm.runInContext("playAlertChime('danger');", sandbox);
assert.equal(webAudioCtxCreated, 0, 'Radio FM must never trigger WebAudio');
assert.equal(nativeToneCalls, 0, 'Alerts while Radio FM is active must stay visual-only');

// 3c. When cabin is quiet (no BT/phone/FM/playing/call), delegates to native STREAM_NOTIFICATION tone (still 0 WebAudio!)
vm.runInContext('state.audioMode = "bt"; state.btConnected = false; state.phoneConnected = false; state.playing = false; state.callState = "idle";', sandbox);
vm.runInContext("playAlertChime('danger');", sandbox);
assert.equal(webAudioCtxCreated, 0, 'Even when quiet on tablet, WebView AudioContext must NEVER be created');
assert.equal(nativeToneCalls, 1, 'When cabin is completely quiet, native playNonIntrusiveAlertTone may sound once');

// 3d. Real Chevrolet Joy scenario: 12.7V – 13.0V while driving for 5 minutes -> ZERO false alarms!
const t0 = 1_735_100_000_000;
vm.runInContext('state.obdConnected = true; state.voltageGuardEnabled = true; state.rpm = 1900; state.btConnected = true; state.playing = true;', sandbox);
for (let sec = 0; sec <= 300; sec += 10) {
  const v = sec % 20 === 0 ? 12.7 : 13.0;
  vm.runInContext(`state.voltage = ${v};`, sandbox);
  assert.equal(vm.runInContext(`evaluateAlternatorBatteryGuard(${t0 + sec * 1000})`, sandbox), '',
    `Chevrolet Joy GM RVC cruising (${v}V at t+${sec}s) must NEVER trigger false alternator alarm`);
}
vm.runInContext('updateCockpitProTelemetryUI();', sandbox);
assert.equal(els.get('ck-fs-batt-state').textContent, 'RVC Eco', 'Cockpit must display RVC Eco for 12.7–13.0V running');

// 3e. Genuine alternator failure (<12.2V >= 35s) triggers visual alert with 10-minute anti-spam cooldown & ZERO audio cuts
const tonesBeforeFail = nativeToneCalls;
vm.runInContext('state.voltage = 11.8; state.lastVoltWarnAt = 0;', sandbox);
assert.equal(vm.runInContext(`evaluateAlternatorBatteryGuard(${t0 + 400000})`, sandbox), '', 't+0s starts 35s debounce');
assert.equal(vm.runInContext(`evaluateAlternatorBatteryGuard(${t0 + 436000})`, sandbox), 'alt_low', 't+36s triggers alt_low');
const warnTs1 = vm.runInContext('state.lastVoltWarnAt', sandbox);
assert.equal(warnTs1, t0 + 436000, 'First genuine alert records timestamp');
// 2 minutes later (120s < 600s cooldown) -> MUST NOT re-trigger notification spam!
assert.equal(vm.runInContext(`evaluateAlternatorBatteryGuard(${t0 + 556000})`, sandbox), 'alt_low');
assert.equal(vm.runInContext('state.lastVoltWarnAt', sandbox), warnTs1, 'Anti-spam 10-min cooldown must prevent 45s alert storms');
assert.equal(webAudioCtxCreated, 0, 'Genuine alert must NEVER create WebAudio AudioContext');
assert.equal(nativeToneCalls, tonesBeforeFail, 'Genuine alert while BT music plays must NOT interrupt BT audio');

console.log('ALL V1.1.22 GM RVC & BT AUDIO CHIME SHIELD TESTS PASSED (100%)!');

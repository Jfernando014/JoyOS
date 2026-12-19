import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const html = fs.readFileSync('joy_os_v1_production.html', 'utf8');
const gradle = fs.readFileSync('app/build.gradle.kts', 'utf8');
const otaKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/OtaUpdateManager.kt', 'utf8');
const bridgeKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/bridge/AndroidBridge.kt', 'utf8');
const mainKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/MainActivity.kt', 'utf8');
const gpsKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/GpsTelemetryManager.kt', 'utf8');

// 1. Version consistency across all native + web files
const verMatch = gradle.match(/versionName\s*=\s*"([^"]+)"/);
assert.ok(verMatch, 'build.gradle.kts must declare versionName');
const ver = verMatch[1];
assert.ok(otaKt.includes(`JoyOS-Automotive-Launcher/${ver}`), 'OtaUpdateManager User-Agent must match versionName');
assert.ok(bridgeKt.includes(`"${ver}"`), 'AndroidBridge getAppVersion fallback must match versionName');
assert.ok(mainKt.includes(`JoyOS/${ver}`), 'MainActivity WebView User-Agent must match versionName');
assert.ok(html.includes(`<!-- JOYOS_PROD_VER=${ver} -->`), 'HTML comment version must match versionName');
assert.ok(html.includes(`const JOYOS_VERSION = '${ver}';`), 'JOYOS_VERSION must match versionName');

// 2. Native Kotlin invariants for v1.1.5
assert.ok(gpsKt.includes('val gpsTimeMs: Long = 0L'), 'GpsData must include gpsTimeMs');
assert.ok(bridgeKt.includes('fun collectUniqueStorageRoots('), 'AndroidBridge must deduplicate mounted storage roots');
assert.ok(bridgeKt.includes('fun deduplicateScannedFiles('), 'AndroidBridge must deduplicate scanned files');
assert.ok(bridgeKt.includes('fun switchProfileBluetooth(targetAddress: String)'), 'AndroidBridge must expose switchProfileBluetooth');
assert.ok(bridgeKt.includes('JoyOS_REA_Report.json'), 'inspectOemHardware must save JoyOS_REA_Report.json');
assert.ok(mainKt.includes('fun isObdBluetoothName('), 'MainActivity must identify OBD2 Bluetooth devices to keep them connected');
assert.ok(mainKt.includes('fun disconnectBtDeviceProxy(address: String, skipObd: Boolean = true)'), 'disconnectBtDeviceProxy must skip OBD2 by default');
assert.ok(mainKt.includes('fun switchProfileBluetoothProxy(targetAddress: String)'), 'MainActivity must implement switchProfileBluetoothProxy');

// 3. CSS & Chrome 61 notification / boot layout invariants
assert.ok(/\.notif-stack\s*\{[\s\S]*?top:\s*62px;[\s\S]*?z-index:\s*45;/.test(html), '.notif-stack must start at top: 62px (clearing #clock) and z-index: 45');
assert.ok(/\.notif-stack\s*>\s*\.notif-pill\s*\+\s*\.notif-pill\s*\{\s*margin-top:\s*10px;/.test(html), '.notif-stack must separate stacked pills with margin-top: 10px for Chrome 61');
assert.ok(html.includes('id="prof-edit-bt-select"'), 'Profile editor must include BT phone selector');
assert.ok(html.includes('id="radio-sync-city-btn"'), 'Radio view must include city sync button');
assert.ok(html.includes('id="bt-profile-default-name"'), 'BT settings must display active profile base phone');

// 4. Runtime VM test with cold-boot Android RTC stuck on 2024-03-11!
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
function makeEl(id, tag = 'div') {
  if (id && els.has(id)) return els.get(id);
  const children = [];
  const el = {
    id: id || '',
    tagName: tag.toUpperCase(),
    className: '',
    classList: makeClassList(id === 'profile-selector-overlay' ? ['hidden'] : []),
    style: { setProperty(k, v) { this[k] = v; }, removeProperty(k) { delete this[k]; } },
    dataset: {},
    attrs: {},
    children,
    parentNode: null,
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
    appendChild(c) { c.parentNode = this; children.push(c); return c; },
    removeChild(c) {
      const idx = children.indexOf(c);
      if (idx >= 0) children.splice(idx, 1);
      c.parentNode = null;
      return c;
    },
    remove() { if (this.parentNode) this.parentNode.removeChild(this); },
    contains() { return false; },
    closest() { return null; },
    focus() {},
    blur() {},
    select() {},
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
let dynSeq = 1;
const fakeDoc = {
  documentElement: docEl,
  body: bodyEl,
  getElementById(id) { return makeEl(id); },
  querySelectorAll() { return []; },
  querySelector() { return null; },
  addEventListener() {},
  createElement(tag) { return makeEl(null, tag); }
};

// Mock cold-boot Date = Monday 2024-03-11T15:00:00-05:00 (where lastDigit 2 on LCR042 is NOT restricted in Popayán!)
const RealDate = Date;
let fakeNowMs = RealDate.UTC(2024, 2, 11, 20, 0, 0);
class MockDate extends RealDate {
  constructor(...args) {
    if (args.length === 0) super(fakeNowMs);
    else super(...args);
  }
  static now() { return fakeNowMs; }
}

const store = {
  joyos_v8_r5_vehicle: JSON.stringify({
    plate: 'LCR042',
    city: 'Popayán',
    cityAutoGps: true,
    soatExpiryDate: '2027-04-10',
    rtmExpiryDate: '2027-04-27',
    soatDays: 1125,
    rtmDays: 1142
  }),
  joyos_v8_profiles_min: JSON.stringify([
    { id: 'fernando', name: 'Fernando', accent: 'cyan', theme: 'dark', avatarType: 'preset', avatarPresetId: 'helmet', btDeviceAddress: 'AA:BB:CC:11:22:33', btDeviceName: 'POCO F5 Pro' },
    { id: 'hermano', name: 'Hermano', accent: 'amber', theme: 'dark', avatarType: 'preset', avatarPresetId: 'wheel', btDeviceAddress: 'DD:EE:FF:44:55:66', btDeviceName: 'Galaxy S23' }
  ]),
  joyos_v8_radio_presets: JSON.stringify([
    { freq: 94.9, name: 'La FM', sub: 'BOG', genre: 'Pop', streamUrl: '', color1: '#000', color2: '#111' },
    { freq: 98.5, name: 'Radioacktiva', sub: 'BOG', genre: 'Rock', streamUrl: '', color1: '#000', color2: '#111' },
    { freq: 99.9, name: 'W Radio', sub: 'BOG', genre: 'News', streamUrl: '', color1: '#000', color2: '#111' },
    { freq: 100.9, name: 'Caracol', sub: 'BOG', genre: 'News', streamUrl: '', color1: '#000', color2: '#111' },
    { freq: 103.9, name: 'La X', sub: 'BOG', genre: 'Pop', streamUrl: '', color1: '#000', color2: '#111' },
    { freq: 104.9, name: 'Olímpica', sub: 'BOG', genre: 'Latin', streamUrl: '', color1: '#000', color2: '#111' }
  ])
};

const btCalls = [];
const sandbox = {
  console,
  Math,
  Date: MockDate,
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
  navigator: { userAgent: 'Chrome/61.0', onLine: false },
  location: { search: '?prod=1', href: 'file:///index.html' },
  localStorage: {
    getItem: (k) => (Object.prototype.hasOwnProperty.call(store, k) ? store[k] : null),
    setItem: (k, v) => { store[k] = String(v); },
    removeItem: (k) => { delete store[k]; }
  },
  performance: { now: () => 5000 },
  requestAnimationFrame(fn) { fn(5000); return 1; },
  cancelAnimationFrame() {},
  setTimeout: () => 1,
  clearTimeout() {},
  setInterval() { return 1; },
  clearInterval() {},
  addEventListener() {},
  removeEventListener() {},
  Audio: function () { return { pause() {}, play() { return Promise.resolve(); }, addEventListener() {}, removeAttribute() {} }; },
  AndroidBridge: {
    getAppVersion: () => '1.1.5',
    getInstalledApps: () => '[]',
    getWifiStatus: () => '{"enabled":false,"connected":false}',
    getBluetoothStatus: () => '{"enabled":true,"connected":true,"phoneConnected":true,"device":"POCO F5 Pro"}',
    getBluetoothBondedDevices: () => JSON.stringify([
      { name: 'ANDROID-VLINK', address: '00:11:22:33:44:55', type: 'obd', connected: true },
      { name: 'POCO F5 Pro', address: 'AA:BB:CC:11:22:33', type: 'phone', connected: true },
      { name: 'Galaxy S23', address: 'DD:EE:FF:44:55:66', type: 'phone', connected: false }
    ]),
    switchProfileBluetooth(addr) { btCalls.push(addr); return JSON.stringify({ ok: true, address: addr, message: 'OK' }); },
    getCallStatus: () => '{"active":false,"state":"idle"}',
    getBatteryStatus: () => '{"voltage":12.6}',
    getMasterVolume: () => 15,
    getBtMusicMetadata: () => '{}'
  }
};
sandbox.window = sandbox;
vm.createContext(sandbox);
vm.runInContext(mainJs, sandbox);

// Test 1: Zero-flash boot sequence: skipBootCeremony opens #profile-selector-overlay BEFORE boot fades out!
vm.runInContext('triggerBootCeremony(false, true); skipBootCeremony();', sandbox);
assert.ok(!fakeDoc.getElementById('profile-selector-overlay').classList.contains('hidden'),
  'Profile selector must open IMMEDIATELY inside skipBootCeremony (0ms flash of Home)');

// Test 2: Selecting brother's profile switches Bluetooth phone & closes profile selector (leaving OBD2 alone)
vm.runInContext('handleProfileTileClick(1);', sandbox);
assert.equal(btCalls.length, 1);
assert.equal(btCalls[0], 'DD:EE:FF:44:55:66', 'Selecting Hermano profile must call switchProfileBluetooth for Galaxy S23');

// Test 3: Phone list shows "Fijar base" / "★ Base" on phones, NEVER on OBD2
vm.runInContext('renderBluetoothDevicesList();', sandbox);
const btHtml = fakeDoc.getElementById('bt-devices-list-container').innerHTML;
assert.ok(btHtml.includes('★ Base'), 'Brother Galaxy S23 row must show active ★ Base indicator');
assert.ok(btHtml.includes('Fijar base'), 'Fernando POCO row must allow Fijar base');
const obdIdx = btHtml.indexOf('ANDROID-VLINK');
const obdSegment = btHtml.slice(obdIdx, btHtml.indexOf('</div>', btHtml.indexOf('En línea', obdIdx)));
assert.ok(!obdSegment.includes('toggleProfileDefaultBtDevice'), 'OBD2 row must NEVER expose base phone switch or disconnect button');

// Test 4: Legacy Bogotá radio presets auto-sync to Popayán real FM stations
vm.runInContext("applyDetectedCity('Popayán', 'GPS', false);", sandbox);
const radioFreqs = vm.runInContext('radioStations.map(s => s.freq).join(",")', sandbox);
assert.equal(radioFreqs, '91.7,94.7,98.1,100.1,104.1,106.1', 'Legacy Bogotá stations must auto-sync to Popayán FM dial');

// Test 5: Home legal notification deduplication + in-place Pico y Placa / SOAT correction on GPS/NTP sync!
vm.runInContext('while(notifQueue.length) removeNotificationById(notifQueue[0].id, "up"); window._joyBootInProgress = false; showHomeFloatingNotice(true);', sandbox);
assert.equal(vm.runInContext('notifQueue.filter(n => n.dedupKey === "home_legal_notice").length', sandbox), 1, 'Initial Home tap shows 1 legal notification');
assert.equal(vm.runInContext('notifQueue.find(n => n.dedupKey === "home_legal_notice").title', sandbox), 'Hoy puedes salir', 'On mocked 2024-03-11 Monday, LCR042 was initially free');
// Tapping Inicio again while active must NOT stack a duplicate!
vm.runInContext('completeSwitchTab("home"); showHomeFloatingNotice(true);', sandbox);
assert.equal(vm.runInContext('notifQueue.filter(n => n.dedupKey === "home_legal_notice").length', sandbox), 1, 'Active Home legal notification must NEVER duplicate/stack when tapping Inicio');

// Now simulate Tuesday 2026-11-24 GPS UTC timestamp arriving while RTC is still stuck on 2024-03-11!
const tuesday2026Ms = RealDate.UTC(2026, 10, 24, 19, 0, 0); // Tue 2026-11-24 14:00 COT -> LCR042 restricted in Popayán (1,2)!
vm.runInContext(`window.onGpsUpdate({ lat: 2.4448, lon: -76.6147, speed: 0, gpsTimeMs: ${tuesday2026Ms}, hasFix: true });`, sandbox);
assert.equal(vm.runInContext('r5State.soatDays', sandbox), 137, 'SOAT 2027-04-10 minus 2026-11-24 must recompute to 137 days (not 1125!)');
assert.equal(vm.runInContext('r5State.rtmDays', sandbox), 154, 'RTM 2027-04-27 minus 2026-11-24 must recompute to 154 days (not 1142!)');
assert.equal(vm.runInContext('r5State.picoRestricted', sandbox), true, 'Pico y Placa must immediately recompute to restricted without app restart');
assert.equal(vm.runInContext('notifQueue.filter(n => n.dedupKey === "home_legal_notice").length', sandbox), 1, 'Date sync must update existing notification IN PLACE without stacking');
assert.ok(vm.runInContext('notifQueue.find(n => n.dedupKey === "home_legal_notice").title', sandbox).includes('No puedes salir · Pico y Placa (Popayán)'),
  'Active notification must update in-place to No puedes salir · Pico y Placa (Popayán)');

// Dismissing notification makes tapping Inicio show it once again
vm.runInContext('dismissHomeNotice();', sandbox);
assert.equal(vm.runInContext('notifQueue.filter(n => n.dedupKey === "home_legal_notice").length', sandbox), 0, 'Dismiss clears active legal notification');
vm.runInContext('completeSwitchTab("home");', sandbox);
assert.equal(vm.runInContext('notifQueue.filter(n => n.dedupKey === "home_legal_notice").length', sandbox), 1, 'Once inactive, returning to Inicio shows the notification again');

console.log('ALL V1.1.5 FIXES & REGRESSION TESTS PASSED (100%)!');

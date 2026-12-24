import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const html = fs.readFileSync('joy_os_v1_production.html', 'utf8');
const assetHtml = fs.readFileSync('app/src/main/assets/www/index.html', 'utf8');
const gradle = fs.readFileSync('app/build.gradle.kts', 'utf8');
const mainKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/MainActivity.kt', 'utf8');
const bridgeKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/bridge/AndroidBridge.kt', 'utf8');
const otaKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/OtaUpdateManager.kt', 'utf8');
const routerKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/OemBluetoothRouter.kt', 'utf8');
const hcnRadioKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/HcnRadioController.kt', 'utf8');

// 1. Version & byte-identical HTML sync
assert.equal(html, assetHtml, 'joy_os_v1_production.html and index.html must be byte-identical');
const vcMatch = gradle.match(/versionCode\s*=\s*(\d+)/);
const vnMatch = gradle.match(/versionName\s*=\s*"([^"]+)"/);
assert.ok(vcMatch && Number(vcMatch[1]) >= 27, 'Gradle versionCode must be >= 27');
const ver = vnMatch ? vnMatch[1] : '';
assert.ok(ver && html.includes(`JOYOS_PROD_VER=${ver}`) && html.includes(`const JOYOS_VERSION = '${ver}';`), 'HTML version must match Gradle');
assert.ok(otaKt.includes(`JoyOS-Automotive-Launcher/${ver}`), 'OtaUpdateManager UA must match Gradle');
assert.ok(mainKt.includes(`JoyOS/${ver}`), 'MainActivity UA must match Gradle');
assert.ok(bridgeKt.includes(`?: "${ver}"`), 'AndroidBridge fallback version must match Gradle');

// 2. Native OEM package bindings & theme bloat filtering
assert.ok(bridgeKt.includes('lower.contains(".auto.theme.")') && bridgeKt.includes('hiddenThemeCount'),
  'inspectOemHardware() must exclude HCN .auto.theme.* skin packages');
assert.ok(bridgeKt.includes('"com.hcn.autoradio"') && bridgeKt.includes('"com.hcn.autosetting"') && bridgeKt.includes('"com.hcn.autoeq"'),
  'AndroidBridge must prioritize verified HCN OEM packages');
assert.ok(bridgeKt.includes('ComponentName("com.autochips.bluetooth", "com.autochips.bluetooth.BtMusicActivity")'),
  'AndroidBridge.openNativeBtMusic() must target exported com.autochips.bluetooth.BtMusicActivity');
assert.ok(routerKt.includes('ComponentName("com.autochips.bluetooth", "com.autochips.bluetooth.BtMusicActivity")') && routerKt.includes('"autoradio"'),
  'OemBluetoothRouter must prioritize exported com.autochips.bluetooth.BtMusicActivity and detect autoradio source');

// 3. HcnRadioController AIDL contract & safety invariants
assert.ok(hcnRadioKt.includes('com.hcn.autoradio.IRadioServiceAPI') && hcnRadioKt.includes('com.hcn.autoradio.IRadioCallBack'),
  'HcnRadioController must use verified HCN IRadioServiceAPI and IRadioCallBack descriptors');
assert.ok(hcnRadioKt.includes('TX_V31_PROBE_IS_SEEK = 26') && hcnRadioKt.includes('probeIsV31'),
  'HcnRadioController must auto-probe 25-tx vs 31-tx contract via tx #26');
assert.ok(!hcnRadioKt.includes('TX_GOTO_FREQ_INDEX = 16') && !hcnRadioKt.includes('transactWithIntArg(binder, 16'),
  'HcnRadioController must NEVER invoke tx #16 (gotoFreqIndex) so factory FM presets are never corrupted');
assert.ok(hcnRadioKt.includes('PLAY_AUDIO_COOLDOWN_MS') && hcnRadioKt.includes('BIND_COOLDOWN_MS'),
  'HcnRadioController must cooldown-guard bindService and requestPlayAudio against HCN SourceService force-stop');
assert.ok(mainKt.includes('hcnRadioController = HcnRadioController(') && mainKt.includes('hcnRadioController.release()'),
  'MainActivity must wire HcnRadioController and release it in onDestroy()');
const activateMatches = [...mainKt.matchAll(/hcnRadioController\.activateFm\(/g)];
assert.equal(activateMatches.length, 1, 'hcnRadioController.activateFm must only appear inside the lazy onActivateHardwareRadio lambda');
assert.ok(mainKt.includes('onActivateHardwareRadio = { freqMhz -> hcnRadioController.activateFm(freqMhz).toString() }'),
  'MainActivity must wire activateFm strictly lazily via onActivateHardwareRadio');
assert.ok(bridgeKt.includes('val wasHardwareFmActive') && bridgeKt.includes('onEnsureOemBtRouted?.invoke(true)'),
  'activateBtAudioSink() must stop active hardware FM and trigger immediate OEM BT audio mux handoff');

// 3b. Music Hero Play button glow must not be clipped by overflow-hidden on Track Info & Controls container
assert.ok(html.includes('w-full max-w-xl min-w-0 overflow-visible flex flex-col items-center gap-3.5 pb-2 px-4'),
  'Music controls container must use overflow-visible so the Play button radial glow is not clipped at the bottom edge');
assert.ok(html.includes('max-width: 560px; overflow: hidden;'),
  'Song title wrapper must still enforce strict horizontal overflow clipping independently');

// 4. Runtime JS VM verification (compact OEM list + full HCN FM Radio lifecycle & RDS)
const scriptMatches = [...html.matchAll(/<script>([\s\S]*?)<\/script>/g)];
const mainJs = scriptMatches[scriptMatches.length - 1][1];

// Chrome 61 syntax safety check on main script
assert.ok(!mainJs.includes('?.'), 'Main JS must not use ES2020 optional chaining (?.)');
assert.ok(!mainJs.includes('??'), 'Main JS must not use ES2020 nullish coalescing (??)');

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
    disabled: false,
    checked: false,
    children: [],
    setAttribute(k, v) { this.attrs[k] = String(v); },
    getAttribute(k) { return this.attrs[k] !== undefined ? this.attrs[k] : null; },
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

const log = [];
let openNativeRadioCalls = 0;
let joyAudioPlayCalls = 0;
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
  navigator: { userAgent: 'Mozilla/5.0 Chrome/61.0.3163.98 JoyOS/1.1.14', onLine: true, platform: 'Linux armv7l' },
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
  Audio: function () {
    return {
      addEventListener() {},
      pause() { log.push('audio:pause'); },
      play() { joyAudioPlayCalls++; log.push('audio:play'); return Promise.resolve(); },
      removeAttribute() {},
      src: '',
      paused: true
    };
  },
  Image: function () { return {}; },
  fetch: () => Promise.resolve({ ok: true, json: () => Promise.resolve({}) }),
  AndroidBridge: {
    getAppVersion: () => '1.1.14',
    getMasterVolume: () => 15,
    setMasterVolume: (v) => { log.push('vol:' + v); },
    sendMediaKeyEvent: (k) => { log.push('media:' + k); },
    activateBtAudioSink: () => { log.push('bt:activate'); return true; },
    openNativeRadio: () => { openNativeRadioCalls++; log.push('radio:openNative'); return true; },
    isHardwareRadioSupported: () => true,
    activateHardwareRadio: (f) => { log.push('fm:activate:' + f); return JSON.stringify({ ok: true, supported: true, connected: true, active: true, muted: false, freqMhz: f, backend: 'hcn-aidl-25' }); },
    stopHardwareRadio: () => { log.push('fm:stop'); return true; },
    tuneRadio: (f) => { log.push('fm:tune:' + f); return true; },
    seekRadio: (d) => { log.push('fm:seek:' + d); return true; },
    setRadioMute: (m) => { log.push('fm:mute:' + m); return true; },
    getBluetoothStatus: () => JSON.stringify({ enabled: true, connected: true, phoneConnected: true, obdConnected: true, device: 'JF5RCHO', deviceAddress: 'AA:BB:CC:DD:EE:01', phoneBattery: 85, phoneSignal: 4, pairedCount: 2 }),
    getBluetoothBondedDevices: () => JSON.stringify([{ name: 'JF5RCHO', address: 'AA:BB:CC:DD:EE:01', connected: true, type: 'phone' }]),
    getProfileBluetoothMap: () => '{}',
    saveProfileBluetooth: () => true,
    getWifiStatus: () => JSON.stringify({ enabled: true, connected: true, ssid: 'JoyWiFi' }),
    getHotspotStatus: () => JSON.stringify({ enabled: false }),
    getBatteryStatus: () => JSON.stringify({ voltage: '14.2', source: 'obd2' }),
    getCpuTemperature: () => 45,
    getSystemRamInfo: () => JSON.stringify({ usedGb: '0,9', totalGb: '2,0', availMb: 1100 }),
    getStorageStats: () => JSON.stringify({ mounted: true, freeGb: '25,6', totalGb: '32,0', usedPercent: 20 }),
    getSystemPermissionsStatus: () => JSON.stringify({ location: true, bluetooth: true, storage: true, writeSettings: true, installPackages: true, notificationListener: true, phone: true, isDefaultLauncher: true, grantedCount: 7, totalCount: 7 }),
    isNotificationListenerEnabled: () => true,
    getObdSetupStatus: () => JSON.stringify({ connected: true, transport: 'ble', deviceName: 'IOS-Vlink' })
  }
};
sandbox.window = sandbox;
sandbox.self = sandbox;
sandbox.globalThis = sandbox;

vm.createContext(sandbox);
vm.runInContext(mainJs, sandbox);

// Test A: Compact OEM packages list (even if 60 theme APKs arrive in payload, JS filters them & keeps item.d crisp!)
const fakePkgs = [
  { package: 'com.hcn.autoradio', label: 'Radio', enabled: true },
  { package: 'com.autochips.bluetooth', label: 'Bluetooth', enabled: true },
  { package: 'com.hcn.audioinputsource', label: 'AudioInputSource', enabled: true },
  { package: 'com.hcn.autoeq', label: 'Igualada', enabled: true },
  { package: 'com.hcn.autosetting', label: 'Configuraciones del Vehículo', enabled: true },
  { package: 'com.hcn.autofan', label: 'Fan', enabled: true }
];
for (let i = 1; i <= 60; i++) {
  fakePkgs.push({ package: 'com.hcn.auto.theme.xt' + i, label: 'com.hcn.auto.theme.xt' + i, enabled: true });
}
vm.runInContext(`applyNativeHardwareJsonToInfo(${JSON.stringify({
  model: '8227L_demo',
  display: 'full_8227L_demo-user 13.1',
  oemRadioApp: 'com.hcn.autoradio/.RadioMain',
  oemBtApp: 'com.autochips.bluetooth/.MainBluetoothActivity',
  hwRadioSupported: true,
  oemPackages: fakePkgs,
  hardwareNodes: [{ path: '/dev/fm', readable: true, writable: false }]
})});`, sandbox);
const oemRow = vm.runInContext(`ajData.find(c => c.id === 'info_hw').it.find(x => x.l === 'Paquetes OEM detectados')`, sandbox);
assert.equal(oemRow.v, '6 módulos OEM', 'Must exclude 60 com.hcn.auto.theme.* packages from count');
assert.ok(!oemRow.d.includes('auto.theme') && oemRow.d.length < 110, 'OEM row description must be compact (<110 chars), got: ' + oemRow.d);

// Test B: Switching BT -> Radio FM on HCN unit pauses BT, activates native HCN FM, stays in JoyOS (does NOT open stock app)
log.length = 0;
vm.runInContext(`setAudioMode('radio', true);`, sandbox);
assert.ok(log.includes('media:pause'), 'Switching to Radio must pause BT media');
assert.ok(log.some(e => e.startsWith('fm:activate:')), 'Switching to Radio on HCN must call activateHardwareRadio');
assert.equal(openNativeRadioCalls, 0, 'HCN native unit must stay in JoyOS #radio-stage instead of launching stock Radio app');

// Test C: Selecting preset tunes physical HCN tuner directly without launching HTML5 web audio stream
log.length = 0;
joyAudioPlayCalls = 0;
vm.runInContext(`selectStation(2);`, sandbox); // W Radio 98.1 (has streamUrl in preset)
assert.ok(log.includes('fm:tune:98.1'), 'Selecting preset on HCN must tune physical FM chip to 98.1 MHz');
assert.equal(joyAudioPlayCalls, 0, 'Must NOT start HTML5 joyAudio stream when native HCN FM chip is active');

// Test D: Seeking delegates to real HCN hardware without overwriting frequency with fake local list
log.length = 0;
vm.runInContext(`seekFmBand(1);`, sandbox);
assert.ok(log.includes('fm:seek:1'), 'Seek up must invoke AndroidBridge.seekRadio(1)');
assert.ok(!log.some(e => e.startsWith('fm:tune:')), 'Hardware seek must NOT immediately overwrite frequency with local fake pool');

// Test E: Live hardware RDS & stereo callback updates JoyOS UI live
vm.runInContext(`window.onHardwareRadioEvent({ supported: true, connected: true, active: true, muted: false, freqMhz: 100.1, stereo: true, rdsName: 'RADIO UNO', rdsText: 'La de Uno Popayan', backend: 'hcn-aidl-25' });`, sandbox);
assert.equal(makeEl('radio-big-freq').textContent, '100.1', 'Live HCN freq callback must update #radio-big-freq');
assert.equal(makeEl('radio-status-badge').textContent, 'FM STEREO · RDS', 'Live RDS callback must update #radio-status-badge');
assert.equal(makeEl('radio-station-title').textContent, 'RADIO UNO · La de Uno Popayan', 'Live RDS PS/RT must render in #radio-station-title');

// Test F: Play/Pause in Radio mode hardware-mutes / unmutes FM
log.length = 0;
vm.runInContext(`togglePlay();`, sandbox);
assert.ok(log.includes('fm:mute:true'), 'Tapping Pause in Radio mode must hardware-mute FM');
assert.equal(makeEl('radio-status-badge').textContent, 'FM EN PAUSA · HCN', 'Muted badge must reflect paused HCN FM');
log.length = 0;
vm.runInContext(`togglePlay();`, sandbox);
assert.ok(log.includes('fm:mute:false'), 'Tapping Play in Radio mode must hardware-unmute FM');

// Test G: Switching Radio FM -> Bluetooth stops hardware FM BEFORE activating BT A2DP sink
log.length = 0;
vm.runInContext(`setAudioMode('bt');`, sandbox);
const stopIdx = log.indexOf('fm:stop');
const btIdx = log.indexOf('bt:activate');
assert.ok(stopIdx >= 0 && btIdx > stopIdx, 'Switching Radio -> BT must call stopHardwareRadio() BEFORE activateBtAudioSink()');

console.log('ALL v1.1.14 HCN RADIO & COMPACT OEM SETTINGS CHECKS PASSED!');

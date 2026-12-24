import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const html = fs.readFileSync('joy_os_v1_production.html', 'utf8');
const assetHtml = fs.readFileSync('app/src/main/assets/www/index.html', 'utf8');
const gradle = fs.readFileSync('app/build.gradle.kts', 'utf8');
const mainKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/MainActivity.kt', 'utf8');
const bridgeKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/bridge/AndroidBridge.kt', 'utf8');
const otaKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/OtaUpdateManager.kt', 'utf8');
const phoneSrvKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/services/PhoneTelemetryServer.kt', 'utf8');

// 1. Version & byte-identical HTML sync
assert.equal(html, assetHtml, 'joy_os_v1_production.html and index.html must be byte-identical');
const vcMatch = gradle.match(/versionCode\s*=\s*(\d+)/);
const vnMatch = gradle.match(/versionName\s*=\s*"([^"]+)"/);
assert.ok(vcMatch && Number(vcMatch[1]) >= 28, 'Gradle versionCode must be >= 28');
const ver = vnMatch ? vnMatch[1] : '';
assert.ok(ver && html.includes(`JOYOS_PROD_VER=${ver}`) && html.includes(`const JOYOS_VERSION = '${ver}';`), 'HTML version must match Gradle');
assert.ok(otaKt.includes(`JoyOS-Automotive-Launcher/${ver}`), 'OtaUpdateManager UA must match Gradle');
assert.ok(mainKt.includes(`JoyOS/${ver}`), 'MainActivity UA must match Gradle');
assert.ok(bridgeKt.includes(`?: "${ver}"`), 'AndroidBridge fallback version must match Gradle');

// 2. Native WebView zoom lock & IME close recovery
assert.ok(mainKt.includes('setSupportZoom(false)'), 'MainActivity WebView must disable zoom support by default');
assert.ok(mainKt.includes('private fun resetWebViewScaleAndScroll()') && mainKt.includes('webView.zoomOut()'),
  'MainActivity must implement resetWebViewScaleAndScroll() with zoomOut() + scrollTo(0, 0)');
assert.ok(mainKt.includes('imeLayoutListener') && mainKt.includes('removeOnGlobalLayoutListener(imeLayoutListener)'),
  'MainActivity must watch soft-keyboard collapse via OnGlobalLayoutListener and detach it in onDestroy()');
assert.ok(bridgeKt.includes('fun resetWebViewZoom(): Boolean'),
  'AndroidBridge must expose resetWebViewZoom() to JS');
assert.ok(html.includes('<meta id="joy-viewport-meta" name="viewport" content="width=1040, user-scalable=no" />'),
  'Viewport meta must keep width=1040 and disable stuck input zoom with user-scalable=no');

// 2b. PhoneTelemetryServer local HTTP + UDP endpoint for exact 1% battery & charging
assert.ok(phoneSrvKt.includes('const val DEFAULT_PORT = 8765') && phoneSrvKt.includes('ServerSocket') && phoneSrvKt.includes('DatagramSocket'),
  'PhoneTelemetryServer must listen on both HTTP and UDP Broadcast port 8765');
assert.ok(phoneSrvKt.includes('FRESH_TTL_MS') && phoneSrvKt.includes('low.startsWith("on ")'),
  'PhoneTelemetryServer must enforce freshness TTL and parse MacroDroid On (AC)/On (USB) power states');
assert.ok(mainKt.includes('phoneTelemetryServer = PhoneTelemetryServer') && mainKt.includes('phoneTelemetryServer.start()') && mainKt.includes('phoneTelemetryServer.stop()'),
  'MainActivity must start PhoneTelemetryServer and cleanly stop it in onDestroy()');
assert.ok(bridgeKt.includes('fun getPhoneTelemetryEndpointInfo(): String') && bridgeKt.includes('json.put("phoneBatteryExact", hasExactWifi)') && bridgeKt.includes('json.put("phoneCharging", finalPhoneCharging)'),
  'AndroidBridge must expose getPhoneTelemetryEndpointInfo() and exact/charging flags in getBluetoothStatus()');

// 3. Decluttered #radio-stage top bar & context-aware #music-more-menu DOM layout
const radioStageStart = html.indexOf('<div id="radio-stage"');
const radioStageEnd = html.indexOf('<!-- Center Hero Frequency Readout', radioStageStart);
const radioTopRow = html.slice(radioStageStart, radioStageEnd);
assert.ok(radioTopRow.includes('id="radio-status-badge"') && radioTopRow.includes('stepRadioFreq(-0.1)') && radioTopRow.includes('stepRadioFreq(0.1)'),
  '#radio-stage top row must keep RDS/status badge and +/- 0.1 MHz fine tuning');
assert.ok(!radioTopRow.includes('id="radio-sync-city-btn"') && !radioTopRow.includes('id="radio-inspect-oem-btn"') && !radioTopRow.includes('openNativeRadio'),
  '#radio-stage top row must NOT be cluttered with Sync City, Radio de Fabrica, or Inspect Radio pills');

const menuStart = html.indexOf('id="music-more-menu"');
const menuEnd = html.indexOf('<!-- STAGE 1: BLUETOOTH HERO', menuStart);
const menuHtml = html.slice(menuStart, menuEnd);
assert.ok(menuHtml.includes('id="music-more-bt-group"') && menuHtml.includes('id="music-more-radio-group"'),
  '#music-more-menu must separate BT and Radio options into dedicated context groups');
const radioGroupHtml = menuHtml.slice(menuHtml.indexOf('id="music-more-radio-group"'));
assert.ok(radioGroupHtml.includes('id="radio-sync-city-btn"') && radioGroupHtml.includes('id="music-radio-native-btn"') && radioGroupHtml.includes('id="radio-inspect-oem-btn"'),
  'Radio context group inside #music-more-menu must hold Sync City, Radio de Fabrica, and Inspect Radio OEM');

// 4. Runtime JS VM verification (context-aware popover + input blur viewport scale reset)
const scriptMatches = [...html.matchAll(/<script>([\s\S]*?)<\/script>/g)];
const mainJs = scriptMatches[scriptMatches.length - 1][1];
assert.ok(!mainJs.includes('?.') && !mainJs.includes('??'), 'Main JS must remain 100% Chrome 61 compatible');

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
  const initCls = id === 'profile-selector-overlay' || id === 'music-more-radio-group'
    ? ['hidden']
    : (id === 'map-dest-picker-overlay' ? ['is-hidden'] : []);
  const el = {
    id: id || '',
    className: '',
    classList: makeClassList(initCls),
    style: { setProperty(k, v) { this[k] = v; }, removeProperty(k) { delete this[k]; } },
    dataset: {},
    attrs: id === 'joy-viewport-meta' ? { content: 'width=1040, user-scalable=no' } : {},
    textContent: '',
    innerHTML: '',
    value: '',
    disabled: false,
    checked: false,
    scrollTop: 0,
    scrollLeft: 0,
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

const docListeners = {};
const scheduledTimeouts = [];
let nativeZoomResets = 0;
let scrollToCalls = [];
let wifiOnlineMock = true;
const store = new Map();

const sandbox = {
  console, Math, Date, JSON, Number, String, Boolean, Array, Object, RegExp, Error, Promise, Map, Set,
  parseInt, parseFloat, isNaN, isFinite, encodeURIComponent, decodeURIComponent,
  setTimeout: (fn, ms) => { scheduledTimeouts.push({ fn, ms }); return scheduledTimeouts.length; },
  clearTimeout: () => {},
  setInterval: () => 1,
  clearInterval: () => {},
  requestAnimationFrame: () => 1,
  cancelAnimationFrame: () => {},
  scrollTo: (x, y) => { scrollToCalls.push([x, y]); },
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
  navigator: { userAgent: 'Mozilla/5.0 Chrome/61.0.3163.98 JoyOS/1.1.15', onLine: true, platform: 'Linux armv7l' },
  location: { href: 'file:///android_asset/www/index.html', reload() {} },
  document: {
    documentElement: makeEl('html'),
    body: makeEl('body'),
    head: makeEl('head'),
    activeElement: null,
    getElementById: (id) => makeEl(id),
    querySelector: () => makeEl(''),
    querySelectorAll: () => [],
    createElement: (tag) => Object.assign(makeEl(''), { tagName: tag.toUpperCase() }),
    addEventListener(ev, fn) { (docListeners[ev] = docListeners[ev] || []).push(fn); },
    removeEventListener() {}
  },
  Audio: function () { return { addEventListener() {}, pause() {}, play() { return Promise.resolve(); }, removeAttribute() {}, src: '', paused: true }; },
  Image: function () { return {}; },
  fetch: () => Promise.resolve({ ok: true, json: () => Promise.resolve({}) }),
  AndroidBridge: {
    getAppVersion: () => '1.1.15',
    getMasterVolume: () => 15,
    resetWebViewZoom: () => { nativeZoomResets++; return true; },
    sendMediaKeyEvent: () => {},
    activateBtAudioSink: () => true,
    isHardwareRadioSupported: () => true,
    activateHardwareRadio: (f) => JSON.stringify({ ok: true, supported: true, connected: true, active: true, freqMhz: f }),
    stopHardwareRadio: () => true,
    getBluetoothStatus: () => JSON.stringify({ enabled: true, connected: true, phoneConnected: true, device: 'JF5RCHO', deviceAddress: 'AA:BB:CC:DD:EE:01', phoneBattery: 85, phoneSignal: 4, pairedCount: 2 }),
    getBluetoothBondedDevices: () => JSON.stringify([{ name: 'JF5RCHO', address: 'AA:BB:CC:DD:EE:01', connected: true, type: 'phone' }]),
    getProfileBluetoothMap: () => '{}',
    saveProfileBluetooth: () => true,
    getWifiStatus: () => JSON.stringify({ enabled: true, connected: wifiOnlineMock, ssid: wifiOnlineMock ? 'PhoneHotspot' : 'Desconectado', ip: wifiOnlineMock ? '192.168.43.25' : '' }),
    getPhoneTelemetryEndpointInfo: () => JSON.stringify({
      running: true, wifiConnected: wifiOnlineMock, ip: wifiOnlineMock ? '192.168.43.25' : '', port: 8765,
      macrodroidUrl: 'http://192.168.43.25:8765/phone?batt=[battery]&charging=[power]',
      udpTarget: '255.255.255.255:8765', udpPayload: 'JOYOS:[battery]:[power]',
      exact: false, battery: -1, charging: false, source: 'none', ageSec: -1
    }),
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

const btGroup = makeEl('music-more-bt-group');
const radioGroup = makeEl('music-more-radio-group');
const syncLabel = makeEl('radio-sync-city-label');

// Test A: Context-aware Music overflow popover — BT mode hides Radio options; Radio mode hides BT options
vm.runInContext("setAudioMode('bt'); toggleMusicMoreMenu();", sandbox);
assert.equal(btGroup.classList.contains('hidden'), false, 'BT mode must show #music-more-bt-group');
assert.equal(radioGroup.classList.contains('hidden'), true, 'BT mode must HIDE #music-more-radio-group (zero radio options in BT!)');

vm.runInContext("closeMusicMoreMenu(); setAudioMode('radio', true); toggleMusicMoreMenu();", sandbox);
assert.equal(radioGroup.classList.contains('hidden'), false, 'Radio mode must show #music-more-radio-group');
assert.equal(btGroup.classList.contains('hidden'), true, 'Radio mode must HIDE #music-more-bt-group');
assert.ok(syncLabel.textContent.startsWith('Sincronizar · '), 'Sync city menu item label must preserve icon and update city text');

// Test B: Input focusout triggers viewport scale reset + scrollTo(0, 0) + native resetWebViewZoom()
scheduledTimeouts.length = 0;
scrollToCalls = [];
nativeZoomResets = 0;
sandbox.document.documentElement.scrollTop = 140;
sandbox.document.activeElement = sandbox.document.body;
(docListeners.focusout || []).forEach(fn => fn({ target: { tagName: 'INPUT', type: 'text' } }));
assert.ok(scheduledTimeouts.length >= 1, 'focusout on text input must schedule viewport scale restore');
scheduledTimeouts[0].fn();
assert.ok(scrollToCalls.some(([x, y]) => x === 0 && y === 0), 'resetJoyViewportScale must scroll window back to (0, 0)');
assert.equal(sandbox.document.documentElement.scrollTop, 0, 'documentElement.scrollTop must reset to 0');
assert.equal(nativeZoomResets, 1, 'focusout restore must invoke AndroidBridge.resetWebViewZoom()');
assert.equal(makeEl('joy-viewport-meta').getAttribute('content'), 'width=1041, user-scalable=no', 'viewport meta must pulse to force Chromium 61 visual viewport re-fit');
// Run the follow-up 40ms meta restore timer
scheduledTimeouts[scheduledTimeouts.length - 1].fn();
assert.equal(makeEl('joy-viewport-meta').getAttribute('content'), 'width=1040, user-scalable=no', 'viewport meta must settle cleanly back to width=1040, user-scalable=no');

// Test C: Switching focus directly from input A -> input B must NOT prematurely reset zoom while typing
scheduledTimeouts.length = 0;
nativeZoomResets = 0;
sandbox.document.activeElement = { tagName: 'INPUT', type: 'text' };
(docListeners.focusout || []).forEach(fn => fn({ target: { tagName: 'INPUT', type: 'text' } }));
scheduledTimeouts.forEach(t => t.fn());
assert.equal(nativeZoomResets, 0, 'Moving focus from one input to another must not prematurely reset zoom');

// Test D: Battery visual indicator — pure BT HFP hides coarse %, shows green >30% and yellow <=30%; Wi-Fi exact shows % + ⚡
const battFill = makeEl('top-batt-fill');
const battBolt = makeEl('top-batt-bolt');
const battText = makeEl('top-phone-batt');

// D1: Pure BT HFP 60% (no Wi-Fi exact telemetry) -> NO % text, green visual fill bar
vm.runInContext("state.theme = 'dark'; state.wifiConnected = false; state.phoneConnected = true; state.phoneBattery = 60; state.phoneBatteryExact = false; state.phoneCharging = false; syncTopBarPhoneReadouts();", sandbox);
assert.equal(battText.style.display, 'none', 'Pure BT HFP mode must hide coarse % label');
assert.equal(battBolt.style.display, 'none', 'BT HFP mode must hide charging bolt');
assert.equal(battFill.getAttribute('fill'), '#22c55e', 'Battery > 30% must render green fill');
assert.ok(parseFloat(battFill.getAttribute('width')) > 9, 'Battery 60% fill width must scale proportionally');

// D2: Pure BT HFP 20% (<= 30%) -> NO % text, yellow visual fill bar
vm.runInContext("state.phoneBattery = 20; state.phoneBatteryExact = false; syncTopBarPhoneReadouts();", sandbox);
assert.equal(battText.style.display, 'none', 'Pure BT HFP low battery must still hide coarse % label');
assert.equal(battFill.getAttribute('fill'), '#facc15', 'Battery <= 30% in dark mode must render yellow fill');

// D3: Exact Wi-Fi telemetry push 73% + charging -> shows exact 73%, green bar, and ⚡ charging bolt!
vm.runInContext("window.onPhoneBatteryTelemetry({ exact: true, battery: 73, charging: true, source: 'wifi-http' });", sandbox);
assert.equal(battText.style.display, 'inline', 'Exact Wi-Fi telemetry must display exact % label');
assert.equal(battText.textContent, '73%', 'Exact Wi-Fi telemetry must render exact 73%');
assert.equal(battBolt.style.display, 'inline-block', 'Charging state over Wi-Fi must display ⚡ lightning bolt');
assert.equal(battFill.getAttribute('fill'), '#22c55e', 'Exact 73% battery must render green fill');

// D4: Exact Wi-Fi telemetry 24% unplugged -> shows exact 24%, yellow bar, no bolt
vm.runInContext("window.onPhoneBatteryTelemetry({ exact: true, battery: 24, charging: false, source: 'wifi-udp' });", sandbox);
assert.equal(battText.style.display, 'inline', 'Exact Wi-Fi low battery must display exact %');
assert.equal(battText.textContent, '24%', 'Exact Wi-Fi low battery must render 24%');
assert.equal(battBolt.style.display, 'none', 'Unplugged state must hide ⚡ bolt');
assert.equal(battFill.getAttribute('fill'), '#facc15', 'Exact 24% (<= 30%) must render yellow fill');

// D5: Wi-Fi disconnects -> automatically falls back to visual-only battery icon (no stale exact % or bolt)
wifiOnlineMock = false;
vm.runInContext("updateHardwareStatus(true);", sandbox);
assert.equal(vm.runInContext('state.phoneBatteryExact', sandbox), false, 'Disconnecting Wi-Fi must clear phoneBatteryExact');
assert.equal(battText.style.display, 'none', 'Disconnecting Wi-Fi must hide % text and fall back to visual icon');
assert.equal(battBolt.style.display, 'none', 'Disconnecting Wi-Fi must hide charging bolt');

// D6: Setup modal displays both UDP Broadcast (no-IP) and HTTP URL
vm.runInContext('showJoySysDialog = function(o) { globalThis.__battDlg = o; }; openPhoneBatteryWifiSetup();', sandbox);
assert.ok(sandbox.__battDlg && sandbox.__battDlg.preText.includes('255.255.255.255:8765') && sandbox.__battDlg.preText.includes('/phone?batt='),
  'Setup dialog must show both zero-IP UDP Broadcast and HTTP endpoint URL');

console.log('ALL v1.1.15 WEBVIEW ZOOM, CONTEXT-AWARE RADIO MENU & EXACT BATTERY CHECKS PASSED!');

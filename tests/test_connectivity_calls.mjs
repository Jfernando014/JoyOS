import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import vm from 'node:vm';

const rootDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const htmlPath = rootDir + '/joy_os_v1_production.html';
const assetPath = rootDir + '/app/src/main/assets/www/index.html';
const html = fs.readFileSync(htmlPath, 'utf8');
const assetHtml = fs.readFileSync(assetPath, 'utf8');

const failures = [];
let assertionCount = 0;
function assert(cond, msg) {
  assertionCount++;
  if (!cond) failures.push(msg);
}

// 1. Byte-identical check & ES2017 checks on inline <script>
assert(html === assetHtml, 'joy_os_v1_production.html must be byte-identical to app/src/main/assets/www/index.html');
const scriptMatches = [...html.matchAll(/<script>([\s\S]*?)<\/script>/g)];
assert(scriptMatches.length > 0, 'Expected inline script block');
for (const m of scriptMatches) {
  const code = m[1];
  // Check ES2017 hazards outside strings/comments heuristically via regex (optional chaining / nullish coalescing)
  const stripped = code
    .replace(/\/\*[\s\S]*?\*\//g, '')
    .replace(/\/\/[^\n]*/g, '')
    .replace(/'(?:\\.|[^'\\])*'|"(?:\\.|[^"\\])*"|`(?:\\.|[^`\\])*`/g, '""');
  assert(!/\?\./.test(stripped), 'Optional chaining (?.) is not allowed in Oreo WebView ES2017 script');
  assert(!/\?\?/.test(stripped), 'Nullish coalescing (??) is not allowed in Oreo WebView ES2017 script');
}

// Mock DOM & AndroidBridge
const idMatches = [...html.matchAll(/id=["']([^"']+)["']/g)].map(m => m[1]);
const elements = new Map();

function makeEl(id = '') {
  const styleObj = {
    setProperty(k, v) { this[k] = String(v); },
    removeProperty(k) { delete this[k]; },
    getPropertyValue(k) { return this[k] || ''; }
  };
  const attrs = {};
  const dataset = {};
  const el = {
    id,
    tagName: id.includes('img') || id.includes('cov') || id.includes('cover') || id.includes('thumb') ? 'IMG' : 'DIV',
    style: styleObj,
    dataset,
    className: '',
    _innerHTML: '',
    textContent: '',
    _src: '',
    value: '',
    clientWidth: 640,
    clientHeight: 200,
    offsetWidth: 640,
    offsetHeight: 200,
    classList: {
      _set: new Set(),
      add(...cs) { cs.forEach(c => this._set.add(c)); },
      remove(...cs) { cs.forEach(c => this._set.delete(c)); },
      toggle(c, force) {
        if (force === true) this._set.add(c);
        else if (force === false) this._set.delete(c);
        else if (this._set.has(c)) this._set.delete(c);
        else this._set.add(c);
      },
      contains(c) { return this._set.has(c); }
    },
    attrs: attrs,
    _listeners: {},
    setAttribute(k, v) { attrs[k] = String(v); },
    getAttribute(k) { return attrs[k] !== undefined ? attrs[k] : (k === 'src' ? this._src : null); },
    addEventListener(type, fn) {
      if (!this._listeners[type]) this._listeners[type] = [];
      this._listeners[type].push(fn);
    },
    removeEventListener() {},
    _dispatch(type, evObj) {
      (this._listeners[type] || []).forEach(fn => fn(evObj));
    },
    querySelector() { return makeEl(); },
    querySelectorAll() { return []; },
    closest() { return null; },
    appendChild(c) { return c; },
    insertBefore(c) { return c; },
    remove() {},
    contains() { return false; },
    setPointerCapture() {},
    releasePointerCapture() {},
    getBoundingClientRect() { return { left: 0, top: 0, width: 300, height: 24, right: 300, bottom: 24 }; },
    scrollIntoView() {},
    focus() {},
    getContext() {
      return {
        drawImage() {},
        fillRect() {},
        clearRect() {},
        getImageData() { return { data: new Uint8ClampedArray(16 * 16 * 4) }; }
      };
    }
  };
  Object.defineProperty(el, 'src', {
    get() { return el._src; },
    set(v) { el._src = String(v || ''); attrs['src'] = el._src; }
  });
  Object.defineProperty(el, 'innerHTML', {
    get() { return el._innerHTML; },
    set(v) { el._innerHTML = String(v || ''); }
  });
  return el;
}

idMatches.forEach(id => {
  if (!elements.has(id)) elements.set(id, makeEl(id));
});

let mockBtStatus = {
  enabled: true,
  connected: true,
  phoneConnected: false,
  obdConnected: true,
  device: 'OBDII',
  deviceAddress: 'AA:BB:CC:00:11:22',
  phoneBattery: -1,
  phoneSignal: -1,
  a2dpConnected: false,
  hfpConnected: false
};
let mockBonded = [
  { name: 'OBDII', address: 'AA:BB:CC:00:11:22', type: 'obd', connected: true, a2dpConnected: false, hfpConnected: false, battery: -1, signal: -1 },
  { name: 'Pixel 8 Pro', address: '11:22:33:44:55:66', type: 'phone', connected: false, a2dpConnected: false, hfpConnected: false, battery: -1, signal: -1 }
];
let mockCallStatus = {
  state: 'idle',
  active: false,
  name: '',
  number: '',
  avatar: '',
  source: '',
  startedAt: 0,
  durationSec: 0,
  muted: false
};
const callsMade = {
  connectedAddresses: [],
  disconnectedAddresses: [],
  dialedNumbers: [],
  hotspotRequests: [],
  answeredCount: 0,
  endedCount: 0,
  mutedToggled: false
};

const localStorageMap = new Map();
const fakeWindow = {
  innerWidth: 1280,
  innerHeight: 720,
  devicePixelRatio: 1,
  localStorage: {
    getItem(k) { return localStorageMap.has(k) ? localStorageMap.get(k) : null; },
    setItem(k, v) { localStorageMap.set(k, String(v)); },
    removeItem(k) { localStorageMap.delete(k); }
  },
  addEventListener() {},
  removeEventListener() {},
  AndroidBridge: {
    getAppVersion: () => '1.1.0',
    getMasterVolume: () => 15,
    getWifiStatus: () => JSON.stringify({ enabled: true, connected: true, ssid: 'CarHotspot', ip: '192.168.43.10', rssi: -55, linkSpeed: 72, internet: true, hotspot: false }),
    setHotspotEnabled: (enabled) => {
      callsMade.hotspotRequests.push(enabled);
      return JSON.stringify({ ok: false, active: false, openedSettings: true, message: 'Android restringe Hotspot directo; ajuste abierto' });
    },
    getBluetoothStatus: () => JSON.stringify(mockBtStatus),
    getBluetoothBondedDevices: () => JSON.stringify(mockBonded),
    connectBluetoothDevice: (addr) => {
      callsMade.connectedAddresses.push(addr);
      return JSON.stringify({ ok: true, requested: true, openedSettings: false, message: 'Conectando a Pixel 8 Pro...' });
    },
    disconnectBluetoothDevice: (addr) => {
      callsMade.disconnectedAddresses.push(addr);
      return JSON.stringify({ ok: true, requested: true, openedSettings: false, message: 'Desconectando Pixel 8 Pro...' });
    },
    setBluetoothPower: (enabled) => false, // simulate API 33+ dialog fallback
    getBatteryStatus: () => JSON.stringify({ voltage: '12.6', level: 74, charging: false }),
    getSystemPermissionsStatus: () => JSON.stringify({
      location: true, bluetooth: true, storage: true, writeSettings: true, installPackages: true, notificationListener: true, phone: true
    }),
    getMusicFiles: () => '[]',
    getBtMusicMetadata: () => '{}',
    getCallStatus: () => JSON.stringify(mockCallStatus),
    answerActiveCall: () => {
      callsMade.answeredCount++;
      mockCallStatus = { ...mockCallStatus, state: 'active', active: true, startedAt: Date.now() };
      fakeWindow.onCallStateChanged(mockCallStatus);
      return true;
    },
    endActiveCall: () => {
      callsMade.endedCount++;
      mockCallStatus = { state: 'idle', active: false, name: '', number: '', avatar: '', source: '', startedAt: 0, durationSec: 0, muted: false };
      fakeWindow.onCallStateChanged(mockCallStatus);
      return true;
    },
    toggleCallMute: () => {
      callsMade.mutedToggled = !callsMade.mutedToggled;
      mockCallStatus.muted = callsMade.mutedToggled;
      fakeWindow.onCallStateChanged(mockCallStatus);
      return callsMade.mutedToggled;
    },
    dialPhoneNumber: (num) => {
      callsMade.dialedNumbers.push(num);
      return JSON.stringify({ ok: true, direct: true, number: num, message: 'Marcando vía Bluetooth manos libres a ' + num + '...' });
    },
    loadPersistentJson: () => '',
    savePersistentJson: () => true,
    openWifiSettings: () => true,
    openBluetoothSettings: () => true,
    openHotspotSettings: () => true,
    openNotificationListenerSettings: () => true
  }
};

const fakeDocument = {
  body: makeEl('body'),
  documentElement: makeEl('html'),
  getElementById(id) {
    if (!elements.has(id)) elements.set(id, makeEl(id));
    return elements.get(id);
  },
  querySelector() { return makeEl(); },
  querySelectorAll() { return []; },
  createElement(tag) { return makeEl('created_' + tag); },
  addEventListener() {}
};

class FakeAudio {
  constructor() { this.src = ''; this.paused = true; this.preload = 'auto'; }
  addEventListener() {}
  play() { this.paused = false; return Promise.resolve(); }
  pause() { this.paused = true; }
}

const sandbox = {
  window: fakeWindow,
  document: fakeDocument,
  localStorage: fakeWindow.localStorage,
  navigator: { userAgent: 'JoyOS-Test', platform: 'Linux', onLine: false },
  Audio: FakeAudio,
  Image: class { set src(v) {} },
  console,
  Math, JSON, Date, Array, Object, String, Number, Boolean, RegExp, Error, Promise,
  parseInt, parseFloat, isNaN, encodeURIComponent, decodeURIComponent,
  setTimeout: () => 1,
  clearTimeout: () => {},
  setInterval: () => 1,
  clearInterval: () => {},
  requestAnimationFrame: () => 1,
  fetch: () => Promise.reject(new Error('offline'))
};
sandbox.window.window = sandbox.window;
Object.assign(sandbox.window, sandbox);

const ctx = vm.createContext(sandbox);
for (const m of scriptMatches) {
  vm.runInContext(m[1], ctx);
}
const getVar = (expr) => vm.runInContext(expr, ctx);

// TEST 1: OBD-only connected must NEVER fake 100% phone battery or leak 74% tablet battery!
ctx.updateHardwareStatus();
ctx.renderAll();
assert(elements.get('top-phone-batt').textContent === '--%', 'OBD-only connected must keep #top-phone-batt at --% instead of tablet 74% or 100%, got: ' + elements.get('top-phone-batt').textContent);
assert(elements.get('bt-card-phone-name').textContent === 'Solo escáner OBD2 activo', 'BT card should clarify when only OBD2 is connected, got: ' + elements.get('bt-card-phone-name').textContent);
assert(elements.get('sig-bar-1').getAttribute('opacity') === '0.22', 'Signal bars must stay dim when phoneConnected is false');

// TEST 2: Real phone connected WITHOUT HFP battery reporting -> shows 'BT', never fake '100%'
mockBtStatus = {
  enabled: true,
  connected: true,
  phoneConnected: true,
  obdConnected: false,
  device: 'Pixel 8 Pro',
  deviceAddress: '11:22:33:44:55:66',
  phoneBattery: -1,
  phoneSignal: -1,
  a2dpConnected: true,
  hfpConnected: true
};
mockBonded[1].connected = true;
mockBonded[1].a2dpConnected = true;
mockBonded[1].hfpConnected = true;
ctx.updateHardwareStatus();
ctx.renderAll();
assert(elements.get('top-phone-batt').textContent === 'BT', 'Connected phone without HFP battery should display BT rather than fake 100%, got: ' + elements.get('top-phone-batt').textContent);

// TEST 3: Real phone HFP telemetry battery=65, signal=3 -> visual-only battery icon (no coarse %) + 3 active signal bars; exact Wi-Fi displays 65%
mockBtStatus.phoneBattery = 65;
mockBtStatus.phoneBatteryExact = false;
mockBtStatus.phoneSignal = 3;
mockBonded[1].battery = 65;
mockBonded[1].signal = 3;
ctx.updateHardwareStatus();
ctx.renderAll();
assert(elements.get('top-phone-batt').style.display === 'none', 'Coarse HFP battery must hide % text and show visual battery icon');
assert(elements.get('top-batt-fill').getAttribute('fill') === '#22c55e', 'Battery 65% (>30%) must fill green');
assert(elements.get('sig-bar-3').getAttribute('opacity') === '1', 'sig-bar-3 should be full opacity for signal=3');
assert(elements.get('sig-bar-4').getAttribute('opacity') === '0.22', 'sig-bar-4 should be dim for signal=3');
mockBtStatus.phoneBatteryExact = true;
ctx.updateHardwareStatus();
ctx.renderAll();
assert(elements.get('top-phone-batt').textContent === '65%', 'Exact Wi-Fi battery must display exact 65%, got: ' + elements.get('top-phone-batt').textContent);

// TEST 4: Connect Bluetooth device action invokes bridge with MAC address
ctx.selectBtDevice(1);
assert(callsMade.connectedAddresses.includes('11:22:33:44:55:66'), 'selectBtDevice should call AndroidBridge.connectBluetoothDevice with Pixel address');

// TEST 5: Incoming call overlay -> answer -> mute -> minimize -> end call
ctx.window.onCallStateChanged({
  state: 'ringing',
  active: true,
  name: 'Carlos Perez',
  number: '+573001112233',
  source: 'hfp',
  muted: false
});
assert(!elements.get('joy-call-overlay').classList.contains('hidden'), 'Incoming ringing call must show #joy-call-overlay');
assert(elements.get('joy-call-name').textContent === 'Carlos Perez', 'Caller name must render in overlay');
assert(!elements.get('joy-call-btn-answer').classList.contains('hidden'), 'Answer button must be visible while ringing');
assert(elements.get('joy-call-end-label').textContent === 'Rechazar', 'Reject label expected while ringing');

ctx.answerJoyCall();
assert(callsMade.answeredCount === 1, 'answerJoyCall should invoke AndroidBridge.answerActiveCall');
assert(getVar('state.callState') === 'active', 'Call state should become active');
assert(elements.get('joy-call-btn-answer').classList.contains('hidden'), 'Answer button should hide once active');
assert(!elements.get('joy-call-timer').classList.contains('hidden'), 'Call timer should show while active');
assert(elements.get('joy-call-end-label').textContent === 'Colgar', 'Hangup label expected while active');

ctx.toggleJoyCallMute();
assert(getVar('state.callMuted') === true, 'toggleJoyCallMute should set callMuted=true');
assert(elements.get('joy-call-mute-label').textContent === 'Micrófono silenciado', 'Mute button text should update');

ctx.minimizeJoyCall();
assert(elements.get('joy-call-overlay').classList.contains('hidden'), 'Minimize should hide main call overlay');
assert(!elements.get('joy-call-mini-pill').classList.contains('hidden'), 'Minimize should reveal floating mini pill');

ctx.endJoyCall();
assert(callsMade.endedCount === 1, 'endJoyCall should invoke AndroidBridge.endActiveCall');
assert(getVar('state.callState') === 'idle', 'Call state should return to idle');
assert(elements.get('joy-call-mini-pill').classList.contains('hidden'), 'Mini pill should hide when call ends');

// TEST 6: Outbound dialer in BT subview
ctx.openBluetoothDirect('phone');
assert(getVar('state.btRightTab') === 'phone', 'openBluetoothDirect(phone) should activate phone dialer tab');
assert(!elements.get('bt-dialpad-pane').classList.contains('hidden'), 'Dialpad pane should be visible');
ctx.pressDialKey('3');
ctx.pressDialKey('0');
ctx.pressDialKey('0');
ctx.pressDialKey('5');
assert(elements.get('bt-dial-input').value === '3005', 'Dial input should accumulate digits');
ctx.backspaceDialKey();
assert(elements.get('bt-dial-input').value === '300', 'Backspace should remove last digit');
ctx.placeDialCall();
assert(callsMade.dialedNumbers[0] === '300', 'placeDialCall should invoke AndroidBridge.dialPhoneNumber(300)');
assert(elements.get('bt-recent-calls').innerHTML.includes('300'), 'Recent calls should persist dialed number 300');

// TEST 7: Honest Hotspot toggle & Telephony permission readout
const wifiCat = getVar('ajData').find(c => c.id === 'wifi');
const hotspotIdx = wifiCat.it.findIndex(x => x.l === 'Punto de acceso Wi-Fi (Hotspot)');
assert(hotspotIdx >= 0, 'Expected Hotspot toggle in wifi category');
const hotspotFlatKey = getVar("Object.keys(ajFlat).find(k => ajFlat[k] && ajFlat[k].l === 'Punto de acceso Wi-Fi (Hotspot)')");
assert(Boolean(hotspotFlatKey), 'Hotspot item must exist in ajFlat lookup map');
const ajList = elements.get('aj-list');
const fakeRow = { dataset: { k: hotspotFlatKey } };
const fakeBtn = {
  dataset: { a: 't' },
  closest: (sel) => (sel === '.aj-row' ? fakeRow : null)
};
ajList._dispatch('click', {
  target: {
    closest: (sel) => (sel === '[data-a]' ? fakeBtn : null)
  }
});
assert(callsMade.hotspotRequests.length === 1 && callsMade.hotspotRequests[0] === true, 'Hotspot click should invoke setHotspotEnabled(true)');
assert(wifiCat.it[hotspotIdx].v === false, 'Hotspot switch must stay false when OS blocks direct activation');

const infoHw = getVar('ajData').find(c => c.id === 'info_hw');
const phonePermItem = infoHw && infoHw.it.find(x => x.l === 'Telefonía y Llamadas (HFP)');
assert(phonePermItem && phonePermItem.v === 'Concedido', 'Phone/HFP permission status should display Concedido when p.phone is true');

if (failures.length > 0) {
  console.error('FAILURES (' + failures.length + '/' + assertionCount + '):', failures);
  process.exit(1);
}
console.log('ALL CONNECTIVITY, CALLS, HOTSPOT & BATTERY TELEMETRY TESTS PASSED (' + assertionCount + '/' + assertionCount + ' assertions)');

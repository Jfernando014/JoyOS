import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const htmlPath = 'joy_os_v1_production.html';
const assetPath = 'app/src/main/assets/www/index.html';
const html = fs.readFileSync(htmlPath, 'utf8');
const assetHtml = fs.readFileSync(assetPath, 'utf8');

assert.equal(html, assetHtml, 'Production HTML and Android asset HTML must be byte-identical');

// 1. Verify CSS syntax integrity & no broken --tw-ring-inset
assert.ok(!html.includes('--tw-ring-top'), 'Broken --tw-ring-top property should not exist');
assert.ok(html.includes('--tw-ring-inset: ;'), '--tw-ring-inset must be preserved');
assert.ok(html.includes('.bg-\\[\\#0284c7\\]'), 'Missing .bg-[#0284c7] utility');
const s1Start = html.indexOf('<style>', html.indexOf('</style>', html.indexOf('<style id="tailwind-precompiled">')));
const s1End = html.indexOf('</style>', s1Start);
const style1 = html.slice(s1Start, s1End);
assert.ok(style1.includes('-webkit-appearance: none;'), 'Native button appearance must be disabled in Style1');

// 2. Verify Simulator Panel starts hidden in HTML
assert.match(html, /<div id="sim-widget-panel"[^>]*class="hidden [^"]*"[^>]*style="display:\s*none;"/i, 'Signal simulator must start hidden');

// 3. Parse every <script> block cleanly via new Function (catches ES syntax errors immediately)
const scriptMatches = [...html.matchAll(/<script>([\s\S]*?)<\/script>/g)];
assert.ok(scriptMatches.length >= 2, 'Expected inline scripts');
for (let i = 0; i < scriptMatches.length; i++) {
  new Function(scriptMatches[i][1]);
}

// 4. Execute in VM mocking Android 8.1 WebView (Chrome 61 userAgent & Bridge)
const idMatches = [...html.matchAll(/id=["']([^"']+)["']/g)].map(m => m[1]);
const elements = new Map();

function makeEl(id = '') {
  const attrs = {};
  const el = {
    id,
    tagName: id.includes('img') || id.includes('cov') || id.includes('cover') || id.includes('thumb') ? 'IMG' : 'DIV',
    style: {
      setProperty(k, v) { this[k] = String(v); },
      removeProperty(k) { delete this[k]; },
      getPropertyValue(k) { return this[k] || ''; }
    },
    dataset: {},
    className: '',
    _innerHTML: '',
    textContent: '',
    _src: '',
    value: '',
    scrollHeight: 0, // simulates missing CSS flex gap in Chromium 61!
    clientWidth: 1024,
    clientHeight: 600,
    offsetWidth: 1024,
    offsetHeight: 600,
    children: [],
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
    setAttribute(k, v) { attrs[k] = String(v); },
    getAttribute(k) { return attrs[k] !== undefined ? attrs[k] : (k === 'src' ? el._src : null); },
    addEventListener() {},
    removeEventListener() {},
    querySelector() { return makeEl(); },
    querySelectorAll() { return []; },
    closest() { return null; },
    appendChild(c) { el.children.push(c); return c; },
    insertBefore(c) { el.children.push(c); return c; },
    removeChild(c) { return c; },
    remove() {},
    contains() { return false; },
    setPointerCapture() {},
    releasePointerCapture() {},
    getBoundingClientRect() { return { left: 100, top: 0, width: 400, height: 24, right: 500, bottom: 24 }; },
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

const bridgeCalls = {
  mediaKeys: [],
  activateSinkCount: 0,
  seeks: [],
};

let mockBtStatus = { enabled: true, connected: false, phoneConnected: false, device: 'Sin dispositivo' };

const winListeners = {};
const fakeLocalStorage = new Map();
const docEl = makeEl('html');
const fakeWindow = {
  innerWidth: 1024,
  innerHeight: 600,
  devicePixelRatio: 1,
  location: { search: '?prod=1', href: 'file:///android_asset/www/index.html?prod=1', reload() {} },
  localStorage: {
    getItem: k => fakeLocalStorage.has(k) ? fakeLocalStorage.get(k) : null,
    setItem: (k, v) => fakeLocalStorage.set(k, String(v)),
    removeItem: k => fakeLocalStorage.delete(k)
  },
  addEventListener(type, fn) { (winListeners[type] = winListeners[type] || []).push(fn); },
  removeEventListener(type, fn) { if (winListeners[type]) winListeners[type] = winListeners[type].filter(f => f !== fn); },
  AndroidBridge: {
    getAppVersion: () => '1.1.0',
    getMasterVolume: () => 12,
    getBluetoothStatus: () => JSON.stringify(mockBtStatus),
    getWifiStatus: () => JSON.stringify({ enabled: true, connected: false }),
    getSystemPermissionsStatus: () => JSON.stringify({
      location: true, bluetooth: true, storage: true, writeSettings: true, installPackages: true, notificationListener: true
    }),
    getMusicFiles: () => '[]',
    getBtMusicMetadata: () => '{}',
    loadPersistentJson: () => '',
    savePersistentJson: () => true,
    activateBtAudioSink: () => { bridgeCalls.activateSinkCount++; return true; },
    sendMediaKeyEvent: (act) => { bridgeCalls.mediaKeys.push(act); },
    seekActiveMedia: (sec) => { bridgeCalls.seeks.push(sec); return true; },
    getInstalledApps: () => JSON.stringify([
      {
        name: 'Spotify',
        packageName: 'com.spotify.music',
        iconDataUri: 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII='
      }
    ]),
    getSystemRamInfo: () => JSON.stringify({ usedGb: '2.92 GB', totalGb: '4.0 GB', pct: 73 })
  }
};

const fakeDocument = {
  body: makeEl('body'),
  documentElement: docEl,
  getElementById(id) {
    if (!elements.has(id)) elements.set(id, makeEl(id));
    return elements.get(id);
  },
  querySelector() { return makeEl(); },
  querySelectorAll() { return []; },
  createElement(tag) { return makeEl('created_' + tag); },
  addEventListener() {}
};

const sandbox = {
  window: fakeWindow,
  document: fakeDocument,
  localStorage: fakeLocalStorage,
  navigator: {
    userAgent: 'Mozilla/5.0 (Linux; Android 8.1.0; AC8227L Build/O11019; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/61.0.3163.98 Safari/537.36',
    platform: 'Linux armv7l',
    onLine: false
  },
  Audio: class {
    constructor() { this.src = ''; this.paused = true; }
    addEventListener() {}
    play() { this.paused = false; return Promise.resolve(); }
    pause() { this.paused = true; }
  },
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
sandbox.localStorage = fakeWindow.localStorage;

const ctx = vm.createContext(sandbox);
for (const m of scriptMatches) {
  vm.runInContext(m[1], ctx);
}

const getVar = (expr) => vm.runInContext(expr, ctx);

// Assertions!
assert.equal(docEl.classList.contains('is-native-car'), true, 'is-native-car class must be detected');
assert.equal(docEl.classList.contains('legacy-flex-gap'), true, 'legacy-flex-gap must be set on Chrome 61');
assert.equal(docEl.classList.contains('dark'), true, 'dark class must be set on <html> in dark theme');

assert.equal(ctx.decodeMediaText('La+Isla+Bonita'), 'La Isla Bonita', 'Must decode + as space');
assert.equal(ctx.decodeMediaText('Cancion%20Prueba'), 'Cancion Prueba', 'Must decode %20');
assert.equal(ctx.isPlaceholderMedia('Not Provided'), true, 'Must treat Not Provided as placeholder');
assert.equal(ctx.isPlaceholderMedia('<unknown>'), true, 'Must treat <unknown> as placeholder');
assert.equal(ctx.isPlaceholderMedia('Madonna'), false, 'Real artist is not placeholder');
assert.equal(ctx.hexToRgba('#7fe3ff', 0.47), 'rgba(127, 227, 255, 0.47)', 'hexToRgba formatting');

// BT metadata with real queue + placeholders + '+' encoding
vm.runInContext("state._prevBtConnected = false; state.btAutoPlay = true; window._btTransportLockUntil = 0;", ctx);
bridgeCalls.mediaKeys.length = 0;
bridgeCalls.activateSinkCount = 0;
mockBtStatus = {
  enabled: true,
  connected: true,
  phoneConnected: true,
  device: 'POCO F5 Pro',
  phoneBattery: 88,
  phoneSignal: 4
};
ctx.updateHardwareStatus();
// Must call activateBtAudioSink + sendMediaKeyEvent('play') WITHOUT double toggle pause!
assert.ok(bridgeCalls.activateSinkCount >= 1, 'Must call activateBtAudioSink on BT auto-play');
assert.deepEqual(bridgeCalls.mediaKeys, ['play'], 'Auto-play must send single explicit play without toggle');
assert.equal(getVar('state.playing'), true, 'Auto-play must leave state.playing = true');

// Clear transport lock to test explicit togglePlay -> 'pause', not 'toggle'
vm.runInContext("window._btTransportLockUntil = 0;", ctx);
ctx.togglePlay();
assert.equal(bridgeCalls.mediaKeys[bridgeCalls.mediaKeys.length - 1], 'pause', 'Pause must send explicit pause');
assert.equal(getVar('state.playing'), false);

// CoverFlow queue sync from real Android MediaController queue
ctx.window.onBtMusicMetadata(JSON.stringify({
  title: 'La+Isla+Bonita',
  artist: 'Not Provided',
  album: 'Not Provided',
  playing: true,
  durationSec: 244,
  positionSec: 40,
  supportsSeek: true,
  queue: [
    { title: 'Previous+Real+Song', artist: 'Madonna', active: false, offset: -1 },
    { title: 'La+Isla+Bonita', artist: 'Not Provided', active: true, offset: 0 },
    { title: 'Next+Queued+Track', artist: 'Aventura', active: false, offset: 1 }
  ]
}));
assert.equal(getVar('songs[0].title'), 'La Isla Bonita', 'Live title decoded');
assert.equal(getVar('songs[0].artist'), 'POCO F5 Pro', 'Placeholder artist falls back cleanly');
assert.equal(getVar('state.btQueue.length'), 3, 'Queue slice saved');
assert.ok(fakeDocument.getElementById('coverflow-stage').innerHTML.includes('Next Queued Track'), 'CoverFlow shows real next queued track instead of demo song');
assert.ok(!fakeDocument.getElementById('coverflow-stage').innerHTML.includes('Not Provided'), 'CoverFlow must never show raw Not Provided');

// Hardware bezel volume sync callback
ctx.window.onHardwareVolumeChanged(11);
assert.equal(getVar('state.vol'), 11, 'onHardwareVolumeChanged must update state.vol');

// App Drawer renders real PNG iconDataUri
ctx.renderAppsUI();
const appsHtml = fakeDocument.getElementById('os-apps-grid').innerHTML;
assert.ok(appsHtml.includes('data:image/png;base64,'), 'App drawer must render native iconDataUri');

// Settings RAM label must not print GB GB
ctx.updateMoreSystemReadouts();
const ramText = fakeDocument.getElementById('settings-ram-val').textContent;
assert.ok(!/GB\s*GB/i.test(ramText), 'settings-ram-val must not repeat GB twice: ' + ramText);

// Touch seekbar interaction (touchstart -> pointerdown dedup -> touchmove -> touchend)
const mockTouchEv = {
  type: 'touchstart',
  clientX: 300,
  touches: [{ clientX: 300 }],
  preventDefault() {},
  stopPropagation() {}
};
const seekEl = makeEl('seek');
ctx.startSeekAudio(mockTouchEv, seekEl);
// Second start from pointerdown on same tap must be ignored while seeking
ctx.startSeekAudio({ type: 'pointerdown', clientX: 300, stopPropagation() {} }, seekEl);
assert.equal(getVar('window._isSeekingAudio'), true, 'Seek drag must lock _isSeekingAudio');
(winListeners.touchmove || []).forEach(fn => fn({ type: 'touchmove', cancelable: true, touches: [{ clientX: 350 }], preventDefault() {} }));
(winListeners.touchend || []).forEach(fn => fn({ type: 'touchend' }));
assert.equal(getVar('window._isSeekingAudio'), false, 'Seek release must unlock _isSeekingAudio');
assert.equal(bridgeCalls.seeks.length, 1, 'Touch seekbar must invoke seekActiveMedia exactly once on release');
assert.ok(bridgeCalls.seeks[0] > 0, 'Seek position should match dragged fraction');

console.log('ALL CHROME 61 / REAL-HARDWARE REGRESSION TESTS PASSED!');

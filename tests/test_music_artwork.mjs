import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import vm from 'node:vm';

const htmlPath = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', 'joy_os_v1_production.html');
const html = fs.readFileSync(htmlPath, 'utf8');

// Extract all inline IDs from HTML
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
    setAttribute(k, v) { attrs[k] = String(v); },
    getAttribute(k) { return attrs[k] !== undefined ? attrs[k] : (k === 'src' ? this._src : null); },
    addEventListener() {},
    removeEventListener() {},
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

const localStorageMap = new Map();
let mockMusicFiles = [];
const twoLocalTracks = [
  {
    title: 'Local Track 1',
    artist: 'Artist A',
    album: 'Album A',
    durationSec: 200,
    path: '/sdcard/Music/track1.mp3',
    uri: 'file:///sdcard/Music/track1.mp3',
    source: 'internal',
    hasEmbeddedArt: true,
    coverDataUri: 'data:image/jpeg;base64,/9j/4AAQSkZJRg==',
    color1: '#ef4444',
    color2: '#f97316'
  },
  {
    title: 'Track Without Cover',
    artist: 'Artist B',
    album: 'USB Stick',
    durationSec: 185,
    path: '/storage/usb0/track2.mp3',
    uri: 'file:///storage/usb0/track2.mp3',
    source: 'usb',
    hasEmbeddedArt: false
  }
];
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
    getSystemPermissionsStatus: () => JSON.stringify({
      location: true, bluetooth: true, storage: true, writeSettings: true, installPackages: true, notificationListener: true
    }),
    getMusicFiles: () => JSON.stringify(mockMusicFiles),
    getBtMusicMetadata: () => '{}',
    loadPersistentJson: () => '',
    savePersistentJson: () => true,
    seekActiveMedia: (sec) => { fakeWindow._lastSeekSec = sec; return true; },
    sendMediaKeyEvent: (act) => { fakeWindow._lastMediaKey = act; },
    openNotificationListenerSettings: () => { fakeWindow._openedNotifSettings = true; return true; }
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

const timers = [];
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
  setTimeout: (fn) => { const id = timers.length + 1; timers.push(fn); return id; },
  clearTimeout: () => {},
  setInterval: () => 1,
  clearInterval: () => {},
  requestAnimationFrame: () => 1,
  fetch: () => Promise.reject(new Error('offline'))
};
sandbox.window.window = sandbox.window;
Object.assign(sandbox.window, sandbox);

const scriptMatches = [...html.matchAll(/<script>([\s\S]*?)<\/script>/g)];
const ctx = vm.createContext(sandbox);
for (const m of scriptMatches) {
  vm.runInContext(m[1], ctx);
}

// Helper to inspect top-level let/const/var inside VM lexical scope
const getVar = (expr) => vm.runInContext(expr, ctx);
const failures = [];
function assert(cond, msg) {
  if (!cond) failures.push(msg);
}

// 1. Check initial waiting state, 8 art themes, no pill & no theme name labels
const themes = getVar('musicArtThemes');
assert(Array.isArray(themes) && themes.length === 8, 'Expected 8 musicArtThemes');
assert(!html.includes('music-art-theme-btn'), 'Top-right theme pill should be removed');
let curSongs = getVar('songs');
assert(curSongs.length === 1 && curSongs[0].isWaitingPlaceholder === true, 'Initial state with 0 device tracks should show waiting placeholder');
assert(!decodeURIComponent(curSongs[0].cover).includes('<text'), 'Idle theme SVG cover should not render theme name text');
ctx.switchTab('music');
assert(elements.get('music-ambient-bg').style.opacity === '1', 'music-ambient-bg should be visible in music tab');

// 2. Check Coverflow with 1 waiting track: should NOT clone identical cover 5 times
const cfHtml1 = elements.get('coverflow-stage').innerHTML;
assert(cfHtml1.includes('selectMusicVisualTheme('), 'When songs.length === 1, lateral coverflow cards should trigger selectMusicVisualTheme');
assert(elements.get('home-cov-curr').src !== elements.get('home-cov-next').src, 'Home mini-coverflow side card should differ from center when 1 song');

// 3. Test cycling visual theme changes cover + background colors + persistence
const beforeC1 = elements.get('blob-primary').style.background;
ctx.cycleMusicVisualTheme();
const afterC1 = elements.get('blob-primary').style.background;
assert(beforeC1 !== afterC1, 'cycleMusicVisualTheme should change blob-primary color: ' + beforeC1 + ' vs ' + afterC1);
assert(localStorageMap.get('joyos_music_idle_theme') === '1', 'Idle theme index should persist to localStorage');

// 4. Test refreshMusicFromDevice loads real cover + varied fallback cover
mockMusicFiles = twoLocalTracks;
ctx.refreshMusicFromDevice();
curSongs = getVar('songs');
assert(curSongs.length === 2, 'Expected 2 tracks loaded from AndroidBridge.getMusicFiles');
assert(curSongs[0].hasRealCover === true && curSongs[0].color1 === '#ef4444', 'First MP3 should keep real coverDataUri & extracted color1');
assert(curSongs[1].hasRealCover === false && curSongs[1].cover.startsWith('data:image/svg+xml'), 'Second MP3 without embedded art should get varied SVG theme');
assert(elements.get('music-cover-blur-img').src === 'data:image/jpeg;base64,/9j/4AAQSkZJRg==', 'Background blur img should use real cover src');

// 5. Test live Bluetooth/MediaSession metadata with real cover + progress + paused state visibility
ctx.window.onBtMusicMetadata({
  title: 'Midnight City',
  artist: 'M83',
  album: 'Hurry Up, We\'re Dreaming',
  durationSec: 244,
  positionSec: 61,
  playing: false,
  coverDataUri: 'data:image/jpeg;base64,LIVEART123',
  color1: '#a855f7',
  color2: '#ec4899',
  sourceApp: 'com.spotify.music'
});
curSongs = getVar('songs');
assert(curSongs[0].title === 'Midnight City', 'Live track should be placed at songs[0]');
assert(elements.get('music-hero-title').textContent === 'Midnight City', 'Real paused song should still display title instead of Audio del Sistema');
assert(elements.get('blob-primary').style.background === '#a855f7', 'blob-primary should match live cover dominant color');
assert(elements.get('blob-secondary').style.background === '#ec4899', 'blob-secondary should match live cover secondary color');
assert(elements.get('music-cover-blur-img').src === 'data:image/jpeg;base64,LIVEART123', 'music-cover-blur-img should match live coverDataUri');
assert(Math.round(getVar('state.songProgressPct')) === 25, 'songProgressPct should sync from positionSec (61/244 = 25%)');
assert(themes.every(t => !t.label), 'Visual themes should not carry exposed label names');

// 6. Test live Bluetooth track WITHOUT cover -> varied non-flat cover & colors
ctx.window.onBtMusicMetadata({
  title: 'Canción Sin Carátula',
  artist: 'Artista BT',
  durationSec: 180,
  playing: true
});
curSongs = getVar('songs');
assert(curSongs[0].title === 'Canción Sin Carátula', 'Second live track should prepend cleanly');
assert(curSongs[0].hasRealCover === false && curSongs[0].cover.startsWith('data:image/svg+xml'), 'BT track without image should get stylized fallback cover');
assert(curSongs.length === 4, 'History should preserve recent live tracks plus local tracks (2 live + 2 local = 4)');

// 7. Test permissions readout includes MediaSession listener
const infoHw = getVar('ajData').find(c => c.id === 'info_hw');
const notifItem = infoHw && infoHw.it.find(x => x.l && x.l.includes('Lectura de Música'));
assert(notifItem && notifItem.v === 'Concedido', 'NotificationListener permission status should show Concedido when true');

if (failures.length > 0) {
  console.error('FAILURES:', failures);
  process.exit(1);
}
console.log('ALL MUSIC ARTWORK & BLUR TESTS PASSED (7/7 assertions)');

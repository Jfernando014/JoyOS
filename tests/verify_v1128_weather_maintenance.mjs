import fs from 'node:fs';
import vm from 'node:vm';
import assert from 'node:assert/strict';

const html = fs.readFileSync('joy_os_v1_production.html', 'utf8');
const assetHtml = fs.readFileSync('app/src/main/assets/www/index.html', 'utf8');
const bridgeKt = fs.readFileSync('app/src/main/java/com/joyos/launcher/bridge/AndroidBridge.kt', 'utf8');
const gradle = fs.readFileSync('app/build.gradle.kts', 'utf8');

// 1. Byte-identical HTML mirror & Gradle sanity
assert.equal(html, assetHtml, 'joy_os_v1_production.html and app/src/main/assets/www/index.html must be byte-identical');
const vcMatch = gradle.match(/versionCode\s*=\s*(\d+)/);
assert.ok(vcMatch && Number(vcMatch[1]) >= 40, 'versionCode must be >= 40');

// 2. Native GPS Weather Bridge invariants
assert.ok(bridgeKt.includes('fun getCachedWeatherJson(): String') && bridgeKt.includes('fun fetchWeatherAsync(jsLat: Double, jsLon: Double)'),
  'AndroidBridge must expose getCachedWeatherJson() and fetchWeatherAsync(jsLat, jsLon)');
assert.ok(bridgeKt.includes('api.open-meteo.com/v1/forecast') &&
  bridgeKt.includes('apparent_temperature,weather_code,is_day,precipitation_probability') &&
  bridgeKt.includes('joyos_weather_cache') &&
  bridgeKt.includes('window.onNativeWeatherUpdate'),
  'Native weather fetcher must pull real sky/feels-like/rain from Open-Meteo using native GPS and persist offline cache');
const rwIdx = html.indexOf('function refreshDynamicWeather(');
const rwSlice = rwIdx > 0 ? html.slice(rwIdx, rwIdx + 1800) : '';
assert.ok(rwSlice.length > 0 && !rwSlice.includes('navigator.geolocation.getCurrentPosition'),
  'refreshDynamicWeather must NOT depend on Chrome 61 navigator.geolocation');

// 3. UI & Chrome 61 scroll safety invariants
['top-weather-icon', 'top-weather-temp', 'top-weather-rain', 'ss-weather-icon', 'ss-weather-text'].forEach(id => {
  assert.ok(html.includes(`id="${id}"`), `Weather widget must include #${id}`);
});
['r5-sub-oil-km', 'r5-sub-belt-km', 'r5-sub-brakes-km', 'r5-sub-filter-km', 'r5-sub-tires-km',
  'r5-input-oil', 'r5-input-belt', 'r5-input-brakes', 'r5-input-filter', 'r5-input-tires'].forEach(id => {
  assert.ok(html.includes(`id="${id}"`), `Joy 1.4L Maintenance UI must include #${id}`);
});
assert.ok(html.includes('.r5-maint-scroll {\n      display: block;') || html.includes('.r5-maint-scroll {\r\n      display: block;'),
  '.r5-maint-scroll must use display: block for Chrome 61 anti-squish scrolling');
assert.ok(html.includes('.r5-edit-scroll {\n      display: block;') || html.includes('.r5-edit-scroll {\r\n      display: block;'),
  '.r5-edit-scroll must use display: block for Chrome 61 anti-squish scrolling');

// 4. Runtime JS VM verification
const scriptMatches = [...html.matchAll(/<script>([\s\S]*?)<\/script>/g)];
const mainJs = scriptMatches[scriptMatches.length - 1][1];
assert.ok(!mainJs.includes('?.') && !mainJs.includes('??'), 'Main JS must remain 100% Chrome 61 ES2017 compatible');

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
    style: { cssText: '', setProperty(k, v) { this[k] = v; }, removeProperty(k) { delete this[k]; } },
    dataset: {},
    attrs: {},
    textContent: '',
    innerHTML: '',
    value: '',
    disabled: false,
    checked: false,
    scrollTop: 0,
    children: [],
    setAttribute(k, v) { this.attrs[k] = String(v); },
    getAttribute(k) { return this.attrs[k] !== undefined ? this.attrs[k] : null; },
    removeAttribute(k) { delete this.attrs[k]; },
    addEventListener() {},
    removeEventListener() {},
    appendChild(c) { if (c && c.id) els.set(c.id, c); this.children.push(c); return c; },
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

const weatherFetchCalls = [];
const cachedBootWeather = JSON.stringify({
  ok: true, cached: true, tempC: 18, feelsLikeC: 17, weatherCode: 61, isDay: 1, rainProb: 70, lat: 2.4419, lon: -76.6063, updatedAt: Date.now() - 60000
});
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
  navigator: { userAgent: 'Mozilla/5.0 Chrome/61.0.3163.98 JoyOS/1.1.28', onLine: true, platform: 'Linux armv7l' },
  location: { href: 'file:///android_asset/www/index.html', search: '', reload() {} },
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
  Audio: function () { return { addEventListener() {}, pause() {}, play() { return Promise.resolve(); }, removeAttribute() {}, src: '', paused: true }; },
  Image: function () { return {}; },
  fetch: () => Promise.resolve({ ok: true, json: () => Promise.resolve({}) }),
  AndroidBridge: {
    getAppVersion: () => '1.1.28',
    getMasterVolume: () => 15,
    getCachedWeatherJson: () => cachedBootWeather,
    fetchWeatherAsync: (lat, lon) => { weatherFetchCalls.push({ lat, lon }); },
    savePersistentJson: (k, v) => { store.set('native:' + k, v); return true; },
    loadPersistentJson: (k) => store.get('native:' + k) || '',
    getBluetoothStatus: () => JSON.stringify({ enabled: true, connected: false }),
    getBluetoothBondedDevices: () => '[]',
    getProfileBluetoothMap: () => '{}',
    saveProfileBluetooth: () => true,
    getWifiStatus: () => JSON.stringify({ enabled: true, connected: true, ssid: 'Test', ip: '192.168.1.2' }),
    getHotspotStatus: () => JSON.stringify({ enabled: false }),
    getBatteryStatus: () => JSON.stringify({ voltage: '14.2', source: 'obd2' }),
    getCpuTemperature: () => 45,
    getSystemRamInfo: () => JSON.stringify({ usedGb: '0,9', totalGb: '2,0', availMb: 1100 }),
    getStorageStats: () => JSON.stringify({ mounted: true, freeGb: '25,6', totalGb: '32,0', usedPercent: 20 }),
    getSystemPermissionsStatus: () => JSON.stringify({ grantedCount: 7, totalCount: 7, isDefaultLauncher: true }),
    isNotificationListenerEnabled: () => true,
    getObdSetupStatus: () => JSON.stringify({ connected: false })
  }
};
sandbox.window = sandbox;
sandbox.self = sandbox;
sandbox.globalThis = sandbox;
vm.createContext(sandbox);
vm.runInContext(mainJs, sandbox);

// Test A: Boot loads cached weather immediately instead of staying stuck at hardcoded 22°C
assert.equal(makeEl('top-weather-temp').textContent, '18 °C', 'Boot must hydrate cached weather temp immediately');
assert.equal(makeEl('top-weather-rain').classList.contains('hidden'), false, 'Rain badge must show when cached rainProb >= 30%');
assert.ok(makeEl('top-weather-rain').textContent.includes('70%'), 'Rain badge must show cached rain percentage');

// Test B: Native GPS fix triggers fetchWeatherAsync with real coordinates
vm.runInContext('window.onGpsUpdate({ hasFix: true, lat: 2.4512, lon: -76.5988, speed: 0, bearing: 0, gpsTimeMs: Date.now() });', sandbox);
assert.ok(weatherFetchCalls.length >= 1, 'First native GPS fix must trigger AndroidBridge.fetchWeatherAsync');
assert.equal(Number(weatherFetchCalls[weatherFetchCalls.length - 1].lat.toFixed(4)), 2.4512);

// Test C: Storm live weather updates top bar icon/rain + screensaver text + offline cache
vm.runInContext("window.onNativeWeatherUpdate({ ok: true, cached: false, tempC: 19, feelsLikeC: 18, weatherCode: 95, isDay: 1, rainProb: 85, lat: 2.4512, lon: -76.5988, updatedAt: Date.now() });", sandbox);
assert.equal(makeEl('top-weather-temp').textContent, '19 °C');
assert.ok(makeEl('top-weather-icon').innerHTML.includes('polyline'), 'Storm WMO 95 must render lightning bolt SVG');
assert.ok(makeEl('top-weather-rain').textContent.includes('85%'), 'Top bar must show 85% rain badge');
assert.ok(makeEl('ss-weather-text').textContent.includes('Tormenta') && makeEl('ss-weather-text').textContent.includes('Sens. 18 °C') && makeEl('ss-weather-text').textContent.includes('85%'),
  'Screensaver must show real sky condition, feels-like temp, and rain probability');
assert.ok(store.has('joyos_v1_weather_cache'), 'Fresh weather snapshot must persist to localStorage cache');

// Test D: Clear sunny sky hides rain badge and switches icon to sun
vm.runInContext("window.onNativeWeatherUpdate({ ok: true, cached: false, tempC: 25, feelsLikeC: 26, weatherCode: 0, isDay: 1, rainProb: 10, lat: 2.4512, lon: -76.5988, updatedAt: Date.now() });", sandbox);
assert.ok(makeEl('top-weather-icon').innerHTML.includes('circle'), 'Clear WMO 0 daytime must render sun SVG');
assert.equal(makeEl('top-weather-rain').classList.contains('hidden'), true, 'Low rain probability (10%) on clear sky must hide rain badge');

// Test E: Joy 1.4L 5-item maintenance plan reset + automatic deduction from Trip Log (with sub-km carry!)
vm.runInContext(`
  resetMaintenanceItem('oil');
  resetMaintenanceItem('belt');
  resetMaintenanceItem('brakes');
  resetMaintenanceItem('filterPlugs');
  resetMaintenanceItem('tiresRot');
  r5State.maintCarryKm = 0;
  window._activeTrip = {
    startedAt: Date.now() - 900000,
    lastSampleTs: Date.now(),
    lastMovedAt: Date.now(),
    parkedSinceMs: 0,
    lastTripKm: 12.6,
    distanceKm: 12.6,
    maxSpeedKmh: 62,
    speedSum: 40,
    speedSamples: 1,
    maxCoolantC: 90,
    minVolt: 13.1,
    maxVolt: 14.2,
    consSum: 13.2,
    consSamples: 1,
    driver: 'JFer'
  };
  finalizeActiveTrip('engine_off', Date.now());
`, sandbox);
assert.equal(vm.runInContext('r5State.oilKmLeft', sandbox), 6988, 'Oil must auto-deduct 12 km from 7000 -> 6988');
assert.equal(vm.runInContext('r5State.beltKmLeft', sandbox), 49988, 'Timing belt must auto-deduct 12 km from 50000 -> 49988');
assert.equal(vm.runInContext('r5State.brakesKmLeft', sandbox), 24988, 'Brake pads must auto-deduct 12 km from 25000 -> 24988');
assert.equal(vm.runInContext('r5State.filterPlugsKmLeft', sandbox), 14988, 'Air filter/plugs must auto-deduct 12 km from 15000 -> 14988');
assert.equal(vm.runInContext('r5State.tiresRotKmLeft', sandbox), 9988, 'Tire rotation must auto-deduct 12 km from 10000 -> 9988');
assert.equal(vm.runInContext('r5State.maintCarryKm', sandbox), 0.6, 'Sub-km remainder 0.6 km must be carried cleanly');

// Second short 0.7 km trip -> 0.6 + 0.7 = 1.3 km -> deducts 1 km more, carry 0.3
vm.runInContext(`
  window._activeTrip = {
    startedAt: Date.now() - 120000,
    lastSampleTs: Date.now(),
    lastMovedAt: Date.now(),
    parkedSinceMs: 0,
    lastTripKm: 0.7,
    distanceKm: 0.7,
    maxSpeedKmh: 35,
    speedSum: 25,
    speedSamples: 1,
    maxCoolantC: 88,
    minVolt: 13.0,
    maxVolt: 14.1,
    consSum: 12.8,
    consSamples: 1,
    driver: 'JFer'
  };
  finalizeActiveTrip('parked_timeout', Date.now());
`, sandbox);
assert.equal(vm.runInContext('r5State.oilKmLeft', sandbox), 6987, 'Sub-km carry must trigger exact 1 km deduction on subsequent short trip');
assert.equal(vm.runInContext('r5State.beltKmLeft', sandbox), 49987);

// Test F: Daily discreet visual startup alert fires ONCE per day when SOAT <= 15d or Maintenance <= 500 km
vm.runInContext(`
  localStorage.removeItem('joyos_last_maint_alert_day');
  notifQueue.length = 0;
  r5State.soatDays = 12;
  r5State.rtmDays = 90;
  setMaintItemKm('belt', 380);
  recomputeR5LegalStatus();
`, sandbox);
assert.equal(vm.runInContext('r5State.maintAlert', sandbox), true, 'belt at 380 km must set maintAlert = true');
const firstRun = vm.runInContext('checkDailyLegalAndMaintenanceAlert(false);', sandbox);
assert.equal(firstRun, true, 'First daily check with due SOAT/belt must emit notification');
const dailyNotif = vm.runInContext("notifQueue.find(function(n){ return n && n.dedupKey === 'joy_daily_maint_reminder'; })", sandbox);
assert.ok(dailyNotif && dailyNotif.tag.includes('SOAT (12 días)') && dailyNotif.tag.includes('Correa de distribución (380 km)'),
  'Daily reminder must summarize due SOAT and timing belt clearly');
const secondRunSameDay = vm.runInContext('checkDailyLegalAndMaintenanceAlert(false);', sandbox);
assert.equal(secondRunSameDay, false, 'Second check on the same calendar day must be suppressed (max 1 alert/day)');

console.log('ALL v1.1.28 NATIVE GPS WEATHER & JOY 1.4L MAINTENANCE PLAN CHECKS PASSED!');

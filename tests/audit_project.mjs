import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const html = fs.readFileSync(root + '/joy_os_v1_production.html', 'utf8');
const assetHtml = fs.readFileSync(root + '/app/src/main/assets/www/index.html', 'utf8');
const bridge = fs.readFileSync(root + '/app/src/main/java/com/joyos/launcher/bridge/AndroidBridge.kt', 'utf8');
const mainKt = fs.readFileSync(root + '/app/src/main/java/com/joyos/launcher/MainActivity.kt', 'utf8');
const gradle = fs.readFileSync(root + '/app/build.gradle.kts', 'utf8');

console.log('1. HTML <-> asset byte match:', html === assetHtml);
const gradleVer = (gradle.match(/versionName\s*=\s*"([^"]+)"/) || [])[1];
const htmlVer = (html.match(/const JOYOS_VERSION\s*=\s*'([^']+)'/) || [])[1];
console.log('2. Versions -> gradle:', gradleVer, '| HTML JOYOS_VERSION:', htmlVer);

// 3. Bridge JS -> Kotlin
const ktMethods = new Set([...bridge.matchAll(/@JavascriptInterface[\s\S]*?(?:override\s+)?fun\s+([A-Za-z0-9_]+)\s*\(/g)].map(m => m[1]));
const jsCalls = new Set([...html.matchAll(/AndroidBridge\.([A-Za-z0-9_]+)\s*\(/g)].map(m => m[1]));
const jsAllRefs = new Set([...html.matchAll(/AndroidBridge\.([A-Za-z0-9_]+)\b/g)].map(m => m[1]));
console.log('3. JS calls missing @JavascriptInterface:', [...jsCalls].filter(c => !ktMethods.has(c)));
console.log('4. JS property refs missing @JavascriptInterface:', [...jsAllRefs].filter(c => !ktMethods.has(c)));

// 4. Kotlin -> JS callbacks
const ktToJs = new Set();
for (const src of [bridge, mainKt]) {
  for (const m of src.matchAll(/window\.([A-Za-z0-9_]+)\s*\(/g)) ktToJs.add(m[1]);
  for (const m of src.matchAll(/typeof\s+([A-Za-z0-9_]+)\s*===\s*'function'/g)) ktToJs.add(m[1]);
}
const missingInJs = [];
for (const fn of ktToJs) {
  const re = new RegExp(`(?:function\\s+${fn}\\b|window\\.${fn}\\s*=)`);
  if (!re.test(html)) missingInJs.push(fn);
}
console.log('5. Kotlin -> JS callbacks missing definition in HTML:', missingInJs);

// 5. HTML inline handlers -> global JS function check
const bodyOnly = html.replace(/<script>[\s\S]*?<\/script>/g, '');
const scripts = [...html.matchAll(/<script>([\s\S]*?)<\/script>/g)].map(m => m[1]).join('\n');
const inlineFns = new Set();
for (const m of bodyOnly.matchAll(/\son(?:click|change|input|pointerdown|pointerup|pointerleave|pointercancel|mousedown|mouseup|mouseleave|touchstart|touchend|contextmenu|error)=["']([^"']+)["']/gi)) {
  const snippet = m[1];
  for (const call of snippet.matchAll(/([A-Za-z_$][A-Za-z0-9_$]*)\s*\(/g)) {
    const name = call[1];
    if (!['if', 'typeof', 'return', 'event', 'Number', 'String', 'Boolean', 'parseInt', 'parseFloat', 'alert', 'confirm', 'setTimeout', 'Date', 'Math', 'encodeURIComponent'].includes(name) && !snippet.includes('.' + name + '(')) {
      inlineFns.add(name);
    }
  }
}
const missingInline = [];
for (const fn of inlineFns) {
  const re = new RegExp(`(?:function\\s+${fn}\\b|(?:var|let|const)\\s+${fn}\\s*=|window\\.${fn}\\s*=)`);
  if (!re.test(scripts)) missingInline.push(fn);
}
console.log('6. Inline HTML onclick/event calls missing in <script>:', missingInline);

// 6. Check ES2017 / Chromium ~66+ compatibility (Android 8.1 WebView)
const stripped = scripts
  .replace(/\/\*[\s\S]*?\*\//g, '')
  .replace(/\/\/[^\n]*/g, '')
  .replace(/'(?:\\.|[^'\\])*'|"(?:\\.|[^"\\])*"|`(?:\\.|[^`\\])*`/g, '""');
const checks = [
  ['optional chaining ?.', /\?\./g],
  ['nullish coalescing ??', /\?\?/g],
  ['String.replaceAll', /\.replaceAll\s*\(/g],
  ['Array.at', /\.at\s*\(/g],
  ['Array.flat(', /\.flat\s*\(/g],
  ['String.matchAll', /\.matchAll\s*\(/g],
  ['Object.hasOwn', /Object\.hasOwn\s*\(/g],
  ['Object.fromEntries', /Object\.fromEntries\s*\(/g],
  ['structuredClone', /\bstructuredClone\s*\(/g],
  ['Promise.allSettled', /Promise\.allSettled\s*\(/g],
];
for (const [label, re] of checks) {
  const hits = stripped.match(re) || [];
  if (hits.length > 0) console.log('7. WebView ES2017/API hazard ->', label, 'hits:', hits.length);
}
console.log('7. WebView JS scan done.');

// 7. Local asset links check inside app/src/main/assets/www/
const assetRefs = [...html.matchAll(/(?:src|href)=["']([^"'#]+)["']/gi)]
  .map(m => m[1])
  .filter(u => !u.startsWith('http') && !u.startsWith('data:') && !u.startsWith('javascript:') && !u.startsWith('mailto:') && u !== '');
const missingAssets = assetRefs.filter(u => !fs.existsSync(root + '/app/src/main/assets/www/' + u));
console.log('8. Local assets referenced in HTML:', assetRefs);
console.log('8b. Missing local assets in www/:', missingAssets);

// 8. Check unused @JavascriptInterface methods (informational)
console.log('9. Unused @JavascriptInterface methods (info):', [...ktMethods].filter(m => !jsAllRefs.has(m)));

// 9. Check Tailwind/CSS classes across HTML & JS template literals against precompiled <style> blocks
const styleBlocks = [...html.matchAll(/<style[^>]*>([\s\S]*?)<\/style>/g)].map(m => m[1]).join('\n');
const classMatches = new Set();
const bodyHtml = html.split('<script>')[0];
for (const m of bodyHtml.matchAll(/\bclass="([^"]+)"/g)) {
  for (const c of m[1].trim().split(/\s+/)) {
    if (c && !c.includes('${')) classMatches.add(c);
  }
}
for (const m of html.matchAll(/(?:bg-emerald|bg-rose|bg-sky|bg-amber|border-emerald|border-rose|border-sky|border-amber|text-emerald|text-rose|text-sky|text-amber|min-w-\[|max-w-\[|tracking-widest|animate-pulse|flex-wrap|border-0|outline-none)[A-Za-z0-9_\/\[\]\-\.:\(\)]*/g)) {
  classMatches.add(m[0]);
}
const missingCss = [];
for (const c of classMatches) {
  const twEsc = c.replace(/([\/\[\]:\.%()])/g, '\\$1');
  if (!styleBlocks.includes('.' + twEsc) && !styleBlocks.includes('.' + c)) {
    missingCss.push(c);
  }
}
console.log('10. CSS classes not found in <style> blocks:', missingCss);

// 11. Scan ALL class strings inside <script> too (excluding dynamic ${} expressions)
const jsClassMatches = new Set();
for (const m of scripts.matchAll(/(?:\bclass=|className\s*=\s*['"`])([^'"`]+)/g)) {
  const cleaned = m[1].replace(/\$\{[^}]+\}/g, ' ');
  for (const c of cleaned.trim().split(/\s+/)) {
    if (c && !c.includes('$') && !c.includes('+') && !c.includes('{') && /^[a-z0-9!\-:\/\[\]\.#()%_]+$/i.test(c)) {
      jsClassMatches.add(c);
    }
  }
}
const missingJsCss = [];
for (const c of jsClassMatches) {
  const twEsc = c.replace(/([\/\[\]:\.%()])/g, '\\$1');
  if (!styleBlocks.includes('.' + twEsc) && !styleBlocks.includes('.' + c)) {
    missingJsCss.push(c);
  }
}
console.log('11. JS template CSS classes not found in <style> blocks:', missingJsCss);

import fs from 'fs';

const html = fs.readFileSync('joy_os_v1_production.html', 'utf8');
const s0Idx = html.indexOf('<style id="tailwind-precompiled">');
const s0End = html.indexOf('</style>', s0Idx);
const s1Idx = html.indexOf('<style>', s0End);
const s1End = html.indexOf('</style>', s1Idx);
const s0 = html.slice(s0Idx, s0End);
const s1 = html.slice(s1Idx, s1End);

for (const [name, s] of [['Style0', s0], ['Style1', s1]]) {
  const checks = {
    atLayer: /@layer/g,
    isFn: /:is\(/g,
    whereFn: /:where\(/g,
    hasFn: /:has\(/g,
    rgbSlash: /rgb\([^)]*\/[^)]*\)/g,
    hslSlash: /hsl\([^)]*\/[^)]*\)/g,
    insetProp: /\binset(?:-(?:inline|block))?:/g,
    placeItems: /place-(?:items|content|self):/g,
    clampFn: /clamp\(/g,
    minMaxFn: /[:\s,](?:min|max)\(/g,
    aspectRatio: /aspect-ratio:/g,
    indivTransform: /(?:^|[;{]\s*)(?:translate|scale|rotate)\s*:/gm,
    dvh: /\d+(?:dvh|svh|lvh)/g,
    focusVisible: /:focus-visible/g,
    gridGapMissing: /display:\s*grid[^}]*\bgap:/g,
    flexGapMissing: /display:\s*flex[^}]*\bgap:/g,
    overscroll: /overscroll-behavior/g,
  };
  const out = {};
  for (const [k, r] of Object.entries(checks)) {
    const m = s.match(r);
    out[k] = m ? m.length : 0;
  }
  console.log(name, JSON.stringify(out, null, 2));
}

// Also check HTML/JS for hex8 (#RRGGBBAA), ?. or ?? outside comments, flatMap, etc.
const bodyStart = html.indexOf('<body>');
const scriptStart = html.lastIndexOf('<script>');
const js = html.slice(scriptStart, html.indexOf('</script>', scriptStart));
console.log('JS ?.:', (js.match(/\?\.[a-zA-Z_$]/g) || []).length);
console.log('JS ??:', (js.match(/\?\?/g) || []).length);
console.log('JS hex8 literal (#XXXXXXXX):', (js.match(/#[0-9a-fA-F]{8}\b/g) || []).length);
console.log('JS template hex8 (${...}XX):', (js.match(/\$\{[^}]+\}[0-9a-fA-F]{2}\b/g) || []).length);

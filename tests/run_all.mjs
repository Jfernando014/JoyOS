import { spawnSync } from 'node:child_process';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const testsDir = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(testsDir, '..');

const CANONICAL_SUITES = [
  'audit_css_61.mjs',
  'audit_project.mjs',
  'test_connectivity_calls.mjs',
  'test_music_artwork.mjs',
  'verify_chrome61_regressions.mjs',
  'verify_v114_fixes.mjs',
  'verify_v115_fixes.mjs',
  'verify_v116_optimizations.mjs',
  'verify_v117_fixes.mjs',
  'verify_v118_obd_scanner.mjs',
  'verify_v119_cockpit_nav_perf.mjs',
  'verify_v1110_stability.mjs',
  'verify_v1111_bt_recovery_ui.mjs',
  'verify_v1112_music_menu.mjs',
  'verify_v1113_radio_rea.mjs',
  'verify_v1114_hcn_radio.mjs',
  'verify_v1115_zoom_radio_menu.mjs',
  'verify_v1116_obd_checkup_audio.mjs',
  'verify_v1117_stability_hardening.mjs',
  'verify_v1118_perf_voltage_guard.mjs',
  'verify_v1119_trip_swc_boot.mjs',
  'verify_v1120_pico_schedule.mjs',
  'verify_v1121_colombia_holidays.mjs',
  'verify_v1122_rvc_audio_shield.mjs',
  'verify_v1124_map_gpu_turbo.mjs',
  'verify_v1125_checkup_layout_recent_routes.mjs',
  'verify_v1127_nearby_search_voice.mjs',
  'verify_v1128_weather_maintenance.mjs',
];

let passed = 0;
const failed = [];

for (const suite of CANONICAL_SUITES) {
  const fullPath = path.join(testsDir, suite);
  const res = spawnSync(process.execPath, [fullPath], {
    cwd: repoRoot,
    encoding: 'utf8',
  });
  const ok = res.status === 0;
  if (ok) {
    passed++;
    console.log(`[PASS] ${suite}`);
  } else {
    failed.push(suite);
    console.error(`[FAIL] ${suite} (exit ${res.status})`);
    if (res.stdout) console.error(res.stdout.trim());
    if (res.stderr) console.error(res.stderr.trim());
  }
}

console.log(`\n=== JoyOS Verification Summary: ${passed}/${CANONICAL_SUITES.length} PASS ===`);
if (failed.length > 0) {
  console.error('Failed suites:', failed.join(', '));
  process.exit(1);
}

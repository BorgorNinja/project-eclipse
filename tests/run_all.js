/* Project Eclipse — run every Node test suite (core-dependent modules load the real core.js). */
'use strict';
const { spawnSync } = require('child_process');
const path = require('path');
const suites = ['physics.test.js', 'sim.test.js', 'rig.test.js', 'platformer.test.js', 'cloth.test.js', 'expression.test.js', 'viewmodel.test.js', 'model.test.js', 'perf.test.js', 'scripting.test.js', 'network.test.js', 'combat.test.js', 'templates.test.js', 'glmath.test.js', 'validate.test.js'];
let failed = 0;
for (const s of suites) {
  const file = path.join(__dirname, s);
  console.log('\n=== ' + s + ' ===');
  const r = spawnSync(process.execPath, [file], { stdio: 'inherit' });
  if (r.status !== 0) { failed++; console.log('FAILED: ' + s); }
}
console.log('\n' + (failed ? failed + ' suite(s) FAILED' : 'ALL SUITES PASSED (' + suites.length + ')'));
process.exit(failed ? 1 : 0);

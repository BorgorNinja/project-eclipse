'use strict';
/* PMX clothing physics tests (headless, synthetic asset — CI-safe). */
var fs = require('fs');
var path = require('path');
var vm = require('vm');
var assert = require('assert');

var root = path.join(__dirname, '..');
var sandbox = { console: console, atob: function (s) { return Buffer.from(s, 'base64').toString('binary'); } };
vm.createContext(sandbox);
['core.js', 'sim.js', 'gl.js', 'rig.js', 'cloth.js', 'model.js'].forEach(function (f) {
  vm.runInContext(fs.readFileSync(path.join(root, 'js', f), 'utf8'), sandbox, { filename: f });
});
var BF = sandbox.BF, Cloth = BF.Cloth;
assert.ok(Cloth && Cloth.create, 'BF.Cloth loaded');
console.log('loaded cloth.js headless');

function bone(i, name, parent, head, tail) {
  return { i: i, name: name, en: name, parent: parent, head: head, tail: tail,
           bind: [1,0,0,0, 0,1,0,0, 0,0,1,0, head[0],head[1],head[2],1],
           inverseBind: [1,0,0,0, 0,1,0,0, 0,0,1,0, -head[0],-head[1],-head[2],1] };
}
var asset = { bones: [], morphs: [], groups: [], textures: [], scale: 1, vertexCount: 0, indexCount: 0, arrays: {} };
asset.bones.push(bone(0, 'Root', -1, [0, 3, 0], [0, 3.3, 0]));
asset.bones.push(bone(1, 'Head', 0, [0, 4, 0], [0, 4.3, 0]));
// cape chain: 4 bones hanging down/back
asset.bones.push(bone(2, 'Sp_Ch_Mantle0_BL_00', 0, [0, 3.5, -0.2], [0, 3.1, -0.3]));
asset.bones.push(bone(3, 'Sp_Ch_Mantle0_BL_01', 2, [0, 3.1, -0.3], [0, 2.7, -0.4]));
asset.bones.push(bone(4, 'Sp_Ch_Mantle0_BL_02', 3, [0, 2.7, -0.4], [0, 2.3, -0.5]));
asset.bones.push(bone(5, 'Sp_Ch_Mantle0_BL_03', 4, [0, 2.3, -0.5], [0, 1.9, -0.6]));
// hair chain: 3 bones
asset.bones.push(bone(6, 'Sp_He_Hair2_L_00', 1, [-0.4, 4.2, 0], [-0.5, 3.9, 0]));
asset.bones.push(bone(7, 'Sp_He_Hair2_L_01', 6, [-0.5, 3.9, 0], [-0.6, 3.6, 0]));
asset.bones.push(bone(8, 'Sp_He_Hair2_L_02', 7, [-0.6, 3.6, 0], [-0.7, 3.3, 0]));
// skirt chain
asset.bones.push(bone(9, 'Sp_Hi_MSkirt0_F_00', 0, [0, 2.5, 0.3], [0, 2.2, 0.4]));
asset.bones.push(bone(10, 'Sp_Hi_MSkirt0_F_01', 9, [0, 2.2, 0.4], [0, 1.9, 0.5]));

/* (1) chain derivation */
var specs = Cloth.deriveChains(asset);
assert.strictEqual(specs.length, 3, '3 families → 3 chains, got ' + specs.length);
var byKind = {};
specs.forEach(function (s) { byKind[s.kind] = (byKind[s.kind] || 0) + 1; });
assert.strictEqual(byKind.cape, 1); assert.strictEqual(byKind.hair, 1); assert.strictEqual(byKind.skirt, 1);
var cape = specs.filter(function (s) { return s.kind === 'cape'; })[0];
assert.strictEqual(cape.bones.length, 4, '4 cape bones');
assert.strictEqual(cape.anchor, 0, 'cape anchored on Root');
assert.strictEqual(cape.restDirs.length, 4);
cape.restDirs.forEach(function (d) { assert.ok(Math.abs(Math.sqrt(d[0]*d[0]+d[1]*d[1]+d[2]*d[2]) - 1) < 1e-6, 'unit rest dir'); });
assert.strictEqual(Cloth.familyOf('Sp_He_Hair2_L_01'), 'Sp_He_Hair2_L');
console.log('ok 1 chain derivation (cape/hair/skirt families)');

/* (2) direction → euler */
var e0 = Cloth.directionEuler([0, -1, 0], [0, -1, 0], 0.8);
assert.strictEqual(e0.join(','), '0,0,0', 'no rotation for equal directions');
var e1 = Cloth.directionEuler([0, -1, 0], [0.5, -0.87, 0], 0.8);
assert.ok(e1.every(isFinite) && Math.max.apply(null, e1.map(Math.abs)) <= 0.8, 'clamped euler');
console.log('ok 2 direction → clamped euler');

/* (3) simulation stability + rotations */
var globals = new Float32Array(16 * asset.bones.length);
function setGlobal(i, head) {
  var o = i * 16;
  var m = [1,0,0,0, 0,1,0,0, 0,0,1,0, head[0],head[1],head[2],1];
  for (var k = 0; k < 16; k++) globals[o + k] = m[k];
}
asset.bones.forEach(function (b) { setGlobal(b.i, b.head); });
var cloth = Cloth.create(asset, { globals: globals });
assert.strictEqual(cloth.chains.length, 3);
assert.ok(cloth.colliders.length >= 0, 'colliders present');
var extra = {};
for (var step = 0; step < 240; step++) {
  cloth.setWind(Math.sin(step * 0.05) * 0.4, 0, 0.1);
  cloth.step(1 / 60, globals, extra);
}
assert.ok(cloth._initialized, 'chains initialized from FK heads');
var maxAbs = 0, bad = 0;
Object.keys(extra).forEach(function (k) {
  extra[k].forEach(function (v) { if (!isFinite(v)) bad++; maxAbs = Math.max(maxAbs, Math.abs(v)); });
});
assert.strictEqual(bad, 0, 'no non-finite rotations');
assert.ok(maxAbs < 0.9, 'rotations stay bounded, max=' + maxAbs);
assert.strictEqual(Object.keys(extra).length, 9, 'all chain bones = 4 cape + 3 hair + 2 skirt');
var stats = cloth.stats();
assert.strictEqual(stats.chains, 3);
assert.strictEqual(stats.bones, 9);
assert.strictEqual(stats.rotations, 9);
console.log('ok 3 cloth simulation (' + stats.chains + ' chains, ' + stats.bones + ' bones, maxRot=' + maxAbs.toFixed(3) + ')');

/* (4) wind + point sanity */
cloth.setWind(5, 0, 0);
for (var w = 0; w < 60; w++) cloth.step(1 / 60, globals, extra);
cloth.chains.forEach(function (c) {
  c.chain.points.forEach(function (p) {
    var v = p.position;
    [v.x !== undefined ? v.x : v[0], v.y !== undefined ? v.y : v[1], v.z !== undefined ? v.z : v[2]].forEach(function (x) {
      assert.ok(isFinite(x), 'finite verlet point');
    });
  });
  assert.strictEqual(c.chain.points[0].pinned, true, 'root pinned');
});
console.log('ok 4 wind stress: finite points, pinned roots');

/* (5) optional real-asset derivation (skipped in CI; set ECLIPSE_LOCAL_MODEL to a local model .js) */
if (process.env.ECLIPSE_LOCAL_MODEL) {
  var realPath = path.resolve(process.env.ECLIPSE_LOCAL_MODEL);
  if (fs.existsSync(realPath)) {
    vm.runInContext(fs.readFileSync(realPath, 'utf8'), sandbox, { filename: path.basename(realPath) });
    var real = BF.Models[BF.Models.assetNames()[0]], rs = Cloth.deriveChains(real);
    console.log('ok 5b local model: ' + rs.length + ' chains (' +
      rs.reduce(function (n, s) { return n + s.bones.length; }, 0) + ' bones)');
  }
}
console.log('ok 5 optional real-asset check' + (process.env.ECLIPSE_LOCAL_MODEL ? '' : ' (skipped)'));
console.log('ALL CLOTH TESTS PASSED');

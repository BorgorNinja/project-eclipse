'use strict';
/* BloxIt skinned-model tests: synthetic PMX importer round-trip, asset
   decoding/expansion, identity-pose skin maths and bone-name mapping.
   CI-safe: never reads a real character model unless ECLIPSE_LOCAL_PMX is set. */
var fs = require('fs');
var path = require('path');
var vm = require('vm');
var cp = require('child_process');
var os = require('os');
var assert = require('assert');

var root = path.join(__dirname, '..');
var sandbox = {
  console: console,
  atob: function (s) { return Buffer.from(s, 'base64').toString('binary'); }
};
vm.createContext(sandbox);
['core.js', 'sim.js', 'gl.js', 'rig.js', 'model.js'].forEach(function (f) {
  vm.runInContext(fs.readFileSync(path.join(root, 'js', f), 'utf8'), sandbox, { filename: f });
});
var BF = sandbox.BF, Models = BF.Models, Rig = BF.Rig, GLM = BF.GLMath;
assert.ok(Models && Models.instantiate, 'BF.Models loaded');
assert.ok(GLM && GLM.fromTRS, 'BF.GLMath loaded');
console.log('loaded model.js headless (core + sim + gl + rig)');

/* ---------------------------------------------- synthetic PMX builder */
function textUTF16(s) {
  var b = Buffer.from(s, 'utf16le'), h = Buffer.alloc(4);
  h.writeInt32LE(b.length, 0);
  return Buffer.concat([h, b]);
}
function f32(a) { var b = Buffer.alloc(4 * a.length); a.forEach(function (v, i) { b.writeFloatLE(v, i * 4); }); return b; }
function i32(v) { var b = Buffer.alloc(4); b.writeInt32LE(v, 0); return b; }
function buildPMX() {
  var parts = [];
  parts.push(Buffer.from('PMX ', 'ascii'));
  parts.push(f32([2.0]));
  parts.push(Buffer.from([8, 0, 0, 2, 1, 1, 2, 1, 1])); // globalsCount + globals
  parts.push(textUTF16('Test'), textUTF16('Test'), textUTF16('synthetic'), textUTF16('synthetic'));
  // 3 vertices (a triangle): 2× BDEF1 with bone 0, 1× BDEF2 bones 0,1
  parts.push(i32(3));
  function vert(p, n, uv2, type, bones, weights, edge) {
    var v = [];
    v.push(f32(p), f32(n), f32(uv2), Buffer.from([type]));
    bones.forEach(function (b) { var x = Buffer.alloc(2); x.writeInt16LE(b, 0); v.push(x); });
    if (type === 1) v.push(f32([weights[0]]));
    v.push(f32([edge]));
    return Buffer.concat(v);
  }
  parts.push(vert([0, 0, 0], [0, 1, 0], [0, 1], 0, [0], [1], 1));
  parts.push(vert([1, 0, 0], [0, 1, 0], [1, 1], 0, [0], [1], 1));
  parts.push(vert([0, 2, 0], [0, 1, 0], [0, 0], 1, [0, 1], [0.6, 0.4], 1));
  parts.push(i32(3)); // surface count
  var idx = Buffer.alloc(6); idx.writeUInt16LE(0, 0); idx.writeUInt16LE(1, 2); idx.writeUInt16LE(2, 4);
  parts.push(idx);
  parts.push(i32(0)); // textures
  parts.push(i32(1)); // materials
  parts.push(textUTF16('Body'), textUTF16('Body'));
  parts.push(f32([1, 1, 1, 1]), f32([0, 0, 0]), f32([5]), f32([1, 1, 1]));
  parts.push(Buffer.from([0x1f])); // flags
  parts.push(f32([0, 0, 0, 1]), f32([1]));
  parts.push(Buffer.from([0xff, 0xff, 0, 0, 0xff])); // tex -1, env -1, envBlend 0, toonRef 0, toon -1
  parts.push(textUTF16(''), i32(3));
  // 2 bones: root (head 0,1,0) and child (head 0,2,0)
  parts.push(i32(2));
  parts.push(textUTF16('Root'), textUTF16('Root'), f32([0, 1, 0]));
  var pi = Buffer.alloc(2); pi.writeInt16LE(-1, 0); parts.push(pi, i32(0), Buffer.from([0x02, 0x00]), f32([0, 1, 0]));
  parts.push(textUTF16('Head'), textUTF16('Head'), f32([0, 2, 0]));
  pi = Buffer.alloc(2); pi.writeInt16LE(0, 0); parts.push(pi, i32(0), Buffer.from([0x02, 0x00]), f32([0, 1, 0]));
  parts.push(i32(0)); // morphs
  parts.push(i32(0)); // frames
  parts.push(i32(0)); // rigid bodies
  parts.push(i32(0)); // joints
  return Buffer.concat(parts);
}

/* (1) importer round-trip on the synthetic PMX */
var tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'bloxit-model-test-'));
var pmxPath = path.join(tmpDir, 'test.pmx'), outPath = path.join(tmpDir, 'test-model.js');
fs.writeFileSync(pmxPath, buildPMX());
var r = cp.spawnSync(process.execPath,
  [path.join(root, 'scripts', 'import-model.js'), '--pmx', pmxPath, '--out', outPath, '--name', 'Test'],
  { encoding: 'utf8' });
assert.strictEqual(r.status, 0, 'importer succeeded: ' + (r.stderr || r.stdout));
assert.ok(/parsed to exact EOF/.test(r.stdout), 'importer consumed the whole file');
assert.ok(fs.existsSync(outPath), 'asset emitted');
vm.runInContext(fs.readFileSync(outPath, 'utf8'), sandbox, { filename: 'test-model.js' });
var asset = BF.Models.Test;
assert.ok(asset && asset.format === 'bloxit-model-1', 'asset assigned');
assert.strictEqual(asset.vertexCount, 3, '3 vertices');
assert.strictEqual(asset.indexCount, 3, '3 indices');
assert.strictEqual(asset.groups.length, 1, '1 material group');
assert.strictEqual(asset.groups[0].count, 3, 'group covers all faces');
assert.strictEqual(asset.bones.length, 2, '2 bones');
assert.ok(Math.abs(asset.scale - 5 / 2) < 1e-5, 'scale = height/2');
assert.ok(/NOT REDISTRIBUTABLE|LOCAL PLAYTEST/.test(asset.license), 'license warning present');
assert.ok(asset.groups[0].chunks.length >= 1, 'palette chunks emitted');
console.log('ok 1 synthetic PMX importer round-trip (exact EOF, counts, scale)');

/* (2) instantiate + expand */
var mesh = Models.instantiate(asset);
assert.ok(mesh, 'instantiate ok');
assert.strictEqual(mesh.pos.length, 9, 'pos decoded');
assert.strictEqual(mesh.norm.length, 9, 'norm decoded');
assert.strictEqual(mesh.uv.length, 6, 'uv decoded');
assert.strictEqual(mesh.idx.length, 3, 'idx decoded');
assert.strictEqual(mesh.boneIdx.length, 12, 'boneIdx decoded');
assert.strictEqual(mesh.weight.length, 12, 'weight decoded');
assert.strictEqual(mesh.idx[2], 2, 'index value');
var soup = Models.expand(mesh);
assert.strictEqual(soup.count, 3, 'expanded soup count');
assert.strictEqual(soup.pos.length, 9, 'expanded pos');
assert.strictEqual(Math.round(soup.pos[3 * 2 + 1]), Math.round(mesh.pos[2 * 3 + 1]), 'expansion maps vertex 2');
console.log('ok 2 instantiate/expand (base64 arrays → triangle soup)');

/* (3) identity-pose skin matrices + CPU skinning */
var mapping = Models.boneMapping(Rig.placeholder(), asset);
assert.ok(mapping && mapping.canonToIndex, 'bone mapping returns map');
var mats = Models.computeSkinMats(GLM, asset, mapping, {}, null);
assert.strictEqual(mats.length, 32, '2 bones × 16 floats');
for (var i = 0; i < 2; i++) {
  for (var k = 0; k < 16; k++) {
    var expected = k % 5 === 0 ? 1 : 0; // identity matrix diagonal 0,5,10,15
    assert.ok(Math.abs(mats[i * 16 + k] - expected) < 1e-5,
      'identity skin matrix bone ' + i + ' element ' + k + ' = ' + mats[i * 16 + k]);
  }
}
var outP = new Float32Array(soup.count * 3), outN = new Float32Array(soup.count * 3);
Models.cpuSkin(soup, mats, outP, outN);
for (var j = 0; j < soup.pos.length; j++)
  assert.ok(Math.abs(outP[j] - soup.pos[j]) < 1e-5, 'identity skin preserves position ' + j);
for (j = 0; j < soup.norm.length; j++)
  assert.ok(Math.abs(outN[j] - soup.norm[j]) < 1e-5, 'identity skin preserves normal ' + j);
console.log('ok 3 FK/LBS maths (identity pose → unchanged mesh)');

/* (4) bone mapping + optional local-file parse (never in CI) */
var rig = Rig.placeholder();
var fakeAsset = { bones: [
  { i: 0, name: 'センター', en: 'Center' },
  { i: 1, name: '上半身', en: 'Spine' },
  { i: 2, name: '頭', en: 'Head' },
  { i: 3, name: '左腕', en: 'Arm_L' }
] };
var m2 = Models.boneMapping(rig, fakeAsset);
assert.strictEqual(m2.canonToIndex.root, 0, 'root alias');
assert.strictEqual(m2.canonToIndex.head, 2, 'head alias');
assert.strictEqual(m2.canonToIndex.upperArmL, 3, 'arm alias');
if (process.env.ECLIPSE_LOCAL_PMX) {
  var local = path.resolve(process.env.ECLIPSE_LOCAL_PMX);
  var outLocal = path.join(tmpDir, 'local.js');
  var rr = cp.spawnSync(process.execPath,
    [path.join(root, 'scripts', 'import-model.js'), '--pmx', local, '--out', outLocal, '--name', 'Local'],
    { encoding: 'utf8', timeout: 180000 });
  assert.strictEqual(rr.status, 0, 'local importer: ' + (rr.stderr || rr.stdout));
  assert.ok(/parsed to exact EOF/.test(rr.stdout), 'local PMX exact EOF');
  console.log('ok 4b local PMX parse: ' + rr.stdout.trim().split('\n').filter(function (l) { return /vertices=|bones=|textures=/.test(l); }).join(' | '));
}
/* (5) D/EX deform chain + UV expression atlas */
(function () {
  var fake = { bones: [
    { i: 0, name: 'センター', en: 'Center' },
    { i: 1, name: 'leg D_R', en: 'leg D_R' },
    { i: 2, name: 'knee D_L', en: 'knee D_L' },
    { i: 3, name: 'ankle D_R', en: 'ankle D_R' },
    { i: 4, name: 'toe EX_L', en: 'toe EX_L' }
  ] };
  var m = Models.boneMapping(Rig.placeholder(), fake);
  assert.strictEqual(m.poseIndex[1], 'upperLegR', 'right leg deform bone');
  assert.strictEqual(m.poseIndex[2], 'lowerLegL', 'left knee deform bone');
  assert.strictEqual(m.poseIndex[3], 'footR', 'right ankle deform bone');
  assert.strictEqual(m.poseIndex[4], 'footL', 'left toe deform bone');
  // UV morph driver: +du, -dv (flipY baked).
  var uvAsset = { morphs: [
    { name: 'Neutral', en: 'Neutral', type: 3, uv: [{ v: 1, du: 0.75, dv: 0.25 }] },
    { name: 'Blink', en: 'Blink', type: 3, uv: [] }
  ] };
  var fakeMesh = { vertexCount: 3, idx: [0, 1, 2], pos: new Float32Array(9), norm: new Float32Array(9),
                   uv: new Float32Array([0.1, 0.2, 0.3, 0.4, 0.5, 0.6]),
                   boneIdx: new Uint16Array(12), weight: new Uint8Array(12) };
  var soup = { count: 3, pos: new Float32Array(9), norm: new Float32Array(9),
               uv: fakeMesh.uv, boneIdx: new Uint16Array(12), weight: new Uint8Array(12) };
  var drv = Models.buildUVDriver(uvAsset, fakeMesh, soup);
  var uv = drv.apply([{ index: Models.findMorph(uvAsset, 'Neutral'), weight: 1 }]);
  assert.ok(Math.abs(uv[2] - (0.3 + 0.75)) < 1e-6, 'du applied to expanded vertex 1');
  assert.ok(Math.abs(uv[3] - (0.4 - 0.25)) < 1e-6, 'dv negated for baked flipY');
  assert.ok(Math.abs(uv[0] - 0.1) < 1e-6, 'untouched vertex stays at base');
  var uv0 = drv.apply([]);
  assert.ok(Math.abs(uv0[2] - 0.3) < 1e-6, 'no morphs restores base UVs');
  console.log('ok 5 D/EX deform retargeting + UV expression morphs');
})();
console.log('ok 4 bone-name mapping (JP/EN aliases)' + (process.env.ECLIPSE_LOCAL_PMX ? ' + local PMX' : ' (local PMX skipped)'));

fs.rmSync(tmpDir, { recursive: true, force: true });
/* (6) two-handed aim pose */
(function () {
  var M = sandbox.BF.Models;
  var keys = Object.keys(M.AIM_POSE);
  assert.strictEqual(keys.length, 6, '6 arm/hand channels');
  keys.forEach(function (k) {
    assert.ok(M.AIM_POSE[k].every(function (v) { return Math.abs(v) <= 0.6; }), 'aim channel within cap: ' + k);
  });
  var pose = { upperArmR: { r: [0.2, 0.1, 0] } };
  M.applyAimPose(pose, 0);
  assert.strictEqual(pose.upperArmR.r[1], 0.1, 'w=0 leaves pose');
  M.applyAimPose(pose, 0.5);
  assert.ok(Math.abs(pose.upperArmR.r[1] - (0.1 + M.AIM_POSE.upperArmR[1]) / 2) < 1e-9, 'w=0.5 midpoint');
  M.applyAimPose(pose, 1);
  assert.ok(Math.abs(pose.upperArmR.r[0] - M.AIM_POSE.upperArmR[0]) < 1e-9, 'w=1 target');
  assert.strictEqual(typeof M.applyAimPose, 'function');
  console.log('ok 6 aim pose blend + arm-cap safety');
})();
console.log('ALL MODEL TESTS PASSED');

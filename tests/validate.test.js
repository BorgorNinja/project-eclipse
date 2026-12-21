'use strict';
/* Asset validator and placeholder operator tests (Node only; no DOM). */
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const zlib = require('zlib');
const v = require('../scripts/validate-assets.js');
const gen = require('../scripts/make-placeholder-operator.js');

const opDir = path.join(__dirname, '..', 'assets', 'operators', 'placeholder');
const glb = gen.buildGlb();

assert.strictEqual(gen.crc32(Buffer.from('IEND')), 0xae426082, 'crc32 matches the PNG IEND chunk');
const png = gen.encodePng(4, 8, () => [1, 2, 3]);
assert.deepStrictEqual(v.imageSize(png), { width: 4, height: 8, format: 'png' }, 'PNG size comes from IHDR');
/* The IHDR chunk ends at byte 33, so the IDAT data starts at byte 41. */
assert.strictEqual(zlib.inflateSync(png.subarray(41, 41 + png.readUInt32BE(33))).length, (4 * 3 + 1) * 8, 'PNG IDAT inflates to the raw scanlines');
assert.throws(() => v.readGlb(Buffer.alloc(32)), /not a GLB/, 'non-GLB input is rejected');
console.log('ok 1 encoders and GLB header');

assert.ok(gen.buildGlb().equals(glb), 'placeholder generator is deterministic');
assert.ok(fs.readFileSync(path.join(opDir, 'placeholder.glb')).equals(glb),
  'committed placeholder.glb matches the generator (run: npm run placeholder)');
console.log('ok 2 placeholder GLB is deterministic and committed');

const stats = v.glbStats(glb, opDir);
assert.strictEqual(stats.triangles, 204, 'placeholder triangle count');
assert.strictEqual(stats.joints.length, 22, 'placeholder joint count');
assert.strictEqual(stats.morphNames.length, 5, 'placeholder blendshape count');
assert.deepStrictEqual(stats.images.map((im) => [im.width, im.height]), [[256, 256], [256, 256], [256, 256]], 'placeholder textures');
assert.deepStrictEqual(v.checkBudgets(Object.assign({ stage: 'placeholder' }, stats)).errors, [], 'placeholder passes the budgets');
console.log('ok 3 placeholder operator passes the budgets');

function prod(over) {
  return Object.assign({
    stage: 'production',
    triangles: 52000,
    joints: v.CORE_BONES.slice(),
    skins: 1,
    morphNames: ['expr_a', 'expr_b', 'expr_c', 'expr_d', 'grip'],
    unnamedMorphs: 0,
    images: [{ name: 'base', width: 2048, height: 2048 }, { name: 'normal', width: 2048, height: 2048 }],
    extensionsRequired: [],
    bytes: 10 * 1024 * 1024,
    externalBytes: 0
  }, over);
}
const errorsOf = (s) => v.checkBudgets(s).errors.join(' | ');
assert.strictEqual(errorsOf(prod({})), '', 'a conforming production operator passes');
assert.ok(/max 60000/.test(errorsOf(prod({ triangles: 61000 }))), 'over 60K triangles fails');
assert.ok(/production minimum/.test(errorsOf(prod({ triangles: 30000 }))), 'under 45K fails in production');
assert.strictEqual(errorsOf(prod({ stage: 'placeholder', triangles: 204 })), '', 'placeholder is exempt from the minimum');
assert.ok(/deforming bones/.test(errorsOf(prod({ joints: v.CORE_BONES.concat(Array.from({ length: 13 }, (_, i) => 'Hair' + i)) }))), 'over 32 bones fails');
assert.ok(/missing core bones: Spine/.test(errorsOf(prod({ joints: v.CORE_BONES.filter((b) => b !== 'Spine') }))), 'missing core bone fails');
assert.ok(/expr_\*/.test(errorsOf(prod({ morphNames: ['expr_a', 'expr_b', 'expr_c', 'grip'] }))), 'needs exactly 4 expressions');
assert.ok(/grip/.test(errorsOf(prod({ morphNames: ['expr_a', 'expr_b', 'expr_c', 'expr_d'] }))), 'needs a grip blendshape');
assert.ok(/powers of two/.test(errorsOf(prod({ images: [{ name: 'base', width: 1000, height: 1000 }] }))), 'texture sizes must be powers of two');
assert.ok(/max 2048/.test(errorsOf(prod({ images: [{ name: 'base', width: 4096, height: 4096 }] }))), 'textures above 2048 fail');
assert.ok(/download/.test(errorsOf(prod({ bytes: 13 * 1024 * 1024 }))), 'downloads over 12 MB fail');
assert.ok(/no skin/.test(errorsOf(prod({ skins: 0 }))), 'unskinned operators fail');
assert.ok(/extensions/.test(errorsOf(prod({ extensionsRequired: ['KHR_draco_mesh_compression'] }))), 'required extensions the engine cannot decode fail');
assert.ok(/without names/.test(errorsOf(prod({ unnamedMorphs: 2 }))), 'unnamed blendshapes fail');
console.log('ok 4 budget rules');

const repo = v.runAll();
assert.deepStrictEqual(repo.errors, [], 'repository passes validation: ' + repo.errors.join('; '));
console.log('ok 5 repository passes validation (ledger, operators, excluded content, references)');

console.log('ALL VALIDATE TESTS PASSED');

'use strict';
/*
 * BloxIt PMX 2.0 importer (build-time, zero npm dependencies).
 *
 *   node scripts/import-model.js --pmx /path/to/character.pmx \
 *        --out assets/models/character.js --name Character
 *
 * Reads a locally obtained MMD PMX model + its textures/ PNGs and emits ONE
 * self-contained classic script (`assets/models/character.js`) that assigns
 * `BF.Models.<name>` in the `bloxit-model-1` format. Loadable via <script>
 * from file:// — no fetch, no CORS, no build
 * step, no runtime dependency on the PMX file.
 *
 * The generated file is GITIGNORED and must never be committed or packed
 * into a release: PMX fan ports of commercial characters are not
 * redistributable. This tool is for local, personal playtesting only.
 * See assets/models/README.md for licensing notes.
 *
 * PMX 2.0 layout reference (little-endian, `text` = int32 byteLength+bytes):
 *   "PMX " + float version + byte globalsCount + globals[8] + 4 texts
 *   vertexCount + vertices[pos,norm,uv,addVec4[],deform,edgeScale]
 *   surfaceCount + vertexIndices
 *   textureCount + texts
 *   materialCount + materials[name,name,diffuse,specular,specStrength,
 *       ambient,flags,edgeColor,edgeScale,texIdx,envIdx,envBlend,
 *       toonRef,toonValue,memo,surfaceCount]
 *   boneCount + bones[...], morphCount + morphs[...], frames, rigid bodies,
 *   joints (and optional PMX 2.1 soft bodies — parsed for cursor sanity).
 */
const fs = require('fs');
const path = require('path');

/* ------------------------------------------------------------------ CLI */
const args = process.argv.slice(2);
function arg(name, dflt) {
  const i = args.indexOf('--' + name);
  return i >= 0 && i + 1 < args.length ? args[i + 1] : dflt;
}
const PMX = arg('pmx');
const OUT = arg('out', 'assets/models/character.js');
const NAME = arg('name', 'Character');
const TEXDIR = arg('textures');
const TARGET_HEIGHT = Number(arg('height', 5)) || 5;

if (!PMX) {
  console.error('[import-model] usage: node scripts/import-model.js --pmx <file.pmx> [--out assets/models/character.js] [--name Character]');
  process.exit(2);
}
if (!fs.existsSync(PMX)) {
  console.error('[import-model] PMX not found: ' + PMX);
  console.error('[import-model] Download/extract your own model first; CI never fetches one.');
  process.exit(1);
}

/* --------------------------------------------------------------- Reader */
const buf = fs.readFileSync(PMX);
const R = {
  b: buf, o: 0, enc: 'utf-16le', addVec4: 0,
  sz: { vertex: 2, texture: 1, material: 1, bone: 2, morph: 1, rigid: 1 }
};
function need(n) { if (R.o + n > buf.length) throw new Error('PMX truncated at byte ' + R.o + ' (need ' + n + ')'); }
R.u8 = function () { need(1); return buf.readUInt8(R.o++); };
R.i8 = function () { need(1); return buf.readInt8(R.o++); };
R.u16 = function () { need(2); const v = buf.readUInt16LE(R.o); R.o += 2; return v; };
R.i16 = function () { need(2); const v = buf.readInt16LE(R.o); R.o += 2; return v; };
R.i32 = function () { need(4); const v = buf.readInt32LE(R.o); R.o += 4; return v; };
R.u32 = function () { need(4); const v = buf.readUInt32LE(R.o); R.o += 4; return v; };
R.f32 = function () { need(4); const v = buf.readFloatLE(R.o); R.o += 4; return v; };
R.vec2 = function () { return [R.f32(), R.f32()]; };
R.vec3 = function () { return [R.f32(), R.f32(), R.f32()]; };
R.vec4 = function () { return [R.f32(), R.f32(), R.f32(), R.f32()]; };
R.index = function (kind, signed) {
  const s = R.sz[kind];
  let v;
  if (s === 1) v = signed ? R.i8() : R.u8();
  else if (s === 2) v = signed ? R.i16() : R.u16();
  else if (s === 4) v = signed ? R.i32() : R.u32();
  else throw new Error('bad index size ' + s);
  return v;
};
R.text = function () {
  const n = R.i32();
  if (n < 0 || n > buf.length - R.o) throw new Error('bad PMX text length at ' + R.o);
  const bytes = buf.subarray(R.o, R.o + n);
  R.o += n;
  return new TextDecoder(R.enc, { fatal: false }).decode(bytes);
};

/* --------------------------------------------------------------- Header */
if (buf.subarray(0, 4).toString('ascii') !== 'PMX ') throw new Error('not a PMX file');
R.o = 4; // consume "PMX " signature
const version = R.f32();
if (version !== 2.0 && version !== 2.1) console.warn('[import-model] unusual PMX version ' + version);
const globalsCount = R.u8();
const globals = [];
for (let i = 0; i < globalsCount; i++) globals.push(R.u8());
R.enc = globals[0] === 1 ? 'utf-8' : 'utf-16le';
R.addVec4 = globals[1] || 0;
R.sz = { vertex: globals[2], texture: globals[3], material: globals[4],
         bone: globals[5], morph: globals[6], rigid: globals[7] };
for (const k in R.sz) if (![1, 2, 4].includes(R.sz[k])) throw new Error('bad index size for ' + k);
const modelName = R.text(), modelNameEn = R.text(), comment = R.text(), commentEn = R.text();
console.log('[import-model] "' + modelName + '" (' + modelNameEn + ') PMX ' + version +
            ', encoding=' + R.enc + ', indexes=' + JSON.stringify(R.sz));
if (comment) console.log('[import-model] PMX comment: ' + JSON.stringify(comment.replace(/\r/g, '\\r').replace(/\n/g, '\\n')));

/* ------------------------------------------------------------- Vertices */
const V = R.i32();
const rawPos = new Float32Array(V * 3), norm = new Float32Array(V * 3);
const uv = new Float32Array(V * 2);
const boneIdx = new Uint16Array(V * 4).fill(0xffff);
const weight = new Uint8Array(V * 4);
let minY = Infinity, maxY = -Infinity;
let minX = Infinity, maxX = -Infinity, minZ = Infinity, maxZ = -Infinity;
const deformCounts = [0, 0, 0, 0, 0];
for (let v = 0; v < V; v++) {
  const p = R.vec3(), n = R.vec3(), t = R.vec2();
  for (let k = 0; k < R.addVec4; k++) R.vec4();
  rawPos[v * 3] = p[0]; rawPos[v * 3 + 1] = p[1]; rawPos[v * 3 + 2] = p[2];
  norm[v * 3] = -n[0]; norm[v * 3 + 1] = n[1]; norm[v * 3 + 2] = -n[2];
  uv[v * 2] = t[0]; uv[v * 2 + 1] = 1 - t[1]; // flipY baked (gl.js uses UNPACK_FLIP_Y_WEBGL)
  minY = Math.min(minY, p[1]); maxY = Math.max(maxY, p[1]);
  minX = Math.min(minX, p[0]); maxX = Math.max(maxX, p[0]);
  minZ = Math.min(minZ, p[2]); maxZ = Math.max(maxZ, p[2]);
  const type = R.u8();
  deformCounts[type] = (deformCounts[type] || 0) + 1;
  let bi = [], w = [];
  const I = R.sz.bone;
  if (type === 0) { bi = [R.index('bone', true)]; w = [1]; }
  else if (type === 1) { const a = R.index('bone', true), b = R.index('bone', true), w1 = R.f32(); bi = [a, b]; w = [w1, 1 - w1]; }
  else if (type === 2 || type === 4) {
    bi = [R.index('bone', true), R.index('bone', true), R.index('bone', true), R.index('bone', true)];
    w = [R.f32(), R.f32(), R.f32(), R.f32()];
    const sum = w.reduce((a, b2) => a + b2, 0) || 1;
    w = w.map(x => x / sum);
  } else if (type === 3) { // SDEF: degrade to BDEF2 (C, R0, R1 ignored)
    bi = [R.index('bone', true), R.index('bone', true)];
    const w1 = R.f32(); w = [w1, 1 - w1];
    R.vec3(); R.vec3(); R.vec3();
  } else throw new Error('unknown deform type ' + type + ' at vertex ' + v);
  R.f32(); // edge scale
  for (let k = 0; k < 4; k++) {
    if (k < bi.length && bi[k] >= 0 && w[k] > 0) {
      boneIdx[v * 4 + k] = bi[k];
      weight[v * 4 + k] = Math.max(0, Math.min(255, Math.round(w[k] * 255)));
    }
  }
  // normalize quantized weights
  let ws = 0;
  for (let k = 0; k < 4; k++) ws += weight[v * 4 + k];
  if (ws > 0 && ws !== 255) {
    let acc = 0, last = -1;
    for (let k = 0; k < 4; k++) if (weight[v * 4 + k] > 0) last = k;
    for (let k = 0; k < 4; k++) { if (k === last) weight[v * 4 + k] = 255 - acc; else { acc += weight[v * 4 + k]; } }
  }
}
// Rotate π about Y + uniform scale + feet offset (PMX faces -Z; BloxIt +Z).
const S = TARGET_HEIGHT / Math.max(1e-6, maxY - minY);
const pos = new Float32Array(V * 3);
for (let v = 0; v < V; v++) {
  pos[v * 3] = -S * rawPos[v * 3];
  pos[v * 3 + 1] = S * (rawPos[v * 3 + 1] - minY);
  pos[v * 3 + 2] = -S * rawPos[v * 3 + 2];
}
function convPos(p) { return [-S * p[0], S * (p[1] - minY), -S * p[2]]; }
console.log('[import-model] vertices=' + V + ' deform=' + JSON.stringify(deformCounts) +
            ' scale=' + S.toFixed(6) + ' rawY=[' + minY.toFixed(3) + ',' + maxY.toFixed(3) + ']');

/* ---------------------------------------------------------------- Faces */
const indexCount = R.i32();
const idx = new Uint16Array(indexCount);
for (let i = 0; i < indexCount; i++) idx[i] = R.index('vertex', false);
if (indexCount % 3 !== 0) throw new Error('surface count not a multiple of 3');

/* ------------------------------------------------------------- Textures */
const texCount = R.i32();
const texPaths = [];
for (let i = 0; i < texCount; i++) texPaths.push(R.text());
const baseDir = TEXDIR || path.join(path.dirname(PMX), 'textures');
const textures = texPaths.map(function (rel) {
  const clean = rel.replace(/\\/g, '/').split('/').filter(s => s && s !== '.' && s !== '..').join('/');
  let full = path.join(baseDir, path.basename(clean));
  // try exact relative layout too
  if (!fs.existsSync(full)) full = path.join(path.dirname(PMX), clean);
  if (!fs.existsSync(full)) {
    console.warn('[import-model] texture missing: ' + rel);
    return { name: clean, dataURI: '', width: 1, height: 1 };
  }
  const data = fs.readFileSync(full);
  // PNG IHDR width/height (bytes 16..24)
  const w = data.readUInt32BE(16), h = data.readUInt32BE(20);
  return { name: clean, dataURI: 'data:image/png;base64,' + data.toString('base64'), width: w, height: h };
});
console.log('[import-model] textures=' + textures.length + ' (' + textures.filter(t => t.dataURI).length + ' loaded)');

/* ------------------------------------------------------------ Materials */
const matCount = R.i32();
const groups = [];
let faceCursor = 0;
for (let m = 0; m < matCount; m++) {
  const name = R.text(), nameEn = R.text();
  const diffuse = R.vec4(), specular = R.vec3(), specStrength = R.f32(), ambient = R.vec3();
  const flags = R.u8(), edgeColor = R.vec4(), edgeScale = R.f32();
  const texIdx = R.index('texture', true), envIdx = R.index('texture', true);
  const envBlend = R.u8(), toonRef = R.u8();
  const toonValue = toonRef === 0 ? R.index('texture', true) : R.u8();
  R.text(); // memo
  const count = R.i32();
  groups.push({
    kind: String(m), name: nameEn || name, start: faceCursor, count: count,
    tex: texIdx >= 0 ? texIdx : -1,
    diffuse: diffuse, ambient: ambient, specular: specular, specStrength: specStrength,
    flags: flags, edgeColor: edgeColor, edgeScale: edgeScale,
    envIdx: envIdx, envBlend: envBlend, toonRef: toonRef, toonValue: toonValue
  });
  faceCursor += count;
}
if (faceCursor !== indexCount) throw new Error('material surface sum ' + faceCursor + ' != ' + indexCount);

/* ---------------------------------------------------------------- Bones */
const boneCount = R.i32();
const bones = [];
for (let b = 0; b < boneCount; b++) {
  const name = R.text(), nameEn = R.text();
  const head = convPos(R.vec3());
  const parent = R.index('bone', true), layer = R.i32(), flags = R.u16();
  let tail, tailBone = null;
  if (flags & 0x0001) tailBone = R.index('bone', true);
  else tail = convPos(R.vec3());
  let inherit = null, fixedAxis = null, local = null, externalParent = null, ik = null;
  if (flags & 0x0300) inherit = { parent: R.index('bone', true), influence: R.f32() };
  if (flags & 0x0400) fixedAxis = R.vec3();
  if (flags & 0x0800) local = { x: R.vec3(), z: R.vec3() };
  if (flags & 0x2000) externalParent = R.i32();
  if (flags & 0x0020) {
    ik = { target: R.index('bone', true), loopCount: R.i32(), limitRadian: R.f32(), links: [] };
    const links = R.i32();
    for (let l = 0; l < links; l++) {
      const bi = R.index('bone', true), has = R.u8();
      ik.links.push({ bone: bi, min: has ? R.vec3() : null, max: has ? R.vec3() : null });
    }
  }
  if (tailBone !== null && bones[tailBone]) tail = bones[tailBone].head;
  if (!tail) tail = [head[0], head[1] + 0.3, head[2]];
  const bind = new Float32Array(16), inverseBind = new Float32Array(16);
  bind[0] = bind[5] = bind[10] = bind[15] = 1;
  bind[12] = head[0]; bind[13] = head[1]; bind[14] = head[2];
  inverseBind[0] = inverseBind[5] = inverseBind[10] = inverseBind[15] = 1;
  inverseBind[12] = -head[0]; inverseBind[13] = -head[1]; inverseBind[14] = -head[2];
  bones.push({ i: b, name: name, en: nameEn, parent: parent, layer: layer, flags: flags,
               head: head, tail: tail, tailBone: tailBone, inherit: inherit,
               fixedAxis: fixedAxis, local: local, externalParent: externalParent, ik: ik,
               bind: Array.from(bind), inverseBind: Array.from(inverseBind) });
}

/* --------------------------------------------------------------- Morphs */
const morphCount = R.i32();
const morphs = [];
for (let m = 0; m < morphCount; m++) {
  const name = R.text(), nameEn = R.text();
  const panel = R.u8(), type = R.u8(), n = R.i32();
  const items = [];
  for (let i = 0; i < n; i++) {
    if (type === 0) items.push([R.index('morph', true), R.f32()]);
    else if (type === 1) items.push([R.index('vertex', false), R.vec3()]);
    else if (type === 2) items.push([R.index('bone', true), R.vec3(), R.vec4()]);
    else if (type >= 3 && type <= 7) items.push([R.index('vertex', false), R.vec4()]);
    else if (type === 8) {
      items.push([R.index('material', true), R.u8(), R.vec4(), R.vec3(), R.f32(),
                  R.vec3(), R.vec4(), R.f32(), R.vec4(), R.vec4(), R.vec4()]);
    } else if (type === 9) items.push([R.index('morph', true), R.f32()]);
    else if (type === 10) items.push([R.index('rigid', true), R.u8(), R.vec3(), R.vec3()]);
    else throw new Error('unknown morph type ' + type);
  }
  morphs.push({ name: name, en: nameEn, panel: panel, type: type, count: n,
                // UV morphs are the cheap, useful ones for this model
                uv: (type >= 3 && type <= 7) ? items.map(it => ({ v: it[0], du: it[1][0], dv: it[1][1] })) : [] });
}

/* -------------------------------------------------------- Display frames */
const frameCount = R.i32();
const frames = [];
for (let f = 0; f < frameCount; f++) {
  const name = R.text(), nameEn = R.text(), special = R.u8(), n = R.i32(), items = [];
  for (let i = 0; i < n; i++) {
    const t = R.u8();
    items.push({ type: t, index: t === 0 ? R.index('bone', true) : R.index('morph', true) });
  }
  frames.push({ name: name, en: nameEn, special: special, items: items });
}

/* --------------------------------------------------------- Rigid bodies */
const rbCount = R.i32();
const rigidBodies = [];
for (let i = 0; i < rbCount; i++) {
  const name = R.text(), nameEn = R.text();
  const bone = R.index('bone', true), group = R.u8(), mask = R.u16(), shape = R.u8();
  const size = R.vec3(), position = convPos(R.vec3()), rotation = R.vec3();
  const mass = R.f32(), moveDamp = R.f32(), rotDamp = R.f32(), restitution = R.f32(), friction = R.f32(), mode = R.u8();
  rigidBodies.push({ name: name, en: nameEn, bone: bone, group: group, mask: mask, shape: shape,
                     size: size.map(x => x * S), position: position, rotation: rotation,
                     mass: mass, moveDamp: moveDamp, rotDamp: rotDamp,
                     restitution: restitution, friction: friction, mode: mode });
}

/* --------------------------------------------------------------- Joints */
const jointCount = R.i32();
const joints = [];
for (let i = 0; i < jointCount; i++) {
  const name = R.text(), nameEn = R.text(), type = R.u8();
  const a = R.index('rigid', true), b = R.index('rigid', true);
  const position = convPos(R.vec3()), rotation = R.vec3();
  const pmin = R.vec3(), pmax = R.vec3(), rmin = R.vec3(), rmax = R.vec3();
  const pspring = R.vec3(), rspring = R.vec3();
  if (type !== 0) R.index('rigid', true); // PMX 2.1 target
  joints.push({ name: name, a: a, b: b, position: position, rotation: rotation,
                pmin: pmin, pmax: pmax, rmin: rmin, rmax: rmax, pspring: pspring, rspring: rspring, type: type });
}

/* ------------------------------------------------- PMX 2.1 soft bodies */
if (version === 2.1 && R.o + 4 <= buf.length) {
  const sbCount = R.i32();
  for (let i = 0; i < sbCount; i++) {
    R.text(); R.text(); R.u8(); R.index('material', true);
    R.u8(); R.f32(); R.i32(); R.u32(); R.u8(); R.f32(); R.f32(); R.f32();
    R.u8(); R.u8(); R.u8(); R.u8(); R.u8(); R.f32(); R.f32(); R.f32(); R.f32();
    const n = R.i32();
    for (let k = 0; k < n; k++) R.index('rigid', true);
  }
}
if (R.o !== buf.length) console.warn('[import-model] warning: ' + (buf.length - R.o) + ' trailing bytes (cursor ' + R.o + '/' + buf.length + ')');
else console.log('[import-model] parsed to exact EOF (' + buf.length + ' bytes)');

/* ------------------------------------------------------------ Emit asset */
function b64(typed) { return Buffer.from(typed.buffer, typed.byteOffset, typed.byteLength).toString('base64'); }
const bounds = {
  min: convPos([minX, minY, minZ]), max: convPos([maxX, maxY, maxZ])
};
// convPos mirrors X/Z as well, so reorder min/max per axis
const xs = [-S * maxX, -S * minX], zs = [-S * maxZ, -S * minZ];
bounds.min = [Math.min(xs[0], xs[1]), 0, Math.min(zs[0], zs[1])];
bounds.max = [Math.max(xs[0], xs[1]), S * (maxY - minY), Math.max(zs[0], zs[1])];

// Greedy per-group bone-palette chunks (for the future GPU skinning path).
const CAP = 36;
for (const g of groups) {
  const chunks = [];
  let start = g.start, palette = [];
  const end = g.start + g.count;
  for (let i = g.start; i < end; i += 3) {
    const needed = [];
    for (let k = 0; k < 3; k++) {
      const v = idx[i + k];
      for (let w = 0; w < 4; w++) {
        const b = boneIdx[v * 4 + w];
        if (b !== 0xffff && palette.indexOf(b) < 0 && needed.indexOf(b) < 0) needed.push(b);
      }
    }
    if (palette.length + needed.length > CAP && i > start) {
      chunks.push({ start: start, count: i - start, palette: palette.slice() });
      start = i; palette = [];
    }
    for (const b of needed) palette.push(b);
  }
  if (end > start) chunks.push({ start: start, count: end - start, palette: palette.slice() });
  g.chunks = chunks;
}

const asset = {
  format: 'bloxit-model-1',
  name: NAME, source: 'PMX ' + version + ' (local import)',
  license: 'Fan-ported commercial character: LOCAL PLAYTEST ONLY, NOT REDISTRIBUTABLE.',
  credits: 'Port credit from the PMX header comment: ' + JSON.stringify(comment.replace(/\s+/g, ' ').trim()),
  units: 'studs', up: 'y', forward: '+z', height: TARGET_HEIGHT, scale: S,
  vertexCount: V, indexCount: indexCount, boneCount: boneCount,
  arrays: {
    pos: { type: 'f32', data: b64(pos) }, norm: { type: 'f32', data: b64(norm) },
    uv: { type: 'f32', data: b64(uv) }, idx: { type: 'u16', data: b64(idx) },
    boneIdx: { type: 'u16', data: b64(boneIdx) }, weight: { type: 'u8', data: b64(weight) }
  },
  bones: bones.map(function (b) {
    return { i: b.i, name: b.name, en: b.en, parent: b.parent, layer: b.layer, flags: b.flags,
             head: b.head, tail: b.tail, tailBone: b.tailBone,
             bind: b.bind, inverseBind: b.inverseBind,
             inherit: b.inherit, fixedAxis: b.fixedAxis, local: b.local, ik: b.ik };
  }),
  groups: groups, textures: textures,
  morphs: morphs.map(m => ({ name: m.name, en: m.en, panel: m.panel, type: m.type, count: m.count, uv: m.uv })),
  frames: frames.map(f => ({ name: f.name, en: f.en, items: f.items })),
  rigidBodies: rigidBodies, joints: joints,
  bounds: bounds
};
// Compact JSON (no pretty-print): ~2.5 MB of base64 data.
const js =
  '/* GENERATED by scripts/import-model.js — DO NOT COMMIT, DO NOT REDISTRIBUTE.\n' +
  ' * ' + asset.license + '\n' +
  ' * ' + asset.credits + '\n */\n' +
  '(function (g) {\n' +
  '  var BF = g.BF || (g.BF = {});\n' +
  '  BF.Models = BF.Models || {};\n' +
  '  BF.Models[' + JSON.stringify(NAME) + '] = ' + JSON.stringify(asset) + ';\n' +
  '})(typeof window !== "undefined" ? window : globalThis);\n';
fs.mkdirSync(path.dirname(OUT), { recursive: true });
fs.writeFileSync(OUT, js);
console.log('[import-model] wrote ' + OUT + ' (' + (js.length / 1024 / 1024).toFixed(2) + ' MB)');
console.log('[import-model] bones=' + boneCount + ' materials=' + groups.length +
            ' morphs=' + morphs.length + ' frames=' + frames.length +
            ' rigidBodies=' + rigidBodies.length + ' joints=' + joints.length);
console.log('[import-model] ' + asset.license);

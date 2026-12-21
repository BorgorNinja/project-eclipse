#!/usr/bin/env node
/* Writes assets/operators/placeholder/placeholder.glb: a skinned, blendshaped
 * stand-in operator that exercises scripts/validate-assets.js. The output is
 * deterministic and uses only Node built-ins. Run: npm run placeholder
 */
'use strict';
const fs = require('fs');
const path = require('path');

const OUT = path.join(__dirname, '..', 'assets', 'operators', 'placeholder', 'placeholder.glb');

/* [name, parent index (-1 = none), rest position in metres]. Joints 0-19 are the
 * core rig; 20-21 are secondary hair joints. */
const JOINTS = [
  ['Root', -1, [0, 0, 0]],
  ['Hips', 0, [0, 0.95, 0]],
  ['Spine', 1, [0, 1.05, 0]],
  ['Chest', 2, [0, 1.2, 0]],
  ['Neck', 3, [0, 1.45, 0]],
  ['Head', 4, [0, 1.58, 0]],
  ['LeftShoulder', 3, [0.18, 1.4, 0]],
  ['LeftUpperArm', 6, [0.22, 1.4, 0]],
  ['LeftLowerArm', 7, [0.22, 1.12, 0]],
  ['LeftHand', 8, [0.22, 0.9, 0]],
  ['RightShoulder', 3, [-0.18, 1.4, 0]],
  ['RightUpperArm', 10, [-0.22, 1.4, 0]],
  ['RightLowerArm', 11, [-0.22, 1.12, 0]],
  ['RightHand', 12, [-0.22, 0.9, 0]],
  ['LeftUpperLeg', 1, [0.09, 0.92, 0]],
  ['LeftLowerLeg', 14, [0.09, 0.5, 0]],
  ['LeftFoot', 15, [0.09, 0.08, 0]],
  ['RightUpperLeg', 1, [-0.09, 0.92, 0]],
  ['RightLowerLeg', 17, [-0.09, 0.5, 0]],
  ['RightFoot', 18, [-0.09, 0.08, 0]],
  ['HairBack1', 5, [0, 1.66, -0.05]],
  ['HairBack2', 20, [0, 1.5, -0.12]]
];

/* Rigid boxes, each skinned 100% to one joint. The head box carries the
 * expression blendshapes; the right hand box carries grip. */
const BOXES = [
  { joint: 5, c: [0, 1.66, 0], s: [0.2, 0.22, 0.2], head: true },
  { joint: 3, c: [0, 1.2, 0], s: [0.36, 0.4, 0.2] },
  { joint: 1, c: [0, 0.95, 0], s: [0.34, 0.2, 0.2] },
  { joint: 7, c: [0.22, 1.26, 0], s: [0.1, 0.28, 0.1] },
  { joint: 11, c: [-0.22, 1.26, 0], s: [0.1, 0.28, 0.1] },
  { joint: 8, c: [0.22, 1.0, 0], s: [0.09, 0.24, 0.09] },
  { joint: 12, c: [-0.22, 1.0, 0], s: [0.09, 0.24, 0.09] },
  { joint: 9, c: [0.22, 0.8, 0], s: [0.1, 0.14, 0.07] },
  { joint: 13, c: [-0.22, 0.8, 0], s: [0.1, 0.14, 0.07], hand: true },
  { joint: 14, c: [0.09, 0.71, 0], s: [0.13, 0.42, 0.13] },
  { joint: 17, c: [-0.09, 0.71, 0], s: [0.13, 0.42, 0.13] },
  { joint: 15, c: [0.09, 0.29, 0], s: [0.11, 0.4, 0.11] },
  { joint: 18, c: [-0.09, 0.29, 0], s: [0.11, 0.4, 0.11] },
  { joint: 16, c: [0.09, 0.04, 0.04], s: [0.11, 0.08, 0.22] },
  { joint: 19, c: [-0.09, 0.04, 0.04], s: [0.11, 0.08, 0.22] },
  { joint: 20, c: [0, 1.62, -0.12], s: [0.22, 0.16, 0.14] },
  { joint: 21, c: [0, 1.45, -0.18], s: [0.2, 0.18, 0.1] }
];

const MORPHS = ['expr_smile', 'expr_angry', 'expr_surprised', 'expr_blink', 'grip'];
const FACES = [
  [[1, 0, 0], [[1, -1, 1], [1, -1, -1], [1, 1, -1], [1, 1, 1]]],
  [[-1, 0, 0], [[-1, -1, -1], [-1, -1, 1], [-1, 1, 1], [-1, 1, -1]]],
  [[0, 1, 0], [[-1, 1, 1], [1, 1, 1], [1, 1, -1], [-1, 1, -1]]],
  [[0, -1, 0], [[-1, -1, -1], [1, -1, -1], [1, -1, 1], [-1, -1, 1]]],
  [[0, 0, 1], [[-1, -1, 1], [1, -1, 1], [1, 1, 1], [-1, 1, 1]]],
  [[0, 0, -1], [[1, -1, -1], [-1, -1, -1], [-1, 1, -1], [1, 1, -1]]]
];
const UV = [[0, 1], [1, 1], [1, 0], [0, 0]];
const r6 = (x) => Math.round(x * 1e6) / 1e6;

function buildMesh() {
  const pos = [], nrm = [], uv = [], jnt = [], wgt = [], idx = [], ranges = [];
  for (const b of BOXES) {
    const first = pos.length / 3;
    for (const [n, corners] of FACES) {
      const base = pos.length / 3;
      corners.forEach((q, k) => {
        pos.push(b.c[0] + q[0] * b.s[0] / 2, b.c[1] + q[1] * b.s[1] / 2, b.c[2] + q[2] * b.s[2] / 2);
        nrm.push(n[0], n[1], n[2]);
        uv.push(UV[k][0], UV[k][1]);
        jnt.push(b.joint, 0, 0, 0);
        wgt.push(1, 0, 0, 0);
      });
      idx.push(base, base + 1, base + 2, base, base + 2, base + 3);
    }
    ranges.push([first, pos.length / 3]);
  }
  return { pos, nrm, uv, jnt, wgt, idx, ranges };
}

function morphDelta(name, mesh) {
  const d = new Array(mesh.pos.length).fill(0);
  BOXES.forEach((b, bi) => {
    const [from, to] = mesh.ranges[bi];
    for (let v = from; v < to; v++) {
      const ry = mesh.pos[v * 3 + 1] - b.c[1];
      const rz = mesh.pos[v * 3 + 2] - b.c[2];
      let delta = null;
      if (name === 'grip' && b.hand) delta = [0, 0, 0.02];
      if (name !== 'grip' && b.head && rz > 0) {
        if (name === 'expr_smile' && ry < 0) delta = [0, 0.01, 0];
        if (name === 'expr_angry' && ry > 0) delta = [0, -0.01, 0];
        if (name === 'expr_surprised') delta = [0, 0, 0.02];
        if (name === 'expr_blink') delta = [0, -0.005, 0];
      }
      if (delta) d.splice(v * 3, 3, ...delta);
    }
  });
  return d;
}

const CRC_TABLE = Array.from({ length: 256 }, (_, n) => {
  let c = n;
  for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
  return c >>> 0;
});

function crc32(buf) {
  let c = 0xffffffff;
  for (const b of buf) c = CRC_TABLE[(c ^ b) & 0xff] ^ (c >>> 8);
  return (c ^ 0xffffffff) >>> 0;
}

function adler32(buf) {
  let a = 1, b = 0;
  for (const x of buf) {
    a = (a + x) % 65521;
    b = (b + a) % 65521;
  }
  return ((b << 16) | a) >>> 0;
}

/* A zlib stream of stored (uncompressed) blocks. Unlike zlib.deflateSync, its bytes
 * do not vary with the Node version's bundled zlib, so the committed GLB reproduces everywhere. */
function zlibStored(data) {
  const parts = [Buffer.from([0x78, 0x01])];
  let off = 0;
  do {
    const len = Math.min(0xffff, data.length - off);
    const head = Buffer.alloc(5);
    head[0] = off + len >= data.length ? 1 : 0;
    head.writeUInt16LE(len, 1);
    head.writeUInt16LE(len ^ 0xffff, 3);
    parts.push(head, data.subarray(off, off + len));
    off += len;
  } while (off < data.length);
  const check = Buffer.alloc(4);
  check.writeUInt32BE(adler32(data), 0);
  parts.push(check);
  return Buffer.concat(parts);
}

function pngChunk(type, data) {
  const len = Buffer.alloc(4);
  len.writeUInt32BE(data.length, 0);
  const body = Buffer.concat([Buffer.from(type, 'ascii'), data]);
  const crc = Buffer.alloc(4);
  crc.writeUInt32BE(crc32(body), 0);
  return Buffer.concat([len, body, crc]);
}

function encodePng(width, height, pixel) {
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(width, 0);
  ihdr.writeUInt32BE(height, 4);
  ihdr[8] = 8;
  ihdr[9] = 2;
  const rows = Buffer.alloc((width * 3 + 1) * height);
  for (let y = 0; y < height; y++) {
    const row = y * (width * 3 + 1);
    for (let x = 0; x < width; x++) {
      const [r, g, b] = pixel(x, y);
      rows[row + 1 + x * 3] = r;
      rows[row + 2 + x * 3] = g;
      rows[row + 3 + x * 3] = b;
    }
  }
  return Buffer.concat([
    Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]),
    pngChunk('IHDR', ihdr),
    pngChunk('IDAT', zlibStored(rows)),
    pngChunk('IEND', Buffer.alloc(0))
  ]);
}

const checker = (a, b) => (x, y) => (((x >> 5) + (y >> 5)) & 1 ? b : a);
const flat = (c) => () => c;
const TEXTURES = [
  { name: 'base_color', png: () => encodePng(256, 256, checker([226, 150, 196], [120, 88, 160])) },
  { name: 'normal', png: () => encodePng(256, 256, flat([128, 128, 255])) },
  { name: 'metal_rough', png: () => encodePng(256, 256, flat([255, 128, 0])) }
];

function assembleGlb(json, bin) {
  const jsonBytes = Buffer.from(JSON.stringify(json), 'utf8');
  const jsonChunk = Buffer.concat([jsonBytes, Buffer.alloc((4 - (jsonBytes.length % 4)) % 4, 0x20)]);
  const binChunk = Buffer.concat([bin, Buffer.alloc((4 - (bin.length % 4)) % 4, 0)]);
  const header = Buffer.alloc(12);
  header.write('glTF', 0, 'ascii');
  header.writeUInt32LE(2, 4);
  header.writeUInt32LE(12 + 8 + jsonChunk.length + 8 + binChunk.length, 8);
  const jsonHead = Buffer.alloc(8);
  jsonHead.writeUInt32LE(jsonChunk.length, 0);
  jsonHead.write('JSON', 4, 'ascii');
  const binHead = Buffer.alloc(8);
  binHead.writeUInt32LE(binChunk.length, 0);
  binHead.writeUInt32LE(0x004e4942, 4);
  return Buffer.concat([header, jsonHead, jsonChunk, binHead, binChunk]);
}

function buildGlb() {
  const mesh = buildMesh();
  const vcount = mesh.pos.length / 3;
  const chunks = [];
  const bufferViews = [];
  const accessors = [];
  let size = 0;

  function view(buf, target) {
    const pad = (4 - (size % 4)) % 4;
    if (pad) { chunks.push(Buffer.alloc(pad)); size += pad; }
    const v = { buffer: 0, byteOffset: size, byteLength: buf.length };
    if (target) v.target = target;
    chunks.push(buf);
    size += buf.length;
    bufferViews.push(v);
    return bufferViews.length - 1;
  }
  function accessor(buf, componentType, count, type, target, bounds) {
    accessors.push(Object.assign({ bufferView: view(buf, target), componentType, count, type }, bounds || {}));
    return accessors.length - 1;
  }
  const f32 = (arr) => {
    const b = Buffer.alloc(arr.length * 4);
    arr.forEach((x, i) => b.writeFloatLE(x, i * 4));
    return b;
  };
  const bounds = (arr) => {
    const min = [Infinity, Infinity, Infinity], max = [-Infinity, -Infinity, -Infinity];
    for (let i = 0; i < arr.length; i++) {
      min[i % 3] = Math.min(min[i % 3], arr[i]);
      max[i % 3] = Math.max(max[i % 3], arr[i]);
    }
    return { min: min.map(r6), max: max.map(r6) };
  };
  const ARRAY_BUFFER = 34962, ELEMENT_ARRAY_BUFFER = 34963;
  const FLOAT = 5126, UNSIGNED_BYTE = 5121, UNSIGNED_SHORT = 5123;

  const posAcc = accessor(f32(mesh.pos), FLOAT, vcount, 'VEC3', ARRAY_BUFFER, bounds(mesh.pos));
  const nrmAcc = accessor(f32(mesh.nrm), FLOAT, vcount, 'VEC3', ARRAY_BUFFER);
  const uvAcc = accessor(f32(mesh.uv), FLOAT, vcount, 'VEC2', ARRAY_BUFFER);
  const jntAcc = accessor(Buffer.from(mesh.jnt), UNSIGNED_BYTE, vcount, 'VEC4', ARRAY_BUFFER);
  const wgtAcc = accessor(f32(mesh.wgt), FLOAT, vcount, 'VEC4', ARRAY_BUFFER);
  const idxBuf = Buffer.alloc(mesh.idx.length * 2);
  mesh.idx.forEach((x, i) => idxBuf.writeUInt16LE(x, i * 2));
  const idxAcc = accessor(idxBuf, UNSIGNED_SHORT, mesh.idx.length, 'SCALAR', ELEMENT_ARRAY_BUFFER);
  const targets = MORPHS.map((name) => {
    const d = morphDelta(name, mesh);
    return { POSITION: accessor(f32(d), FLOAT, vcount, 'VEC3', ARRAY_BUFFER, bounds(d)) };
  });
  const ibm = Buffer.alloc(JOINTS.length * 64);
  JOINTS.forEach(([, , p], j) => {
    const m = [1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, -p[0], -p[1], -p[2], 1];
    m.forEach((x, k) => ibm.writeFloatLE(x, j * 64 + k * 4));
  });
  const ibmAcc = accessor(ibm, FLOAT, JOINTS.length, 'MAT4');
  const imageViews = TEXTURES.map((t) => view(t.png()));

  const children = JOINTS.map(() => []);
  JOINTS.forEach(([, parent], j) => { if (parent >= 0) children[parent].push(j); });
  const nodes = JOINTS.map(([name, parent, p], j) => {
    const pp = parent >= 0 ? JOINTS[parent][2] : [0, 0, 0];
    const node = { name, translation: [r6(p[0] - pp[0]), r6(p[1] - pp[1]), r6(p[2] - pp[2])] };
    if (children[j].length) node.children = children[j];
    return node;
  });
  nodes.push({ name: 'PlaceholderBody', mesh: 0, skin: 0 });

  const json = {
    asset: { version: '2.0', generator: 'project-eclipse scripts/make-placeholder-operator.js' },
    scene: 0,
    scenes: [{ name: 'Placeholder', nodes: [0, nodes.length - 1] }],
    nodes,
    meshes: [{
      name: 'PlaceholderBody',
      primitives: [{
        attributes: { POSITION: posAcc, NORMAL: nrmAcc, TEXCOORD_0: uvAcc, JOINTS_0: jntAcc, WEIGHTS_0: wgtAcc },
        indices: idxAcc,
        material: 0,
        targets
      }],
      weights: MORPHS.map(() => 0),
      extras: { targetNames: MORPHS }
    }],
    skins: [{ name: 'PlaceholderRig', joints: JOINTS.map((_, j) => j), skeleton: 0, inverseBindMatrices: ibmAcc }],
    materials: [{
      name: 'PlaceholderSkin',
      pbrMetallicRoughness: {
        baseColorTexture: { index: 0 },
        metallicRoughnessTexture: { index: 2 },
        metallicFactor: 1,
        roughnessFactor: 1
      },
      normalTexture: { index: 1 }
    }],
    textures: TEXTURES.map((_, i) => ({ source: i })),
    images: TEXTURES.map((t, i) => ({ name: t.name, mimeType: 'image/png', bufferView: imageViews[i] })),
    accessors,
    bufferViews,
    buffers: [{ byteLength: size }]
  };
  return assembleGlb(json, Buffer.concat(chunks));
}

module.exports = { buildGlb, encodePng, crc32 };

if (require.main === module) {
  fs.mkdirSync(path.dirname(OUT), { recursive: true });
  const glb = buildGlb();
  fs.writeFileSync(OUT, glb);
  console.log('wrote ' + path.relative(process.cwd(), OUT) + ' (' + glb.length + ' bytes)');
}

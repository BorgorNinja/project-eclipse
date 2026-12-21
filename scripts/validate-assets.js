#!/usr/bin/env node
/* Project Eclipse asset validator (Node built-ins only).
 *
 * - Checks each assets/operators/<id>/operator.json against the plan budgets.
 * - Parses the operator's GLB: triangles, deforming bones, blendshapes,
 *   textures, and download size. No decoder dependencies.
 * - Requires a ledger row in assets/LEDGER.json with an allowed license.
 * - Scans shipped files (git-tracked or not ignored) for excluded content:
 *   Mambo, Cygames, and PMX/PMD/VMD files. Checks index.html's local references.
 *
 * Usage: node scripts/validate-assets.js   (exit code 1 on any error)
 */
'use strict';
const fs = require('fs');
const path = require('path');
const cp = require('child_process');

const ROOT = path.join(__dirname, '..');
const OPERATORS = path.join(ROOT, 'assets', 'operators');
const LEDGER_FILE = path.join(ROOT, 'assets', 'LEDGER.json');

const BUDGET = {
  lod0TrisMin: 45000,
  lod0TrisMax: 60000,
  bonesMax: 32,
  secondaryBonesMax: 12,
  expressions: 4,
  textureMaxSize: 2048,
  texturesMax: 8,
  downloadMaxBytes: 12 * 1024 * 1024
};
const CORE_BONES = ['Root', 'Hips', 'Spine', 'Chest', 'Neck', 'Head',
  'LeftShoulder', 'LeftUpperArm', 'LeftLowerArm', 'LeftHand',
  'RightShoulder', 'RightUpperArm', 'RightLowerArm', 'RightHand',
  'LeftUpperLeg', 'LeftLowerLeg', 'LeftFoot',
  'RightUpperLeg', 'RightLowerLeg', 'RightFoot'];
const STAGES = ['placeholder', 'production'];
const ALLOWED_LICENSES = ['MIT', 'CC0-1.0', 'CC-BY-4.0', 'Project-owned'];
const LEDGER_STATUSES = ['approved', 'pending', 'local-only', 'excluded'];
const EXCLUDED_TEXT = /mambo|cygames/i;
const EXCLUDED_FILE = /\.(pmx|pmd|vmd|vpd)$/i;

const normName = (s) => String(s).replace(/[\s_.-]/g, '').toLowerCase();
const CORE_KEYS = CORE_BONES.map(normName);
const isPow2 = (n) => n > 0 && (n & (n - 1)) === 0;
const mb = (bytes) => (bytes / (1024 * 1024)).toFixed(2);

function readGlb(buf) {
  if (buf.length < 20 || buf.toString('ascii', 0, 4) !== 'glTF') throw new Error('not a GLB file');
  const version = buf.readUInt32LE(4);
  if (version !== 2) throw new Error('GLB version ' + version + ' (need 2)');
  const declared = buf.readUInt32LE(8);
  if (declared !== buf.length) throw new Error('GLB header length ' + declared + ' does not match file size ' + buf.length);
  let json = null, bin = null, off = 12;
  while (off + 8 <= buf.length) {
    const len = buf.readUInt32LE(off);
    const type = buf.toString('ascii', off + 4, off + 8);
    const body = buf.subarray(off + 8, off + 8 + len);
    if (body.length !== len) throw new Error('truncated GLB chunk');
    if (type === 'JSON') json = JSON.parse(body.toString('utf8'));
    else if (type === 'BIN\0') bin = body;
    off += 8 + len;
  }
  if (!json) throw new Error('GLB has no JSON chunk');
  return { json, bin };
}

function imageSize(buf) {
  if (buf.length >= 24 && buf.readUInt32BE(0) === 0x89504e47) {
    return { width: buf.readUInt32BE(16), height: buf.readUInt32BE(20), format: 'png' };
  }
  if (buf.length > 4 && buf[0] === 0xff && buf[1] === 0xd8) {
    let i = 2;
    while (i + 4 <= buf.length) {
      if (buf[i] !== 0xff) return null;
      const m = buf[i + 1];
      if (m === 0xff) { i += 1; continue; }
      if (m === 0xd8 || m === 0x01 || (m >= 0xd0 && m <= 0xd9)) { i += 2; continue; }
      if (m >= 0xc0 && m <= 0xcf && m !== 0xc4 && m !== 0xc8 && m !== 0xcc) {
        return { width: buf.readUInt16BE(i + 7), height: buf.readUInt16BE(i + 5), format: 'jpeg' };
      }
      i += 2 + buf.readUInt16BE(i + 2);
    }
  }
  return null;
}

function countTriangles(json) {
  let tris = 0;
  for (const mesh of json.meshes || []) {
    for (const p of mesh.primitives || []) {
      const mode = p.mode === undefined ? 4 : p.mode;
      const accessor = p.indices !== undefined ? p.indices : p.attributes.POSITION;
      const count = json.accessors[accessor].count;
      if (mode === 4) tris += Math.floor(count / 3);
      else if (mode === 5 || mode === 6) tris += Math.max(0, count - 2);
    }
  }
  return tris;
}

function glbStats(buf, dir) {
  const { json, bin } = readGlb(buf);
  const nodeName = (i) => (json.nodes && json.nodes[i] && json.nodes[i].name) || 'node' + i;
  const joints = [];
  const seen = new Set();
  for (const skin of json.skins || []) {
    for (const j of skin.joints) {
      if (!seen.has(j)) { seen.add(j); joints.push(nodeName(j)); }
    }
  }
  const morphNames = [];
  let unnamedMorphs = 0;
  for (const mesh of json.meshes || []) {
    const names = (mesh.extras && mesh.extras.targetNames) || [];
    for (const prim of mesh.primitives || []) {
      unnamedMorphs += Math.max(0, (prim.targets || []).length - names.length);
    }
    for (const n of names) if (!morphNames.includes(n)) morphNames.push(n);
  }
  let externalBytes = 0;
  const images = (json.images || []).map((img, i) => {
    const name = img.name || img.uri || 'image' + i;
    let data = null;
    if (img.bufferView !== undefined) {
      const bv = json.bufferViews[img.bufferView];
      const start = bv.byteOffset || 0;
      data = bin ? bin.subarray(start, start + bv.byteLength) : null;
    } else if (img.uri && img.uri.startsWith('data:')) {
      data = Buffer.from(img.uri.slice(img.uri.indexOf(',') + 1), 'base64');
    } else if (img.uri) {
      const file = path.join(dir, decodeURIComponent(img.uri));
      if (!fs.existsSync(file)) return { name, error: 'external file not found: ' + img.uri };
      data = fs.readFileSync(file);
      externalBytes += data.length;
    }
    if (!data) return { name, error: 'no image data' };
    const size = imageSize(data);
    if (!size) return { name, error: 'unknown image format (PNG or JPEG only)' };
    return { name, width: size.width, height: size.height };
  });
  return {
    triangles: countTriangles(json),
    joints,
    skins: (json.skins || []).length,
    morphNames,
    unnamedMorphs,
    images,
    extensionsRequired: json.extensionsRequired || [],
    bytes: buf.length,
    externalBytes
  };
}

function checkBudgets(s) {
  const errors = [], warnings = [];
  const prod = s.stage === 'production';
  if (!s.skins) errors.push('no skin: operators must be skinned');
  if (s.extensionsRequired.length) errors.push('needs GLB extensions the engine cannot decode: ' + s.extensionsRequired.join(', '));
  if (s.triangles > BUDGET.lod0TrisMax) errors.push('LOD0 has ' + s.triangles + ' triangles (max ' + BUDGET.lod0TrisMax + ')');
  else if (prod && s.triangles < BUDGET.lod0TrisMin) errors.push('LOD0 has ' + s.triangles + ' triangles (production minimum ' + BUDGET.lod0TrisMin + ')');
  const missing = CORE_BONES.filter((b) => !s.joints.some((j) => normName(j) === normName(b)));
  if (missing.length) errors.push('missing core bones: ' + missing.join(', '));
  if (s.joints.length > BUDGET.bonesMax) errors.push(s.joints.length + ' deforming bones (max ' + BUDGET.bonesMax + ')');
  const secondary = s.joints.filter((j) => !CORE_KEYS.includes(normName(j))).length;
  if (secondary > BUDGET.secondaryBonesMax) errors.push(secondary + ' secondary bones (max ' + BUDGET.secondaryBonesMax + ')');
  if (s.unnamedMorphs) errors.push(s.unnamedMorphs + ' blendshape(s) without names (use mesh.extras.targetNames)');
  const expressions = s.morphNames.filter((n) => /^expr_/i.test(n)).length;
  if (expressions !== BUDGET.expressions) errors.push(expressions + ' expr_* blendshapes (need ' + BUDGET.expressions + ')');
  if (!s.morphNames.some((n) => n.toLowerCase() === 'grip')) errors.push('missing "grip" blendshape');
  if (s.images.length > BUDGET.texturesMax) errors.push(s.images.length + ' textures (max ' + BUDGET.texturesMax + ')');
  for (const im of s.images) {
    if (im.error) { errors.push('texture ' + im.name + ': ' + im.error); continue; }
    const dims = im.width + 'x' + im.height;
    if (!isPow2(im.width) || !isPow2(im.height)) errors.push('texture ' + im.name + ' is ' + dims + ' (sides must be powers of two)');
    else if (Math.max(im.width, im.height) > BUDGET.textureMaxSize) errors.push('texture ' + im.name + ' is ' + dims + ' (max ' + BUDGET.textureMaxSize + ')');
  }
  const total = s.bytes + (s.externalBytes || 0);
  if (total > BUDGET.downloadMaxBytes) errors.push('download is ' + mb(total) + ' MB (max ' + mb(BUDGET.downloadMaxBytes) + ' MB)');
  return { errors, warnings };
}

function walk(dir, base, out) {
  for (const ent of fs.readdirSync(dir, { withFileTypes: true })) {
    if (ent.name === '.git' || ent.name === 'node_modules') continue;
    const full = path.join(dir, ent.name);
    if (ent.isDirectory()) walk(full, base, out);
    else out.push(path.relative(base, full).split(path.sep).join('/'));
  }
  return out;
}

function shippedFiles() {
  let list;
  try {
    list = cp.execFileSync('git', ['ls-files', '-co', '--exclude-standard'], {
      cwd: ROOT, encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore']
    }).split('\n').filter(Boolean);
  } catch (e) {
    list = walk(ROOT, ROOT, []);
  }
  return list.filter((f) => fs.existsSync(path.join(ROOT, f)));
}

const isRuntime = (f) => f === 'index.html' || /^(js|css)\//.test(f);

function scanExcluded(files, errors) {
  for (const f of files) {
    if (EXCLUDED_FILE.test(f) || EXCLUDED_TEXT.test(path.basename(f))) errors.push('excluded file in the build: ' + f);
    if (!isRuntime(f)) continue;
    fs.readFileSync(path.join(ROOT, f), 'utf8').split('\n').forEach((line, i) => {
      if (EXCLUDED_TEXT.test(line)) errors.push(f + ':' + (i + 1) + ' contains excluded content');
    });
  }
}

function checkReferences(errors) {
  const html = fs.readFileSync(path.join(ROOT, 'index.html'), 'utf8');
  const re = /(?:src|href)="([^"]+)"/g;
  let m;
  while ((m = re.exec(html))) {
    const ref = m[1];
    if (/^(https?:|data:|#|mailto:|\/\/)/.test(ref)) continue;
    if (!fs.existsSync(path.join(ROOT, ref.split('?')[0]))) errors.push('index.html references a missing file: ' + ref);
  }
}

function loadLedger(errors) {
  const byId = {};
  let entries = [];
  try {
    entries = JSON.parse(fs.readFileSync(LEDGER_FILE, 'utf8')).entries || [];
  } catch (e) {
    errors.push('assets/LEDGER.json: ' + e.message);
  }
  for (const e of entries) {
    if (!e.id || byId[e.id]) errors.push('ledger entry id missing or duplicated: ' + e.id);
    if (!LEDGER_STATUSES.includes(e.status)) errors.push('ledger "' + e.id + '" has unknown status "' + e.status + '"');
    if (e.id) byId[e.id] = e;
  }
  return byId;
}

function validateOperator(id, ledger, errors, warnings, report) {
  const dir = path.join(OPERATORS, id);
  const err = (msg) => errors.push(id + ': ' + msg);
  const warn = (msg) => warnings.push(id + ': ' + msg);
  let m;
  try {
    m = JSON.parse(fs.readFileSync(path.join(dir, 'operator.json'), 'utf8'));
  } catch (e) {
    err('operator.json: ' + e.message);
    return;
  }
  if (m.id !== id) err('manifest id "' + m.id + '" must match the folder name');
  if (!m.displayName || !m.role) err('displayName and role are required');
  if (!STAGES.includes(m.stage)) err('stage must be one of ' + STAGES.join(', '));
  const entry = ledger[m.ledger];
  if (!entry) {
    err('ledger id "' + m.ledger + '" is not in assets/LEDGER.json');
  } else {
    if (entry.status === 'excluded' || entry.status === 'local-only') err('ledger "' + entry.id + '" is ' + entry.status + ' and cannot ship');
    if (entry.status === 'pending') (m.stage === 'production' ? err : warn)('ledger "' + entry.id + '" is pending');
    if (!ALLOWED_LICENSES.includes(entry.license)) err('license "' + entry.license + '" is not on the allowlist');
  }
  const rel = m.files && m.files.model;
  if (typeof rel !== 'string' || !/\.glb$/i.test(rel)) { err('files.model must name a .glb file'); return; }
  const file = path.resolve(dir, rel);
  if (!file.startsWith(dir + path.sep) || !fs.existsSync(file)) { err('model not found inside the operator folder: ' + rel); return; }
  let stats;
  try {
    stats = glbStats(fs.readFileSync(file), path.dirname(file));
  } catch (e) {
    err('GLB: ' + e.message);
    return;
  }
  const budget = checkBudgets(Object.assign({ stage: m.stage }, stats));
  budget.errors.forEach(err);
  budget.warnings.forEach(warn);
  report.push({
    id,
    stage: m.stage,
    triangles: stats.triangles,
    bones: stats.joints.length,
    textures: stats.images.length,
    kb: Math.round((stats.bytes + stats.externalBytes) / 1024)
  });
}

function runAll() {
  const errors = [], warnings = [], report = [];
  const ledger = loadLedger(errors);
  scanExcluded(shippedFiles(), errors);
  checkReferences(errors);
  const ids = fs.existsSync(OPERATORS)
    ? fs.readdirSync(OPERATORS, { withFileTypes: true }).filter((d) => d.isDirectory()).map((d) => d.name).sort()
    : [];
  if (!ids.length) warnings.push('no operators found in assets/operators/');
  for (const id of ids) validateOperator(id, ledger, errors, warnings, report);
  return { errors, warnings, report };
}

function main() {
  const r = runAll();
  for (const row of r.report) {
    console.log('  ' + row.id.padEnd(14) + ' ' + row.stage.padEnd(12) + ' tris ' + String(row.triangles).padStart(6) +
      '  bones ' + row.bones + '  textures ' + row.textures + '  ' + row.kb + ' KB');
  }
  for (const w of r.warnings) console.log('WARN  ' + w);
  for (const e of r.errors) console.log('ERROR ' + e);
  const ok = r.errors.length === 0;
  console.log(ok
    ? 'asset validation passed (' + r.report.length + ' operator' + (r.report.length === 1 ? '' : 's') + ')'
    : 'asset validation FAILED: ' + r.errors.length + ' error(s)');
  process.exitCode = ok ? 0 : 1;
}

if (require.main === module) main();

module.exports = { BUDGET, CORE_BONES, readGlb, imageSize, countTriangles, glbStats, checkBudgets, runAll };

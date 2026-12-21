/*
 * BloxIt - js/render.js
 * Rendering engine: raw WebGL1 via the low-level BF.GL / BF.GLMath
 * module (gl.js) - no external graphics library is used anywhere.
 *
 * Depends on core.js: BF.game (DataModel with Workspace/Lighting),
 * BF.Vector3 / BF.Color3, instances with GetDescendants(), _id, ClassName.
 * Instances marked runtime are SKIPPED (_runtime===true, a runtime
 * ancestor, or membership in core's BF._runtime WeakSet via
 * BF.markRuntime - network.js character models use the WeakSet):
 * avatars are separate rigs built by createAvatar(), never synced parts.
 *
 * =====================================================================
 * CONVENTIONS (integrator MUST read - two different "yaw"s exist)
 * =====================================================================
 * 1) CAMERA yaw (first-person / studio mouse-look Euler, order 'YXZ'):
 *      camera.rotation.x = pitch, camera.rotation.y = yaw
 *      forward = (-sin(yaw)*cos(pitch), sin(pitch), -cos(yaw)*cos(pitch))
 *    Verified against Rx/Ry: (0,0,-1) --Rx(pitch)--> (0,sin,-cos)
 *    --Ry(yaw)--> (-sin(yaw)cos(pitch), sin(pitch), -cos(yaw)cos(pitch)).
 *    Positive pitch looks UP.
 *
 * 2) AVATAR / character yaw (rig facing):
 *      rig faces local +Z. group.rotation.y = yaw.
 *      forward = (sin(yaw), 0, cos(yaw))          <-- NOTE: opposite sign!
 *    So to face movement dir d: yaw = atan2(d.x, d.z).
 *    charYaw = camYaw + PI (mod 2PI), and vice versa.
 *
 * 3) updatePlayerCamera() yaw is ALWAYS CAMERA yaw (convention 1,
 *    in BOTH modes - matching main.js cam.yaw, "yaw 0 faces -Z",
 *    passed unchanged for first/third):
 *    - mode 'first' : pitch = look pitch (positive = look up).
 *    - mode 'third' : pitch = camera ELEVATION (positive = camera
 *      above the character; opposite sign to a first-person
 *      "look up" pitch for the same mouse variable). main.js passes
 *      elevation = 0.35 - mousePitch for third person.
 *        forwardXZ = (-sin(yaw), -cos(yaw))          (camera facing)
 *        camPos = charPos - forwardXZ*cos(pitch)*dist
 *                 + (0, sin(pitch)*dist + 2, 0)      (behind + above)
 *        lookAt = charPos + (0,1.5,0) + forwardXZ*4
 *    A character facing camera-forward has avatar yaw = camYaw+PI
 *    (convention 2); main.js computes that as atan2(vx, vz).
 *
 * 4) Part transforms in sync() are WORLD transforms straight from
 *    Position / CFrame {yaw,pitch,roll rad}, rotation order 'YXZ'
 *    (model = T * Ry * Rx * Rz * S via BF.GLMath.fromTRS). Parent
 *    Model/Folder transforms are ignored (Model/Folder create no mesh).
 *
 * 5) Avatar rigs: origin at FEET, total height 5 studs
 *    (legs 0..1.2, torso 1.2..3.2, head 3.2..4.6, hair cap ..5.0).
 *    rig.update(posCenter, yaw): group.position = posCenter-(0,2.5,0).
 *    parts.LeftArm/RightArm/LeftLeg/RightLeg are PIVOT facades (their
 *    rotation.x is the swing); parts.Head/Torso/Hair are facades with
 *    a visible flag. All limb geometry is the shared unit box scaled
 *    through the model matrix.
 *
 * 6) PERF (see js/perf.js, BF.Perf - may be absent, see fallbacks):
 *    Frame order: updateCamera -> sync() -> [optional]
 *    BF.Perf.applyToRenderer(renderer,...) -> render(). sync() computes
 *    a baseline tier/visibility/shadow pass; applyToRenderer AFTER sync
 *    may override entry.mesh.visible/castShadow/tier (entry.mesh is a
 *    plain {visible, castShadow, position, rotation, scale} facade) and
 *    call setTierLOD(entry, tier); next sync() resets the baseline.
 *    Tiers: 0 FULL (<=lodNear), 1 NEAR (<=lodMid), 2 MID
 *    (<=renderDistance), 3 CULLED (>renderDistance or Perf says so).
 *
 * Performance design (4GB RAM / early-2010 tricks): shared unit
 * geometry per shape|segments (Ball/Cylinder 24->14->8 segs), draw-param
 * cache FIFO-capped at 256, zero-alloc sync (preallocated model matrices,
 * squared distances, timestamp marking), DPR capped 1.25 + renderScale
 * [0.4,1] pixelated upscale, one 1024/2048 shadow map with FULL-tier
 * casters only, fog end clamped to renderDistance (pop-in masking).
 */
(function (global) {
'use strict';
var BF = global.BF || (global.BF = {});
/* Small numeric / type helpers (ES2019-safe, no ?. / ??) */
function clamp(v, min, max) { return v < min ? min : (v > max ? max : v); }
function num(v, def) {
  var n = (typeof v === 'number') ? v : parseFloat(v);
  return isFinite(n) ? n : def;
}
function firstNum() {
  for (var i = 0; i < arguments.length; i++) {
    var n = num(arguments[i], NaN);
    if (isFinite(n)) return n;
  }
  return undefined;
}
function clamp01(v) { return clamp(num(v, 0), 0, 1); }
/* BF.Vector3 may be a class, a factory, or .new(); try them in order. */
function makeVec3(x, y, z) {
  var Ctor = BF && BF.Vector3;
  if (Ctor) {
    var v;
    try { v = new Ctor(x, y, z); if (v && isFinite(v.x) && isFinite(v.y) && isFinite(v.z)) return v; } catch (e) {}
    try { v = new Ctor({ x: x, y: y, z: z }); if (v && isFinite(v.x) && isFinite(v.y) && isFinite(v.z)) return v; } catch (e2) {}
    if (typeof Ctor.new === 'function') {
      try { v = Ctor.new(x, y, z); if (v && isFinite(v.x) && isFinite(v.y) && isFinite(v.z)) return v; } catch (e3) {}
    }
    try { v = Ctor(x, y, z); if (v && isFinite(v.x) && isFinite(v.y) && isFinite(v.z)) return v; } catch (e4) {}
  }
  return { x: x, y: y, z: z };
}
/* Zero-alloc readers into a reused plain {x,y,z} object. */
function readVec3Into(out, v, dx, dy, dz) {
  if (v === null || v === undefined) { out.x = num(dx, 0); out.y = num(dy, 0); out.z = num(dz, 0); return out; }
  if (typeof v === 'number') { out.x = v; out.y = v; out.z = v; return out; }
  if (Object.prototype.toString.call(v) === '[object Array]' && v.length >= 3) {
    out.x = num(v[0], num(dx, 0)); out.y = num(v[1], num(dy, 0)); out.z = num(v[2], num(dz, 0)); return out;
  }
  var x = firstNum(v.x, v.X), y = firstNum(v.y, v.Y), z = firstNum(v.z, v.Z);
  if (x === undefined && y === undefined && z === undefined) {
    var nested = v.Position || v.position;
    if (nested && nested !== v) return readVec3Into(out, nested, dx, dy, dz);
  }
  out.x = (x === undefined) ? num(dx, 0) : x;
  out.y = (y === undefined) ? num(dy, 0) : y;
  out.z = (z === undefined) ? num(dz, 0) : z;
  return out;
}
function readVec3(v, dx, dy, dz) { return readVec3Into({ x: 0, y: 0, z: 0 }, v, dx, dy, dz); }
function positionOfInto(out, inst) {
  if (!inst) { out.x = 0; out.y = 0; out.z = 0; return out; }
  if (inst.Position) return readVec3Into(out, inst.Position, 0, 0, 0);
  var cf = inst.CFrame || inst.cframe;
  if (cf && (cf.Position || cf.position)) return readVec3Into(out, cf.Position || cf.position, 0, 0, 0);
  if (inst.position) return readVec3Into(out, inst.position, 0, 0, 0);
  return readVec3Into(out, inst, 0, 0, 0); /* vector-like inst, else zeros */
}
function sizeOfInto(out, inst) {
  var s = inst && (inst.Size || inst.size);
  if (s) return readVec3Into(out, s, 1, 1, 1);
  out.x = 1; out.y = 1; out.z = 1; return out;
}
/* Argument that may be a Vector3, {x,y,z}, or an instance with .Position */
function readPosArg(v) {
  if (v && typeof v === 'object' && v.Position) return readVec3(v.Position, 0, 0, 0);
  return readVec3(v, 0, 0, 0);
}
function rotationOfInto(out, inst) {
  var yaw = 0, pitch = 0, roll = 0;
  var cf = inst && (inst.CFrame || inst.cframe);
  if (cf && typeof cf === 'object') {
    var y1 = firstNum(cf.yaw, cf.Yaw, cf.heading);
    var p1 = firstNum(cf.pitch, cf.Pitch);
    var r1 = firstNum(cf.roll, cf.Roll);
    yaw = (y1 === undefined) ? 0 : y1;
    pitch = (p1 === undefined) ? 0 : p1;
    roll = (r1 === undefined) ? 0 : r1;
    if (y1 === undefined && cf.rotation && typeof cf.rotation === 'object') {
      var ry = firstNum(cf.rotation.y, cf.rotation.Y);
      var rx = firstNum(cf.rotation.x, cf.rotation.X);
      var rz = firstNum(cf.rotation.z, cf.rotation.Z);
      yaw = (ry === undefined) ? 0 : ry;
      pitch = (rx === undefined) ? 0 : rx;
      roll = (rz === undefined) ? 0 : rz;
    }
  } else if (inst) {
    var y2 = firstNum(inst.Yaw, inst.yaw), p2 = firstNum(inst.Pitch, inst.pitch), r2 = firstNum(inst.Roll, inst.roll);
    yaw = (y2 === undefined) ? 0 : y2;
    pitch = (p2 === undefined) ? 0 : p2;
    roll = (r2 === undefined) ? 0 : r2;
  }
  out.yaw = yaw; out.pitch = pitch; out.roll = roll;
  return out;
}
/* Colour helpers */
var DEF_PART_COLOR = { r: 0.75, g: 0.75, b: 0.75 };
function readColorInto(out, v, def) {
  var d = def || DEF_PART_COLOR;
  if (v === null || v === undefined) { out.r = d.r; out.g = d.g; out.b = d.b; return out; }
  if (typeof v === 'number' && isFinite(v)) {
    if (v <= 1) { out.r = v; out.g = v; out.b = v; return out; } /* grey */
    var n = Math.floor(v);
    out.r = ((n >> 16) & 255) / 255; out.g = ((n >> 8) & 255) / 255; out.b = (n & 255) / 255;
    return out;
  }
  if (typeof v === 'string') {
    var s = v.replace('#', '');
    if (/^[0-9a-fA-F]{6}$/.test(s)) {
      var m = parseInt(s, 16);
      out.r = ((m >> 16) & 255) / 255; out.g = ((m >> 8) & 255) / 255; out.b = (m & 255) / 255;
      return out;
    }
    out.r = d.r; out.g = d.g; out.b = d.b; return out;
  }
  if (Object.prototype.toString.call(v) === '[object Array]' && v.length >= 3) {
    out.r = clamp01(v[0]); out.g = clamp01(v[1]); out.b = clamp01(v[2]); return out;
  }
  var r = firstNum(v.r, v.R, v.red, v.Red);
  var g = firstNum(v.g, v.G, v.green, v.Green);
  var b = firstNum(v.b, v.B, v.blue, v.Blue);
  if (r === undefined && g === undefined && b === undefined && v.Color) return readColorInto(out, v.Color, d);
  out.r = clamp01(r === undefined ? d.r : r);
  out.g = clamp01(g === undefined ? d.g : g);
  out.b = clamp01(b === undefined ? d.b : b);
  return out;
}
function readColor(v, def) { return readColorInto({ r: 0, g: 0, b: 0 }, v, def); }
function rgbByte(v) { return Math.round(clamp01(v) * 255); }
function rgbToHexNum(rgb) { return (rgbByte(rgb.r) << 16) | (rgbByte(rgb.g) << 8) | rgbByte(rgb.b); }
function hexNumToKey(n) { var s = (n >>> 0).toString(16); while (s.length < 6) s = '0' + s; return s; }
function cssRgba(rgb, alpha) {
  return 'rgba(' + rgbByte(rgb.r) + ',' + rgbByte(rgb.g) + ',' + rgbByte(rgb.b) + ',' + clamp01(alpha) + ')';
}
function luminance(rgb) { return 0.2126 * clamp01(rgb.r) + 0.7152 * clamp01(rgb.g) + 0.0722 * clamp01(rgb.b); }
/* Instance helpers */
function classNameOf(inst) {
  if (!inst || typeof inst !== 'object') return '';
  var c = inst.ClassName || inst.className || inst._className || inst.__className;
  if (typeof c === 'string') return c;
  var fn = inst.GetClassName || inst.getClassName;
  if (typeof fn === 'function') { try { var g = fn.call(inst); if (typeof g === 'string') return g; } catch (e) {} }
  return '';
}
function instanceIsA(inst, name) {
  if (!inst) return false;
  var fn = inst.IsA || inst.isA;
  if (typeof fn === 'function') { try { return !!fn.call(inst, name); } catch (e) {} }
  return classNameOf(inst) === name;
}
function getChildren(inst) {
  if (!inst || typeof inst !== 'object') return [];
  var fn = inst.GetChildren || inst.getChildren;
  if (typeof fn === 'function') { try { var r = fn.call(inst); if (r) return r; } catch (e) {}
  }
  if (Object.prototype.toString.call(inst.Children) === '[object Array]') return inst.Children;
  if (Object.prototype.toString.call(inst._children) === '[object Array]') return inst._children;
  return [];
}
function collectDescendants(root, out) {
  out = out || [];
  var ch = getChildren(root);
  for (var i = 0; i < ch.length; i++) { out.push(ch[i]); collectDescendants(ch[i], out); }
  return out;
}
function isDestroyed(inst) {
  if (!inst) return true;
  if (inst.Destroyed === true || inst._destroyed === true || inst.destroyed === true) return true;
  var fn = inst.IsDestroyed || inst.isDestroyed;
  if (typeof fn === 'function') { try { if (fn.call(inst)) return true; } catch (e) {} }
  return false;
}
function runtimeSet() {
  try { return (global.BF && global.BF._runtime) || (BF && BF._runtime) || null; } catch (e) { return null; }
}
/* Runtime = _runtime property on self/ancestor OR membership in
 * core's BF._runtime WeakSet (BF.markRuntime; network.js marks its
 * character models this way - they are NOT _runtime properties). */
function hasRuntimeFlag(inst, rtSet) {
  var cur = inst, depth = 0;
  var set = (rtSet !== undefined) ? rtSet : runtimeSet();
  var hasFn = !!(set && typeof set.has === 'function');
  while (cur && typeof cur === 'object' && depth < 24) {
    if (cur._runtime === true) return true;
    if (hasFn) { try { if (set.has(cur)) return true; } catch (e) {} }
    cur = cur.Parent || cur.parent || null;
    depth++;
  }
  return false;
}
function renderKeyOf(inst, owner) {
  var id = inst._id;
  if (id === undefined || id === null) id = inst.Guid || inst.guid || inst._guid;
  if (id !== undefined && id !== null) return String(id);
  if (inst._bfRenderId) return String(inst._bfRenderId);
  owner._idCounter = (owner._idCounter || 0) + 1;
  var k = 'bf-instance-' + owner._idCounter;
  try { inst._bfRenderId = k; } catch (e) {}
  return k;
}
function normalizeShape(raw) {
  var s = String(raw || 'Block').toLowerCase();
  if (s === 'ball' || s === 'sphere') return 'Ball';
  if (s === 'cylinder') return 'Cylinder';
  if (s === 'wedge' || s === 'cornerwedge') return 'Wedge';
  return 'Block';
}

/* ------------------------------------------------------------------ */
/* PERF fallback (identical values to perf.js settings if BF.Perf     */
/* is absent at call time; looked up dynamically on every use).       */
/* ------------------------------------------------------------------ */
var PERF_DEFAULTS = { renderDistance: 260, lodNear: 45, lodMid: 110, shadowDistance: 70 };
var SEG_BY_TIER = [24, 14, 8, 8]; /* FULL / NEAR / MID / CULLED */
var MATERIAL_CACHE_CAP = 256;
function perfApi() {
  try { return (global.BF && global.BF.Perf) || (BF && BF.Perf) || null; } catch (e) { return null; }
}
function neededSegments(shape, tier, perf) {
  if (shape !== 'Ball' && shape !== 'Cylinder') return 0;
  var t = clamp(Math.round(num(tier, 0)), 0, 3);
  if (perf && typeof perf.segmentsFor === 'function') {
    try {
      var s = Math.round(num(perf.segmentsFor(shape, t), NaN));
      if (isFinite(s) && s >= 3) return s;
    } catch (e) {}
  }
  return SEG_BY_TIER[t];
}
function fallbackTier(distSq, nearSq, midSq, renderSq) {
  return (distSq <= nearSq) ? 0 : (distSq <= midSq ? 1 : (distSq <= renderSq ? 2 : 3));
}
/* Procedural 128px canvas textures via BF.GL.createTexture (repeat).   */
/* Material maps are luminance-style (texMode 1 = multiply by colour);  */
/* texMode 2 = texture RGB is the colour (avatar face, spawn disc).     */
function makeCanvas(w, h) {
  var canvas = document.createElement('canvas');
  canvas.width = w; canvas.height = h;
  return canvas;
}
function seededRandom(seed) {
  var s = (seed >>> 0) || 1;
  return function () { s = (s * 1664525 + 1013904223) >>> 0; return s / 4294967296; };
}
function paintStuds(ctx, size, alpha) {
  var n = 4, step = size / n, radius = size * 0.095;
  ctx.save();
  for (var ix = 0; ix < n; ix++) {
    for (var iy = 0; iy < n; iy++) {
      var cx = step * ix + step / 2, cy = step * iy + step / 2;
      ctx.globalAlpha = alpha;
      ctx.fillStyle = 'rgb(120,120,120)';
      ctx.beginPath(); ctx.arc(cx, cy + radius * 0.18, radius, 0, Math.PI * 2); ctx.fill();
      var grad = ctx.createRadialGradient(cx - radius * 0.35, cy - radius * 0.35, radius * 0.15, cx, cy, radius);
      grad.addColorStop(0, 'rgb(255,255,255)');
      grad.addColorStop(0.75, 'rgb(238,238,238)');
      grad.addColorStop(1, 'rgb(205,205,205)');
      ctx.fillStyle = grad;
      ctx.beginPath(); ctx.arc(cx, cy, radius, 0, Math.PI * 2); ctx.fill();
      ctx.globalAlpha = alpha * 0.5;
      ctx.strokeStyle = 'rgb(90,90,90)';
      ctx.lineWidth = Math.max(1, size * 0.012);
      ctx.beginPath(); ctx.arc(cx, cy, radius, 0, Math.PI * 2); ctx.stroke();
    }
  }
  ctx.restore();
  ctx.globalAlpha = 1;
}
var TEXTURE_PAINTERS = {
  stud: function (ctx, s) {
    ctx.fillStyle = 'rgb(242,242,242)'; ctx.fillRect(0, 0, s, s);
    paintStuds(ctx, s, 1);
  },
  grass: function (ctx, s, rng) {
    ctx.fillStyle = 'rgb(196,228,168)'; ctx.fillRect(0, 0, s, s);
    var cols = ['rgb(165,205,125)', 'rgb(215,240,185)', 'rgb(180,215,140)', 'rgb(225,248,200)', 'rgb(155,195,115)'];
    for (var i = 0; i < 1100; i++) {
      ctx.fillStyle = cols[Math.floor(rng() * cols.length)];
      ctx.globalAlpha = 0.5 + rng() * 0.5;
      ctx.fillRect(rng() * s, rng() * s, 1 + rng() * 3, 1 + rng() * 4);
    }
    ctx.globalAlpha = 1;
    paintStuds(ctx, s, 0.35); /* classic studs hint, per spec */
  },
  brick: function (ctx, s, rng) {
    ctx.fillStyle = 'rgb(248,244,238)'; ctx.fillRect(0, 0, s, s); /* mortar */
    var rowH = s / 4, brickW = s / 2, mortar = Math.max(2, s * 0.03);
    for (var row = 0; row < 4; row++) {
      var off = (row % 2) ? -brickW / 2 : 0;
      for (var col = -1; col < 3; col++) {
        var v = 205 + Math.floor(rng() * 45);
        ctx.fillStyle = 'rgb(' + v + ',' + Math.round(v * 0.82) + ',' + Math.round(v * 0.74) + ')';
        ctx.fillRect(off + col * brickW + mortar / 2, row * rowH + mortar / 2, brickW - mortar, rowH - mortar);
      }
    }
  },
  wood: function (ctx, s, rng) {
    ctx.fillStyle = 'rgb(238,220,188)'; ctx.fillRect(0, 0, s, s);
    var plankW = s / 4;
    for (var p = 0; p < 4; p++) {
      var v = 215 + Math.floor(rng() * 30);
      ctx.fillStyle = 'rgb(' + v + ',' + Math.round(v * 0.88) + ',' + Math.round(v * 0.7) + ')';
      ctx.fillRect(p * plankW, 0, plankW, s);
      ctx.strokeStyle = 'rgba(110,80,50,0.55)';
      ctx.lineWidth = Math.max(1, s * 0.014);
      ctx.beginPath(); ctx.moveTo(p * plankW + 1, 0); ctx.lineTo(p * plankW + 1, s); ctx.stroke();
      for (var g = 0; g < 7; g++) {
        var gx = p * plankW + 3 + rng() * (plankW - 6);
        ctx.strokeStyle = 'rgba(150,110,65,' + (0.18 + rng() * 0.3) + ')';
        ctx.lineWidth = 1;
        ctx.beginPath(); ctx.moveTo(gx, 0);
        ctx.quadraticCurveTo(gx + (rng() - 0.5) * 8, s / 2, gx + (rng() - 0.5) * 5, s);
        ctx.stroke();
      }
    }
  },
  metal: function (ctx, s, rng) {
    ctx.fillStyle = 'rgb(228,228,231)'; ctx.fillRect(0, 0, s, s);
    for (var i = 0; i < 220; i++) {
      var v = 175 + Math.floor(rng() * 75);
      ctx.strokeStyle = 'rgba(' + v + ',' + v + ',' + (v + 3) + ',' + (0.25 + rng() * 0.5) + ')';
      ctx.lineWidth = rng() < 0.12 ? 2 : 1;
      var y = rng() * s;
      ctx.beginPath(); ctx.moveTo(0, y); ctx.lineTo(s, y + (rng() - 0.5) * 2); ctx.stroke();
    }
  },
  rock: function (ctx, s, rng) {
    ctx.fillStyle = 'rgb(214,214,214)'; ctx.fillRect(0, 0, s, s);
    for (var i = 0; i < 260; i++) {
      var v = 165 + Math.floor(rng() * 85);
      ctx.fillStyle = 'rgba(' + v + ',' + v + ',' + v + ',0.55)';
      ctx.beginPath();
      ctx.arc(rng() * s, rng() * s, 2 + rng() * 9, 0, Math.PI * 2);
      ctx.fill();
    }
    ctx.strokeStyle = 'rgba(95,95,95,0.4)';
    for (var c = 0; c < 9; c++) {
      ctx.lineWidth = 1;
      ctx.beginPath();
      var x = rng() * s, y = rng() * s;
      ctx.moveTo(x, y);
      ctx.lineTo(x + (rng() - 0.5) * 44, y + (rng() - 0.5) * 44);
      ctx.stroke();
    }
  },
  sand: function (ctx, s, rng) {
    ctx.fillStyle = 'rgb(240,224,176)'; ctx.fillRect(0, 0, s, s);
    var cols = ['rgb(225,204,145)', 'rgb(250,238,200)', 'rgb(215,195,135)', 'rgb(235,218,165)'];
    for (var i = 0; i < 1400; i++) {
      ctx.fillStyle = cols[Math.floor(rng() * cols.length)];
      ctx.globalAlpha = 0.4 + rng() * 0.6;
      ctx.fillRect(rng() * s, rng() * s, 1 + rng() * 2, 1 + rng() * 2);
    }
    ctx.globalAlpha = 1;
  }
};
function proceduralCanvas(kind) {
  var size = 128;
  var canvas = makeCanvas(size, size);
  var ctx = canvas.getContext('2d');
  var seed = 7;
  for (var i = 0; i < kind.length; i++) seed = (seed * 31 + kind.charCodeAt(i)) >>> 0;
  TEXTURE_PAINTERS[kind](ctx, size, seededRandom(seed));
  return canvas;
}
function faceCanvas(headRgb) {
  var size = 128;
  var canvas = makeCanvas(size, size);
  var ctx = canvas.getContext('2d');
  ctx.fillStyle = cssRgba(headRgb, 1);
  ctx.fillRect(0, 0, size, size);
  ctx.fillStyle = 'rgb(25,22,18)';
  ctx.beginPath(); ctx.ellipse(42, 50, 6, 11, 0, 0, Math.PI * 2); ctx.fill();
  ctx.beginPath(); ctx.ellipse(86, 50, 6, 11, 0, 0, Math.PI * 2); ctx.fill();
  ctx.strokeStyle = 'rgb(25,22,18)';
  ctx.lineWidth = 6; ctx.lineCap = 'round';
  ctx.beginPath(); ctx.arc(64, 70, 24, Math.PI * 0.18, Math.PI * 0.82); ctx.stroke();
  ctx.fillStyle = 'rgba(255,120,120,0.35)';
  ctx.beginPath(); ctx.ellipse(28, 76, 9, 6, 0, 0, Math.PI * 2); ctx.fill();
  ctx.beginPath(); ctx.ellipse(100, 76, 9, 6, 0, 0, Math.PI * 2); ctx.fill();
  return canvas;
}
function nameCanvas(name) {
  var canvas = makeCanvas(256, 64);
  var ctx = canvas.getContext('2d');
  ctx.clearRect(0, 0, 256, 64);
  var fontSize = 28;
  ctx.font = 'bold ' + fontSize + 'px Arial, sans-serif';
  while (fontSize > 10 && ctx.measureText(name).width > 230) {
    fontSize -= 2;
    ctx.font = 'bold ' + fontSize + 'px Arial, sans-serif';
  }
  ctx.textAlign = 'center';
  ctx.textBaseline = 'middle';
  ctx.lineWidth = 4;
  ctx.strokeStyle = 'rgba(0,0,0,0.75)';
  ctx.strokeText(name, 128, 34);
  ctx.fillStyle = '#ffffff';
  ctx.fillText(name, 128, 34);
  return canvas;
}
function spawnDiscCanvas() {
  var size = 128;
  var canvas = makeCanvas(size, size);
  var ctx = canvas.getContext('2d');
  ctx.clearRect(0, 0, size, size);
  ctx.fillStyle = 'rgb(18,181,165)';
  ctx.beginPath(); ctx.arc(64, 64, 62, 0, Math.PI * 2); ctx.fill();
  ctx.strokeStyle = 'rgba(255,255,255,0.9)';
  ctx.lineWidth = 7;
  ctx.beginPath(); ctx.arc(64, 64, 42, 0, Math.PI * 2); ctx.stroke();
  ctx.lineWidth = 5;
  ctx.beginPath(); ctx.moveTo(64, 10); ctx.lineTo(64, 40); ctx.stroke();
  ctx.beginPath(); ctx.moveTo(64, 88); ctx.lineTo(64, 118); ctx.stroke();
  ctx.beginPath(); ctx.moveTo(10, 64); ctx.lineTo(40, 64); ctx.stroke();
  ctx.beginPath(); ctx.moveTo(88, 64); ctx.lineTo(118, 64); ctx.stroke();
  ctx.fillStyle = 'rgb(255,255,255)';
  ctx.beginPath(); ctx.arc(64, 64, 11, 0, Math.PI * 2); ctx.fill();
  return canvas;
}
/* Best-effort GL texture deletion: gl.js texture handles are opaque;
 * only delete when an internal GL handle field is actually present. */
function tryDeleteGLTexture(R, tex) {
  try {
    if (!R || !R.gl || typeof R.gl.deleteTexture !== 'function' || !tex) return;
    var h = (tex.tex !== undefined && tex.tex !== null) ? tex.tex
      : ((tex.handle !== undefined && tex.handle !== null) ? tex.handle : null);
    if (h !== null && h !== undefined) R.gl.deleteTexture(h);
  } catch (e) {}
}
/* Material classification */
function canonicalMaterial(raw) {
  var s = String(raw || 'Plastic').toLowerCase().replace(/[^a-z]/g, '');
  switch (s) {
    case 'grass': return 'Grass';
    case 'brick': return 'Brick';
    case 'wood': case 'woodplanks': return 'Wood';
    case 'metal': case 'diamondplate': case 'corrodedmetal': return 'Metal';
    case 'rock': case 'slate': case 'granite': case 'pebble': case 'concrete': case 'basalt': return 'Rock';
    case 'sand': return 'Sand';
    case 'neon': return 'Neon';
    case 'glass': case 'ice': return 'Glass';
    case 'forcefield': return 'ForceField';
    case 'smoothplastic': return 'SmoothPlastic';
    case 'plastic': return 'Plastic';
    default: return 'Plain';
  }
}
/* mapKind null = plain colour (texMode 0). */
var MATERIAL_FINISH = {
  Grass: { mapKind: 'grass' },
  Brick: { mapKind: 'brick' },
  Wood: { mapKind: 'wood' },
  Metal: { mapKind: 'metal' },
  Rock: { mapKind: 'rock' },
  Sand: { mapKind: 'sand' },
  Plastic: { mapKind: null },
  SmoothPlastic: { mapKind: null },
  Plain: { mapKind: null }
};

/* ------------------------------------------------------------------ */
/* UDim2 / GUI helpers. Core UDim2 fields are xs,xo,ys,yo (scale/      */
/* offset); nested {X:{Scale,Offset}} shapes are also tolerated.      */
/* ------------------------------------------------------------------ */
function udimParts(u) {
  var d = { xs: 0, xo: 0, ys: 0, yo: 0 };
  if (!u || typeof u !== 'object') return d;
  var xs = firstNum(u.xs, u.scaleX, u.ScaleX, u.sx);
  var xo = firstNum(u.xo, u.offsetX, u.OffsetX, u.ox);
  var ys = firstNum(u.ys, u.scaleY, u.ScaleY, u.sy);
  var yo = firstNum(u.yo, u.offsetY, u.OffsetY, u.oy);
  if (xs === undefined && u.X && typeof u.X === 'object') { xs = firstNum(u.X.Scale, u.X.scale); xo = firstNum(u.X.Offset, u.X.offset); }
  if (ys === undefined && u.Y && typeof u.Y === 'object') { ys = firstNum(u.Y.Scale, u.Y.scale); yo = firstNum(u.Y.Offset, u.Y.offset); }
  if (xs === undefined && u.x && typeof u.x === 'object') { xs = firstNum(u.x.scale, u.x.Scale); xo = firstNum(u.x.offset, u.x.Offset); }
  if (ys === undefined && u.y && typeof u.y === 'object') { ys = firstNum(u.y.scale, u.y.Scale); yo = firstNum(u.y.offset, u.y.Offset); }
  d.xs = (xs === undefined) ? 0 : xs; d.xo = (xo === undefined) ? 0 : xo;
  d.ys = (ys === undefined) ? 0 : ys; d.yo = (yo === undefined) ? 0 : yo;
  return d;
}
function cssLen(scale, offset) {
  if (scale === 0) return offset + 'px';
  if (offset === 0) return (scale * 100) + '%';
  return offset > 0
    ? ('calc(' + (scale * 100) + '% + ' + offset + 'px)')
    : ('calc(' + (scale * 100) + '% - ' + (-offset) + 'px)');
}
function anchorOf(inst) {
  var a = inst && (inst.AnchorPoint || inst.anchorPoint);
  if (!a || typeof a !== 'object') return { x: 0, y: 0 };
  if (Object.prototype.toString.call(a) === '[object Array]') {
    return { x: num(a[0], 0), y: num(a[1], 0) };
  }
  var x = firstNum(a.x, a.X), y = firstNum(a.y, a.Y);
  return { x: (x === undefined) ? 0 : x, y: (y === undefined) ? 0 : y };
}
var GUI_CLASSES = {
  Frame: 1, TextLabel: 1, TextButton: 1, ImageLabel: 1, ImageButton: 1,
  ScrollingFrame: 1, ViewportFrame: 1, ScreenGui: 1
};
function isGuiNode(inst) {
  var cls = classNameOf(inst);
  if (GUI_CLASSES[cls]) return true;
  if (!cls && inst && inst.Position && inst.Size) {
    var p = udimParts(inst.Position), s = udimParts(inst.Size);
    if (p.xs !== undefined && s.xs !== undefined) return true;
  }
  return false;
}
function parseTimeOfDay(v) {
  if (typeof v === 'number' && isFinite(v)) return clamp(v, 0, 24);
  if (typeof v === 'string') {
    var parts = v.split(':');
    if (parts.length >= 1) {
      var h = num(parts[0], NaN);
      if (isFinite(h)) {
        var m = parts.length > 1 ? num(parts[1], 0) : 0;
        var s2 = parts.length > 2 ? num(parts[2], 0) : 0;
        return clamp(h + m / 60 + s2 / 3600, 0, 24);
      }
    }
  }
  return 14; /* sensible mid-afternoon default */
}
/* Column-major affine point transform (selection box corners). */
function xformPoint(m, x, y, z, out, off) {
  var w = m[3] * x + m[7] * y + m[11] * z + m[15];
  var iw = (w !== 0 && isFinite(w)) ? 1 / w : 1;
  out[off] = (m[0] * x + m[4] * y + m[8] * z + m[12]) * iw;
  out[off + 1] = (m[1] * x + m[5] * y + m[9] * z + m[13]) * iw;
  out[off + 2] = (m[2] * x + m[6] * y + m[10] * z + m[14]) * iw;
}
var BOX_CORNERS = [
  [-0.5, -0.5, -0.5], [0.5, -0.5, -0.5], [0.5, 0.5, -0.5], [-0.5, 0.5, -0.5],
  [-0.5, -0.5, 0.5], [0.5, -0.5, 0.5], [0.5, 0.5, 0.5], [-0.5, 0.5, 0.5]
];
var BOX_EDGES = [
  0, 1, 1, 2, 2, 3, 3, 0,
  4, 5, 5, 6, 6, 7, 7, 4,
  0, 4, 1, 5, 2, 6, 3, 7
];
/* Renderer */
function Renderer(container, game, opts) {
  if (!(this instanceof Renderer)) return new Renderer(container, game, opts);
  if (typeof container === 'string') container = document.getElementById(container);
  this.container = container || null;
  this.game = game || null;
  var options = opts || {};
  this._highShadows = !!options.highShadows;

  this.selected = null;
  this.selectionBox = { visible: false };
  this._selVisible = false;
  this.shadowsEnabled = true;
  this.renderScale = 1;
  this.stats = { drawn: 0, culled: 0, tierCounts: [0, 0, 0, 0] };

  /* Perf config cache (filled by _updatePerfCfg from BF.Perf/dynamic). */
  this._cfgRenderDistance = PERF_DEFAULTS.renderDistance;
  this._cfgLodNear = PERF_DEFAULTS.lodNear;
  this._cfgLodMid = PERF_DEFAULTS.lodMid;
  this._cfgShadowDistance = PERF_DEFAULTS.shadowDistance;

  /* Reused temps - the sync hot loop must not allocate. */
  this._tPos = { x: 0, y: 0, z: 0 };
  this._tSize = { x: 1, y: 1, z: 1 };
  this._tRot = { yaw: 0, pitch: 0, roll: 0 };
  this._tRgb = { r: 1, g: 1, b: 1 };
  this._tRgb2 = { r: 1, g: 1, b: 1 };
  this._tApplyPos = { x: 0, y: 0, z: 0 };
  this._camPos = { x: 0, y: 0, z: 0 };
  this._camForward = { x: 0, y: 0, z: -1 };
  this._camRight = { x: 1, y: 0, z: 0 };
  this._camUp = { x: 0, y: 1, z: 0 };
  this._syncFrame = 0;
  this._idCounter = 0;
  this._camMode = 'studio';

  /* Maps / caches */
  this._meshes = new Map();        /* guid(String(_id)) -> entry */
  this._geoCache = new Map();      /* "Shape|segs" -> shared BF.GL geometry */
  this._matCache = new Map();      /* key -> draw-param wrapper (FIFO cap) */
  this._texCache = {};             /* kind -> shared BF.GL texture */
  this._avatars = new Set();       /* live rigs */
  this._guiSignature = null;
  this._guiOnButton = null;
  this._disposed = false;
  this._discParams = null;
  this._discTex = null;
  this._lastPlayerPos = { x: 0, y: 0, z: 0 };
  this._pickParts = [];            /* rebuilt every sync() for pick() */
  this._pickWarned = false;
  this._transScratch = [];         /* transparent entries, reused per render */
  this._discScratch = [];          /* spawn entries needing a disc draw */

  /* Preallocated matrix / array scratch (column-major Float32Array16). */
  this._view = new Float32Array(16);
  this._proj = new Float32Array(16);
  this._lightVP = new Float32Array(16);
  this._mLightView = new Float32Array(16);
  this._mLightOrtho = new Float32Array(16);
  this._mDisc1 = new Float32Array(16);
  this._mDisc2 = new Float32Array(16);
  this._mRoot = new Float32Array(16);
  this._mPiv = new Float32Array(16);
  this._mLoc = new Float32Array(16);
  this._mTmp = new Float32Array(16);
  this._selModel = new Float32Array(16);
  this._selCorners = new Float32Array(24);
  this._selPositions = new Float32Array(72); /* 12 edges, line segments */
  this._viewEye = [0, 0, 0];
  this._viewCenter = [0, 0, 0];
  this._upY = [0, 1, 0];
  this._upX = [1, 0, 0];
  this._focus = [0, 0, 0];
  this._lightEye = [0, 0, 0];
  this._camRightA = [1, 0, 0];
  this._camUpA = [0, 1, 0];
  this._sprCenter = [0, 0, 0];
  this._trPos = [0, 0, 0];
  this._trScale = [1, 1, 1];

  /* Frame lighting state, refreshed by _applyLighting() during sync. */
  this._light = {
    bg: [0.45, 0.65, 0.9],
    fogColor: [0.45, 0.65, 0.9],
    fogNear: 0, fogFar: 0,
    hemiSky: [1, 1, 1],
    hemiGround: [0.54, 0.57, 0.44],
    sunDir: [0.3, 0.9, -0.3],
    sunColor: [1, 1, 1],
    globalShadows: true
  };

  this.studioCam = { target: makeVec3(0, 0, 0), yaw: 0.7, pitch: 0.5, dist: 40 };
  this.playerCam = { yaw: 0, pitch: 0.15, dist: 12, mode: 'third' };

  /* Low-level GL context. BF.GL is required, but only checked here so
   * that merely loading this file (e.g. in Node) never throws. */
  var GL = BF.GL, GLM = BF.GLMath;
  if (!GL || typeof GL.create !== 'function' || !GLM) {
    throw new Error('[BloxIt] render.js: BF.GL / BF.GLMath unavailable (gl.js not loaded); BF.Renderer cannot be constructed.');
  }
  if (typeof document === 'undefined') {
    throw new Error('[BloxIt] render.js: document is unavailable; BF.Renderer cannot be constructed.');
  }
  var antialias = false;
  try { antialias = !!(global.navigator && global.navigator.hardwareConcurrency >= 4); } catch (e) { antialias = false; }
  var canvas = document.createElement('canvas');
  var R = GL.create(canvas, { antialias: antialias });
  if (!R) {
    throw new Error('[BloxIt] render.js: BF.GL.create() returned null (WebGL unavailable); BF.Renderer cannot be constructed.');
  }
  this._gl = R;
  this.renderer = R;          /* compat alias (old field name) */
  this.gl = R.gl || null;
  this.canvas = R.canvas || canvas;
  this.domElement = this.canvas;
  this.domElement.style.display = 'block';
  this.domElement.style.position = 'relative';
  this.domElement.style.width = '100%';
  this.domElement.style.height = '100%';
  this.domElement.style.touchAction = 'none';

  /* Scene facade: main.js only touches scene.remove in a fallback if
   * removeAvatar were missing (it is not), so a no-op suffices. */
  this.scene = { remove: function () {} };

  /* Camera facade (plain object; rotation.x = pitch, rotation.y = yaw,
   * order 'YXZ'; yaw/pitch props mirror rotation for readers). */
  var camObj = {
    position: { x: 0, y: 0, z: 0 },
    rotation: { x: 0, y: 0, z: 0 },
    yaw: 0,
    pitch: 0,
    fov: 70,
    aspect: 1,
    near: 0.1,
    far: 1000,
    getWorldDirection: function (target) {
      var yaw = num(camObj.rotation.y, num(camObj.yaw, 0));
      var pitch = num(camObj.rotation.x, num(camObj.pitch, 0));
      var cp = Math.cos(pitch);
      var fx = -Math.sin(yaw) * cp, fy = Math.sin(pitch), fz = -Math.cos(yaw) * cp;
      if (target && typeof target === 'object') {
        if (Object.prototype.toString.call(target) === '[object Array]') {
          target[0] = fx; target[1] = fy; target[2] = fz;
        } else {
          target.x = fx; target.y = fy; target.z = fz;
        }
      }
      return target;
    }
  };
  this.camera = camObj;

  /* DOM: canvas + GUI overlay inside the (relatively positioned) parent. */
  if (this.container) {
    /* Only force 'relative' when the container is statically positioned COMPUTED-style-wise:
       an inline-style check misses stylesheet positioning (e.g. position:absolute from CSS),
       and forcing relative there collapses absolute-inset containers to content height. */
    var _cpos = '';
    try { _cpos = (this.container.ownerDocument.defaultView.getComputedStyle(this.container).position || ''); } catch (e) { _cpos = this.container.style.position || ''; }
    if (!_cpos || _cpos === 'static') this.container.style.position = 'relative';
    this.container.style.overflow = 'hidden';
    this.container.appendChild(this.domElement);
  }
  this.guiLayer = document.createElement('div');
  this.guiLayer.style.position = 'absolute';
  this.guiLayer.style.top = '0'; this.guiLayer.style.left = '0';
  this.guiLayer.style.right = '0'; this.guiLayer.style.bottom = '0';
  this.guiLayer.style.width = '100%'; this.guiLayer.style.height = '100%';
  this.guiLayer.style.pointerEvents = 'none';
  this.guiLayer.style.overflow = 'hidden';
  this.guiLayer.style.zIndex = '10';
  this.guiLayer.style.fontFamily = 'Arial, sans-serif';
  this.guiLayer.style.userSelect = 'none';
  if (this.container) this.container.appendChild(this.guiLayer);

  /* Pixel ratio: capped at 1.25 by default (4GB laptops), then scaled. */
  if (isFinite(num(options.renderScale, NaN))) this.setRenderScale(options.renderScale);
  else this.setRenderScale(1);

  /* Resize: window listener always, ResizeObserver additionally if present. */
  var self = this;
  this._onResize = function () { self.resize(); };
  if (typeof global.addEventListener === 'function') global.addEventListener('resize', this._onResize);
  this._resizeObserver = null;
  if (typeof ResizeObserver !== 'undefined' && this.container) {
    try {
      this._resizeObserver = new ResizeObserver(function () { self.resize(); });
      this._resizeObserver.observe(this.container);
    } catch (e) { this._resizeObserver = null; }
  }

  this.resize();
  this.updateStudioCamera();
  try { this.sync(); } catch (e) {
    if (global.console && global.console.warn) global.console.warn('[BloxIt] initial sync failed:', e);
  }
}
BF.Renderer = Renderer;
BF.Renderer.create = function (container, game, opts) { return new Renderer(container, game, opts); };
/* Yaw conversion helpers (see header conventions 1/2). */
BF.Renderer.charYawToCamYaw = function (charYaw) { return num(charYaw, 0) + Math.PI; };
BF.Renderer.camYawToCharYaw = function (camYaw) { return num(camYaw, 0) + Math.PI; };
/* Perf config / stats */
Renderer.prototype._updatePerfCfg = function (perf) {
  var s = (perf && perf.settings) || {};
  var rd = num(s.renderDistance, PERF_DEFAULTS.renderDistance);
  var ln = num(s.lodNear, PERF_DEFAULTS.lodNear);
  var lm = num(s.lodMid, PERF_DEFAULTS.lodMid);
  var sd = num(s.shadowDistance, PERF_DEFAULTS.shadowDistance);
  this._cfgRenderDistance = (rd > 0) ? rd : PERF_DEFAULTS.renderDistance;
  this._cfgLodNear = (ln > 0) ? ln : PERF_DEFAULTS.lodNear;
  this._cfgLodMid = (lm > this._cfgLodNear) ? lm : PERF_DEFAULTS.lodMid;
  this._cfgShadowDistance = (sd > 0) ? sd : PERF_DEFAULTS.shadowDistance;
};
Renderer.prototype._resetStats = function () {
  var tc = this.stats.tierCounts;
  tc[0] = 0; tc[1] = 0; tc[2] = 0; tc[3] = 0;
  this.stats.drawn = 0;
  this.stats.culled = 0;
};
/* Live stats object (same reference, refreshed by each sync pass). */
Renderer.prototype.getStats = function () { return this.stats; };
/* Render scale / resize */
Renderer.prototype.setRenderScale = function (s) {
  var v = clamp(num(s, this.renderScale || 1), 0.4, 1);
  this.renderScale = v;
  if (this.domElement) {
    this.domElement.style.imageRendering = (v < 1) ? 'pixelated' : '';
  }
  this._applySize();
  return v;
};
Renderer.prototype.resize = function () {
  if (this._disposed) return;
  this._applySize();
};
/* Pushes the drawing-buffer size (client px * capped DPR * renderScale)
 * into BF.GL and refreshes camera.aspect from CSS pixels. */
Renderer.prototype._applySize = function () {
  if (!this._gl || !this.container) return;
  var w = this.container.clientWidth || 0;
  var h = this.container.clientHeight || 0;
  if (!w || !h) { /* hidden container: keep last sane size, avoid NaN aspect */
    if (this._lastSize && this._lastSize.w) { w = this._lastSize.w; h = this._lastSize.h; }
    else { w = 1; h = 1; }
  }
  this._lastSize = { w: w, h: h };
  var dpr = 1;
  try { dpr = num(global.devicePixelRatio, 1) || 1; } catch (e) { dpr = 1; }
  var scale = Math.min(dpr, 1.25) * (this.renderScale || 1);
  var bw = Math.max(1, Math.round(w * scale));
  var bh = Math.max(1, Math.round(h * scale));
  try { this._gl.resize(bw, bh); } catch (e2) {}
  if (this.camera) this.camera.aspect = w / h;
};

/* ------------------------------------------------------------------ */
/* Geometry cache: ONE shared BF.GL geometry per shape|segments. */
/* ------------------------------------------------------------------ */
Renderer.prototype._getGeometry = function (shape, segs) {
  var effSegs = (shape === 'Ball' || shape === 'Cylinder') ? Math.round(num(segs, 24)) : 0;
  var key = shape + '|' + effSegs;
  var hit = this._geoCache.get(key);
  if (hit) return hit;
  var R = this._gl, geo = null;
  try {
    if (shape === 'Ball' && typeof R.geoSphere === 'function') geo = R.geoSphere(effSegs);
    else if (shape === 'Cylinder' && typeof R.geoCylinder === 'function') geo = R.geoCylinder(effSegs);
    else if (shape === 'Wedge' && typeof R.geoWedge === 'function') geo = R.geoWedge();
    else if (shape === 'Disc' && typeof R.geoDisc === 'function') geo = R.geoDisc();
    else if (typeof R.geoBox === 'function') geo = R.geoBox();
  } catch (e) { geo = null; }
  if (!geo) return null;
  this._geoCache.set(key, geo);
  return geo;
};
/* Swap an entry's geometry if needed. Returns true if swapped. */
Renderer.prototype._swapGeometry = function (entry, shape, segs) {
  var effSegs = (shape === 'Ball' || shape === 'Cylinder') ? segs : 0;
  var key = shape + '|' + effSegs;
  var draw = entry && entry._draw;
  if (!draw) return false;
  if (entry._geoKey === key && draw.geoKey === key && draw.geo) {
    entry._builtShape = shape; entry.lastShape = shape; entry.tierSegs = effSegs;
    return false;
  }
  var geo = this._getGeometry(shape, effSegs);
  if (!geo) return false;
  draw.geo = geo;
  draw.geoKey = key;
  entry._geoKey = key;
  entry._builtShape = shape;
  entry.lastShape = shape;
  entry.tierSegs = effSegs;
  return true;
};
/* setTierLOD(entry, tier): geometry ONLY (records tier/tierSegs);
 * visibility/shadow stay owned by sync()/Perf. No-op if segs unchanged. */
Renderer.prototype.setTierLOD = function (entry, tier) {
  if (!entry || !entry._draw || (!entry.mesh && !entry.mainMesh)) return false;
  var t = clamp(Math.round(num(tier, entry.tier || 0)), 0, 3);
  var perf = perfApi();
  this._updatePerfCfg(perf);
  var shape = entry.lastShape || entry._builtShape || 'Block';
  if (entry.isSpawn) shape = 'Block';
  var segs = neededSegments(shape, t, perf);
  entry.tier = t;
  if (entry._builtShape === shape && entry.tierSegs === segs) return false;
  return this._swapGeometry(entry, shape, segs);
};
Renderer.prototype._shadowAllowed = function (tier, dist, distSq, perf) {
  if (perf && typeof perf.shadowFor === 'function') {
    try { return !!perf.shadowFor(tier, isFinite(dist) ? dist : Math.sqrt(distSq)); } catch (e) {}
  }
  return tier === 0 && distSq <= this._cfgShadowDistance * this._cfgShadowDistance;
};
Renderer.prototype._cosHalfDiag = function () {
  var cam = this.camera;
  if (!cam) return 0.5;
  var tanV = Math.tan((num(cam.fov, 70) * Math.PI / 180) / 2);
  var tanH = tanV * (num(cam.aspect, 1) || 1);
  return 1 / Math.sqrt(1 + tanV * tanV + tanH * tanH);
};
/* Cheap cone test (MID tier only): sphere vs diagonal-FOV cone, using
 * precomputed cos(halfDiag). Slightly conservative = never false-culls
 * anything that could be on screen (diagonal covers the frustum corners). */
Renderer.prototype._frustumPass = function (dx, dy, dz, distSq, radius, cosHalfDiag) {
  if (distSq <= radius * radius) return true;
  var dist = Math.sqrt(distSq);
  var f = this._camForward;
  var dot = dx * f.x + dy * f.y + dz * f.z;
  return dot > dist * cosHalfDiag - radius;
};
/* Internal tier application shared by sync (countStats=true) and the
 * public applyTier (countStats=false; stats are a sync snapshot). */
Renderer.prototype._applyTier = function (entry, tier, dist, distSq, countStats) {
  if (!entry || !entry.mesh) return false;
  var t = clamp(Math.round(num(tier, 0)), 0, 3);
  entry.tier = t;
  if (countStats) this.stats.tierCounts[t]++;
  if (t >= 3) {
    entry.mesh.visible = false;
    entry.mesh.castShadow = false;
    if (entry.mainMesh) entry.mainMesh.castShadow = false;
    if (countStats) this.stats.culled++;
    return true;
  }
  this.setTierLOD(entry, t);
  var p = entry.mesh.position;
  if (p && isFinite(p.x) && isFinite(p.y) && isFinite(p.z)) {
    this._tApplyPos.x = p.x; this._tApplyPos.y = p.y; this._tApplyPos.z = p.z;
  } else if (entry.instance) {
    positionOfInto(this._tApplyPos, entry.instance);
    p = this._tApplyPos;
  } else { p = this._tApplyPos; p.x = 0; p.y = 0; p.z = 0; }
  var dx = p.x - this._camPos.x, dy = p.y - this._camPos.y, dz = p.z - this._camPos.z;
  var dsq = isFinite(distSq) ? distSq : (dx * dx + dy * dy + dz * dz);
  var visible = true;
  if (t === 2) visible = this._frustumPass(dx, dy, dz, dsq, entry.radius || 0.5, this._cosHalfDiag());
  entry.mesh.visible = visible;
  if (entry.mainMesh && entry.mainMesh !== entry.mesh) entry.mainMesh.visible = visible;
  var perf = perfApi();
  var inst = entry.instance;
  var transp = inst ? clamp(num(inst.Transparency, 0), 0, 1) : 0;
  entry._castShadowWanted = !!inst && inst.CastShadow !== false && transp < 0.5;
  var cast = !!inst && inst.CastShadow !== false && transp < 0.5 &&
    this._shadowAllowed(t, dist, dsq, perf);
  entry.mesh.castShadow = cast;
  if (entry.mainMesh) entry.mainMesh.castShadow = cast;
  if (visible) { if (countStats) this.stats.drawn++; }
  else if (countStats) { this.stats.culled++; }
  return true;
};
/* Public cooperative hook: Perf (or the integrator) may call this for a
 * single entry between sync() and render(). Geometry + baseline
 * visibility/shadow for that tier; stats refresh on the next sync(). */
Renderer.prototype.applyTier = function (entry, tier, dist) {
  return this._applyTier(entry, tier, dist, NaN, false);
};
/* Draw-param cache (FIFO cap 256, shared GL textures): wrapper =
 * {params, additive, transparent, depthWrite}; params is the BF.GL.draw
 * arg {color, emissive, opacity, tex?, texByKind?, texMode 0/1/2}. */
Renderer.prototype._getTextureGL = function (kind) {
  var t = this._texCache[kind];
  if (!t) {
    t = null;
    try { t = this._gl.createTexture(proceduralCanvas(kind), { repeat: true }); } catch (e) { t = null; }
    this._texCache[kind] = t;
  }
  return t;
};
Renderer.prototype._buildDrawParams = function (canon, rgb, transp) {
  var opacity = 1 - transp;
  if (canon === 'Neon') {
    return {
      params: { color: [0, 0, 0], emissive: [rgb.r, rgb.g, rgb.b], opacity: (transp > 0) ? opacity : 1, texMode: 0 },
      additive: false, transparent: transp > 0, depthWrite: transp <= 0
    };
  }
  if (canon === 'ForceField') {
    /* cyan-ish tinted shell; translucent even at Transparency 0 */
    var mix = { r: rgb.r * 0.45 + 0.4 * 0.55, g: rgb.g * 0.45 + 0.9 * 0.55, b: rgb.b * 0.45 + 1.0 * 0.55 };
    return {
      params: {
        color: [mix.r, mix.g, mix.b], emissive: [0, 0, 0],
        opacity: (transp > 0) ? opacity : 0.35, texMode: 0, additive: true
      },
      additive: true, transparent: true, depthWrite: false
    };
  }
  if (canon === 'Glass') {
    /* Glass at Transparency 0 still reads as glass (0.35); an explicit
     * Transparency always wins (opacity = 1 - Transparency). */
    return {
      params: { color: [rgb.r, rgb.g, rgb.b], emissive: [0, 0, 0], opacity: (transp > 0) ? opacity : 0.35, texMode: 0 },
      additive: false, transparent: true, depthWrite: false
    };
  }
  var finish = MATERIAL_FINISH[canon] || MATERIAL_FINISH.Plain;
  var tex = finish.mapKind ? this._getTextureGL(finish.mapKind) : null;
  var params = {
    color: [rgb.r, rgb.g, rgb.b], emissive: [0, 0, 0],
    opacity: opacity, texMode: tex ? 1 : 0
  };
  if (tex) params.tex = tex;
  return {
    params: params,
    additive: false,
    transparent: transp > 0,
    /* solid-ish transparent keeps depth sorting sane */
    depthWrite: (transp > 0) ? (opacity >= 0.5) : true
  };
};
/* Cache key: Material|hex|transparencyBucket|topStuds (canonical name). */
Renderer.prototype._getMaterialForEntry = function (entry, matRaw, shape, rgb, transp, topStuds) {
  var canon = canonicalMaterial(matRaw);
  var hexKey = hexNumToKey(rgbToHexNum(rgb));
  var bucket = (Math.round(clamp01(transp) * 100) / 100).toFixed(2);
  var key = canon + '|' + hexKey + '|' + bucket + '|' + (topStuds ? '1' : '0');
  entry.lastMaterialKey = key;
  var cached = this._matCache.get(key);
  if (cached) return cached;
  var wrapper;
  if (topStuds && shape === 'Block' && canon !== 'Neon' && canon !== 'Glass' && canon !== 'ForceField') {
    wrapper = this._buildDrawParams(canon, rgb, transp);
    var studTex = this._getTextureGL('stud');
    var sideTex = wrapper.params.tex || null;
    var byKind = { py: studTex };
    if (sideTex) { byKind.px = sideTex; byKind.nx = sideTex; byKind.nz = sideTex; byKind.pz = sideTex; byKind.ny = sideTex; }
    wrapper.params.texByKind = byKind;
    if (!wrapper.params.tex && studTex) wrapper.params.texMode = 1;
  } else {
    wrapper = this._buildDrawParams(canon, rgb, transp);
  }
  this._matCache.set(key, wrapper);
  while (this._matCache.size > MATERIAL_CACHE_CAP) {
    var oldest = this._matCache.keys().next().value;
    if (oldest === undefined) break;
    this._matCache.delete(oldest);
  }
  return wrapper;
};
Renderer.prototype._getDiscParams = function () {
  if (!this._discParams) {
    if (!this._discTex) {
      try { this._discTex = this._gl.createTexture(spawnDiscCanvas(), {}); } catch (e) { this._discTex = null; }
    }
    this._discParams = {
      color: [1, 1, 1], emissive: [0, 0, 0], opacity: 1,
      tex: this._discTex, texMode: this._discTex ? 2 : 0
    };
  }
  return this._discParams;
};
/* Entry creation / removal */
function plainFacade() {
  return {
    visible: true,
    castShadow: false,
    position: { x: 0, y: 0, z: 0 },
    rotation: { x: 0, y: 0, z: 0 },
    scale: { x: 1, y: 1, z: 1 }
  };
}
Renderer.prototype._createEntry = function (inst, key, isSpawn) {
  var shape0 = isSpawn ? 'Block' : normalizeShape(inst.Shape);
  var segs0 = neededSegments(shape0, 0, perfApi());
  var mesh = plainFacade();
  var mainMesh = isSpawn ? plainFacade() : mesh;
  var disc = isSpawn ? plainFacade() : null;
  var draw = {
    geo: this._getGeometry(shape0, segs0),
    geoKey: shape0 + '|' + ((shape0 === 'Ball' || shape0 === 'Cylinder') ? segs0 : 0),
    model: new Float32Array(16),
    discModel: isSpawn ? new Float32Array(16) : null,
    discGeo: isSpawn ? this._getGeometry('Disc', 0) : null,
    params: null,
    opacity: 1,
    transparent: false,
    additive: false,
    depthWrite: true,
    distSq: 0
  };
  try { if (BF.GLMath && BF.GLMath.identity) BF.GLMath.identity(draw.model); } catch (e) {}
  if (draw.discModel) { try { if (BF.GLMath && BF.GLMath.identity) BF.GLMath.identity(draw.discModel); } catch (e2) {} }
  var entry = {
    mesh: mesh,
    mainMesh: mainMesh,
    disc: disc,
    instance: inst,
    guid: key,
    isSpawn: !!isSpawn,
    lastShape: null,
    lastMaterial: null,
    lastColorKey: null,
    lastMaterialKey: null,
    tier: 0,
    tierSegs: -1,
    radius: 0.5,
    _radius: 0.5,
    _geoKey: null,
    _builtShape: null,
    _matBuilt: false,
    _lastMaterialRaw: null,
    _lastColorHex: -1,
    _lastTransparency: -1,
    _lastTopSurface: null,
    _castShadowWanted: false, /* perf.js reads/combines this (see applyToRenderer) */
    _syncMark: -1,
    _draw: draw
  };
  this._meshes.set(key, entry);
  return entry;
};
Renderer.prototype._removeEntry = function (key, entry) {
  /* Shared pooled geometry/textures/draw-params are intentionally NOT
   * disposed here: they belong to the caches and are reused. */
  this._meshes.delete(key);
};
/* Lighting */
Renderer.prototype._applyLighting = function (perf) {
  var game = this.game;
  if (!game) return;
  this._updatePerfCfg(perf || perfApi());
  var L = game.Lighting || {};
  var rgb = this._tRgb2;
  var light = this._light;
  /* Background */
  readColorInto(rgb, L.BackgroundColor, { r: 0.45, g: 0.65, b: 0.9 });
  light.bg[0] = rgb.r; light.bg[1] = rgb.g; light.bg[2] = rgb.b;
  /* Fog: end clamped to renderDistance (pop-in masking), explicit
   * smaller FogEnd respected. No fog when FogEnd<=0/undefined. */
  var fogEnd = num(L.FogEnd, 0);
  if (fogEnd > 0) {
    var effEnd = Math.min(fogEnd, this._cfgRenderDistance);
    var fogStart = num(L.FogStart, 0);
    if (fogStart >= effEnd) fogStart = effEnd * 0.6;
    var fogRgb = readColorInto(this._tRgb, L.FogColor, { r: rgb.r, g: rgb.g, b: rgb.b });
    light.fogColor[0] = fogRgb.r; light.fogColor[1] = fogRgb.g; light.fogColor[2] = fogRgb.b;
    light.fogNear = fogStart;
    light.fogFar = effEnd;
  } else {
    light.fogColor[0] = rgb.r; light.fogColor[1] = rgb.g; light.fogColor[2] = rgb.b;
    light.fogNear = 0;
    light.fogFar = 0;
  }
  /* Hemisphere from Ambient luminance (sky tinted by the ambient
   * colour); directional intensity comes from Brightness. */
  var amb = L.Ambient || L.OutdoorAmbient;
  var ambRgb = readColorInto(this._tRgb, amb, { r: 0.5, g: 0.5, b: 0.5 });
  var ambLum = luminance(ambRgb);
  var intensity = 0.35 + ambLum;
  var k = (ambLum > 0.01) ? (intensity / ambLum) : 1;
  light.hemiSky[0] = ambRgb.r * k; light.hemiSky[1] = ambRgb.g * k; light.hemiSky[2] = ambRgb.b * k;
  var gk = 0.35 + ambLum * 0.5;
  light.hemiGround[0] = 0.54 * gk; light.hemiGround[1] = 0.57 * gk; light.hemiGround[2] = 0.44 * gk;
  /* Sun from TimeOfDay "HH:MM:SS": daylight arc 06:00-18:00, azimuth
   * sweeps east->west, elevation peaks near noon. Night is clamped
   * to a low fixed "moon" elevation so the sun direction stays valid.
   * sunDir points TO the sun. */
  var brightness = Math.max(0, num(L.Brightness, 1));
  light.globalShadows = (L.GlobalShadows === undefined) ? true : !!L.GlobalShadows;
  var hour = parseTimeOfDay(L.TimeOfDay);
  var dayT = clamp((hour - 6) / 12, 0, 1);
  var isNight = (hour < 6 || hour > 18);
  var elev = isNight ? 0.35 : Math.max(0.12, Math.sin(dayT * Math.PI) * 1.05);
  var azim = (dayT - 0.5) * Math.PI;
  var ce = Math.cos(elev);
  var sx = 100 * ce * Math.sin(azim);
  var sy = 100 * Math.sin(elev) + 10;
  var sz = -100 * ce * Math.cos(azim);
  var sl = Math.sqrt(sx * sx + sy * sy + sz * sz) || 1;
  light.sunDir[0] = sx / sl; light.sunDir[1] = sy / sl; light.sunDir[2] = sz / sl;
  var warmth = isNight ? 0 : (1 - Math.sin(dayT * Math.PI)); /* low sun = warm */
  var sr = 1, sg = isNight ? 0.75 : (0.72 + 0.28 * (1 - warmth)), sb = isNight ? 1 : (0.45 + 0.5 * (1 - warmth));
  light.sunColor[0] = sr * brightness;
  light.sunColor[1] = sg * brightness;
  light.sunColor[2] = sb * brightness;
};
Renderer.prototype.applyLighting = function () { this._applyLighting(null); };

/* ------------------------------------------------------------------ */
/* sync(): per-frame O(n) baseline tier/visibility/shadow pass. Parts
 * beyond renderDistance skip rebuild work (transform still updates, so
 * re-entry into range detects changes made while culled). */
/* ------------------------------------------------------------------ */
Renderer.prototype.sync = function () {
  if (this._disposed) return;
  var game = this.game;
  var ws = game && game.Workspace;
  if (!ws) {
    if (game) { try { this._applyLighting(null); } catch (e) {} }
    return;
  }
  var list = null;
  if (typeof ws.GetDescendants === 'function') {
    try { list = ws.GetDescendants(); } catch (e) { list = null; }
  }
  if (!list) list = collectDescendants(ws, []);
  if (Object.prototype.toString.call(list) !== '[object Array]') {
    try { list = Array.prototype.slice.call(list); } catch (e2) { list = []; }
  }

  var perf = perfApi();
  this._updatePerfCfg(perf);
  /* Refresh camera cache from the live camera facade (cheap scalars). */
  this._syncCamCache();
  var cosHalfDiag = this._cosHalfDiag();
  var nearSq = this._cfgLodNear * this._cfgLodNear;
  var midSq = this._cfgLodMid * this._cfgLodMid;
  var renderSq = this._cfgRenderDistance * this._cfgRenderDistance;
  var perfTiers = !!(perf && typeof perf.tierForDistance === 'function');
  var rtSet = runtimeSet();
  var GLM = BF.GLMath;

  this._resetStats();
  this._syncFrame += 1;
  var frameMark = this._syncFrame;
  var tPos = this._tPos, tSize = this._tSize, tRot = this._tRot, tRgb = this._tRgb;
  var pickParts = this._pickParts;
  pickParts.length = 0;

  for (var i = 0; i < list.length; i++) {
    var inst = list[i];
    if (!inst || inst === ws) continue;
    if (inst._runtime === true || hasRuntimeFlag(inst, rtSet)) continue;
    if (isDestroyed(inst)) continue;
    var cls = classNameOf(inst);
    var isSpawn = (cls === 'SpawnLocation') || (!cls && instanceIsA(inst, 'SpawnLocation'));
    var isPart = false;
    if (!isSpawn) {
      if (cls === 'Part') isPart = true;
      else if (!cls && instanceIsA(inst, 'Part')) isPart = true;
      else if (!cls && inst.Shape !== undefined && inst.Size !== undefined) isPart = true;
    }
    if (!isSpawn && !isPart) continue; /* Model/Folder/etc: no mesh */

    var key = renderKeyOf(inst, this);
    var entry = this._meshes.get(key);
    if (!entry) entry = this._createEntry(inst, key, isSpawn);
    entry.instance = inst;
    entry._syncMark = frameMark;
    /* Picking list: every part/spawn, regardless of tier, visibility
     * or transparency (near-invisible parts stay pickable, as before). */
    pickParts.push(inst);

    /* Transform first (always, even when distance-culled). */
    positionOfInto(tPos, inst);
    sizeOfInto(tSize, inst);
    rotationOfInto(tRot, inst);
    var draw = entry._draw;
    var trPos = this._trPos, trScale = this._trScale;
    trPos[0] = tPos.x; trPos[1] = tPos.y; trPos[2] = tPos.z;
    trScale[0] = tSize.x; trScale[1] = tSize.y; trScale[2] = tSize.z;
    if (GLM) GLM.fromTRS(draw.model, trPos, tRot.yaw, tRot.pitch, tRot.roll, trScale);
    var mesh = entry.mesh;
    mesh.position.x = tPos.x; mesh.position.y = tPos.y; mesh.position.z = tPos.z;
    mesh.rotation.x = tRot.pitch; mesh.rotation.y = tRot.yaw; mesh.rotation.z = tRot.roll;
    mesh.scale.x = tSize.x; mesh.scale.y = tSize.y; mesh.scale.z = tSize.z;
    if (entry.mainMesh !== mesh) {
      entry.mainMesh.position.x = tPos.x; entry.mainMesh.position.y = tPos.y; entry.mainMesh.position.z = tPos.z;
      entry.mainMesh.rotation.x = tRot.pitch; entry.mainMesh.rotation.y = tRot.yaw; entry.mainMesh.rotation.z = tRot.roll;
      entry.mainMesh.scale.x = tSize.x; entry.mainMesh.scale.y = tSize.y; entry.mainMesh.scale.z = tSize.z;
    }
    var radius = 0.5 * Math.sqrt(tSize.x * tSize.x + tSize.y * tSize.y + tSize.z * tSize.z);
    entry.radius = entry._radius = radius > 0 ? radius : 0.5;

    var dx = tPos.x - this._camPos.x, dy = tPos.y - this._camPos.y, dz = tPos.z - this._camPos.z;
    var distSq = dx * dx + dy * dy + dz * dz;
    draw.distSq = distSq;
    var distVal = NaN;
    var tier;
    if (perfTiers) {
      distVal = Math.sqrt(distSq);
      var pt = NaN;
      try { pt = perf.tierForDistance(distVal); } catch (e3) { pt = NaN; }
      tier = isFinite(num(pt, NaN)) ? clamp(Math.round(num(pt, 0)), 0, 3) : fallbackTier(distSq, nearSq, midSq, renderSq);
    } else {
      tier = fallbackTier(distSq, nearSq, midSq, renderSq);
    }
    entry.tier = tier;
    this.stats.tierCounts[tier]++;

    /* Spawn disc sits on the box top face, in world terms:
     * centre = pos + R * (0, Size.y/2 + 0.02, 0), diameter scaled to
     * min(Size.x, Size.z) * 0.9 (unit disc spans 1). */
    if (isSpawn && tier < 3 && GLM && draw.discModel) {
      var dd = Math.min(tSize.x, tSize.z) * 0.9;
      if (!(dd > 0)) dd = 0.9;
      /* mDisc1 = T(pos) * R (unit scale); mDisc2 = T(local top offset) * S(dd,1,dd) */
      trScale[0] = 1; trScale[1] = 1; trScale[2] = 1;
      GLM.fromTRS(this._mDisc1, trPos, tRot.yaw, tRot.pitch, tRot.roll, trScale);
      trPos[0] = 0; trPos[1] = tSize.y / 2 + 0.02; trPos[2] = 0;
      trScale[0] = dd; trScale[1] = 1; trScale[2] = dd;
      GLM.fromTRS(this._mDisc2, trPos, 0, 0, 0, trScale);
      GLM.multiply(draw.discModel, this._mDisc1, this._mDisc2);
      trPos[0] = tPos.x; trPos[1] = tPos.y; trPos[2] = tPos.z;
      trScale[0] = tSize.x; trScale[1] = tSize.y; trScale[2] = tSize.z;
    }

    /* Render-distance thinning: beyond range, skip ALL rebuild work. */
    if (tier >= 3) {
      entry._castShadowWanted = inst.CastShadow !== false && clamp(num(inst.Transparency, 0), 0, 1) < 0.5;
      mesh.visible = false;
      mesh.castShadow = false;
      if (entry.mainMesh) entry.mainMesh.castShadow = false;
      this.stats.culled++;
      continue;
    }

    try {
      var curShape = isSpawn ? 'Block' : normalizeShape(inst.Shape);
      var neededSegs = neededSegments(curShape, tier, perf);
      if (!(entry._builtShape === curShape && entry.tierSegs === neededSegs)) {
        this._swapGeometry(entry, curShape, neededSegs);
      }

      var curMatRaw = (typeof inst.Material === 'string' && inst.Material) ? inst.Material : 'Plastic';
      var curTop = (typeof inst.TopSurface === 'string') ? inst.TopSurface : '';
      var curTransp = clamp(num(inst.Transparency, 0), 0, 1);
      readColorInto(tRgb, inst.Color || inst.color, DEF_PART_COLOR);
      var curHexNum = rgbToHexNum(tRgb);

      var matMatches = entry._matBuilt &&
        entry._lastMaterialRaw === curMatRaw &&
        entry._lastColorHex === curHexNum &&
        entry._lastTransparency === curTransp &&
        entry._lastTopSurface === curTop;
      if (!matMatches) {
        var topStuds = !isSpawn && curShape === 'Block' && curTop === 'Studs';
        var wrapper = this._getMaterialForEntry(entry, curMatRaw, curShape, tRgb, curTransp, topStuds);
        draw.params = wrapper.params;
        draw.opacity = wrapper.params.opacity;
        draw.transparent = wrapper.transparent;
        draw.additive = wrapper.additive;
        draw.depthWrite = wrapper.depthWrite;
        entry._matBuilt = true;
        entry._lastMaterialRaw = curMatRaw;
        entry._lastColorHex = curHexNum;
        entry._lastTransparency = curTransp;
        entry._lastTopSurface = curTop;
        entry.lastMaterial = wrapper.params;
        entry.lastColorKey = hexNumToKey(curHexNum);
      }

      var visible = true;
      if (tier === 2) visible = this._frustumPass(dx, dy, dz, distSq, entry.radius, cosHalfDiag);
      visible = visible && inst.Visible !== false;
      mesh.visible = visible;
      if (entry.mainMesh !== mesh) entry.mainMesh.visible = visible;
      if (entry.disc) entry.disc.visible = visible;

      var castAllowed = this._shadowAllowed(tier, distVal, distSq, perf);
      entry._castShadowWanted = inst.CastShadow !== false && curTransp < 0.5;
      var cast = inst.CastShadow !== false && curTransp < 0.5 && castAllowed;
      mesh.castShadow = cast;
      if (entry.mainMesh) entry.mainMesh.castShadow = cast;

      if (visible) this.stats.drawn++; else this.stats.culled++;
    } catch (e4) {
      if (global.console && global.console.warn) global.console.warn('[BloxIt] sync failed for instance', inst && inst.Name, e4);
    }
  }

  /* Removals: entries not marked this frame are gone/destroyed. */
  var deadKeys = [];
  this._meshes.forEach(function (e, k) { if (e._syncMark !== frameMark) deadKeys.push(k); });
  for (var d = 0; d < deadKeys.length; d++) {
    var dead = this._meshes.get(deadKeys[d]);
    if (dead) this._removeEntry(deadKeys[d], dead);
  }

  this._updateSelectionTransform();
  try { this._applyLighting(perf); } catch (e5) {
    if (global.console && global.console.warn) global.console.warn('[BloxIt] lighting failed:', e5);
  }
};
/* Selection */
Renderer.prototype._disposeSelectionBox = function () {
  this._selVisible = false;
  if (this.selectionBox) this.selectionBox.visible = false;
};
Renderer.prototype.setSelected = function (inst) {
  this.selected = inst || null;
  this._updateSelectionTransform();
};
Renderer.prototype.getSelected = function () { return this.selected; };
Renderer.prototype._updateSelectionTransform = function () {
  var inst = this.selected;
  var GLM = BF.GLMath;
  if (!inst || isDestroyed(inst) || !GLM) { this._selVisible = false; if (this.selectionBox) this.selectionBox.visible = false; return; }
  var entry = null;
  var k = null;
  try { k = renderKeyOf(inst, this); } catch (e) { k = null; }
  if (k !== null && k !== undefined) entry = this._meshes.get(String(k));
  if (!entry) { this._selVisible = false; if (this.selectionBox) this.selectionBox.visible = false; return; }
  positionOfInto(this._tPos, inst);
  sizeOfInto(this._tSize, inst);
  rotationOfInto(this._tRot, inst);
  var sx = (Math.abs(this._tSize.x) > 0 ? this._tSize.x : 1) * 1.05;
  var sy = (Math.abs(this._tSize.y) > 0 ? this._tSize.y : 1) * 1.05;
  var sz = (Math.abs(this._tSize.z) > 0 ? this._tSize.z : 1) * 1.05;
  GLM.fromTRS(this._selModel, [this._tPos.x, this._tPos.y, this._tPos.z],
    this._tRot.yaw, this._tRot.pitch, this._tRot.roll, [sx, sy, sz]);
  var corners = this._selCorners;
  for (var i = 0; i < 8; i++) {
    var c = BOX_CORNERS[i];
    xformPoint(this._selModel, c[0], c[1], c[2], corners, i * 3);
  }
  var pos = this._selPositions;
  for (var e = 0; e < BOX_EDGES.length; e++) {
    var ci = BOX_EDGES[e] * 3;
    pos[e * 3] = corners[ci]; pos[e * 3 + 1] = corners[ci + 1]; pos[e * 3 + 2] = corners[ci + 2];
  }
  this._selVisible = inst.Visible !== false;
  if (this.selectionBox) this.selectionBox.visible = this._selVisible;
};
/* Picking */
Renderer.prototype.pick = function (clientX, clientY) {
  if (!this.container || !this.camera || this._disposed) return null;
  var Physics = BF.Physics;
  if (!Physics || typeof Physics.raycast !== 'function') {
    if (!this._pickWarned) {
      this._pickWarned = true;
      if (global.console && global.console.warn) global.console.warn('[BloxIt] pick(): BF.Physics.raycast unavailable; picking disabled.');
    }
    return null;
  }
  var rect = this.container.getBoundingClientRect();
  if (!rect || !rect.width || !rect.height) return null;
  /* Tolerate canvas-relative coords too (the removed Studio picker subtracted the
   * rect before calling): genuine client clicks inside the canvas are
   * always >= rect.left/top, so a smaller value must be relative. In
   * the shipped fullscreen layout the rect sits at 0,0 and the two
   * coordinate styles are identical. */
  var px = clientX, py = clientY;
  if (px < rect.left) px += rect.left;
  if (py < rect.top) py += rect.top;
  var ndcX = ((px - rect.left) / rect.width) * 2 - 1;
  var ndcY = -(((py - rect.top) / rect.height) * 2 - 1);
  this._syncCamCache();
  var cam = this.camera;
  var tanV = Math.tan((num(cam.fov, 70) * Math.PI / 180) / 2);
  var tanH = tanV * (num(cam.aspect, 1) || 1);
  var f = this._camForward, r = this._camRight, u = this._camUp;
  var ax = ndcX * tanH, ay = ndcY * tanV;
  var dx = f.x + r.x * ax + u.x * ay;
  var dy = f.y + r.y * ax + u.y * ay;
  var dz = f.z + r.z * ax + u.z * ay;
  var len = Math.sqrt(dx * dx + dy * dy + dz * dz);
  if (!len) return null;
  var origin = { x: this._camPos.x, y: this._camPos.y, z: this._camPos.z };
  var dir = { x: dx / len, y: dy / len, z: dz / len };
  var hit = null;
  try { hit = Physics.raycast(origin, dir, this._pickParts, { maxDistance: 1000 }); } catch (e) { return null; }
  if (!hit) return null;
  var inst = hit.part || hit.instance || hit.object || null;
  if (!inst) return null;
  var p = hit.point || hit.position || hit;
  return {
    instance: inst,
    point: makeVec3(num(p.x, 0), num(p.y, 0), num(p.z, 0)),
    distance: num(hit.distance, 0)
  };
};
/* Cameras */
Renderer.prototype._refreshCamForward = function () {
  var cam = this.camera;
  if (!cam) return;
  var yaw = num(cam.rotation.y, num(cam.yaw, 0));
  var pitch = num(cam.rotation.x, num(cam.pitch, 0));
  var cp = Math.cos(pitch);
  var fx = -Math.sin(yaw) * cp, fy = Math.sin(pitch), fz = -Math.cos(yaw) * cp;
  this._camForward.x = fx; this._camForward.y = fy; this._camForward.z = fz;
  /* YXZ camera basis: right = (cos(yaw), 0, -sin(yaw)), up = right x fwd */
  var rx = Math.cos(yaw), ry = 0, rz = -Math.sin(yaw);
  this._camRight.x = rx; this._camRight.y = ry; this._camRight.z = rz;
  var ux = ry * fz - rz * fy, uy = rz * fx - rx * fz, uz = rx * fy - ry * fx;
  var ul = Math.sqrt(ux * ux + uy * uy + uz * uz);
  if (ul > 1e-9) { ux /= ul; uy /= ul; uz /= ul; } else { ux = 0; uy = 1; uz = 0; }
  this._camUp.x = ux; this._camUp.y = uy; this._camUp.z = uz;
  this._camRightA[0] = rx; this._camRightA[1] = ry; this._camRightA[2] = rz;
  this._camUpA[0] = ux; this._camUpA[1] = uy; this._camUpA[2] = uz;
};
Renderer.prototype._syncCamCache = function () {
  if (!this.camera) return;
  this._camPos.x = this.camera.position.x;
  this._camPos.y = this.camera.position.y;
  this._camPos.z = this.camera.position.z;
  this._refreshCamForward();
};
Renderer.prototype._setCamRot = function (pitch, yaw) {
  var cam = this.camera;
  cam.rotation.x = pitch; cam.rotation.y = yaw; cam.rotation.z = 0;
  cam.pitch = pitch; cam.yaw = yaw;
};
Renderer.prototype.updateStudioCamera = function () {
  var cam = this.studioCam || {};
  var t = readVec3(cam.target, 0, 0, 0);
  var dist = Math.max(0.1, num(cam.dist, 40));
  var yaw = num(cam.yaw, 0.7);
  var pitch = clamp(num(cam.pitch, 0.5), -1.54, 1.54);
  var cp = Math.cos(pitch);
  this.camera.position.x = t.x + dist * cp * Math.sin(yaw);
  this.camera.position.y = t.y + dist * Math.sin(pitch);
  this.camera.position.z = t.z + dist * cp * Math.cos(yaw);
  /* Looking at the target: camera yaw = studio yaw, camera pitch is
   * the negation of the studio elevation pitch (see header). */
  this._setCamRot(-pitch, yaw);
  this._camMode = 'studio';
  this._syncCamCache();
  return this.camera;
};
/* updatePlayerCamera(charPos, yaw, pitch, mode, dist): omitted args
 * fall back to playerCam/last charPos; provided args are stored back.
 * yaw is CAMERA yaw both modes; first pitch = look up+, third pitch =
 * camera elevation (see header conventions). */
Renderer.prototype.updatePlayerCamera = function (charPos, yaw, pitch, mode, dist) {
  var pc = this.playerCam;
  var pos;
  if (charPos !== undefined && charPos !== null) {
    pos = readPosArg(charPos);
    this._lastPlayerPos.x = pos.x; this._lastPlayerPos.y = pos.y; this._lastPlayerPos.z = pos.z;
  } else {
    pos = this._lastPlayerPos;
  }
  if (yaw !== undefined && yaw !== null && isFinite(num(yaw, NaN))) pc.yaw = num(yaw, pc.yaw);
  if (pitch !== undefined && pitch !== null && isFinite(num(pitch, NaN))) pc.pitch = num(pitch, pc.pitch);
  if (mode === 'first' || mode === 'third') pc.mode = mode;
  if (dist !== undefined && dist !== null && isFinite(num(dist, NaN))) pc.dist = Math.max(0.1, num(dist, pc.dist));
  var y = num(pc.yaw, 0), p = num(pc.pitch, 0.15);
  var d = Math.max(0.1, num(pc.dist, 12));
  var m = (pc.mode === 'first') ? 'first' : 'third';

  if (m === 'first') {
    var fp = clamp(p, -1.45, 1.45);
    this.camera.position.x = pos.x;
    this.camera.position.y = pos.y + 2.2;
    this.camera.position.z = pos.z;
    this._setCamRot(fp, y);
  } else {
    var elev = clamp(p, -0.35, 1.35); /* elevation: positive = camera above */
    var fx = -Math.sin(y), fz = -Math.cos(y); /* camera forward XZ (yaw 0 faces -Z) */
    var cp = Math.cos(elev);
    var camY = pos.y + Math.sin(elev) * d + 2;
    if (camY < pos.y - 1.2) camY = pos.y - 1.2; /* never bury camera under character */
    var cx = pos.x - fx * cp * d;
    var cz = pos.z - fz * cp * d;
    this.camera.position.x = cx;
    this.camera.position.y = camY;
    this.camera.position.z = cz;
    /* lookAt target = charPos + (fx*4, 1.5, fz*4); derive the stored
     * camera pitch from that direction, yaw stays the passed camYaw. */
    var dx = (pos.x + fx * 4) - cx;
    var dy = (pos.y + 1.5) - camY;
    var dz = (pos.z + fz * 4) - cz;
    var camPitch = Math.atan2(dy, Math.sqrt(dx * dx + dz * dz));
    this._setCamRot(camPitch, y);
  }
  this._camMode = 'player';
  this._syncCamCache();
  return this.camera;
};
/* Avatar rigs (separate from synced Workspace parts) */
var AVATAR_DEFAULT_COLORS = {
  head: { r: 0.961, g: 0.804, b: 0.188 },
  torso: { r: 0.051, g: 0.412, b: 0.671 },
  leftArm: { r: 0.961, g: 0.804, b: 0.188 },
  rightArm: { r: 0.961, g: 0.804, b: 0.188 },
  leftLeg: { r: 0.643, g: 0.741, b: 0.278 },
  rightLeg: { r: 0.643, g: 0.741, b: 0.278 },
  hair: { r: 0.25, g: 0.16, b: 0.1 }
};
function avatarColor(colors, keys, def) {
  if (colors) {
    for (var i = 0; i < keys.length; i++) {
      if (colors[keys[i]] !== undefined && colors[keys[i]] !== null) {
        return readColor(colors[keys[i]], def);
      }
    }
  }
  return { r: def.r, g: def.g, b: def.b };
}
Renderer.prototype.createAvatar = function (name, colors) {
  var label = (name === undefined || name === null) ? '' : String(name);
  var cHead = avatarColor(colors, ['head', 'Head', 'headColor', 'HeadColor'], AVATAR_DEFAULT_COLORS.head);
  var cTorso = avatarColor(colors, ['torso', 'Torso', 'torsoColor', 'TorsoColor'], AVATAR_DEFAULT_COLORS.torso);
  var cLArm = avatarColor(colors, ['leftArm', 'LeftArm', 'lArm', 'LeftArmColor'], AVATAR_DEFAULT_COLORS.leftArm);
  var cRArm = avatarColor(colors, ['rightArm', 'RightArm', 'rArm', 'RightArmColor'], AVATAR_DEFAULT_COLORS.rightArm);
  var cLLeg = avatarColor(colors, ['leftLeg', 'LeftLeg', 'lLeg', 'LeftLegColor'], AVATAR_DEFAULT_COLORS.leftLeg);
  var cRLeg = avatarColor(colors, ['rightLeg', 'RightLeg', 'rLeg', 'RightLegColor'], AVATAR_DEFAULT_COLORS.rightLeg);
  var cHair = avatarColor(colors, ['hair', 'Hair', 'hairColor', 'HairColor'], AVATAR_DEFAULT_COLORS.hair);
  var renderer = this;

  function limbParams(rgb) {
    return { color: [rgb.r, rgb.g, rgb.b], emissive: [0, 0, 0], opacity: 1, texMode: 0 };
  }
  function pivotFacade() {
    return { visible: true, castShadow: true, rotation: { x: 0, y: 0, z: 0 } };
  }
  function boxFacade() {
    return { visible: true, castShadow: true, receiveShadow: true,
      position: { x: 0, y: 0, z: 0 }, rotation: { x: 0, y: 0, z: 0 }, scale: { x: 1, y: 1, z: 1 } };
  }

  /* Proportions (total 5 studs, origin at feet):
   * legs 0..1.2 | torso 1.2..3.2 | head 3.2..4.6 | hair cap ..5.0 */
  var group = plainFacade();
  var bobGroup = plainFacade();

  var faceTex = null, nameTex = null;
  try { faceTex = this._gl.createTexture(faceCanvas(cHead), {}); } catch (e) { faceTex = null; }
  if (label) {
    try { nameTex = this._gl.createTexture(nameCanvas(label), {}); } catch (e2) { nameTex = null; }
  }
  var headParams = {
    color: [cHead.r, cHead.g, cHead.b], emissive: [0, 0, 0], opacity: 1,
    texMode: faceTex ? 2 : 0
  };
  if (faceTex) headParams.texByKind = { pz: faceTex };

  var limbDraws = {
    legL: { params: limbParams(cLLeg) },
    legR: { params: limbParams(cRLeg) },
    armL: { params: limbParams(cLArm) },
    armR: { params: limbParams(cRArm) },
    torso: { params: limbParams(cTorso) },
    head: { params: headParams },
    hair: { params: limbParams(cHair) }
  };

  var nameSprite = null;
  if (label) {
    nameSprite = {
      visible: true,
      position: { x: 0, y: 5.85, z: 0 },
      rotation: { x: 0, y: 0, z: 0 },
      scale: { x: 5, y: 1.25, z: 1 }
    };
  }

  var rig = {
    group: group,
    root: group,
    bobGroup: bobGroup,
    name: label,
    nameSprite: nameSprite,
    parts: {
      Head: boxFacade(),
      Torso: boxFacade(),
      LeftArm: pivotFacade(),
      RightArm: pivotFacade(),
      LeftLeg: pivotFacade(),
      RightLeg: pivotFacade(),
      Hair: boxFacade()
    },
    walkPhase: 0,
    walkAmount: 0,
    _headVisible: true,
    _disposed: false,
    _faceTex: faceTex,
    _nameTex: nameTex,
    _limbDraws: limbDraws,
    /* Stored state the render pass recomputes limb matrices from. */
    _state: {
      feet: { x: 0, y: 0, z: 0 },
      yaw: 0,
      walkPhase: 0,
      walkAmount: 0,
      headVisible: true,
      colors: {
        head: cHead, torso: cTorso, leftArm: cLArm, rightArm: cRArm,
        leftLeg: cLLeg, rightLeg: cRLeg, hair: cHair
      }
    },
    /* phase is a walk-cycle angle (radians of stride), amount 0..1.
     * Opposite limbs swing in anti-phase; bob at stride frequency. */
    setWalk: function (phase, amount) {
      var a = clamp(num(amount, 1), 0, 1);
      var ph = num(phase, 0);
      this.walkPhase = ph;
      this.walkAmount = a;
      if (this._state) { this._state.walkPhase = ph; this._state.walkAmount = a; }
      var swing = Math.sin(ph) * 0.9 * a;
      this.parts.LeftLeg.rotation.x = swing;
      this.parts.RightLeg.rotation.x = -swing;
      this.parts.LeftArm.rotation.x = -swing * 0.85;
      this.parts.RightArm.rotation.x = swing * 0.85;
      bobGroup.position.y = Math.abs(Math.sin(ph)) * 0.08 * a;
    },
    /* posCenter is the character CENTRE (e.g. HumanoidRootPart-style):
     * feet go at posCenter.y-2.5. yaw is AVATAR yaw: facing+(sin,cos). */
    update: function (posCenter, yawRad) {
      var p = readPosArg(posCenter);
      var yaw = num(yawRad, 0);
      group.position.x = p.x; group.position.y = p.y - 2.5; group.position.z = p.z;
      group.rotation.y = yaw;
      if (this._state) {
        this._state.feet.x = p.x; this._state.feet.y = p.y - 2.5; this._state.feet.z = p.z;
        this._state.yaw = yaw;
      }
    },
    /* Hides/shows head + hair + name label (first-person support). */
    setHeadVisible: function (v) {
      var vis = !!v;
      this._headVisible = vis;
      if (this._state) this._state.headVisible = vis;
      this.parts.Head.visible = vis;
      this.parts.Hair.visible = vis;
      if (nameSprite) nameSprite.visible = vis;
    },
    dispose: function () {
      if (this._disposed) return;
      this._disposed = true;
      try { renderer._avatars.delete(rig); } catch (e) {}
      /* Per-rig GL textures (face/name) are dropped; shared material
       * textures belong to the renderer cache, never per-rig. */
      tryDeleteGLTexture(renderer._gl, faceTex);
      tryDeleteGLTexture(renderer._gl, nameTex);
      this._faceTex = null;
      this._nameTex = null;
    }
  };
  rig.setWalk(0, 0);
  this._avatars.add(rig);
  return rig;
};
/* Optional locally-imported skinned character (BF.Models / docs/12).
   Default behaviour is unchanged when no asset is present. */
Renderer.prototype.createSkinnedAvatar = function (name, asset) {
  if (!BF.Models || !BF.Models.createSkinRig || !asset || !this._gl) return null;
  var rig = null;
  try { rig = BF.Models.createSkinRig(this._gl, BF.GLMath, asset, {}); }
  catch (e) { return null; }
  if (!rig) return null;
  rig._skinnedAsset = name || asset.name || 'model';
  this._avatars.add(rig);
  return rig;
};
Renderer.prototype.removeAvatar = function (rig) {
  if (!rig) return;
  if (rig.group) this._avatars.delete(rig);
  if (typeof rig.dispose === 'function') rig.dispose();
  else {
    tryDeleteGLTexture(this._gl, rig._faceTex);
    tryDeleteGLTexture(this._gl, rig._nameTex);
  }
};
/* Draws one rig (shared unit box). root = TRS(feet, yaw); limbs =
 * root*T(pivot)*Rx(swing)*T(0,-h/2,0)*S(size) - swings/bob read live
 * from the part facades, so setWalk() and direct writes both work. */
Renderer.prototype._drawRig = function (rig, R, GLM) {
  var group = rig.group;
  if (!group || group.visible === false) return;
  var parts = rig.parts;
  var draws = rig._limbDraws;
  if (!draws) return;
  var geo = this._getGeometry('Block', 0);
  if (!geo) return;
  var fx = num(group.position.x, 0), fy = num(group.position.y, 0), fz = num(group.position.z, 0);
  var yaw = num(group.rotation.y, 0);
  var bob = rig.bobGroup ? num(rig.bobGroup.position.y, 0) : 0;
  var root = this._mRoot, piv = this._mPiv, loc = this._mLoc, tmp = this._mTmp;
  var trPos = this._trPos, trScale = this._trScale;
  trPos[0] = fx; trPos[1] = fy; trPos[2] = fz;
  trScale[0] = 1; trScale[1] = 1; trScale[2] = 1;
  GLM.fromTRS(root, trPos, yaw, 0, 0, trScale);

  function drawBox(cx, cy, cz, sx, sy, sz, params) {
    trPos[0] = cx; trPos[1] = cy; trPos[2] = cz;
    trScale[0] = sx; trScale[1] = sy; trScale[2] = sz;
    GLM.fromTRS(loc, trPos, 0, 0, 0, trScale);
    GLM.multiply(tmp, root, loc);
    R.draw(geo, tmp, params);
  }
  function drawLimb(pivotFacadeObj, px, py, w, h, d, params) {
    var swing = pivotFacadeObj && pivotFacadeObj.rotation ? num(pivotFacadeObj.rotation.x, 0) : 0;
    trPos[0] = px; trPos[1] = py + bob; trPos[2] = 0;
    trScale[0] = 1; trScale[1] = 1; trScale[2] = 1;
    GLM.fromTRS(piv, trPos, 0, swing, 0, trScale);
    trPos[0] = 0; trPos[1] = -h / 2; trPos[2] = 0;
    trScale[0] = w; trScale[1] = h; trScale[2] = d;
    GLM.fromTRS(loc, trPos, 0, 0, 0, trScale);
    GLM.multiply(tmp, root, piv);
    /* reuse loc via piv composition: tmp = root*piv, out in loc slot */
    GLM.multiply(piv, tmp, loc);
    R.draw(geo, piv, params);
  }

  if (!parts.LeftLeg || parts.LeftLeg.visible !== false) drawLimb(parts.LeftLeg, -0.5, 1.2, 0.9, 1.2, 0.9, draws.legL.params);
  if (!parts.RightLeg || parts.RightLeg.visible !== false) drawLimb(parts.RightLeg, 0.5, 1.2, 0.9, 1.2, 0.9, draws.legR.params);
  if (!parts.Torso || parts.Torso.visible !== false) drawBox(0, 2.2 + bob, 0, 1.6, 2.0, 0.8, draws.torso.params);
  if (!parts.LeftArm || parts.LeftArm.visible !== false) drawLimb(parts.LeftArm, -1.1, 3.1, 0.6, 2.0, 0.6, draws.armL.params);
  if (!parts.RightArm || parts.RightArm.visible !== false) drawLimb(parts.RightArm, 1.1, 3.1, 0.6, 2.0, 0.6, draws.armR.params);
  if (!parts.Head || parts.Head.visible !== false) drawBox(0, 3.9 + bob, 0, 1.4, 1.4, 1.4, draws.head.params);
  if (!parts.Hair || parts.Hair.visible !== false) drawBox(0, 4.75 + bob, 0, 1.5, 0.35, 1.5, draws.hair.params);
};
/* Player GUI (DOM overlay) */
Renderer.prototype._guiNodeSignature = function (inst, out, depth) {
  if (!inst || depth > 24) return;
  var cls = classNameOf(inst);
  var bg = readColor(inst.BackgroundColor3 || inst.BackgroundColor, { r: 1, g: 1, b: 1 });
  var tc = readColor(inst.TextColor3 || inst.TextColor, { r: 1, g: 1, b: 1 });
  var p = udimParts(inst.Position), s = udimParts(inst.Size), a = anchorOf(inst);
  out.push(
    cls, inst.Name || '',
    (inst.Visible === false) ? '0' : '1',
    p.xs + ',' + p.xo + ',' + p.ys + ',' + p.yo,
    s.xs + ',' + s.xo + ',' + s.ys + ',' + s.yo,
    a.x + ',' + a.y,
    rgbToHexNum(bg), num(inst.BackgroundTransparency, -1),
    rgbToHexNum(tc), num(inst.TextTransparency, -1),
    String(inst.Text || ''),
    num(inst.TextSize || inst.FontSize, -1),
    num(inst.BorderSizePixel, -1), num(inst.Rotation, 0), num(inst.ZIndex, 0),
    (inst.Enabled === false) ? '0' : '1',
    String(inst.TextXAlignment || ''), String(inst.TextYAlignment || '')
  );
  var ch = getChildren(inst);
  for (var i = 0; i < ch.length; i++) {
    if (isGuiNode(ch[i])) this._guiNodeSignature(ch[i], out, depth + 1);
  }
};
Renderer.prototype._collectScreenGuis = function (root, out) {
  if (!root) return out;
  var cls = classNameOf(root);
  if (cls === 'ScreenGui') { out.push(root); return out; }
  if (cls === 'BillboardGui' || cls === 'SurfaceGui') return out; /* not screen-space */
  var ch = getChildren(root);
  for (var i = 0; i < ch.length; i++) this._collectScreenGuis(ch[i], out);
  return out;
};
Renderer.prototype._buildGuiNode = function (inst, parentEl, onButton) {
  var cls = classNameOf(inst);
  var isButton = (cls === 'TextButton' || cls === 'ImageButton');
  var el = document.createElement('div');
  var st = el.style;
  var pos = udimParts(inst.Position);
  var size = udimParts(inst.Size);
  var anchor = anchorOf(inst);
  st.position = 'absolute';
  st.left = cssLen(pos.xs, pos.xo);
  st.top = cssLen(pos.ys, pos.yo);
  st.width = cssLen(size.xs, size.xo);
  st.height = cssLen(size.ys, size.yo);
  st.boxSizing = 'border-box';
  st.margin = '0';
  st.padding = '2px';
  var tr = '';
  if (anchor.x || anchor.y) tr = 'translate(' + (-anchor.x * 100) + '%,' + (-anchor.y * 100) + '%)';
  var rot = num(inst.Rotation, 0);
  if (rot) tr += (tr ? ' ' : '') + 'rotate(' + rot + 'deg)';
  if (tr) st.transform = tr;
  if (inst.ZIndex !== undefined && inst.ZIndex !== null) st.zIndex = String(Math.round(num(inst.ZIndex, 0)));

  var bgDef = (cls === 'TextLabel') ? 1 : 0;
  var bgTransp = clamp01(num(inst.BackgroundTransparency, bgDef));
  var bg = readColor(inst.BackgroundColor3 || inst.BackgroundColor, { r: 1, g: 1, b: 1 });
  st.backgroundColor = cssRgba(bg, 1 - bgTransp);
  var borderPx = num(inst.BorderSizePixel, 0);
  if (borderPx > 0) {
    var bc = readColor(inst.BorderColor3 || inst.BorderColor, { r: 0, g: 0, b: 0 });
    var bTransp = clamp01(num(inst.BorderTransparency, 0));
    st.border = Math.round(borderPx) + 'px solid ' + cssRgba(bc, 1 - bTransp);
  } else {
    st.border = 'none';
  }

  if (cls === 'TextLabel' || cls === 'TextButton' || inst.Text !== undefined) {
    var tc = readColor(inst.TextColor3 || inst.TextColor, { r: 1, g: 1, b: 1 });
    var tTransp = clamp01(num(inst.TextTransparency, 0));
    st.color = cssRgba(tc, 1 - tTransp);
    st.fontSize = Math.max(1, num(inst.TextSize || inst.FontSize, 14)) + 'px';
    st.fontFamily = 'Arial, sans-serif';
    st.lineHeight = '1.2';
    st.display = 'flex';
    st.flexDirection = 'column';
    /* column flex: justifyContent is the VERTICAL (Y) axis,
     * alignItems is the HORIZONTAL (X) axis. */
    var xa = String(inst.TextXAlignment || 'Center');
    var ya = String(inst.TextYAlignment || 'Center');
    st.justifyContent = (ya === 'Top') ? 'flex-start' : (ya === 'Bottom' ? 'flex-end' : 'center');
    st.alignItems = (xa === 'Left') ? 'flex-start' : (xa === 'Right' ? 'flex-end' : 'center');
    st.textAlign = (xa === 'Left') ? 'left' : (xa === 'Right' ? 'right' : 'center');
    st.whiteSpace = 'pre-wrap';
    st.wordBreak = 'break-word';
    st.overflow = 'hidden';
    el.textContent = String(inst.Text || '');
    if (isButton) st.fontWeight = 'bold';
  } else {
    st.display = 'block';
    st.overflow = inst.ClipsDescendants ? 'hidden' : 'visible';
  }

  if (inst.Visible === false) st.display = 'none';

  if (isButton) {
    st.pointerEvents = 'auto';
    st.cursor = 'pointer';
    el.addEventListener('click', function (ev) {
      if (ev && ev.stopPropagation) ev.stopPropagation();
      var sig = inst.MouseButton1Click;
      try {
        if (sig && typeof sig.fire === 'function') sig.fire();
        else if (sig && typeof sig.Fire === 'function') sig.Fire();
        else if (typeof sig === 'function') sig();
      } catch (e) {}
      if (onButton) { try { onButton(inst); } catch (e2) {} }
    });
  } else {
    st.pointerEvents = 'none';
  }

  parentEl.appendChild(el);
  if (inst.Visible === false) return el; /* hidden subtree stays hidden */
  var ch = getChildren(inst);
  for (var i = 0; i < ch.length; i++) {
    if (isGuiNode(ch[i]) && classNameOf(ch[i]) !== 'ScreenGui') {
      this._buildGuiNode(ch[i], el, onButton);
    }
  }
  return el;
};
/* syncGui(guiRoots, onButton): Enabled ScreenGuis (single root or a
 * container to search also tolerated). Rebuilds DOM only when the
 * signature changed; button clicks fire MouseButton1Click then
 * onButton(inst). Pass [] to clear. */
Renderer.prototype.syncGui = function (guiRoots, onButton) {
  if (this._disposed) return false;
  if (onButton) this._guiOnButton = onButton;
  var cb = this._guiOnButton;
  var roots = [];
  if (guiRoots) {
    if (Object.prototype.toString.call(guiRoots) === '[object Array]') roots = guiRoots;
    else roots = [guiRoots];
  }
  var screens = [];
  for (var i = 0; i < roots.length; i++) this._collectScreenGuis(roots[i], screens);
  var enabled = [];
  for (var j = 0; j < screens.length; j++) {
    if (screens[j].Enabled !== false) enabled.push(screens[j]);
  }
  var sigParts = [];
  for (var k = 0; k < enabled.length; k++) this._guiNodeSignature(enabled[k], sigParts, 0);
  var signature = sigParts.join(';');
  /* main.js clears guiLayer every Studio frame: if the cached signature
   * matches but the DOM was emptied externally, rebuild anyway. */
  if (signature === this._guiSignature &&
      !(signature && this.guiLayer.children && this.guiLayer.children.length === 0)) return false;
  this._guiSignature = signature;
  this.guiLayer.innerHTML = '';
  for (var n = 0; n < enabled.length; n++) {
    var ch = getChildren(enabled[n]);
    for (var c = 0; c < ch.length; c++) {
      if (isGuiNode(ch[c]) && classNameOf(ch[c]) !== 'ScreenGui') {
        this._buildGuiNode(ch[c], this.guiLayer, cb);
      }
    }
  }
  return true;
};
/* Shadows toggle / render / dispose */
Renderer.prototype.setShadowsEnabled = function (b) {
  this.shadowsEnabled = !!b;
  try { this._applyLighting(null); } catch (e) {}
};
Renderer.prototype.render = function () {
  if (this._disposed || !this._gl) return;
  var R = this._gl;
  var GLM = BF.GLMath;
  if (!GLM) return;
  /* Resize check: container client size changed since last sizing. */
  if (this.container) {
    var cw = this.container.clientWidth || 0;
    var chh = this.container.clientHeight || 0;
    if (cw && chh && (!this._lastSize || this._lastSize.w !== cw || this._lastSize.h !== chh)) this.resize();
  }
  this._syncCamCache();
  var light = this._light;

  /* --- Shadow pass (before beginFrame so GL can bind the map) --- */
  var shadowOn = false;
  var wantShadow = light.globalShadows && this.shadowsEnabled && !!R.shadowAvailable;
  if (wantShadow) {
    var focus = this._focus;
    if (this._camMode === 'studio') {
      var t3 = readVec3(this.studioCam && this.studioCam.target, 0, 0, 0);
      focus[0] = t3.x; focus[1] = t3.y; focus[2] = t3.z;
    } else {
      focus[0] = this._lastPlayerPos.x; focus[1] = this._lastPlayerPos.y; focus[2] = this._lastPlayerPos.z;
    }
    var sd = light.sunDir;
    var eye = this._lightEye;
    eye[0] = focus[0] + sd[0] * 80;
    eye[1] = focus[1] + sd[1] * 80;
    eye[2] = focus[2] + sd[2] * 80;
    var up = (Math.abs(sd[1]) > 0.92) ? this._upX : this._upY;
    GLM.lookAt(this._mLightView, eye, focus, up);
    GLM.ortho(this._mLightOrtho, -45, 45, -45, 45, 1, 160);
    GLM.multiply(this._lightVP, this._mLightOrtho, this._mLightView);
    var begun = false;
    try { begun = !!R.beginShadow(this._lightVP, this._highShadows ? 2048 : 1024); } catch (e) { begun = false; }
    if (begun) {
      shadowOn = true;
      var it0 = this._meshes.values();
      var step0;
      while (!(step0 = it0.next()).done) {
        var e0 = step0.value;
        if (e0.mesh.visible && e0.mesh.castShadow && e0.tier === 0 && e0._draw && e0._draw.params) {
          /* casters only: (spawn entries cast with their box) */
          R.drawDepth(e0._draw.geo, e0._draw.model);
        }
      }
      try { R.endShadow(); } catch (e2) {}
    }
  }

  /* --- Frame setup --- */
  var eye2 = this._viewEye, cen = this._viewCenter;
  eye2[0] = this._camPos.x; eye2[1] = this._camPos.y; eye2[2] = this._camPos.z;
  cen[0] = eye2[0] + this._camForward.x;
  cen[1] = eye2[1] + this._camForward.y;
  cen[2] = eye2[2] + this._camForward.z;
  GLM.lookAt(this._view, eye2, cen, this._upY);
  var fovRad = num(this.camera.fov, 70) * Math.PI / 180;
  GLM.perspective(this._proj, fovRad, num(this.camera.aspect, 1) || 1, 0.1, 1000);
  try { R.setClear(light.bg[0], light.bg[1], light.bg[2], 1); } catch (e3) {}
  R.beginFrame({
    view: this._view,
    proj: this._proj,
    hemiSky: light.hemiSky,
    hemiGround: light.hemiGround,
    sunDir: light.sunDir,
    sunColor: light.sunColor,
    fogColor: light.fogColor,
    fogNear: light.fogNear,
    fogFar: light.fogFar,
    lightVP: shadowOn ? this._lightVP : null,
    shadowOn: shadowOn
  });
  try { R.clear(); } catch (e4) {}

  /* --- Opaque parts (collect transparent + spawn-disc draws) --- */
  var trans = this._transScratch;
  trans.length = 0;
  var discs = this._discScratch;
  discs.length = 0;
  R.setBlend(false);
  R.setDepthTest(true);
  R.setDepthWrite(true);
  var it = this._meshes.values();
  var step;
  while (!(step = it.next()).done) {
    var e = step.value;
    var dr = e._draw;
    if (!e.mesh.visible || !dr || !dr.params || !dr.geo) continue;
    if (e.isSpawn && dr.discModel && dr.discGeo) discs.push(e);
    if (dr.transparent || dr.additive) { trans.push(e); continue; }
    R.draw(dr.geo, dr.model, dr.params);
  }

  /* --- Avatar rigs (opaque) --- */
  if (this._avatars.size) {
    var self = this;
    this._avatars.forEach(function (rig) {
      if (rig._disposed) return;
      if (rig._skinned && typeof rig.draw === 'function') {
        try { rig.draw(self._frameDt || 1 / 60); } catch (e) { /* skinned rig is best-effort */ }
      } else self._drawRig(rig, R, GLM);
    });
  }

  /* --- Transparent parts, far-to-near --- */
  if (trans.length) {
    trans.sort(function (a, b) { return b._draw.distSq - a._draw.distSq; });
    R.setBlend(true);
    R.setDepthTest(true);
    var dw = null;
    for (var ti = 0; ti < trans.length; ti++) {
      var te = trans[ti], td = te._draw;
      var want = td.depthWrite !== false;
      if (want !== dw) { R.setDepthWrite(want); dw = want; }
      R.draw(td.geo, td.model, td.params);
    }
    R.setDepthWrite(false);
  }

  /* --- Spawn discs (after their boxes, in the transparent phase) --- */
  if (discs.length) {
    var discParams = this._getDiscParams();
    R.setBlend(true);
    R.setDepthTest(true);
    R.setDepthWrite(false);
    for (var di = 0; di < discs.length; di++) {
      entriesDiscDraw(discs[di], R, discParams);
    }
  }

  /* --- Name sprites (depth test OFF, so labels read through walls) --- */
  if (this._avatars.size) {
    R.setBlend(true);
    R.setDepthWrite(false);
    R.setDepthTest(false);
    var sc = this._sprCenter;
    var self2 = this;
    this._avatars.forEach(function (rig) {
      if (rig._disposed || !rig._nameTex || !rig.group || !rig.group.position) return;
      if (rig.group.visible === false) return;
      if (rig._headVisible === false) return;
      if (rig.nameSprite && rig.nameSprite.visible === false) return;
      var gp = rig.group.position;
      /* feet origin + 5.6 up (posCenter-based: +3.1 over centre) */
      sc[0] = num(gp.x, 0); sc[1] = num(gp.y, 0) + 5.6; sc[2] = num(gp.z, 0);
      R.drawSprite(rig._nameTex, sc, self2._camRightA, self2._camUpA, 5, 1.25, 1);
    });
    R.setDepthTest(true);
  }

  /* --- Selection lines (depth off) --- */
  if (this._selVisible && this.selected) {
    R.setBlend(false);
    R.setDepthWrite(false);
    R.setDepthTest(false);
    R.drawLines(this._selPositions, null, [1, 1, 0], 1);
    R.setDepthTest(true);
  }

  /* World-particle ejecta (brass + smoke), depth-tested like the world. */
  if (this._ejecta && BF.Ejecta && BF.Ejecta.drawMesh) {
    try { BF.Ejecta.drawMesh(R, GLM, this._ejecta); } catch (e) { /* best-effort */ }
  }

  /* Client-only first-person viewmodel (hands + pistol). Never replicated:
     other players are drawn above as normal skinned rigs. */
  if (this._viewModel && BF.ViewModel && BF.ViewModel.draw) {
    try {
      BF.ViewModel.draw(R, GLM, this._viewModel, {
        x: this._camPos.x, y: this._camPos.y, z: this._camPos.z,
        yaw: this.camera.rotation ? this.camera.rotation.y : this.playerCam.yaw,
        pitch: this.camera.rotation ? this.camera.rotation.x : this.playerCam.pitch
      });
    } catch (e) { /* viewmodel is best-effort */ }
  }

  R.setDepthWrite(true);
  R.setBlend(false);
};
function entriesDiscDraw(entry, R, discParams) {
  R.draw(entry._draw.discGeo, entry._draw.discModel, discParams);
}
Renderer.prototype.dispose = function () {
  if (this._disposed) return;
  this._disposed = true;
  if (typeof global.removeEventListener === 'function' && this._onResize) {
    global.removeEventListener('resize', this._onResize);
  }
  if (this._resizeObserver) { try { this._resizeObserver.disconnect(); } catch (e) {} this._resizeObserver = null; }
  this._disposeSelectionBox();
  /* Avatars own per-rig face/name GL textures. */
  var rigs = [];
  this._avatars.forEach(function (r) { rigs.push(r); });
  for (var i = 0; i < rigs.length; i++) {
    try { if (typeof rigs[i].dispose === 'function') rigs[i].dispose(); } catch (e2) {}
  }
  this._avatars.clear();
  /* Shared caches (geometries/textures are owned by BF.GL; only drop
   * our handle references and delete our uploaded texture handles). */
  this._geoCache.clear();
  this._matCache.clear();
  for (var kind in this._texCache) {
    if (Object.prototype.hasOwnProperty.call(this._texCache, kind)) {
      tryDeleteGLTexture(this._gl, this._texCache[kind]);
    }
  }
  this._texCache = {};
  tryDeleteGLTexture(this._gl, this._discTex);
  this._discTex = null;
  this._discParams = null;
  this._meshes.clear();
  this._pickParts.length = 0;
  this._transScratch.length = 0;
  this._discScratch.length = 0;
  if (this.domElement && this.domElement.parentNode && typeof this.domElement.parentNode.removeChild === 'function') {
    this.domElement.parentNode.removeChild(this.domElement);
  }
  if (this.guiLayer && this.guiLayer.parentNode && typeof this.guiLayer.parentNode.removeChild === 'function') {
    this.guiLayer.parentNode.removeChild(this.guiLayer);
  }
  if (this._gl && typeof this._gl.dispose === 'function') {
    try { this._gl.dispose(); } catch (e3) {}
  }
};

})(typeof window !== 'undefined' ? window : (typeof globalThis !== 'undefined' ? globalThis : this));

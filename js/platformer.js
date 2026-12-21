(function (global) {
'use strict';
/*
 * BloxIt Chibi Platformer (js/platformer.js → BF.Platformer).
 *
 * A complete, testable platformer demo: a level descriptor
 * (`bloxit-platformer-1`), pure gameplay rules, Part/Script builders, and a
 * model slot for user-supplied rig descriptions. DOM-free at load time so
 * all the maths is Node-testable (tests/platformer.test.js).
 *
 * The playable character is driven by the existing engine character
 * (network.Server → Physics.stepCharacter) so no second controller exists;
 * the visible chibi is a fully rigged skeleton of parts driven by BF.Rig
 * FK + animation clips, with real verlet clothing physics (BF.Sim chains).
 * Creator scripts get `Rig` and `Platformer` as sandbox globals.
 *
 * External character models: see assets/models/README.md and
 * docs/11-PLATFORMER-AND-RIGS.md. No third-party art ships in this repo;
 * users can drop their own locally obtained model/rig into assets/models/.
 */
var BF = global.BF || (global.BF = {});
var Platformer = BF.Platformer || (BF.Platformer = {});
Platformer.VERSION = 'bloxit-platformer-1';

function isNum(v) { return typeof v === 'number' && isFinite(v); }
function num(v, d) { return isNum(v) ? v : d; }
function clamp(v, a, b) { return v < a ? a : (v > b ? b : v); }
function arr3(v, d) { return arrN(v, 3, d || [0, 0, 0]); }
function arrN(v, n, d) {
  if (v && v.length >= n) { var ok = true; for (var i = 0; i < n; i++) if (!isNum(v[i])) ok = false; if (ok) return v.slice(0, n); }
  return d.slice();
}
function v3(x, y, z) { return new BF.Vector3(x, y, z); }
function safeSet(o, k, v) { try { o[k] = v; } catch (e) {} }
function childrenOf(inst) {
  if (!inst) return [];
  try { if (typeof inst.GetChildren === 'function') return inst.GetChildren().slice(); } catch (e) {}
  return (inst.Children && inst.Children.length) ? inst.Children.slice() : [];
}
function descendantsOf(inst, out) {
  out = out || [];
  var kids = childrenOf(inst);
  for (var i = 0; i < kids.length; i++) { out.push(kids[i]); descendantsOf(kids[i], out); }
  return out;
}
function findByName(root, name) {
  var all = descendantsOf(root);
  for (var i = 0; i < all.length; i++) if (all[i].Name === name) return all[i];
  return null;
}
function findByClass(root, cls) {
  var all = descendantsOf(root), out = [];
  for (var i = 0; i < all.length; i++) if (all[i].ClassName === cls) out.push(all[i]);
  return out;
}
function addInst(cls, parent, name) {
  var inst = BF.Instance.new(cls, parent || undefined);
  if (name) safeSet(inst, 'Name', name);
  return inst;
}
function styled(inst, pos, size, color, opts) {
  opts = opts || {};
  safeSet(inst, 'Size', v3(size[0], size[1], size[2]));
  safeSet(inst, 'Position', v3(pos[0], pos[1], pos[2]));
  if (color) safeSet(inst, 'Color', BF.Color3.fromRGB(color[0], color[1], color[2]));
  if (opts.material) safeSet(inst, 'Material', opts.material);
  if (opts.shape) safeSet(inst, 'Shape', opts.shape);
  safeSet(inst, 'Anchored', opts.anchored !== false);
  safeSet(inst, 'CanCollide', opts.canCollide !== false);
  if (opts.transparency !== undefined) safeSet(inst, 'Transparency', opts.transparency);
  return inst;
}
function part(parent, name, pos, size, color, opts) {
  return styled(addInst('Part', parent, name), pos, size, color, opts);
}

/* ------------------------------------------------------------------ level */
var DEFAULT_LEVEL = {
  format: 'bloxit-platformer-1',
  name: 'Chibi Platformer',
  spawn: [0, 1, 10],
  gravity: 60, jumpPower: 30, speed: 16,
  bounds: { minX: -26, maxX: 26, minZ: -125, maxZ: 22, minY: -20 },
  camera: { yaw: 0, elevation: 0.20, dist: 18, followLerp: 0.12 },
  platforms: [],
  collectibles: [],
  checkpoints: [],
  hazards: [],
  goal: { x: 0, y: 10, z: -104, size: [6, 1, 6], requiresAll: false },
  timeLimit: 120, coinsTotal: 12,
  rig: { source: 'procedural' }
};
(function makeLevel() {
  var defs = [
    // id, x, y(top), z, w, h, d, color, motion
    // Wide practice deck so running/jumping/landing can be tested without
    // falling off instantly (the rest of the course keeps its gaps).
    ['Platform01', 0, 0, 10, 24, 1, 30, [92, 168, 74], null],
    ['Platform02', 0, 1, -2, 8, 1, 8, [110, 180, 90], null],
    ['Platform03', 6, 2, -15, 7, 1, 7, [235, 200, 90], { axis: 'x', amplitude: 3, period: 5, phase: 0, kind: 'sine' }],
    ['Platform04', -2, 3, -27, 9, 1, 9, [120, 170, 230], null],
    ['Platform05', -9, 4, -39, 7, 1, 7, [235, 140, 175], null],
    ['Platform06', 0, 5, -51, 8, 1, 8, [160, 140, 235], { axis: 'z', amplitude: 3, period: 6, phase: 1, kind: 'sine' }],
    ['Platform07', 9, 6, -63, 7, 1, 7, [120, 210, 190], null],
    ['Platform08', 2, 7, -75, 9, 1, 9, [235, 180, 100], null],
    ['Platform09', -7, 8, -87, 7, 1, 7, [140, 200, 235], { axis: 'x', amplitude: 4, period: 5.5, phase: 2, kind: 'sine' }],
    ['Platform10', -1, 9, -98, 8, 1, 8, [180, 235, 140], null],
    ['Platform11', 0, 9.5, -104, 10, 1, 10, [220, 220, 235], null],
    ['GoalDeck', 0, 10, -104, 6, 1, 6, [255, 215, 80], null]
  ];
  for (var i = 0; i < defs.length; i++) {
    var d = defs[i];
    DEFAULT_LEVEL.platforms.push({
      id: d[0], name: d[0], x: d[1], y: d[2], z: d[3],
      size: [d[4], d[5], d[6]], color: d[7], motion: d[8]
    });
  }
  var coins = [
    [0, 2.2, 10], [0, 3.2, -2], [6, 4.2, -15], [-2, 5.2, -27],
    [-9, 6.2, -39], [0, 7.2, -51], [9, 8.2, -63], [2, 9.2, -75],
    [-7, 10.2, -87], [-1, 11.2, -98]
  ];
  for (var c = 0; c < coins.length; c++)
    DEFAULT_LEVEL.collectibles.push({ id: 'Coin' + (c < 9 ? '0' : '') + (c + 1), kind: 'coin',
      x: coins[c][0], y: coins[c][1], z: coins[c][2], value: 10, spin: true });
  DEFAULT_LEVEL.collectibles.push({ id: 'Gem01', kind: 'gem', x: 2, y: 9.5, z: -75, value: 25, spin: true });
  DEFAULT_LEVEL.collectibles.push({ id: 'Gem02', kind: 'gem', x: 0, y: 12, z: -104, value: 25, spin: true });
  DEFAULT_LEVEL.collectibles.push({ id: 'Pistol01', kind: 'pistol', x: 4, y: 2.2, z: 10, value: 0, spin: false });
  DEFAULT_LEVEL.checkpoints = [
    { id: 'Checkpoint1', x: -2, y: 3.2, z: -27, size: [3, 0.4, 3] },
    { id: 'Checkpoint2', x: 2, y: 7.2, z: -75, size: [3, 0.4, 3] },
    { id: 'Checkpoint3', x: 0, y: 9.7, z: -104, size: [3, 0.4, 3] }
  ];
})();
Platformer.DEFAULT_LEVEL = DEFAULT_LEVEL;

Platformer.level = function (opts) {
  opts = opts || {};
  var lvl = JSON.parse(JSON.stringify(DEFAULT_LEVEL));
  if (opts.origin) {
    var ox = num(opts.origin.x, 0), oz = num(opts.origin.z, 0), oy = num(opts.origin.y, 0);
    lvl.spawn = [lvl.spawn[0] + ox, lvl.spawn[1] + oy, lvl.spawn[2] + oz];
    lvl.platforms.forEach(function (p) { p.x += ox; p.y += oy; p.z += oz; });
    lvl.collectibles.forEach(function (c) { c.x += ox; c.y += oy; c.z += oz; });
    lvl.checkpoints.forEach(function (c) { c.x += ox; c.y += oy; c.z += oz; });
    lvl.goal.x += ox; lvl.goal.y += oy; lvl.goal.z += oz;
    lvl.bounds.minX += ox; lvl.bounds.maxX += ox;
    lvl.bounds.minZ += oz; lvl.bounds.maxZ += oz;
  }
  if (opts.gravity) lvl.gravity = opts.gravity;
  if (opts.timeLimit) lvl.timeLimit = opts.timeLimit;
  lvl.coinsTotal = lvl.collectibles.filter(function (c) { return c.kind !== 'pistol'; }).length;
  return lvl;
};
Platformer.validateLevel = function (lvl) {
  var errors = [];
  if (!lvl || lvl.format !== Platformer.VERSION) errors.push('format');
  if (!lvl.platforms || !Array.isArray(lvl.platforms) || lvl.platforms.length < 3) errors.push('platforms');
  if (!lvl.collectibles || !Array.isArray(lvl.collectibles)) errors.push('collectibles');
  if (!lvl.checkpoints || !Array.isArray(lvl.checkpoints)) errors.push('checkpoints');
  if (!lvl.goal || !isNum(lvl.goal.x) || !isNum(lvl.goal.y)) errors.push('goal');
  if (!arr3(lvl.spawn, null).length) errors.push('spawn');
  var coinCount = (lvl.collectibles || []).filter(function (c) { return c.kind !== 'pistol'; }).length;
  if (lvl.coinsTotal !== coinCount) errors.push('coinsTotal mismatch');
  (lvl.platforms || []).forEach(function (p) {
    if (!p.id || !isNum(p.x) || !isNum(p.y) || !isNum(p.z) || !p.size || p.size.length !== 3) errors.push('platform ' + p.id);
    if (p.motion && (!isNum(p.motion.period) || p.motion.period < 3 || !isNum(p.motion.amplitude))) errors.push('motion ' + p.id);
  });
  (lvl.collectibles || []).forEach(function (c) { if (!c.id || !isNum(c.x) || !isNum(c.y) || !isNum(c.z) || !isNum(c.value)) errors.push('collectible ' + c.id); });
  (lvl.checkpoints || []).forEach(function (c) { if (!c.id || !isNum(c.x) || !isNum(c.y) || !isNum(c.z)) errors.push('checkpoint ' + c.id); });
  return { ok: errors.length === 0, errors: errors };
};

/* ------------------------------------------------------------ pure rules */
Platformer.createState = function (lvl) {
  lvl = lvl || DEFAULT_LEVEL;
  return {
    time: 0, score: 0, coins: 0, checkpoint: null, won: false, dead: false,
    deaths: 0, timeup: false, collected: Object.create(null), hitCheckpoints: Object.create(null),
    message: '', beat: 0, lastClip: ''
  };
};
Platformer.stepState = function (state, dt, ctx) {
  var events = [];
  if (!state.won) {
    state.time += num(dt, 0);
    var limit = num(ctx && ctx.timeLimit, 120);
    if (limit > 0 && state.time >= limit && !state.timeup) {
      state.timeup = true; state.dead = true; state.deaths++;
      events.push({ type: 'timeup' });
    }
  }
  if (ctx) {
    if (ctx.dead && !state.dead) { state.dead = true; state.deaths++; events.push({ type: 'death' }); }
    if (ctx.dancing) state.beat = Math.floor(state.time * 2); // 120 BPM
  }
  return events;
};
function boxCenter(b) { return (b && b.center) || { x: 0, y: 0, z: 0 }; }
function overlaps(a, b, pad) {
  pad = num(pad, 0);
  if (!a || !b || !a.min || !a.max || !b.min || !b.max) return false;
  return a.min.x < b.max.x + pad && a.max.x > b.min.x - pad &&
         a.min.y < b.max.y + pad && a.max.y > b.min.y - pad &&
         a.min.z < b.max.z + pad && a.max.z > b.min.z - pad;
}
function boxAt(pos, size) {
  return {
    min: { x: pos[0] - size[0] / 2, y: pos[1] - size[1] / 2, z: pos[2] - size[2] / 2 },
    max: { x: pos[0] + size[0] / 2, y: pos[1] + size[1] / 2, z: pos[2] + size[2] / 2 },
    center: { x: pos[0], y: pos[1], z: pos[2] }, size: { x: size[0], y: size[1], z: size[2] }
  };
}
Platformer.checkCollectibles = function (state, lvl, playerBox) {
  var events = [];
  if (!state.won) (lvl.collectibles || []).forEach(function (c) {
    if (state.collected[c.id]) return;
    if (overlaps(playerBox, boxAt([c.x, c.y, c.z], [1.4, 1.4, 1.4]), 0.6)) {
      state.collected[c.id] = true;
      if (c.kind === 'pistol') {
        state.message = 'Pistol equipped — press V for first person, click to fire!';
        events.push({ type: 'equip', id: c.id, kind: 'pistol' });
        return;
      }
      state.coins++; state.score += num(c.value, 10);
      state.message = (c.kind === 'gem' ? 'Gem +' : 'Coin +') + num(c.value, 10);
      events.push({ type: 'collect', id: c.id, kind: c.kind, value: num(c.value, 10) });
    }
  });
  return events;
};
Platformer.checkCheckpoints = function (state, lvl, playerBox) {
  var events = [];
  (lvl.checkpoints || []).forEach(function (c) {
    if (state.hitCheckpoints[c.id]) return;
    if (overlaps(playerBox, boxAt([c.x, c.y, c.z], (c.size || [3, 0.4, 3]).map(function (v) { return v + 1; })), 0.6)) {
      state.hitCheckpoints[c.id] = true;
      state.checkpoint = c.id;
      state.message = 'Checkpoint!';
      events.push({ type: 'checkpoint', id: c.id, x: c.x, y: c.y, z: c.z });
    }
  });
  return events;
};
Platformer.checkGoal = function (state, lvl, playerBox) {
  if (state.won || !lvl.goal) return [];
  var g = lvl.goal;
  if (g.requiresAll && state.coins < (lvl.coinsTotal || 0)) return [];
  if (!overlaps(playerBox, boxAt([g.x, g.y + 1.5, g.z], g.size || [6, 3, 6]), 0.8)) return [];
  state.won = true; state.message = 'You reached the goal!';
  return [{ type: 'win' }];
};
Platformer.respawnPosition = function (state, lvl) {
  if (state && state.checkpoint) {
    for (var i = 0; i < (lvl.checkpoints || []).length; i++) {
      var c = lvl.checkpoints[i];
      if (c.id === state.checkpoint) return [c.x, c.y + 2.8, c.z];
    }
  }
  return [lvl.spawn[0], lvl.spawn[1] + 2.5, lvl.spawn[2]];
};
Platformer.motionPosition = function (p, t) {
  var m = p && p.motion;
  var pos = [num(p && p.x, 0), num(p && p.y, 0), num(p && p.z, 0)];
  if (!m || m.kind !== 'sine') return pos;
  var axis = m.axis === 'y' ? 1 : (m.axis === 'z' ? 2 : 0);
  var period = Math.max(0.001, num(m.period, 4));
  pos[axis] += Math.sin((num(t, 0) / period) * Math.PI * 2 + num(m.phase, 0)) * num(m.amplitude, 0);
  return pos;
};
Platformer.cameraTarget = function (lvl, charPos, prev) {
  var cam = lvl.camera || {};
  var pos = arr3(charPos, [0, 0, 0]);
  var lerp = clamp(num(cam.followLerp, 0.12), 0, 1);
  var out = arr3(prev, pos);
  out[0] = out[0] + (pos[0] - out[0]) * lerp;
  out[1] = out[1] + (pos[1] - out[1]) * lerp;
  out[2] = out[2] + (pos[2] - out[2]) * lerp;
  return { position: out, yaw: num(cam.yaw, 0), elevation: num(cam.elevation, 0.2), dist: num(cam.dist, 18) };
};

/* ----------------------------------------------------------- model slot */
var _hasGun = false;
var _gunListeners = [];
function setGunState(on) {
  var next = !!on;
  if (next === _hasGun) return _hasGun;
  _hasGun = next;
  for (var i = 0; i < _gunListeners.length; i++) {
    try { _gunListeners[i](_hasGun); } catch (e) {}
  }
  return _hasGun;
}
Platformer.equipGun = function (on) { return setGunState(on !== false); };
Platformer.toggleGun = function () { return setGunState(!_hasGun); };
Platformer.hasGun = function () { return _hasGun; };
Platformer.onGunChange = function (cb) {
  if (typeof cb === 'function') _gunListeners.push(cb);
  return function () { var i = _gunListeners.indexOf(cb); if (i >= 0) _gunListeners.splice(i, 1); };
};
var _activeRig = null;
var _skinnedHidden = false;
/* True when a local PMX/skinned model asset is loaded: the procedural
   bone/cloth visual parts must stay hidden, otherwise they draw a second
   "skeleton" over the real character. */
Platformer.hasSkinnedModel = function () {
  if (!BF.Models) return false;
  try { return (BF.Models.assetNames ? BF.Models.assetNames().length : 0) > 0; }
  catch (e) { return false; }
};
Platformer.setDance = function (on) {
  try {
    if (BF.Models && BF.Models.setDancing) BF.Models.setDancing(!!on);
  } catch (e) {}
  return !!on;
};
Platformer.isDancing = function () { return !!(BF.Models && BF.Models.isDancing && BF.Models.isDancing()); };
Platformer.syncRigVisibility = function (game) {
  if (!game || !game.GetDescendants) return 0;
  var hide = Platformer.hasSkinnedModel();
  if (hide === _skinnedHidden) return 0;
  var n = 0, d = game.GetDescendants();
  for (var i = 0; i < d.length; i++) {
    if (!/^(Bone_|Cloth_)/.test(d[i].Name || '')) continue;
    var want = hide ? 1 : (d[i]._bloxitVisualTransparency === undefined ? 0 : d[i]._bloxitVisualTransparency);
    if (d[i].Transparency !== want) { d[i].Transparency = want; n++; }
  }
  _skinnedHidden = hide;
  return n;
};
Platformer.setActiveRig = function (rig) {
  _activeRig = rig || null;
  return !!_activeRig;
};
Platformer.activeRig = function () { return _activeRig; };
Platformer.loadRigText = function (text) {
  try {
    var rig = JSON.parse(text);
    var res = BF.Rig && BF.Rig.validate ? BF.Rig.validate(rig) : { ok: false, errors: ['BF.Rig unavailable'] };
    if (!res.ok) return { ok: false, errors: res.errors };
    _activeRig = rig;
    // Host-side persistence is best-effort; sandbox scripts cannot touch it.
    try {
      if (typeof global.localStorage === 'object' && global.localStorage)
        global.localStorage.setItem('bloxit_rig_v1', JSON.stringify(rig));
    } catch (e) {}
    return { ok: true, errors: [], rig: rig };
  } catch (e) {
    return { ok: false, errors: ['Rig JSON parse failed: ' + (e && e.message ? e.message : 'invalid JSON')] };
  }
};

/* --------------------------------------------------------- script sources */
/* The embedded Script source must pass BF.Scripts.compileCheck (banned-token
   scan): no window/document/fetch/localStorage/constructor/Function/etc. */
Platformer.motionSource = function (p) {
  var m = p.motion || { axis: 'x', amplitude: 0, period: 4, phase: 0 };
  var axis = m.axis === 'y' ? 'y' : (m.axis === 'z' ? 'z' : 'x');
  return [
    'var target = script.Parent;',
    'var base = ' + JSON.stringify([p.x, p.y, p.z]) + ';',
    'var axis = "' + axis + '", amp = ' + num(m.amplitude, 0) + ', period = ' + num(m.period, 4) + ', phase = ' + num(m.phase, 0) + ';',
    'var t = 0;',
    'while (true) {',
    '  t += 0.05;',
    '  var p = new Vector3(base[0], base[1], base[2]);',
    '  p[axis] += Math.sin(t / period * Math.PI * 2 + phase) * amp;',
    '  target.Position = p;',
    '  await wait(0.05);',
    '}'
  ].join('\n');
};

Platformer.mainSource = function (lvl) {
  lvl = lvl || DEFAULT_LEVEL;
  return [
    'var LEVEL = ' + JSON.stringify(lvl) + ';',
    'var level = Platformer.level(LEVEL);',
    'var rig = Platformer.activeRig() || Rig.placeholder();',
    'var world = Sim.createWorld({ gravity: level.gravity });',
    'var cloth = Rig.createClothRig(rig, world);',
    'var anim = Rig.createAnimator(rig, { blendTime: 0.15 });',
    'var state = Platformer.createState(level);',
    'var lastP = null, t = 0, hudAcc = 0;',
    'function allOf(root, cls) { var out = []; var d = root && root.GetDescendants ? root.GetDescendants() : []; for (var i = 0; i < d.length; i++) if (d[i].ClassName === cls) out.push(d[i]); return out; }',
    'function findPart(name) { var d = workspace.GetDescendants(); for (var i = 0; i < d.length; i++) if (d[i].Name === name) return d[i]; return null; }',
    'function findLocalRoot() {',
    '  var want = game.LocalPlayerName ? game.LocalPlayerName + "_Character" : null;',
    '  var d = workspace.GetDescendants();',
    '  for (var i = 0; i < d.length; i++) {',
    '    var p = d[i];',
    '    if (p.Name !== "HumanoidRootPart" || !p.Parent) continue;',
    '    if (!want || (p.Parent.Name === want)) return p;',
    '  }',
    '  return null;',
    '}',
    'function findByPrefix(prefix) { var out = [], d = workspace.GetDescendants(); for (var i = 0; i < d.length; i++) if (d[i].Name && d[i].Name.indexOf(prefix) === 0) out.push(d[i]); return out; }',
    'var root = null, hum = null;',
    'for (var tries = 0; tries < 40 && !root; tries++) { root = findLocalRoot(); if (!root) await wait(0.1); }',
    'if (!root) { print("Chibi Platformer: waiting for the player character..."); }',
    'if (root && root.Parent && root.Parent.FindFirstChild) hum = root.Parent.FindFirstChild("Humanoid");',
    'var skinned = Platformer.hasSkinnedModel();',
    'var bones = {}, bp = findByPrefix("Bone_");',
    'for (var bi = 0; bi < bp.length; bi++) { if (skinned) bp[bi].Transparency = 1; else bones[bp[bi].Name.slice(5)] = bp[bi]; }',
    'var panels = {}, pool = findByPrefix("Cloth_"), specIds = ["skirt", "hairPony", "hairL", "ribbon", "tailTip"];',
    'if (skinned) for (var si0 = 0; si0 < pool.length; si0++) pool[si0].Transparency = 1;',
    'for (var pi = 0; pi < pool.length; pi++) { var nm = pool[pi].Name; for (var si = 0; si < specIds.length; si++) { if (nm.indexOf("Cloth_" + specIds[si] + "_") === 0) { var id = specIds[si]; if (!panels[id]) panels[id] = []; panels[id].push(pool[pi]); } } }',
    'var coins = {}, cs = findByPrefix("Pickup_");',
    'for (var ci = 0; ci < cs.length; ci++) coins[cs[ci].Name.slice(7)] = cs[ci];',
    'function findAny(name) { var d = game.GetDescendants(); for (var i = 0; i < d.length; i++) if (d[i].Name === name) return d[i]; return null; }',
    'function label(name) { return findAny(name); }',
    'var scoreLbl = label("ScoreLabel"), timerLbl = label("TimerLabel"), msgLbl = label("MessageLabel"), winLbl = label("WinLabel");',
    'var restartBtn = label("RestartButton");',
    'if (restartBtn && restartBtn.MouseButton1Click) restartBtn.MouseButton1Click.Connect(function () {',
    '  state = Platformer.createState(level);',
    '  Platformer.equipGun(false);',
    '  for (var k in coins) if (coins[k]) coins[k].Transparency = 0;',
    '  if (winLbl) winLbl.Visible = false;',
    '  if (msgLbl) msgLbl.Text = "Restart!";',
    '});',
    'function colliders() { var out = [], d = workspace.GetDescendants(); for (var i = 0; i < d.length; i++) { var p = d[i]; if (p.CanCollide === true && p.Size && p.Size.x > 0) out.push(p); } return out; }',
    'function setCF(p, a) { if (p) p.CFrame = new CFrame(new Vector3(a.position[0], a.position[1], a.position[2]), a.yaw, a.pitch, a.roll); }',
    'function setPanel(p, a) { if (p) { p.CFrame = new CFrame(new Vector3(a.position[0], a.position[1], a.position[2]), a.yaw, a.pitch, a.roll); p.Size = new Vector3(a.size[0], a.size[1], a.size[2]); } }',
    'function timeText(sec) { var s = Math.max(0, Math.floor(sec)); var m = Math.floor(s / 60); var r = s - m * 60; return (m < 10 ? "0" : "") + m + ":" + (r < 10 ? "0" : "") + r; }',
    'print("Chibi Platformer: GO! Collect coins, reach checkpoints, dance at the goal. Press B to dance!");',
    'while (true) {',
    '  var dt = 1 / 60; t += dt;',
    '  var p = root ? root.Position : new Vector3(0, 0, 0);',
    '  var yaw = root && root.CFrame && isFinite(root.CFrame.yaw) ? root.CFrame.yaw : 0;',
    '  var speed = lastP ? Math.sqrt(Math.pow(p.x - lastP.x, 2) + Math.pow(p.z - lastP.z, 2)) / dt : 0;',
    '  lastP = new Vector3(p.x, p.y, p.z);',
    '  var grounded = root ? Physics.findGround(p, colliders(), 1.2, { sizeY: 5 }) !== null : true;',
    '  var danceNow = state.won;',
    '  Platformer.setDance(danceNow);',
    '  if (Platformer.syncRigVisibility) Platformer.syncRigVisibility(game);',
    '  var ctx = { speed: speed, grounded: grounded, jumping: !grounded, dancing: danceNow,',
    '              won: state.won, dead: state.dead, timeLimit: level.timeLimit };',
    '  var pose = anim.update(dt, ctx);',
    '  var fk = Rig.forwardKinematics(rig, pose, { position: [p.x, p.y - 2.5, p.z], yaw: yaw });',
    '  for (var bn in bones) if (fk[bn]) { setCF(bones[bn], fk[bn]); }',
    '  cloth.pin(fk);',
    '  // Weapon parts are host-driven from the RENDERED skinned hand (main.js),',
    '  // not from this script\'s separate canonical rig — otherwise the gun floats.',
    '  world.step(dt);',
    '  for (var id in panels) { var ps = cloth.panels(id), arr = panels[id]; for (var q = 0; q < arr.length && q < ps.length; q++) setPanel(arr[q], ps[q]); }',
    '  var box = { min: new Vector3(p.x - 1, p.y - 2.5, p.z - 0.5), max: new Vector3(p.x + 1, p.y + 2.5, p.z + 0.5),',
    '              center: new Vector3(p.x, p.y, p.z), size: new Vector3(2, 5, 1) };',
    '  var evs = Platformer.stepState(state, dt, ctx)',
    '    .concat(Platformer.checkCollectibles(state, level, box))',
    '    .concat(Platformer.checkCheckpoints(state, level, box))',
    '    .concat(Platformer.checkGoal(state, level, box));',
    '  for (var e = 0; e < evs.length; e++) {',
    '    var ev = evs[e];',
    '    if (ev.type === "collect") { var cp = coins[ev.id]; if (cp) cp.Transparency = 1; if (msgLbl) msgLbl.Text = ev.kind === "gem" ? "Gem +" + ev.value : "Coin +" + ev.value; }',
    '    if (ev.type === "equip") { var wp = coins[ev.id]; if (wp) wp.Transparency = 1; Platformer.equipGun(true); if (msgLbl) msgLbl.Text = "Pistol equipped — press V, click to fire!"; print("Pistol equipped!"); }',
    '    if (ev.type === "checkpoint") {',
    '      var old = allOf(workspace, "SpawnLocation");',
    '      for (var oi = 0; oi < old.length; oi++) old[oi].Destroy();',
    '      var sp = Instance.new("SpawnLocation", workspace);',
    '      sp.Name = "PlatformerSpawn"; sp.Size = new Vector3(2.5, 0.3, 2.5);',
    '      sp.Position = new Vector3(ev.x, ev.y, ev.z); sp.Anchored = true;',
    '      if (msgLbl) msgLbl.Text = "Checkpoint!";',
    '    }',
    '    if (ev.type === "win") { anim.play("dance"); if (winLbl) winLbl.Visible = true; if (msgLbl) msgLbl.Text = "You win! Dance time!"; print("You reached the goal! Dance!"); }',
    '    if (ev.type === "timeup" || ev.type === "death") { if (hum && hum.TakeDamage) hum.TakeDamage(100); }',
    '  }',
    '  if (root && p.y < level.bounds.minY && !state.dead) { state.dead = true; state.deaths++; if (hum && hum.TakeDamage) hum.TakeDamage(100); }',
    '  for (var cn in coins) { var cpart = coins[cn]; if (cpart && cpart.Transparency === 0) { var cf = cpart.CFrame; if (cf) cf.yaw = t * 3; } }',
    '  hudAcc += dt;',
    '  if (hudAcc >= 0.1) {',
    '    hudAcc = 0;',
    '    if (scoreLbl) scoreLbl.Text = "Coins " + state.coins + "/" + level.coinsTotal + "   Score " + state.score;',
    '    if (timerLbl) timerLbl.Text = timeText(state.time) + "   Deaths " + state.deaths;',
    '  }',
    '  await wait(dt);',
    '}'
  ].join('\n');
};

/* ------------------------------------------------------------- builders */
/* Builds the whole demo into `game` (DataModel) or a parent Instance.
   Idempotent: removes any previous PlatformerRoot/Gui/Script first. */
Platformer.build = function (gameOrParent, opts) {
  opts = opts || {};
  var lvl = Platformer.level(opts.level || { origin: opts.origin });
  var game = gameOrParent;
  // If a Workspace was passed, climb to the DataModel for service lookups.
  if (gameOrParent && gameOrParent.ClassName === 'Workspace') game = gameOrParent.Parent || gameOrParent;
  var workspace = (game && game.Workspace) || (gameOrParent && gameOrParent.ClassName === 'Workspace' ? gameOrParent : null);
  var parent = workspace || gameOrParent;
  if (!parent) return null;
  function getService(name) {
    if (!game || !game.FindFirstChild) return null;
    var s = game.FindFirstChild(name);
    if (!s) s = addInst('Folder', game, name);
    return s;
  }
  // idempotency cleanup
  var prev = findByName(parent, 'PlatformerRoot');
  if (prev) prev.Destroy();
  var sss = getService('ServerScriptService');
  if (sss) { var oldS = findByName(sss, 'PlatformerScript'); if (oldS) oldS.Destroy(); }
  var sg = getService('StarterGui');
  if (sg) { var oldG = findByName(sg, 'PlatformerGui'); if (oldG) oldG.Destroy(); }

  var root = addInst('Folder', parent, 'PlatformerRoot');
  // platforms + moving platform scripts
  for (var i = 0; i < lvl.platforms.length; i++) {
    var p = lvl.platforms[i];
    var plat = part(root, p.id, [p.x, p.y - p.size[1] / 2, p.z], p.size, p.color,
      { material: p.material || 'Plastic', anchored: true, canCollide: true });
    if (p.motion) {
      var ms = addInst('Script', plat, p.id + '_Motion');
      safeSet(ms, 'Source', Platformer.motionSource(p));
    }
  }
  // spawn
  var spawn = addInst('SpawnLocation', root, 'SpawnLocation');
  styled(spawn, [lvl.spawn[0], lvl.spawn[1] - 0.5, lvl.spawn[2]], [8, 1, 8], [0, 200, 180],
    { anchored: true, canCollide: true });
  // checkpoints (visual pads; script turns them into spawn points)
  for (var k = 0; k < lvl.checkpoints.length; k++) {
    var cp = lvl.checkpoints[k];
    part(root, cp.id, [cp.x, cp.y, cp.z], cp.size || [3, 0.4, 3], [255, 210, 70],
      { material: 'Neon', anchored: true, canCollide: false });
  }
  // goal arch + podium
  var g = lvl.goal;
  part(root, 'Goal', [g.x, g.y - 0.5, g.z], g.size || [6, 1, 6], [255, 215, 80],
    { material: 'Neon', anchored: true, canCollide: true });
  part(root, 'GoalArchL', [g.x - 3, g.y + 3, g.z], [1, 6, 1], [255, 120, 180], { anchored: true, canCollide: true });
  part(root, 'GoalArchR', [g.x + 3, g.y + 3, g.z], [1, 6, 1], [255, 120, 180], { anchored: true, canCollide: true });
  part(root, 'GoalArchTop', [g.x, g.y + 6, g.z], [7, 1, 1], [255, 180, 80], { material: 'Neon', anchored: true, canCollide: true });
  // collectibles (visual only; script hides them)
  for (var c = 0; c < lvl.collectibles.length; c++) {
    var co = lvl.collectibles[c];
    part(root, 'Pickup_' + co.id, [co.x, co.y, co.z], [0.9, 0.9, 0.9],
      co.kind === 'gem' ? [120, 220, 255] : [255, 215, 60],
      { material: 'Neon', shape: co.kind === 'gem' ? 'Ball' : 'Cylinder', anchored: true, canCollide: false });
  }
  // rigged chibi visual parts (Anchored, CanCollide=false, not runtime).
  // Hidden when a real skinned model asset is loaded locally.
  var hideVisualRig = Platformer.hasSkinnedModel();
  var rig = Platformer.activeRig() || (BF.Rig ? BF.Rig.placeholder() : null);
  if (rig) {
    for (var bi = 0; bi < rig.bones.length; bi++) {
      var b = rig.bones[bi];
      var bp = part(root, 'Bone_' + b.name, [0, -30, 0], b.size, b.color,
        { shape: b.shape || 'Block', anchored: true, canCollide: false,
          transparency: hideVisualRig || b.visible === false ? 1 : 0 });
      bp._bloxitVisualTransparency = b.visible === false ? 1 : 0;
    }
    var cloth = rig.cloth || [];
    for (var ci2 = 0; ci2 < cloth.length; ci2++) {
      var sp = cloth[ci2], vis = sp.visual || {}, size = vis.size || [0.25, 0.25, 0.1];
      var count = (sp.kind === 'cloth') ? Math.max(1, ((sp.cols || 6) - 1) * ((sp.rows || 3) - 1)) : (sp.segments || 5);
      for (var q = 0; q < count; q++) {
        var cpart = part(root, 'Cloth_' + sp.id + '_' + q, [0, -30, 0], size, vis.color || [245, 130, 180],
          { anchored: true, canCollide: false, transparency: hideVisualRig ? 1 : 0 });
        cpart._bloxitVisualTransparency = 0;
      }
    }
  }
  // Third-person pistol: attached to the right hand FK when equipped.
  part(root, 'Weapon_Pistol', [0, -30, 0], [0.10, 0.09, 0.30], [40, 42, 48],
    { material: 'Metal', anchored: true, canCollide: false, transparency: 1 });
  part(root, 'Weapon_Grip', [0, -30, 0], [0.08, 0.18, 0.10], [35, 25, 22],
    { anchored: true, canCollide: false, transparency: 1 });
  part(root, 'Weapon_Slide', [0, -30, 0], [0.10, 0.05, 0.26], [72, 74, 84],
    { material: 'Metal', anchored: true, canCollide: false, transparency: 1 });
  part(root, 'Weapon_Mag', [0, -30, 0], [0.07, 0.16, 0.09], [35, 25, 22],
    { anchored: true, canCollide: false, transparency: 1 });
  // HUD
  if (sg) {
    var gui = addInst('ScreenGui', sg, 'PlatformerGui');
    function label(name, text, pos, size) {
      var l = addInst('TextLabel', gui, name);
      safeSet(l, 'Text', text);
      safeSet(l, 'Position', new BF.UDim2(pos[0], pos[1]));
      safeSet(l, 'Size', new BF.UDim2(size[0], size[1]));
      return l;
    }
    label('ScoreLabel', 'Coins 0/' + lvl.coinsTotal + '   Score 0', [0.02, 0.02], [0.4, 0.06]);
    label('TimerLabel', '00:00   Deaths 0', [0.02, 0.09], [0.4, 0.06]);
    label('MessageLabel', 'Collect coins!', [0.3, 0.8], [0.4, 0.08]);
    var win = label('WinLabel', 'YOU WIN! DANCE!', [0.25, 0.35], [0.5, 0.12]);
    safeSet(win, 'Visible', false);
    var btn = addInst('TextButton', gui, 'RestartButton');
    safeSet(btn, 'Text', 'Restart');
    safeSet(btn, 'Position', new BF.UDim2(0.02, 0.16));
    safeSet(btn, 'Size', new BF.UDim2(0.14, 0.06));
  }
  // main script
  if (sss) {
    var script = addInst('Script', sss, 'PlatformerScript');
    safeSet(script, 'Source', Platformer.mainSource(lvl));
  }
  Platformer.syncRigVisibility(game);
  return root;
};

/* ---------------------------------------------------------- host glue */
Platformer.attach = function (engine) {
  if (typeof document === 'undefined' || typeof global.window === 'undefined') return false;
  if (!engine || !engine.game) return false;
  var attached = false;
  try {
    if (typeof engine.onEvent === 'function') {
      engine.onEvent(function (ev) {
        if (!ev || ev.type !== 'playstate') return;
        var ws = engine.game && engine.game.Workspace;
        var isPlat = ws && typeof ws.GetDescendants === 'function' &&
          findByName(ws, 'PlatformerRoot') !== null;
        attached = !!isPlat && !!ev.playing;
        if (typeof engine.setCamera === 'function') {
          engine.setCamera(attached
            ? { yaw: 0, pitch: 0.35 - 0.20, dist: 18, firstPerson: false }
            : { yaw: 0.6, pitch: 0.3, dist: 14, firstPerson: false });
        }
      });
    }
    // No avatar-hiding wrapper: rigFor() creates EITHER a skinned
    // OR a box rig per player, never both. Hiding generic avatars would
    // also hide bots on the Performance preset (where the skinned count
    // is capped to 1).
  } catch (e) { /* host glue is best-effort */ }
  return true;
};

if (typeof module !== 'undefined' && module.exports) module.exports = Platformer;
})(typeof globalThis !== 'undefined' ? globalThis : this);

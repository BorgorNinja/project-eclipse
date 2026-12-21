(function (global) {
'use strict';
/*
 * BloxIt first-person viewmodel (js/viewmodel.js → BF.ViewModel).
 *
 * Client-only: draws the local player's hands (and an equipped pistol)
 * directly in front of the camera. Other players never see it — their
 * skinned rigs are rendered normally by the shared renderer. No DOM
 * at load time; all transforms are pure maths so Node tests can check them.
 */
var BF = global.BF || (global.BF = {});
var VM = BF.ViewModel || (BF.ViewModel = {});
VM.VERSION = 'bloxit-viewmodel-1';

function isNum(v) { return typeof v === 'number' && isFinite(v); }
function num(v, d) { return isNum(v) ? v : d; }
function clamp(v, a, b) { return v < a ? a : (v > b ? b : v); }
function vadd(a, b) { return [a[0] + b[0], a[1] + b[1], a[2] + b[2]]; }
function vscale(a, s) { return [a[0] * s, a[1] * s, a[2] * s]; }

/* Skin tone + pistol palette (RGB 0..1). */
VM.SKIN = [0.96, 0.80, 0.62];
VM.SLEEVE = [0.42, 0.30, 0.62];
VM.GUN = {
  body: [0.16, 0.17, 0.20], slide: [0.28, 0.29, 0.33],
  grip: [0.20, 0.14, 0.12], sight: [0.55, 0.56, 0.60],
  flash: [1.0, 0.82, 0.30]
};
/* Where the pistol sits relative to the right hand (studs, camera space). */
VM.GUN_OFFSET = { forward: 0.13, right: -0.01, up: 0.035, yaw: 0.06, pitch: 0.0, roll: -0.12 };

/* Seeded LCG (same family as js/gl.js), so flash/shake are deterministic. */
VM.createRng = function (seed) {
  var s = (Number(seed) >>> 0) || 0x9e3779b9;
  return function () { s = (Math.imul(s, 1664525) + 1013904223) >>> 0; return s / 4294967296; };
};
VM.FLASH = { duration: 0.13, attack: 0.008, muzzleForward: 0.32, muzzleUp: 0.045, sparks: 9, smoke: 3 };
VM.WEAPON = { capacity: 15, magOut: 0.70, magIn: 0.85, rack: 0.65 };
/* Slide offset is MUZZLE-POSITIVE in both FP (at oz) and TP (gun local +Z
   after the hand-frame flip): rest near body center, recoil = -travel. */
VM.SLIDE = { restZ: -0.01, travel: 0.075, duration: 0.12, backDur: 0.030, returnDur: 0.090,
             rackBackDur: 0.100, rackDwell: 0.010 };
VM.SLIDE_RETURN_KEYS = [[0,1.00],[18,0.66],[38,0.30],[55,0.04],[66,-0.04],[76,-0.07],[84,-0.03],[90,0]];
VM.slideReturnCurve = function (ms) {
  var ks = VM.SLIDE_RETURN_KEYS, t = clamp(num(ms, 0), 0, 90);
  for (var i = 0; i < ks.length - 1; i++) {
    if (t >= ks[i][0] && t <= ks[i+1][0]) {
      var u = (t - ks[i][0]) / Math.max(0.001, ks[i+1][0] - ks[i][0]);
      var c = 0.5 - 0.5 * Math.cos(Math.PI * u);
      return ks[i][1] + (ks[i+1][1] - ks[i][1]) * c;
    }
  }
  return 0;
};
VM.ADS = { fov: 52, baseFov: 70, zoom: 0.30, sway: 0.70, shake: 0.60,
           bob: 0.80, blend: 0.12, leftX: 0.00, rightX: 0.0, handUp: -0.10,
           gunRight: -0.05, gunUp: 0.01, gunForward: 0.18, recoilScale: 0.60 };
VM.adsFov = function (a) { return VM.ADS.baseFov + (VM.ADS.fov - VM.ADS.baseFov) * clamp(num(a, 0), 0, 1); };
VM.adsDist = function (d, a) {
  var base = Math.max(2, num(d, 14));
  return Math.min(base, Math.max(2, base * (1 - VM.ADS.zoom * clamp(num(a, 0), 0, 1))));
};
VM.adsShake = function (a) { return 1 - VM.ADS.shake * clamp(num(a, 0), 0, 1); };

/* Pure flash envelope: fast attack, smooth decay, exactly 0 at duration. */
VM.flashEnvelope = function (t, duration) {
  var d = num(duration, VM.FLASH.duration);
  var u = clamp(num(t, 0) / d, 0, 1);
  var alpha = Math.min(1, num(t, 0) / VM.FLASH.attack) * Math.pow(1 - u, 1.6);
  var scale = 0.55 + 0.75 * Math.sin(Math.PI * Math.pow(u, 0.6));
  var smokeGate = u <= 0.18 ? 0 : (u >= 0.45 ? 1 - u : (u - 0.18) / 0.27);
  return { t01: u, alpha: alpha, scale: scale, smoke: clamp(smokeGate, 0, 1) };
};

/* Damped-spring camera shake. Never mutates the underlying aim state. */
VM.SHAKE = { life: 0.28, omegaPos: 52, omegaRot: 36, omegaFov: 42, zetaPos: 0.60, zetaRot: 0.45, zetaFov: 0.45 };
VM.adsShakeRot = function (a) { a = clamp(num(a,0),0,1); return 0.30 + 0.70*Math.pow(1-a,2); };
VM.adsShakePos = function (a) { a = clamp(num(a,0),0,1); return 0.55 + 0.45*(1-a); };
VM.adsShake = VM.adsShakeRot;
VM.createShake = function (opts) {
  opts = opts || {};
  var life = Math.max(0.05, num(opts.life, VM.SHAKE.life));
  var motion = opts.reducedMotion ? 0.12 : 1;
  var intensity = clamp(num(opts.intensity, 1), 0, 2);
  var sh = { t: 0, life: life, intensity: intensity, seed: num(opts.seed, 12345) >>> 0,
             d: new Float32Array(7), v: new Float32Array(7) };
  var OM = [52,52,52,36,36,36,42], ZE = [.6,.6,.6,.45,.45,.45,.45];
  var HI = [0.030,0.045,0.015, 0.030,0.034,0.020, 2.2];
  var LO = [-0.030,-0.015,-0.040, -0.030,-0.012,-0.020, -0.4];
  var VMAX = [8,8,8, 4,5,4, 160];
  function clampD(){ for (var i=0;i<7;i++){ if(sh.d[i]>HI[i])sh.d[i]=HI[i]; if(sh.d[i]<LO[i])sh.d[i]=LO[i]; if(!isFinite(sh.d[i]))sh.d[i]=0; } }
  sh.impulse = function (strength) {
    var s = clamp(num(strength,1),0,2) * intensity * motion;
    if (s <= 0) return false;
    var rng = VM.createRng((sh.seed=(Math.imul(sh.seed,1664525)+1013904223)>>>0));
    var R = function(){ return rng()*2-1; };
    sh.v[0] += R()*1.30*s;
    sh.v[1] += (1.1+rng()*0.7)*s; sh.d[1] += 0.010*s;
    sh.v[2] -= (0.9+rng()*0.6)*s; sh.d[2] -= 0.012*s;
    sh.v[3] += R()*1.10*s;
    sh.v[4] += (0.95+R()*0.30)*s; sh.d[4] += 0.010*s;
    sh.v[5] += R()*0.90*s;
    sh.d[6] += 0.9*s; sh.v[6] += 55*s;
    for (var i=0;i<7;i++) sh.v[i]=clamp(sh.v[i],-VMAX[i],VMAX[i]);
    clampD(); sh.t = life; return true;
  };
  sh.update = function (dt) {
    dt = clamp(num(dt,0),0,0.05);
    if (sh.t<=0 || dt<=0) { if(sh.t<=0){sh.d.fill(0);sh.v.fill(0);} return sh; }
    var n = Math.max(1, Math.min(16, Math.ceil(dt*240))), h = dt/n;
    for (var q=0;q<n;q++) for (var i=0;i<7;i++) {
      var k=OM[i]*OM[i], c=2*ZE[i]*OM[i];
      sh.v[i] += (-k*sh.d[i]-c*sh.v[i])*h; sh.d[i] += sh.v[i]*h;
    }
    clampD(); sh.t -= dt;
    if (sh.t<=0){ sh.d.fill(0); sh.v.fill(0); }
    return sh;
  };
  sh.sample = function () {
    var fade = sh.t>0 ? clamp(sh.t/0.06,0,1) : 0;
    var o=[]; for (var i=0;i<7;i++) o[i]=clamp(sh.d[i]*fade, LO[i], HI[i]);
    return { pos:o.slice(0,3), rot:o.slice(3,6), fov:o[6], fade:fade, active:sh.t>0 };
  };
  sh.reset = function(){ sh.t=0; sh.d.fill(0); sh.v.fill(0); return sh; };
  sh.setIntensity = function(v){ intensity=clamp(num(v,1),0,2); sh.intensity=intensity; return intensity; };
  return sh;
};

/* 15-round magazine FSM: idle → magOut → magIn → rack → idle. */
VM.createWeapon = function (opts) {
  opts = opts || {};
  var w = { phase: 'idle', t: 0, ammo: num(opts.ammo, VM.WEAPON.capacity), autoReload: false };
  w.state = function () {
    var durations = { magOut: VM.WEAPON.magOut, magIn: VM.WEAPON.magIn, rack: VM.WEAPON.rack };
    var total = w.phase === 'idle' ? 0 : durations[w.phase] || 0;
    var elapsed = 0;
    if (w.phase === 'magIn') elapsed = VM.WEAPON.magOut + w.t;
    else if (w.phase === 'rack') elapsed = VM.WEAPON.magOut + VM.WEAPON.magIn + w.t;
    else if (w.phase === 'magOut') elapsed = w.t;
    var whole = VM.WEAPON.magOut + VM.WEAPON.magIn + VM.WEAPON.rack;
    return { phase: w.phase, t: w.t, ammo: w.ammo, capacity: VM.WEAPON.capacity,
             progress: total > 0 ? clamp(w.t / total, 0, 1) : 0,
             overall: whole > 0 ? clamp(elapsed / whole, 0, 1) : 0,
             reloading: w.phase !== 'idle', canFire: w.phase === 'idle' && w.ammo > 0 };
  };
  w.fire = function () {
    if (w.phase !== 'idle' || w.ammo <= 0) return null;
    w.ammo--;
    if (w.ammo === 0) w.autoReload = true;
    return { recoil: 1, strength: 1 };
  };
  w.reload = function () {
    if (w.phase !== 'idle' || w.ammo >= VM.WEAPON.capacity) return false;
    w.phase = 'magOut'; w.t = 0;
    return true;
  };
  w.update = function (dt) {
    dt = clamp(num(dt, 0), 0, 0.05);
    if (w.phase === 'idle') {
      if (w.autoReload) { w.autoReload = false; w.reload(); }
      return w;
    }
    w.t += dt;
    if (w.phase === 'magOut' && w.t >= VM.WEAPON.magOut) { w.phase = 'magIn'; w.t -= VM.WEAPON.magOut; }
    if (w.phase === 'magIn' && w.t >= VM.WEAPON.magIn) {
      w.phase = 'rack'; w.t -= VM.WEAPON.magIn; w.ammo = VM.WEAPON.capacity;
    }
    if (w.phase === 'rack' && w.t >= VM.WEAPON.rack) { w.phase = 'idle'; w.t = 0; }
    return w;
  };
  w.reset = function () { w.phase = 'idle'; w.t = 0; w.ammo = VM.WEAPON.capacity; w.autoReload = false; return w; };
  return w;
};

VM.create = function (opts) {
  opts = opts || {};
  var st = {
    time: 0, bob: 0, sway: [0, 0], recoil: 0, equipped: !!opts.equipped,
    visible: !!opts.visible, fireTimer: 0, kick: [0, 0, 0],
    reload: null, flash: { t: VM.FLASH.duration, active: false, parts: [], phase: 0 },
    aim: 0, aiming: false, slideBack: 0, slidePhase: 'rest', slideT: 0, _slideX0: 0, _pendingHold: false, _prevReloadPhase: 'idle',
    _seed: num(opts.seed, 0x9e3779b9) >>> 0
  };
  st.update = function (dt, ctx) {
    dt = clamp(num(dt, 0), 0, 0.05);
    ctx = ctx || {};
    st.time += dt;
    var aimTarget = st.aiming ? 1 : 0;
    st.aim += (aimTarget - st.aim) * Math.min(1, dt / VM.ADS.blend);
    var speed = Math.max(0, num(ctx.speed, 0));
    var move = clamp(speed / 16, 0, 1);
    // Gentle walking bob + a small landing dip (reduced while aiming).
    var bobAmp = (0.018 * move + (ctx.jumping ? 0.012 : 0)) * (1 - VM.ADS.bob * st.aim);
    st.bob = Math.sin(st.time * 10.5) * bobAmp;
    var swayK = 1 - VM.ADS.sway * st.aim;
    var targetSway = [clamp(num(ctx.yawVel, 0) * -0.05, -0.06, 0.06) * swayK,
                      clamp(num(ctx.pitchVel, 0) * -0.04, -0.05, 0.05) * swayK];
    var smooth = Math.min(1, dt * (9 + 9 * st.aim));
    st.sway[0] += (targetSway[0] - st.sway[0]) * smooth;
    st.sway[1] += (targetSway[1] - st.sway[1]) * smooth;
    st.recoil *= Math.exp(-11 * dt);
    if (st.fireTimer > 0) st.fireTimer = Math.max(0, st.fireTimer - dt);
    if (st.flash.active) {
      st.flash.t += dt;
      if (st.flash.t >= VM.FLASH.duration) { st.flash.active = false; st.flash.parts.length = 0; }
    }
    st.reload = ctx.reload || null;
    // Slide state machine: back (30ms easeOutCubic) -> return (90ms cosine
    // keys with forward overshoot) -> rest; hold-open on empty; rack pull.
    var relPh = (st.reload && st.reload.phase) || 'idle';
    if (relPh === 'rack' && st._prevReloadPhase !== 'rack') {
      if (st.slidePhase === 'hold') { st.slidePhase = 'return'; st.slideT = 0; }
      else { st.slidePhase = 'rackBack'; st.slideT = 0; st._slideX0 = st.slideBack; }
    }
    st._prevReloadPhase = relPh;
    var guard = 0;
    while (guard++ < 4) {
      if (st.slidePhase === 'back') {
        st.slideT += dt;
        var u = clamp(st.slideT / VM.SLIDE.backDur, 0, 1);
        st.slideBack = st._slideX0 + (1 - st._slideX0) * (1 - Math.pow(1-u, 3));
        if (u >= 1) { st.slideBack = 1;
          if (st._pendingHold || (st.reload && st.reload.ammo === 0)) st.slidePhase = 'hold';
          else { st.slidePhase = 'return'; st.slideT = 0; }
          continue; }
        break;
      } else if (st.slidePhase === 'return') {
        st.slideT += dt;
        st.slideBack = VM.slideReturnCurve(st.slideT * 1000);
        if (st.slideT >= VM.SLIDE.returnDur) { st.slideBack = 0; st.slidePhase = 'rest'; st.slideT = 0; }
        break;
      } else if (st.slidePhase === 'rackBack') {
        st.slideT += dt;
        var u2 = clamp(st.slideT / VM.SLIDE.rackBackDur, 0, 1);
        var e2 = u2 < 0.5 ? 4*u2*u2*u2 : 1 - Math.pow(-2*u2+2,3)/2;
        st.slideBack = st._slideX0 + (1 - st._slideX0) * e2;
        if (u2 >= 1) { st.slideBack = 1; st.slidePhase = 'rackDwell'; st.slideT = 0; continue; }
        break;
      } else if (st.slidePhase === 'rackDwell') {
        st.slideT += dt; st.slideBack = 1;
        if (st.slideT >= VM.SLIDE.rackDwell) { st.slidePhase = 'return'; st.slideT = 0; continue; }
        break;
      } else { // rest / hold
        if (st.slidePhase === 'hold') st.slideBack = 1;
        break;
      }
    }
    return st;
  };
  st.fire = function (fopts) {
    st.recoil = 1; st.fireTimer = 0.07;
    if (st.slidePhase !== 'hold') {
      st.slidePhase = 'back'; st.slideT = 0; st._slideX0 = clamp(st.slideBack, 0, 1);
      st._pendingHold = !!(fopts && fopts.ammoAfter === 0);
    }
    var rng = VM.createRng((st._seed = (Math.imul(st._seed, 1664525) + 1013904223) >>> 0));
    st.flash.t = 0; st.flash.active = true;
    st.flash.phase = rng() * Math.PI * 2;
    st.flash.parts.length = 0;
    for (var i = 0; i < VM.FLASH.sparks + VM.FLASH.smoke; i++) {
      st.flash.parts.push({
        a: rng() * Math.PI * 2, r: 0.6 + rng() * 0.8,
        len: 0.06 + rng() * 0.22, roll: rng() * 2 - 1,
        tint: rng(), smoke: i >= VM.FLASH.sparks
      });
    }
    return { recoil: 1, strength: 1 };
  };
  st.setEquipped = function (on) { st.equipped = !!on; return st.equipped; };
  st.setVisible = function (on) { st.visible = !!on; return st.visible; };
  st.setAiming = function (on) { st.aiming = !!on; return st.aiming; };
  st.state = function () {
    return { time: st.time, bob: st.bob, sway: st.sway.slice(), recoil: st.recoil,
             equipped: st.equipped, visible: st.visible, firing: st.fireTimer > 0,
             aiming: st.aiming, aim: st.aim, slideBack: clamp(st.slideBack, -0.07, 1), slidePhase: st.slidePhase, slideHoldOpen: st.slidePhase === 'hold' };
  };
  return st;
};

/* Camera basis matching render.js: yaw 0 faces -Z, pitch>0 looks up. */
VM.cameraBasis = function (yaw, pitch) {
  var y = num(yaw, 0), p = num(pitch, 0);
  var cp = Math.cos(p), sp = Math.sin(p);
  return {
    forward: [-Math.sin(y) * cp, sp, -Math.cos(y) * cp],
    right: [Math.cos(y), 0, -Math.sin(y)],
    up: [Math.sin(y) * sp, cp, Math.cos(y) * sp]
  };
};

/* Build world-space TRS specs for hands + gun, anchored to the camera. */
VM.transforms = function (st, camera, opts) {
  opts = opts || {};
  var b = VM.cameraBasis(camera.yaw, camera.pitch);
  var pos = [num(camera.x, 0), num(camera.y, 0), num(camera.z, 0)];
  var yaw = num(camera.yaw, 0), pitch = num(camera.pitch, 0);
  var aim = clamp(num(opts && opts.aim, num(st && st.aim, 0)), 0, 1);
  var recoil = num(st && st.recoil, 0) * (1 - VM.ADS.recoilScale * aim);
  var bob = num(st && st.bob, 0);
  var sway = (st && st.sway) || [0, 0];
  function place(side, dz, dx, dy) {
    // ADS centers/raises the hands and gun; recoil is reduced while aiming.
    dx += ((side < 0 ? VM.ADS.leftX : VM.ADS.rightX) - dx) * aim;
    dy += (VM.ADS.handUp - dy) * aim;
    if (side < 0) dz += (0.60 - dz) * aim; // left hand moves up to support the gun
    var p = vadd(pos, vscale(b.forward, dz - recoil * 0.06));
    p = vadd(p, vscale(b.right, dx + sway[0]));
    p = vadd(p, vscale(b.up, dy + bob + sway[1] + recoil * 0.015));
    return { position: p, yaw: yaw, pitch: pitch, roll: 0 };
  }
  var left = place(-1, 0.52, -0.23, -0.25);
  var right = place(1, 0.50, 0.23, -0.26);
  var out = { left: left, right: right, gun: null };
  if (st && st.equipped) {
    var g = Object.assign({}, VM.GUN_OFFSET);
    g.right += (VM.ADS.gunRight - g.right) * aim;
    g.up += (VM.ADS.gunUp - g.up) * aim;
    g.forward += (VM.ADS.gunForward - g.forward) * aim;
    var rel = st.reload;
    if (rel && rel.reloading) {
      var p = rel.progress || 0;
      if (rel.phase === 'magOut') { g = Object.assign({}, g); g.pitch = -0.42 * p; g.roll += 0.18 * p; }
      else if (rel.phase === 'magIn') { g = Object.assign({}, g); g.pitch = -0.42 * (1 - p); g.roll += 0.18 * (1 - p); }
      else if (rel.phase === 'rack') { g = Object.assign({}, g); g.pitch = -0.12 * (1 - p); }
    }
    var gp = vadd(right.position, vscale(b.forward, g.forward - recoil * 0.05));
    gp = vadd(gp, vscale(b.right, g.right));
    gp = vadd(gp, vscale(b.up, g.up));
    var gyaw = yaw + g.yaw * (1 - aim), gripPitch = pitch + g.pitch, gripRoll = g.roll * (1 - aim);
    out.gun = {
      position: gp, yaw: gyaw, pitch: gripPitch, roll: gripRoll
    };
    // Right hand WRAPS the grip: back toward the wrist and slightly down.
    var gripPos = vadd(gp, vscale(b.forward, -0.12));
    gripPos = vadd(gripPos, vscale(b.up, -0.04));
    out.right = {
      position: gripPos,
      yaw: gyaw, pitch: gripPitch, roll: gripRoll
    };
  }
  return out;
};

/* Optional imported 9mm model (bloxit-model-1, gitignored local asset).
   No skin arrays needed: expand pos/norm/uv/idx into a triangle soup. */
VM.useModel = function (st, asset, R) {
  if (!st || !asset || !BF.Models || !BF.Models.instantiate) return false;
  var mesh = BF.Models.instantiate(asset);
  if (!mesh || !mesh.pos || !mesh.idx) return false;
  var N = mesh.idx.length;
  var soup = { pos: new Float32Array(N * 3), norm: new Float32Array(N * 3),
               uv: new Float32Array(N * 2), count: N };
  for (var i = 0; i < N; i++) {
    var v = mesh.idx[i];
    for (var k = 0; k < 3; k++) {
      soup.pos[i * 3 + k] = mesh.pos[v * 3 + k];
      if (mesh.norm) soup.norm[i * 3 + k] = mesh.norm[v * 3 + k];
    }
    if (mesh.uv) { soup.uv[i * 2] = mesh.uv[v * 2]; soup.uv[i * 2 + 1] = mesh.uv[v * 2 + 1]; }
  }
  soup.groups = (asset.groups || []).map(function (g) {
    return { kind: g.kind, start: g.start, count: g.count, part: g.part || g.name || '' };
  });
  st._gunGeo = soup;
  st._gunTex = Object.create(null);
  if (R && BF.Models.loadTextures) {
    BF.Models.loadTextures(R, asset, function (list) {
      (asset.groups || []).forEach(function (g, gi) {
        st._gunTex[g.kind] = (g.tex >= 0 && list[g.tex]) ? list[g.tex] : null;
        if (!st._gunGroups) st._gunGroups = [];
        st._gunGroups[gi] = { color: g.color || [1, 1, 1], opacity: g.opacity === undefined ? 1 : g.opacity };
      });
    });
  }
  st._gunParts = asset.parts || [];
  return true;
};

VM.HAND_SCALE = 0.62;
VM.useHands = function (st, asset, R, opts) {
  opts = opts || {};
  if (!st || !asset || !BF.Models || !BF.Models.instantiate || !BF.Models.extractHandSoup) return false;
  var mesh = BF.Models.instantiate(asset);
  if (!mesh || !mesh.boneIdx) return false;
  var hand = BF.Models.extractHandSoup(mesh, asset, opts);
  if (!hand || (!hand.L.count && !hand.R.count)) return false;
  var rig = opts.rig || (BF.Rig ? BF.Rig.placeholder() : null);
  if (!rig) return false;
  var mapping = BF.Models.boneMapping(rig, asset);
  mapping.extraRot = Object.create(null);
  mapping.poseScale = num(opts.poseScale, 1.5);
  mapping.armCap = num(opts.armCap, 0.9);
  mapping.poseIndex = mapping.poseIndex || Object.create(null);
  if (!Object.keys(mapping.poseIndex).length) {
    for (var c in mapping.canonToIndex) mapping.poseIndex[mapping.canonToIndex[c]] = c;
  }
  var B = asset.bones.length;
  var H = {
    asset: asset, mapping: mapping, rig: rig,
    skinMats: new Float32Array(16 * B), globals: new Float32Array(16 * B),
    texByKind: opts.texByKind || null, sides: {}
  };
  ['L', 'R'].forEach(function (side) {
    var soup = hand[side];
    if (!soup || !soup.count) return;
    var geo = { pos: soup.pos, norm: soup.norm, uv: soup.uv, count: soup.count, groups: soup.groups };
    var handle = R && R.createSkinnedMesh ? R.createSkinnedMesh(geo) : null;
    H.sides[side] = {
      soup: soup, geo: geo, handle: handle,
      outPos: new Float32Array(soup.pos.length), outNorm: new Float32Array(soup.norm.length)
    };
  });
  if (!H.sides.L && !H.sides.R) return false;
  if (R && BF.Models.loadTextures && !H.texByKind) {
    BF.Models.loadTextures(R, asset, function (list) {
      H.texByKind = Object.create(null);
      (asset.groups || []).forEach(function (g) {
        H.texByKind[g.kind] = (g.tex >= 0 && list[g.tex]) ? list[g.tex] : null;
      });
    });
  }
  st._hands = H;
  return true;
};
VM.updateHands = function (R, GLM, st, t, opts) {
  opts = opts || {};
  var H = st && st._hands;
  if (!H || !R || !GLM || !t) return 0;
  var asset = H.asset, mapping = H.mapping;
  for (var ck in mapping.extraRot) delete mapping.extraRot[ck];
  var pose = {};
  var equipped = st.equipped;
  if (BF.Models && BF.Models.applyAimPose) BF.Models.applyAimPose(pose, equipped ? 1 : 0);
  ['L', 'R'].forEach(function (side) {
    var sd = H.sides[side];
    if (!sd) return;
    var curlBase = equipped ? (side === 'R' ? 0.75 : 0.95) : 0.15;
    var curl = curlBase * (0.55 + 0.45 * num(st.aim, 0)) + 0.15;
    (sd.soup.fingers || []).forEach(function (f) {
      var amt = f.role === 'Thumb' ? curl * 0.45 : curl * (f.seg === 1 ? 0.85 : 1.05);
      mapping.extraRot[f.index] = [0, amt, f.role === 'Thumb' ? 0.25 * curl : 0];
    });
  });
  BF.Models.computeSkinMats(GLM, asset, mapping, pose, H.skinMats, H.globals);
  var drew = 0;
  var mat = { texByKind: H.texByKind, texMode: H.texByKind ? 1 : 0, color: [1,1,1], emissive: [0.04,0.04,0.05], opacity: 1 };
  ['L', 'R'].forEach(function (side) {
    var sd = H.sides[side];
    if (!sd) return;
    var spec = side === 'L' ? t.left : t.right;
    var handIdx = mapping.canonToIndex[side === 'L' ? 'handL' : 'handR'];
    if (handIdx === undefined) return;
    BF.Models.cpuSkin(sd.soup, H.skinMats, sd.outPos, sd.outNorm);
    if (!st._mTmp) st._mTmp = new Float32Array(16);
    if (!st._mInv) st._mInv = new Float32Array(16);
    if (!st._mDelta) st._mDelta = new Float32Array(16);
    GLM.invert(st._mInv, H.globals.subarray(handIdx * 16, handIdx * 16 + 16));
    GLM.fromTRS(st._mTmp, spec.position, spec.yaw, spec.pitch, spec.roll, [VM.HAND_SCALE, VM.HAND_SCALE, VM.HAND_SCALE]);
    GLM.multiply(st._mDelta, st._mTmp, st._mInv);
    if (sd.handle && R.updateSkinnedMesh) R.updateSkinnedMesh(sd.handle, sd.outPos, sd.outNorm);
    R.draw(sd.geo, st._mDelta, mat);
    drew++;
  });
  return drew;
};

/* Draw with the existing raw WebGL1 geometry (no new shaders/textures).
   Depth test is disabled so viewmodel geometry never clips into the world. */
VM.draw = function (R, GLM, st, camera, opts) {
  if (!st || !st.visible || !R || !GLM) return 0;
  var t = VM.transforms(st, camera, { aim: (st && st.aim) || 0 });
  if (!st._m) st._m = new Float32Array(16);
  var m = st._m;
  var box = R.geoBox ? R.geoBox() : null;
  if (!box) return 0;
  var basis = VM.cameraBasis(camera.yaw, camera.pitch);
  // Viewmodel is drawn AFTER the world: clear depth so it composites in
  // front, but keep depth test ON for correct hand-vs-gun self-occlusion.
  if (R.clearDepth) R.clearDepth(); else R.setDepthTest(false);
  R.setDepthWrite(true);
  R.setBlend(false);
  var drew = 0;
  function part(spec, size, color) {
    GLM.fromTRS(m, spec.position, spec.yaw, spec.pitch, spec.roll, size);
    R.draw(box, m, { color: color, emissive: [0.03, 0.03, 0.03], opacity: 1 });
    drew++;
  }
  // Sub-part offsets are in CAMERA space (right, up, forward), so they
  // stay aligned when looking up/down.
  function at(spec, ox, oy, oz) {
    var p = vadd(spec.position, vscale(basis.right, ox));
    p = vadd(p, vscale(basis.up, oy));
    p = vadd(p, vscale(basis.forward, oz));
    return { position: p, yaw: spec.yaw, pitch: spec.pitch, roll: spec.roll };
  }
  // First person is GUN-ONLY: no hand/sleeve geometry (user preference).
  // VM.transforms still computes hand specs (tests + reload poses use them),
  // but nothing hand-shaped is drawn here.
  if (t.gun) {
    var g = t.gun, c = VM.GUN;
    if (st._gunGeo) {
      // Imported 9mm GLB: baked scale/orientation, one draw per material
      // group so base-color textures and factors both work.
      var sb = clamp(num(st.slideBack, -0.07), -0.07, 1);
      var mFrame = st._mFrame || (st._mFrame = new Float32Array(16));
      var mSlide = st._mSlide || (st._mSlide = new Float32Array(16));
      function slidePos() {
        return sb > 0 ? vadd(g.position, vscale(basis.forward, -VM.SLIDE.travel * sb)) : g.position;
      }
      function slidePitch() { return g.pitch + 0.03 * clamp(sb, 0, 1); }
      GLM.fromTRS(mFrame, g.position, g.yaw, g.pitch, g.roll, [1, 1, 1]);
      GLM.fromTRS(mSlide, slidePos(), g.yaw, slidePitch(), g.roll, [1, 1, 1]);
      var gm = st._gunGeo.groups || [];
      for (var gi = 0; gi < gm.length; gi++) {
        var gg = gm[gi], info = (st._gunGroups && st._gunGroups[gi]) || {};
        var tex = st._gunTex[gg.kind];
        var mat = tex
          ? { texByKind: st._gunTex, texMode: 1, color: info.color || [1,1,1], emissive: [0.02,0.02,0.02], opacity: 1 }
          : { texMode: 0, color: info.color || [0.20,0.21,0.24], emissive: [0.02,0.02,0.02], opacity: info.opacity === undefined ? 1 : info.opacity };
        var isSlide = /slide/i.test(gg.part || '');
        R.draw(st._gunGeo, isSlide ? mSlide : mFrame, mat);
        drew++;
      }
    }
    function gunPart(ox, oy, oz, size, color) { part(at(g, ox, oy, oz), size, color); }
    if (!st._gunGeo) {
      // at() oz is MUZZLE-POSITIVE here; slide recoils toward the shooter (-travel).
      gunPart(0, 0, 0, [0.10, 0.09, 0.30], c.body);
      var sbBox = clamp(num(st.slideBack, 0), 0, 1);
      gunPart(0, 0.045, VM.SLIDE.restZ - VM.SLIDE.travel * sbBox, [0.10, 0.05, 0.26], c.slide);
      gunPart(0, -0.11, -0.10, [0.08, 0.18, 0.10], c.grip);
      gunPart(0, 0.09, 0.13, [0.035, 0.03, 0.04], c.sight);
    }
    // Magazine drops / reappears during reload.
    if (st.reload && st.reload.reloading) {
      var rp = st.reload.progress || 0;
      var drop = st.reload.phase === 'magOut' ? rp * 0.30 :
                 (st.reload.phase === 'magIn' ? (1 - rp) * 0.30 : 0);
      if (drop > 0.01) gunPart(0, -0.11 - drop, -0.10 - drop * 0.3, [0.08, 0.18, 0.10], c.grip);
    }
    // Realistic + flashy muzzle flash: core, cross spikes, sparks, smoke.
    if (st.flash && st.flash.active) {
      var env = VM.flashEnvelope(st.flash.t, VM.FLASH.duration);
      var muzzle = at(g, 0, VM.FLASH.muzzleUp, VM.FLASH.muzzleForward);
      if (R.setAdditiveBlend) R.setAdditiveBlend(true); else R.setBlend(true);
      R.setDepthWrite(false);
      function flashPart(spec, size, color, alpha) {
        GLM.fromTRS(m, spec.position, spec.yaw, spec.pitch, spec.roll, size);
        R.draw(box, m, { color: [0, 0, 0], emissive: color, opacity: alpha });
        drew++;
      }
      var sc = env.scale;
      var sph = R.geoSphere ? R.geoSphere(12) : box;
      GLM.fromTRS(m, vadd(muzzle.position, vscale(basis.forward, 0.08 * sc)), g.yaw, g.pitch, 0,
        [0.28 * sc, 0.25 * sc, 0.36 * sc]);
      R.draw(sph, m, { color: [0,0,0], emissive: [1.15, 0.52, 0.14], opacity: env.alpha * 0.55 });
      drew++;
      flashPart(muzzle, [0.17 * sc, 0.16 * sc, 0.22 * sc], [1.85, 1.6, 1.1], env.alpha);
      var spin = st.flash.phase + env.t01 * 2.2;
      for (var spike = 0; spike < 3; spike++) {
        var roll = spin + spike * 1.047;
        flashPart({ position: muzzle.position, yaw: g.yaw, pitch: g.pitch, roll: roll },
          [0.025, 0.025, 0.36 * sc], [1.0, 0.70, 0.20], env.alpha * 0.9);
      }
      for (var pi = 0; pi < st.flash.parts.length; pi++) {
        var p = st.flash.parts[pi];
        if (p.smoke) continue;
        var d = 0.08 + p.r * 0.30 * env.t01;
        var off = vadd(vscale(basis.right, Math.cos(p.a) * d), vscale(basis.up, Math.sin(p.a) * d));
        flashPart({ position: vadd(vadd(muzzle.position, off), vscale(basis.forward, d * 0.4)),
                    yaw: g.yaw, pitch: g.pitch, roll: p.roll * 3 },
          [0.025 * (1 - env.t01), 0.025 * (1 - env.t01), p.len * sc],
          [1.0, 0.55 + p.tint * 0.35, 0.15 + p.tint * 0.4], env.alpha * (1 - env.t01 * 0.5));
      }
      R.setBlend(true); // smoke: normal alpha blend, darkens rather than glows
      for (var si = 0; si < st.flash.parts.length; si++) {
        var sp = st.flash.parts[si];
        if (!sp.smoke || env.smoke <= 0) continue;
        var sd = 0.10 + sp.r * 0.16 * env.t01;
        var soff = vadd(vscale(basis.right, Math.cos(sp.a) * sd), vscale(basis.up, Math.sin(sp.a) * sd + env.t01 * 0.08));
        GLM.fromTRS(m, vadd(muzzle.position, soff), g.yaw, g.pitch, sp.roll * 2,
          [0.06 + env.t01 * 0.12, 0.06 + env.t01 * 0.12, 0.06 + env.t01 * 0.12]);
        R.draw(box, m, { color: [0.35, 0.35, 0.38], emissive: [0.03, 0.03, 0.03], opacity: 0.2 * env.smoke });
        drew++;
      }
      // Screen wash: brief full-screen additive quad (flash lighting).
      if (env.t01 < 0.42 && R.geoQuad) {
        var wash = Math.max(0, 1 - env.t01 * 2.4) * Math.min(1, st.flash.t / 0.004);
        if (wash > 0.01) {
          var fovR = (camera.fovDeg || 70) * Math.PI / 180;
          var Hh = 2 * 1.15 * Math.tan(fovR / 2) * 1.08;
          var asp = (R.width && R.height) ? R.width / R.height : 16 / 9;
          R.setDepthTest(false);
          GLM.fromTRS(m, vadd([camera.x, camera.y, camera.z], vscale(basis.forward, 1.15)),
            camera.yaw, camera.pitch, 0, [Hh * asp, Hh, 1]);
          R.draw(R.geoQuad(), m, { color: [0,0,0], emissive: [1.0, 0.62, 0.28], opacity: 0.16 * wash });
          drew++;
          R.setDepthTest(true);
        }
      }
      if (R.setAdditiveBlend) R.setAdditiveBlend(false);
      R.setDepthWrite(true);
    }
  }
  R.setDepthTest(true);
  R.setDepthWrite(true);
  R.setBlend(false);
  return drew;
};

if (typeof module !== 'undefined' && module.exports) module.exports = VM;
})(typeof globalThis !== 'undefined' ? globalThis : this);

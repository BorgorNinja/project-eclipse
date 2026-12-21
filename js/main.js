/* BloxIt — main integrator: game loop, input, cameras, Play/Stop, HUD, perf wiring.
   Module load order (index.html): core, physics, perf, gl, render, scripting, network, templates, rig, platformer, main. */
(function () {
  'use strict';
  var BF = window.BF;
  var $ = function (id) { return document.getElementById(id); };
  function startError(msg) { var el = $('startError'); if (el) el.textContent = msg; console.error(msg); }
  if (!BF || !BF.game) { startError('Engine failed to load (core.js). Serve the project folder over http:// or open index.html from disk.'); return; }
  if (!BF.GL || !BF.Renderer) { startError('WebGL renderer failed to load (gl.js/render.js). Serve the project folder over http:// in a WebGL-capable browser.'); return; }

  var game = BF.game;
  var STEP = 1 / 60;
  var SAVE_KEY = 'bloxit_place_v1';
  var listeners = [];
  var mode = 'studio'; // 'studio' | 'play'
  var toolMode = 'select';
  var selected = null;
  var server = null;
  var localRec = null;
  var combat = null; // M1 combat controller, one per Play session
  var rigs = {}; // playerId -> rig
  var rigPhase = {};
  var playerName = 'Builder';
  var localShirt = null; // [r,g,b] 0..1 from the Kids Creator wizard
  var withBotsWanted = 3;
  var qualityPreset = 'balanced';
  var shadowsOn = true;
  var dynResOn = true;
  var cam = { yaw: 0.6, pitch: 0.32, dist: 14, firstPerson: false }; // play camera (yaw 0 faces -Z)
  var lookVel = [0, 0]; // camera angular velocity, feeds first-person viewmodel sway
  var aiming = false, aimBlend = 0;
  var ADS = (BF.ViewModel && BF.ViewModel.ADS) || { baseFov: 70, fov: 52, zoom: 0.30, shake: 0.60, blend: 0.12 };
  var SLIDE = (BF.ViewModel && BF.ViewModel.SLIDE) || { restZ: -0.16, travel: 0.075 };
  function setAim(on) {
    aiming = !!(on && BF.Platformer && BF.Platformer.hasGun && BF.Platformer.hasGun());
    if (!aiming && viewModel && viewModel.setAiming) viewModel.setAiming(false);
    return aiming;
  }
  var keys = {};
  var touchVec = { x: 0, y: 0, jump: false };
  var acc = 0, lastT = performance.now(), frameCount = 0, hudTimer = 0, perfTimer = 0, dynTimer = 0, lastScale = 1;
  var chatShownCount = 0;
  var isTouch = ('ontouchstart' in window);

  function emit(ev) { listeners.slice().forEach(function (cb) { try { cb(ev); } catch (e) { console.error(e); } }); }
  function output(level, msg, source) {
    console.log('[' + (level || 'info') + ']' + (source ? ' ' + source + ':' : ''), msg);
    emit({ type: 'output', level: level || 'info', message: String(msg), source: source || null });
  }
  function isTyping() {
    var a = document.activeElement;
    if (!a) return false;
    var t = a.tagName;
    return t === 'INPUT' || t === 'TEXTAREA' || t === 'SELECT' || a.isContentEditable;
  }
  function speedOf(part) {
    var v = part && part.Velocity; if (!v) return 0;
    if (typeof v.length === 'function') return v.length();
    if (typeof v.Magnitude === 'number') return v.Magnitude;
    return Math.sqrt((v.x || 0) * (v.x || 0) + (v.y || 0) * (v.y || 0) + (v.z || 0) * (v.z || 0));
  }
  function getParts() {
    var out = [], ws = game.Workspace;
    if (!ws) return out;
    var desc = ws.GetDescendants ? ws.GetDescendants() : [];
    for (var i = 0; i < desc.length; i++) if (desc[i].IsA && desc[i].IsA('Part')) out.push(desc[i]);
    return out;
  }
  function allScreenGuis() {
    var out = [], sg = game.StarterGui; if (!sg || !sg.GetDescendants) return out;
    var d = sg.GetDescendants();
    for (var i = 0; i < d.length; i++) if (d[i].ClassName === 'ScreenGui') out.push(d[i]);
    return out;
  }

  /* ---------------- Renderer ---------------- */
  var renderer = null;
  try {
    renderer = new BF.Renderer($('viewport'), game);
  } catch (e) { startError('Renderer failed: ' + (e && e.message)); return; }
  // Client-only first-person hands/gun viewmodel (no network replication).
  var viewModel = BF.ViewModel && BF.ViewModel.create ? BF.ViewModel.create({ visible: false }) : null;
  var weapon = BF.ViewModel && BF.ViewModel.createWeapon ? BF.ViewModel.createWeapon() : null;
  var shake = BF.ViewModel && BF.ViewModel.createShake ? BF.ViewModel.createShake({ intensity: 1 }) : null;
  var ejecta = BF.Ejecta && BF.Ejecta.create ? BF.Ejecta.create({}) : null;
  var _lastReloadPhase = 'idle';
  function gunSound(name) {
    try { if (BF.Audio && BF.Audio.unlock) BF.Audio.unlock(); if (BF.Audio && BF.Audio.play) BF.Audio.play(name); }
    catch (e) {}
  }
  function spawnEjecta() {
    if (!ejecta || !viewModel || !renderer.camera) return;
    try {
      var camObj = renderer.camera;
      var basis = BF.ViewModel.cameraBasis(cam.yaw, cam.pitch);
      var t = BF.ViewModel.transforms(viewModel, {
        x: camObj.position.x, y: camObj.position.y, z: camObj.position.z, yaw: cam.yaw, pitch: cam.pitch
      }, {});
      var frame = t.gun ? {
        origin: t.gun.position, right: basis.right, up: basis.up, forward: basis.forward
      } : null;
      if (frame) {
        var lv = localRec && localRec.state && localRec.state.velocity;
        ejecta.spawnShot(frame, lv ? [lv.x || 0, lv.y || 0, lv.z || 0] : [0, 0, 0]);
      }
    } catch (e) {}
  }
  if (renderer.studioCam) {
    renderer.studioCam.target = new BF.Vector3(0, 2, 0);
    renderer.studioCam.yaw = 0.7; renderer.studioCam.pitch = 0.45; renderer.studioCam.dist = 40;
  }

  /* ---------------- Perf presets ---------------- */
  var PRESETS = {
    performance: { renderDistance: 140, lodNear: 28, lodMid: 75, shadowDistance: 45, maxPixelRatio: 1, minRenderScale: 0.45 },
    balanced:    { renderDistance: 260, lodNear: 45, lodMid: 110, shadowDistance: 70, maxPixelRatio: 1.25, minRenderScale: 0.5 },
    ultra:       { renderDistance: 420, lodNear: 70, lodMid: 190, shadowDistance: 130, maxPixelRatio: 2, minRenderScale: 0.6 }
  };
  function applyQuality(name) {
    qualityPreset = PRESETS[name] ? name : 'balanced';
    if (BF.Perf && BF.Perf.configure) {
      var p = PRESETS[qualityPreset];
      BF.Perf.configure({
        renderDistance: p.renderDistance, lodNear: p.lodNear, lodMid: p.lodMid,
        shadowDistance: p.shadowDistance, maxPixelRatio: p.maxPixelRatio,
        minRenderScale: p.minRenderScale, dynamicResolution: dynResOn
      });
    }
    var a = $('qualitySelect'), b = $('qualitySelectHud');
    if (a) a.value = qualityPreset; if (b) b.value = qualityPreset;
    if (renderer && renderer.setRenderScale && !dynResOn) renderer.setRenderScale(1);
  }
  function applyShadows() {
    if (renderer && renderer.setShadowsEnabled) renderer.setShadowsEnabled(shadowsOn);
    if (BF.Perf && BF.Perf.configure) BF.Perf.configure({ shadowDistance: shadowsOn ? PRESETS[qualityPreset].shadowDistance : 0.0001 });
  }

  /* ---------------- Engine API ---------------- */
  function setSelected(inst) {
    selected = inst || null;
    if (renderer && renderer.setSelected) { try { renderer.setSelected(selected); } catch (e) {} }
    emit({ type: 'select', instance: selected });
  }
  function focusInstance(inst) {
    if (!inst || !renderer || !renderer.studioCam) return;
    var p = inst.Position || (inst.CFrame && inst.CFrame.Position);
    if (!p) return;
    var t = renderer.studioCam.target;
    if (t && typeof t.x === 'number') { t.x = p.x; t.y = p.y; t.z = p.z; }
    else renderer.studioCam.target = new BF.Vector3(p.x, p.y, p.z);
    var sizeLen = 8;
    if (inst.Size && typeof inst.Size.length === 'function') sizeLen = inst.Size.length();
    renderer.studioCam.dist = Math.max(10, Math.min(90, sizeLen * 3));
  }
  function savePlaceData() {
    var data = BF.SavePlace(game);
    try { localStorage.setItem(SAVE_KEY, JSON.stringify(data)); } catch (e) {}
    return data;
  }
  function loadPlaceData(data) {
    if (!data) throw new Error('No place data given');
    BF.LoadPlace(game, data);
    if (renderer.sync) renderer.sync();
    emit({ type: 'placeLoaded' });
  }
  function newPlace() {
    stopPlay(true);
    try {
      if (BF.Templates && BF.Templates.clearWorkspace) BF.Templates.clearWorkspace(game);
      else { var ws = game.Workspace; ws.GetChildren().slice().forEach(function (c) { c.Destroy(); }); }
      if (BF.Templates && BF.Templates.build) BF.Templates.build('baseplate', game);
      else {
        var bp = BF.Instance.new('Part', game.Workspace); bp.Name = 'Baseplate';
        bp.Size = new BF.Vector3(64, 2, 64); bp.Position = new BF.Vector3(0, -1, 0);
        bp.Anchored = true; bp.Material = 'Grass';
        var sp = BF.Instance.new('SpawnLocation', game.Workspace); sp.Name = 'Spawn';
        sp.Position = new BF.Vector3(0, 0.5, 0);
      }
    } catch (e) { output('error', 'New place failed: ' + e.message); }
    if (renderer.sync) renderer.sync();
    emit({ type: 'placeLoaded' });
    output('info', 'New place created (baseplate + spawn).');
  }
  /* ---------------- M1 combat feedback ---------------- */
  var killFeedEl = $('killFeed'), crosshairEl = $('crosshair'), hitTimer = null;
  /* The local pistol shot: one hitscan ray from the camera along its view. */
  function shootLocalPistol() {
    if (!combat || !localRec || !renderer.camera) return null;
    var cp = renderer.camera.position, fwd = { x: 0, y: 0, z: -1 };
    if (renderer.camera.getWorldDirection) renderer.camera.getWorldDirection(fwd);
    var res = combat.fire(localRec, { x: cp.x, y: cp.y, z: cp.z }, fwd, BF.Combat.WEAPONS.pistol);
    if (res && res.target) flashHit(res.killed);
    return res;
  }
  function flashHit(kill) {
    if (!crosshairEl) return;
    crosshairEl.classList.remove('hit', 'kill');
    crosshairEl.classList.add(kill ? 'kill' : 'hit');
    clearTimeout(hitTimer);
    hitTimer = setTimeout(function () { crosshairEl.classList.remove('hit', 'kill'); }, kill ? 260 : 150);
  }
  function pushKillFeed(ev) {
    if (!killFeedEl) return;
    var row = document.createElement('div');
    row.className = 'kf';
    row.textContent = ev.killer + '  [' + ev.weapon + ']  ' + ev.victim;
    killFeedEl.appendChild(row);
    while (killFeedEl.children.length > 5) killFeedEl.removeChild(killFeedEl.firstChild);
    setTimeout(function () { if (row.parentNode) row.parentNode.removeChild(row); }, 5000);
  }
  function addBot() {
    if (!server) { output('warn', 'Start Play first (bots join a running server).'); return null; }
    var recs = server.attachBots ? server.attachBots(1) : null;
    var rec = recs && recs[0];
    if (rec) output('info', 'Bot joined: ' + (rec.player ? rec.player.Name : '#' + rec.id));
    return rec || null;
  }
  function removeBot() {
    if (!server || !server.getPlayers) return;
    var bots = server.getPlayers().filter(function (r) { return r.isBot || (r.bot != null); });
    var last = bots[bots.length - 1];
    if (last) { server.removePlayer(last.id); output('info', 'Bot left.'); }
  }

  var engine = {
    game: game,
    renderer: renderer,
    isPlaying: function () { return mode === 'play'; },
    play: function () { startPlay(withBotsWanted); },
    stop: function () { stopPlay(false); },
    getSelected: function () { return selected; },
    select: function (inst) { setSelected(inst || null); },
    focusInstance: focusInstance,
    setToolMode: function (m) { toolMode = m || 'select'; },
    getToolMode: function () { return toolMode; },
    savePlaceData: savePlaceData,
    loadPlaceData: loadPlaceData,
    newPlace: newPlace,
    output: output,
    addBot: addBot,
    removeBot: removeBot,
    setShadows: function (b) { shadowsOn = !!b; applyShadows(); },
    toggleGun: function () {
      return BF.Platformer && BF.Platformer.toggleGun ? BF.Platformer.toggleGun() : false;
    },
    fireGun: function () {
      if (!viewModel || !BF.Platformer || !BF.Platformer.hasGun || !BF.Platformer.hasGun()) return false;
      var receipt = weapon ? weapon.fire() : { recoil: 1 };
      if (!receipt) { gunSound('dry_fire'); return false; }
      viewModel.fire({ ammoAfter: weapon ? weapon.state().ammo : 14 });
      gunSound('pistol_shot');
      spawnEjecta();
      if (shake) shake.impulse(receipt.recoil);
      shootLocalPistol();
      return true;
    },
    reloadGun: function () { return weapon ? weapon.reload() : false; },
    gunState: function () { return weapon ? weapon.state() : null; },
    setAiming: function (on) { return setAim(on !== false); },
    isAiming: function () { return !!aiming; },
    getAimBlend: function () { return aimBlend; },
    ADS: ADS,
    setCamera: function (o) {
      if (!o) return;
      if (isFinite(o.yaw)) cam.yaw = o.yaw;
      if (isFinite(o.pitch)) cam.pitch = o.pitch;
      if (isFinite(o.dist)) cam.dist = Math.max(3, Math.min(28, o.dist));
      if (o.firstPerson !== undefined) cam.firstPerson = !!o.firstPerson;
    },
    setLocalColor: function (rgb) {
      // rgb: [r,g,b] 0..1 (creator shirt colour) — recolour the local avatar live
      localShirt = rgb && rgb.length === 3 ? [rgb[0], rgb[1], rgb[2]] : null;
      if (localRec && rigs[localRec.id]) { var old = rigs[localRec.id]; delete rigs[localRec.id]; disposeRig(old); }
    },
    onEvent: function (cb) {
      listeners.push(cb);
      return function () { var i = listeners.indexOf(cb); if (i >= 0) listeners.splice(i, 1); };
    }
  };
  window.BFEngine = engine;

  /* ---------------- Place bootstrap ---------------- */
  function bootstrapPlace() {
    try {
      if (BF.Templates && BF.Templates.buildDefaultPlace) BF.Templates.buildDefaultPlace(game);
      else if (BF.Templates && BF.Templates.build) BF.Templates.build('showcase', game);
    } catch (e) { console.error(e); }
    if (renderer.sync) renderer.sync();
  }

  /* ---------------- Play / Stop ---------------- */
  var PALETTE = [
    { torso: [0.20, 0.55, 0.95], legs: [0.30, 0.65, 0.30] },
    { torso: [0.95, 0.35, 0.25], legs: [0.20, 0.25, 0.55] },
    { torso: [0.98, 0.80, 0.20], legs: [0.45, 0.30, 0.65] },
    { torso: [0.65, 0.40, 0.85], legs: [0.25, 0.25, 0.25] },
    { torso: [0.20, 0.85, 0.75], legs: [0.90, 0.55, 0.20] },
    { torso: [0.95, 0.55, 0.85], legs: [0.35, 0.45, 0.95] }
  ];
  function rigFor(rec) {
    var id = rec.id;
    if (rigs[id]) return rigs[id];
    var c = PALETTE[(id - 1) % PALETTE.length];
    if (rec === localRec && localShirt) c = { torso: localShirt, legs: c.legs };
    var name = rec.player ? rec.player.Name : 'Player' + id;
    var rig = null;
    // Default avatar for EVERY game: a locally imported skinned model
    // (assets/models/*.js, gitignored) replaces the blocky avatar for the
    // local player and bots in all places/modes. Fresh clones without an
    // imported asset keep the original 7-box avatar.
    try {
      var modelAsset = BF.Models && (function () {
        var names = BF.Models.assetNames ? BF.Models.assetNames() : [];
        return names.length ? BF.Models[names[0]] : null;
      })();
      var skinnedCount = 0;
      for (var rk in rigs) if (rigs[rk] && rigs[rk]._skinned) skinnedCount++;
      // CPU skinning is heavier than boxes: cap concurrent skinned players
      // (local first) so a 5-bot match stays within the 4GB-laptop budget.
      var maxSkinned = qualityPreset === 'performance' ? 1 : 6;
      if (modelAsset && renderer.createSkinnedAvatar &&
          (rec === localRec || skinnedCount < maxSkinned)) {
        rig = renderer.createSkinnedAvatar(modelAsset.name, modelAsset);
      }
    } catch (e) { /* asset is optional */ }
    if (!rig) try {
      rig = renderer.createAvatar(name, {
        torso: BF.Color3(c.torso[0], c.torso[1], c.torso[2]),
        leftLeg: BF.Color3(c.legs[0], c.legs[1], c.legs[2]),
        rightLeg: BF.Color3(c.legs[0], c.legs[1], c.legs[2]),
        head: BF.Color3(0.98, 0.85, 0.45),
        leftArm: BF.Color3(0.98, 0.85, 0.45),
        rightArm: BF.Color3(0.98, 0.85, 0.45)
      });
    } catch (e) { console.error('createAvatar failed', e); }
    rigs[id] = rig; rigPhase[id] = 0;
    return rig;
  }
  function disposeRig(rig) {
    if (!rig) return;
    if (renderer.removeAvatar) { try { renderer.removeAvatar(rig); return; } catch (e) {} }
    if (rig.group && renderer.scene) renderer.scene.remove(rig.group);
  }
  function clearRigs() {
    Object.keys(rigs).forEach(function (k) { disposeRig(rigs[k]); });
    rigs = {}; rigPhase = {};
  }
  function startPlay(botCount) {
    if (mode === 'play') return;
    try {
      if (BF.Platformer && BF.Platformer.equipGun) { try { BF.Platformer.equipGun(false); } catch (e) {} }
      if (weapon) weapon.reset();
      if (shake) shake.reset();
      if (ejecta) ejecta.clear();
      weaponParts = null; aimBlend = 0; setAim(false);
      if (BF.Scripts && BF.Scripts.init) BF.Scripts.init({ game: game, onOutput: function (lvl, msg, src) { output(lvl === 'print' ? 'print' : lvl, msg, src); } });
      server = new BF.Network.Server(game);
      localRec = server.spawnPlayer((playerName || 'Builder').slice(0, 20) || 'Builder');
      // Lets creator scripts pick the LOCAL player's character (bots also
      // have a HumanoidRootPart; picking the first one drives the wrong HUD).
      try { game.LocalPlayerName = (playerName || 'Builder').slice(0, 20) || 'Builder'; } catch (e) {}
      if (botCount > 0 && server.attachBots) server.attachBots(botCount);
      combat = BF.Combat && BF.Combat.create ? BF.Combat.create(server) : null;
      if (combat) combat.onKill(pushKillFeed);
      if (BF.Scripts && BF.Scripts.stopAll) BF.Scripts.stopAll();
      if (BF.Scripts && BF.Scripts.runAll) {
        BF.Scripts.runAll(game);
        if (BF.Scripts.runAllForContext) BF.Scripts.runAllForContext(game, 'client');
      }
    } catch (e) {
      output('error', 'Play failed to start: ' + (e && e.message));
      startError('Play failed: ' + (e && e.message)); return;
    }
    mode = 'play'; acc = 0;
    $('startScreen').classList.add('hidden');
    $('playerHud').classList.remove('hidden');
    $('chatPanel').classList.remove('hidden');
    if (isTouch) $('touchControls').classList.remove('hidden');
    $('playerList').classList.remove('hidden');
    cam.yaw = 0.6; cam.pitch = 0.3; cam.dist = 14; cam.firstPerson = false;
    if (BF.Chat && BF.Chat.clear) { try { BF.Chat.clear(); } catch (e) {} }
    syncChat(true);
    if (BF.Chat && BF.Chat.post) BF.Chat.post('System', playerName + ' joined Project Eclipse!');
    output('info', '▶ Play started — ' + (localRec && localRec.player ? localRec.player.Name : 'Player') + ' spawned.');
    emit({ type: 'playstate', playing: true });
    updateHud(true);
    maybeLockPointer();
  }
  function stopPlay(silent) {
    if (BF.Platformer && BF.Platformer.equipGun) { try { BF.Platformer.equipGun(false); } catch (e) {} }
    if (weapon) weapon.reset();
    if (shake) shake.reset();
    if (ejecta) ejecta.clear();
    weaponParts = null; aimBlend = 0; setAim(false);
    // Park weapon parts so they don't freeze visibly in Studio after a stop.
    var wp0 = findWeaponParts();
    [wp0.gun, wp0.grip, wp0.slide].forEach(function (p) {
      if (p) { try { p.Transparency = 1; p.Position = new BF.Vector3(0, -30, 0); } catch (e) {} }
    });
    if (renderer.camera && renderer.camera.fov) { renderer.camera.fov = ADS.baseFov; if (renderer.camera.updateProjectionMatrix) renderer.camera.updateProjectionMatrix(); }
    if (mode !== 'play' && !server && !localRec) return;
    if (BF.Scripts && BF.Scripts.stopAll) { try { BF.Scripts.stopAll(); } catch (e) {} }
    if (server && server.getPlayers) {
      server.getPlayers().slice().forEach(function (r) { try { server.removePlayer(r.id); } catch (e) {} });
    }
    combat = null; if (killFeedEl) killFeedEl.innerHTML = '';
    server = null; localRec = null;
    clearRigs();
    if (document.pointerLockElement) document.exitPointerLock();
    mode = 'studio';
    $('playerHud').classList.add('hidden');
    $('chatPanel').classList.add('hidden');
    $('touchControls').classList.add('hidden');
    if (renderer.sync) renderer.sync();
    if (!silent) { output('info', '■ Play stopped — back in Studio.'); emit({ type: 'playstate', playing: false }); }
    else emit({ type: 'playstate', playing: false });
  }

  /* ---------------- Input ---------------- */
  document.addEventListener('keydown', function (e) {
    keys[e.code] = true;
    if (mode === 'play') {
      if (e.code === 'Enter' && !isTyping()) { e.preventDefault(); var ci = $('chatInput'); ci.focus(); }
      if (e.code === 'KeyV' && !isTyping()) { cam.firstPerson = !cam.firstPerson; output('info', cam.firstPerson ? 'First-person camera' : 'Third-person camera'); }
      if (e.code === 'KeyG' && !isTyping() && BF.Platformer && BF.Platformer.toggleGun) {
        e.preventDefault();
        var on = BF.Platformer.toggleGun();
        output('info', on ? 'Pistol equipped — V first person, click to fire, R reload' : 'Pistol holstered');
      }
      if (e.code === 'KeyR' && !isTyping() && weapon && weapon.reload) {
        e.preventDefault(); if (weapon.reload()) gunSound('mag_out');
      }
      if (e.code === 'Space') e.preventDefault();
    }
  });
  document.addEventListener('keyup', function (e) { keys[e.code] = false; });
  window.addEventListener('blur', function () { keys = {}; setAim(false); });

  function maybeLockPointer() {
    if (mode !== 'play' || isTouch || isTyping()) return;
    var el = renderer.domElement;
    if (el && el.requestPointerLock && document.pointerLockElement !== el) {
      var p = el.requestPointerLock();
      if (p && p.catch) p.catch(function () {});
    }
  }
  document.addEventListener('pointerlockchange', function () {
    var locked = !!document.pointerLockElement;
    if (!locked) setAim(false);
    $('clickPrompt').classList.toggle('hidden', !(mode === 'play' && !locked && !isTouch));
    $('crosshair').style.opacity = locked ? '1' : '0.35';
  });
  document.addEventListener('mousemove', function (e) {
    if (mode === 'play' && document.pointerLockElement === renderer.domElement) {
      cam.yaw -= e.movementX * 0.0024;
      cam.pitch -= e.movementY * 0.0024;
      cam.pitch = Math.max(-1.25, Math.min(1.35, cam.pitch));
      lookVel[0] = -e.movementX * 0.0024;
      lookVel[1] = -e.movementY * 0.0024;
    }
  });
  // Studio orbit (right-drag) + play click handling on canvas
  var orbiting = false, orbitLast = { x: 0, y: 0 }, panning = false;
  function canvasEl() { return renderer.domElement; }
  document.addEventListener('contextmenu', function (e) { if (e.target === canvasEl()) e.preventDefault(); });
  // attach after renderer canvas exists
  function bindCanvas() {
    var el = canvasEl(); if (!el || el._bfBound) return; el._bfBound = true;
    el.addEventListener('pointerdown', function (e) {
      if (mode === 'play') {
        // Right-click aim must work even before pointer lock engages.
        if (e.button === 2) {
          e.preventDefault();
          setAim(true);
          if (!isTouch && !document.pointerLockElement) maybeLockPointer();
          return;
        }
        if (!isTouch && !document.pointerLockElement && !aiming) { maybeLockPointer(); return; }
        if (e.button === 0) {
          if (viewModel && BF.Platformer && BF.Platformer.hasGun && BF.Platformer.hasGun()) {
            var receipt = weapon ? weapon.fire() : { recoil: 1 };
            if (receipt) {
              viewModel.fire({ ammoAfter: weapon ? weapon.state().ammo : 14 });
              gunSound('pistol_shot');
              spawnEjecta();
              if (shake) shake.impulse(receipt.recoil);
              shootLocalPistol();
            }
          }
          fireClickDetector();
        }
        return;
      }
      // studio camera
      if (e.button === 2) { orbiting = true; orbitLast = { x: e.clientX, y: e.clientY }; }
      if (e.button === 1) { panning = true; orbitLast = { x: e.clientX, y: e.clientY }; e.preventDefault(); }
    });
    el.addEventListener('wheel', function (e) {
      e.preventDefault();
      if (mode === 'play') { if (!cam.firstPerson) cam.dist = Math.max(3, Math.min(28, cam.dist + Math.sign(e.deltaY) * 2)); }
      else if (renderer.studioCam) renderer.studioCam.dist = Math.max(4, Math.min(300, renderer.studioCam.dist + Math.sign(e.deltaY) * (renderer.studioCam.dist * 0.12)));
    }, { passive: false });
  }
  document.addEventListener('pointermove', function (e) {
    if (mode !== 'studio') return;
    var sc = renderer.studioCam; if (!sc) return;
    if (orbiting) {
      sc.yaw += (e.clientX - orbitLast.x) * 0.008;
      sc.pitch -= (e.clientY - orbitLast.y) * 0.008;
      sc.pitch = Math.max(-1.45, Math.min(1.45, sc.pitch));
      orbitLast = { x: e.clientX, y: e.clientY };
    } else if (panning) {
      var s = sc.dist * 0.0016, dx = (e.clientX - orbitLast.x) * s, dy = (e.clientY - orbitLast.y) * s;
      var right = { x: Math.cos(sc.yaw), z: -Math.sin(sc.yaw) };
      sc.target.x -= right.x * dx; sc.target.z -= right.z * dx; sc.target.y += dy;
      orbitLast = { x: e.clientX, y: e.clientY };
    }
  });
  document.addEventListener('pointerdown', function (e) {
    // Fallback: aiming/fire must work even if the canvas handler missed the
    // event (pointer-lock element quirks across browsers).
    if (mode !== 'play' || e.button !== 2) return;
    if (BF.Platformer && BF.Platformer.hasGun && BF.Platformer.hasGun()) setAim(true);
  });
  document.addEventListener('pointerup', function (e) { orbiting = false; panning = false; if (e && e.button === 2) setAim(false); });
  bindCanvas();

  function fireClickDetector() {
    if (!BF.Physics || !localRec || !renderer.camera) return;
    var cp = renderer.camera.position;
    var fwd = { x: 0, y: 0, z: -1 };
    if (renderer.camera.getWorldDirection) renderer.camera.getWorldDirection(fwd);
    var parts = getParts();
    var hit = BF.Physics.raycast(new BF.Vector3(cp.x, cp.y, cp.z), new BF.Vector3(fwd.x, fwd.y, fwd.z), parts, { maxDistance: 64 });
    if (!hit || !hit.part) return;
    var queue = [hit.part], guard = 0;
    while (queue.length && guard++ < 40) {
      var o = queue.shift();
      if (o.ClassName === 'ClickDetector' && o.MouseClick && o.MouseClick.fire) {
        o.MouseClick.fire(localRec.player); return;
      }
      if (o.GetChildren) o.GetChildren().forEach(function (c) { queue.push(c); });
      if (o.Parent) queue.push(o.Parent);
    }
  }

  /* Touch look + joystick */
  (function bindTouch() {
    var lastLook = null;
    document.addEventListener('pointerdown', function (e) {
      if (mode !== 'play' || e.pointerType !== 'touch') return;
      if (e.target === canvasEl() && e.clientX > window.innerWidth * 0.4) lastLook = { x: e.clientX, y: e.clientY, id: e.pointerId };
    });
    document.addEventListener('pointermove', function (e) {
      if (!lastLook || e.pointerId !== lastLook.id) return;
      cam.yaw -= (e.clientX - lastLook.x) * 0.005;
      cam.pitch -= (e.clientY - lastLook.y) * 0.005;
      cam.pitch = Math.max(-1.25, Math.min(1.35, cam.pitch));
      lastLook.x = e.clientX; lastLook.y = e.clientY;
    });
    var up = function (e) { if (lastLook && e.pointerId === lastLook.id) lastLook = null; };
    document.addEventListener('pointerup', up); document.addEventListener('pointercancel', up);
    var base = $('joyBase'), stick = $('joyStick'), joyId = null;
    function joyMove(e) {
      var r = base.getBoundingClientRect(), cx = r.left + r.width / 2, cy = r.top + r.height / 2;
      var dx = e.clientX - cx, dy = e.clientY - cy, m = Math.hypot(dx, dy), max = 40;
      if (m > max) { dx = dx / m * max; dy = dy / m * max; }
      stick.style.left = (34 + dx) + 'px'; stick.style.top = (34 + dy) + 'px';
      touchVec.x = dx / max; touchVec.y = dy / max;
    }
    if (base) {
      base.addEventListener('pointerdown', function (e) { joyId = e.pointerId; base.setPointerCapture(e.pointerId); joyMove(e); });
      base.addEventListener('pointermove', function (e) { if (e.pointerId === joyId) joyMove(e); });
      var joyEnd = function () { joyId = null; touchVec.x = 0; touchVec.y = 0; stick.style.left = '34px'; stick.style.top = '34px'; };
      base.addEventListener('pointerup', joyEnd); base.addEventListener('pointercancel', joyEnd);
    }
    var jb = $('btnJumpTouch');
    if (jb) {
      jb.addEventListener('pointerdown', function (e) { e.preventDefault(); touchVec.jump = true; });
      jb.addEventListener('pointerup', function () { touchVec.jump = false; });
      jb.addEventListener('pointercancel', function () { touchVec.jump = false; });
    }
  })();

  /* ---------------- HUD / chat ---------------- */
  function syncChat(force) {
    if (!BF.Chat || !BF.Chat.messages) return;
    var msgs = BF.Chat.messages;
    if (!force && msgs.length === chatShownCount) return;
    var box = $('chatMessages'); if (!box) return;
    if (force) { box.innerHTML = ''; chatShownCount = 0; }
    for (; chatShownCount < msgs.length; chatShownCount++) {
      var m = msgs[chatShownCount], div = document.createElement('div');
      div.className = 'cm' + (m.author === (localRec && localRec.player ? localRec.player.Name : '') ? ' me' : (m.author === 'System' ? ' system' : ''));
      var b = document.createElement('b'); b.textContent = m.author + ': ';
      div.appendChild(b); div.appendChild(document.createTextNode(m.text));
      box.appendChild(div);
    }
    while (box.children.length > 60) box.removeChild(box.firstChild);
    box.scrollTop = box.scrollHeight;
  }
  function sendChat() {
    var inp = $('chatInput'), text = inp.value.trim();
    if (text && BF.Chat && BF.Chat.post) {
      BF.Chat.post(localRec && localRec.player ? localRec.player.Name : playerName, text);
      syncChat(true);
    }
    inp.value = ''; inp.blur();
  }
  $('chatSend').addEventListener('click', sendChat);
  $('chatInput').addEventListener('keydown', function (e) { if (e.key === 'Enter') { e.preventDefault(); sendChat(); } e.stopPropagation(); });

  var PL_DOT = ['#19d67c', '#3d9be9', '#f2c531', '#e95d3d', '#9b6fe9', '#e963c1'];
  function updateHud(force) {
    if (mode !== 'play') return;
    var fill = $('healthFill'), txt = $('healthText'), ov = $('deathOverlay');
    if (localRec) {
      var h = localRec.humanoid ? Math.max(0, Math.round(localRec.humanoid.Health)) : 100;
      var mx = localRec.humanoid ? (localRec.humanoid.MaxHealth || 100) : 100;
      fill.style.width = (mx > 0 ? (h / mx * 100) : 100) + '%';
      fill.className = h <= 0 ? 'dead' : (h <= 35 ? 'hurt' : '');
      txt.textContent = String(h);
      ov.classList.toggle('hidden', h > 0);
    }
    var pl = $('playerList');
    if (server && server.getPlayers) {
      var recs = server.getPlayers();
      pl.innerHTML = '<div class="plHead">PLAYERS (' + recs.length + ')</div>' + recs.map(function (r, i) {
        var hp = r.humanoid ? Math.max(0, Math.round(r.humanoid.Health)) : 100;
        return '<div class="plRow"><span class="plDot" style="background:' + PL_DOT[i % PL_DOT.length] + '"></span><span>' + (r.player ? r.player.Name : ('Player' + r.id)) + (r === localRec ? ' (you)' : '') + '</span><span style="margin-left:auto;color:#9fb4cc">' + hp + '♥</span></div>';
      }).join('');
    }
  }

  /* ---------------- Movement input ---------------- */
  function computeInput() {
    var sprint = keys['ShiftLeft'] || keys['ShiftRight'];
    var speedBase = 16 * (sprint ? 1.7 : 1);
    var f = (keys['KeyW'] || keys['ArrowUp'] ? 1 : 0) - (keys['KeyS'] || keys['ArrowDown'] ? 1 : 0);
    var r = (keys['KeyD'] || keys['ArrowRight'] ? 1 : 0) - (keys['KeyA'] || keys['ArrowLeft'] ? 1 : 0);
    // touch joystick: up = forward
    f += -touchVec.y; r += touchVec.x;
    var m = Math.hypot(f, r);
    if (m > 1) { f /= m; r /= m; }
    var sin = Math.sin(cam.yaw), cos = Math.cos(cam.yaw);
    // camera forward XZ = (-sin, -cos); right XZ = (cos, -sin)
    var vx = (-sin * f + cos * r) * speedBase;
    var vz = (-cos * f - sin * r) * speedBase;
    var rigYaw = (m > 0.01) ? Math.atan2(vx, vz) : (localRec ? localRec.yaw || 0 : 0);
    return {
      vx: vx, vz: vz, yaw: rigYaw,
      jump: !!(keys['Space'] || touchVec.jump)
    };
  }
  function studioCameraKeys(dt) {
    var sc = renderer.studioCam; if (!sc || isTyping()) return;
    var sp = sc.dist * 0.9 * dt * (keys['ShiftLeft'] ? 3 : 1);
    var sin = Math.sin(sc.yaw), cos = Math.cos(sc.yaw);
    if (keys['KeyW']) { sc.target.x -= sin * sp; sc.target.z -= cos * sp; }
    if (keys['KeyS']) { sc.target.x += sin * sp; sc.target.z += cos * sp; }
    if (keys['KeyA']) { sc.target.x -= cos * sp; sc.target.z += sin * sp; }
    if (keys['KeyD']) { sc.target.x += cos * sp; sc.target.z -= sin * sp; }
    if (keys['KeyQ']) sc.target.y -= sp;
    if (keys['KeyE']) sc.target.y += sp;
  }

  /* ---------------- Main loop ---------------- */
  var _fwd = { x: 0, y: 0, z: -1 };
  function applyPerfCulling() {
    if (!BF.Perf || !BF.Perf.applyToRenderer || !renderer.camera) return;
    try {
      var cp = renderer.camera.position;
      var fwd = _fwd;
      if (renderer.camera.getWorldDirection) renderer.camera.getWorldDirection(fwd);
      var fov = renderer.camera.fov || 70;
      BF.Perf.applyToRenderer(renderer, {
        cameraPos: cp, forward: fwd,
        cosHalfFov: Math.cos((fov * Math.PI / 180) / 2) * 0.85,
        frame: frameCount
      });
    } catch (e) { /* perf is best-effort, never break the frame */ }
  }
  function stepPlay(dt) {
    var input = computeInput();
    if (localRec && server && server.setInput) server.setInput(localRec.id, input);
    if (server && server.step) server.step(dt);
    // dynamic parts (sleeping + far bodies thinned via BF.Perf when available)
    if (BF.Physics && BF.Physics.stepParts) {
      var parts = getParts().filter(function (p) { return !p.Anchored && p.CanCollide !== false; });
      var awake = [];
      for (var i = 0; i < parts.length; i++) {
        var p = parts[i], sp = speedOf(p);
        if (BF.Perf && BF.Perf.Sleep) {
          if (p._sleeping && sp > 0.12) BF.Perf.Sleep.wake(p);
          if (BF.Perf.Sleep.step(p, dt, sp)) continue;
        }
        awake.push(p);
      }
      if (awake.length) BF.Physics.stepParts(awake, dt, (game.Workspace && game.Workspace.Gravity) || 60);
    }
    if (BF.Scripts && BF.Scripts.tick) BF.Scripts.tick(dt);
  }
  /* Third-person weapon: host-driven from the rendered skinned hand.
     The embedded platformer script no longer positions these parts. */
  var GUN_OFFSET = (BF.ViewModel && BF.ViewModel.GUN_OFFSET) ||
    { forward: 0.13, right: -0.01, up: 0.035, yaw: -0.06, pitch: 0, roll: -0.12 };
  var HAND_RADIUS = 0.12;
  var weaponParts = null;
  function findWeaponParts() {
    if (weaponParts && weaponParts.gun && weaponParts.grip && weaponParts.slide && weaponParts.mag) return weaponParts;
    var found = { gun: null, grip: null, slide: null, mag: null }, all = getParts();
    for (var i = 0; i < all.length; i++) {
      if (all[i].Name === 'Weapon_Pistol') found.gun = all[i];
      else if (all[i].Name === 'Weapon_Grip') found.grip = all[i];
      else if (all[i].Name === 'Weapon_Slide') found.slide = all[i];
      else if (all[i].Name === 'Weapon_Mag') found.mag = all[i];
    }
    weaponParts = found;
    return found;
  }
  function updateHeldGun(rig, dead) {
    var w = findWeaponParts();
    var carrying = !dead && !cam.firstPerson && BF.Platformer && BF.Platformer.hasGun &&
      BF.Platformer.hasGun() && localRec && localRec.humanoid && localRec.humanoid.Health > 0;
    var hand = carrying && rig && rig.handWorld ? rig.handWorld('handR') : null;
    if (!hand) {
      [w.gun, w.grip, w.slide, w.mag].forEach(function (p) {
        if (!p) return;
        if (p.Transparency !== 1) p.Transparency = 1;
        if (p.Position && p.Position.y !== -30) p.Position = new BF.Vector3(0, -30, 0);
      });
      return;
    }
    // Frame B orientation: gun Look (-Z local) = character forward, gun Up =
    // world up. Position from the ACTUAL palm (PMX bind wrist->palm offset),
    // so the grip centre sits inside her hand instead of floating 0.34 away.
    var o = GUN_OFFSET;
    var charYaw = (rig.group && rig.group.rotation) ? num2(rig.group.rotation.y, hand.yaw) : hand.yaw;
    var gy2 = charYaw + Math.PI + o.yaw;
    var gpi = o.pitch - cam.pitch * aimBlend;
    var gr = o.roll;
    var handCF = new BF.CFrame(new BF.Vector3(hand.position[0], hand.position[1], hand.position[2]),
      hand.yaw, hand.pitch, hand.roll);
    var palm = handCF.PointToWorldSpace(new BF.Vector3(0.04, -0.06, -0.01));
    var gunCF0 = new BF.CFrame(new BF.Vector3(0, 0, 0), gy2, gpi, gr);
    var gripLocal = new BF.Vector3(0, -0.11, 0.07);
    var gripRot = gunCF0.VectorToWorldSpace(gripLocal);
    var gp = new BF.Vector3(palm.x - gripRot.x, palm.y - gripRot.y, palm.z - gripRot.z);
    var gunCF = new BF.CFrame(gp, gy2, gpi, gr);
    function place(p, v) {
      if (!p) return;
      p.Position = v;
      var cf = p.CFrame;
      if (cf) { cf.yaw = gy2; cf.pitch = gpi; cf.roll = gr; }
      p.Transparency = 0;
    }
    place(w.gun, gp);
    place(w.grip, palm);
    var sb = (viewModel && viewModel.state) ? num2(viewModel.state().slideBack, 0) : 0;
    // SLIDE offsets are muzzle-positive; gun local -Z is the muzzle here.
    var slideP = gunCF.PointToWorldSpace(new BF.Vector3(0, 0.045, -SLIDE.restZ + SLIDE.travel * sb));
    place(w.slide, slideP);
    // Magazine: seated in grip; drops during magOut, rises during magIn.
    var rs = weapon ? weapon.state() : null;
    var magDrop = 0, magVisible = true;
    if (rs && rs.reloading) {
      if (rs.phase === 'magOut') magDrop = (rs.progress || 0) * 0.30;
      else if (rs.phase === 'magIn') magDrop = (1 - (rs.progress || 0)) * 0.30;
      if (rs.phase === 'magOut' && rs.progress > 0.6) magVisible = false;
      if (rs.phase === 'magIn' && rs.progress < 0.3) magVisible = false;
    }
    if (w.mag) {
      if (magVisible) {
        var magP = gunCF.PointToWorldSpace(new BF.Vector3(0, -0.20 - magDrop, 0.02));
        place(w.mag, magP);
      } else {
        w.mag.Transparency = 1;
        w.mag.Position = new BF.Vector3(0, -30, 0);
      }
    }
  }
  function num2(v, d) { return typeof v === 'number' && isFinite(v) ? v : d; }
  function syncRigs(frameDt) {
    if (!server || !server.getPlayers) return;
    var alive = {};
    server.getPlayers().forEach(function (rec) {
      alive[rec.id] = true;
      var rig = rigFor(rec);
      if (!rig || !rec.state) return;
      var pos = rec.state.position, vel = rec.state.velocity;
      var hs = vel ? Math.hypot(vel.x || 0, vel.z || 0) : 0;
      rigPhase[rec.id] = (rigPhase[rec.id] || 0) + frameDt * (2 + hs * 0.55);
      var amt = Math.max(0, Math.min(1, hs / 14));
      // While aiming the character faces the CAMERA forward, not movement.
      var faceYaw = rec.yaw || 0;
      if (rec === localRec && aiming) {
        var want = cam.yaw + Math.PI;
        var cur = faceYaw;
        var diff = want - cur;
        while (diff > Math.PI) diff -= Math.PI * 2;
        while (diff < -Math.PI) diff += Math.PI * 2;
        faceYaw = cur + diff * Math.min(1, frameDt * 10);
      }
      if (rig.update) rig.update(pos, faceYaw);
      if (rig.setWalk) rig.setWalk(rigPhase[rec.id], amt);
      // Feed real character state to the skinned model's animator: idle,
      // walk (speed), jump (airborne) and land clips + squash bounce.
      if (rig._skinned && rig.setAnimContext) {
        var g = !!(rec.state && rec.state.grounded) || !!rec.grounded;
        rig.setAnimContext({
          speed: hs, grounded: g, jumping: !g,
          dancing: BF.Platformer && BF.Platformer.isDancing ? BF.Platformer.isDancing() : false,
          dead: !!(rec.humanoid && rec.humanoid.Health <= 0)
        });
      }
      var dead = rec.humanoid && rec.humanoid.Health <= 0;
      if (rig.group) rig.group.visible = !dead;
      if (rec === localRec && rig.setHeadVisible) rig.setHeadVisible(!cam.firstPerson);
      // Advance the SAME pose the renderer will draw, then place the held
      // weapon from the rendered hand bone (no second/floating skeleton).
      if (rec === localRec && rig.setAimPose)
        rig.setAimPose(!!(BF.Platformer && BF.Platformer.hasGun && BF.Platformer.hasGun()));
      if (rec === localRec && rig.setReloadPose)
        rig.setReloadPose(weapon && BF.Platformer.hasGun() ? weapon.state() : null);
      if (rig._skinned && rig.step) rig.step(frameDt);
      if (rec === localRec) updateHeldGun(rig, dead);
    });
    Object.keys(rigs).forEach(function (k) {
      if (!alive[k]) {
        var rig = rigs[k]; delete rigs[k]; delete rigPhase[k];
        disposeRig(rig);
      }
    });
  }
  function loop(now) {
    requestAnimationFrame(loop);
    var frameMs = Math.min(100, Math.max(0, now - lastT)); lastT = now; frameCount++;
    if (BF.Perf && BF.Perf.Stats && BF.Perf.Stats.noteFrame) BF.Perf.Stats.noteFrame(frameMs);

    if (mode === 'play') {
      acc += Math.min(0.25, frameMs / 1000);
      var steps = 0;
      var input = computeInput();
      while (acc >= STEP && steps < 5) {
        if (localRec && server && server.setInput) server.setInput(localRec.id, input);
        if (server && server.step) server.step(STEP);
        if (combat) combat.update(STEP);
        if (BF.Physics && BF.Physics.stepParts) {
          var parts = getParts().filter(function (p) { return !p.Anchored && p.CanCollide !== false && !p._runtime; });
          var awake = [];
          for (var i = 0; i < parts.length; i++) {
            var p = parts[i], sp = speedOf(p);
            if (BF.Perf && BF.Perf.Sleep) {
              if (p._sleeping && sp > 0.12) BF.Perf.Sleep.wake(p);
              if (BF.Perf.Sleep.step(p, STEP, sp)) continue;
            }
            awake.push(p);
          }
          if (awake.length) BF.Physics.stepParts(awake, STEP, (game.Workspace && game.Workspace.Gravity) || 60);
        }
        if (BF.Scripts && BF.Scripts.tick) BF.Scripts.tick(STEP);
        acc -= STEP; steps++;
      }
      if (acc >= STEP) acc = 0; // drop spiral-of-death debt
      syncRigs(Math.min(0.05, frameMs / 1000));
      renderer._frameDt = Math.min(0.05, frameMs / 1000);
      // First-person viewmodel is CLIENT-ONLY: hide the local player's
      // skinned body, draw hands/gun near the camera. Remote players keep
      // their full rigs (this never touches their rigs).
      lookVel[0] *= 0.82; lookVel[1] *= 0.82; // mouse delta decays between events
      aimBlend += ((aiming ? 1 : 0) - aimBlend) * Math.min(1, (Math.min(0.05, frameMs / 1000) / ADS.blend));
      if (viewModel) {
        var playingFP = mode === 'play' && cam.firstPerson && localRec;
        viewModel.setAiming(aiming);
        viewModel.setVisible(!!playingFP);
        if (playingFP && BF.Platformer && BF.Platformer.hasGun)
          viewModel.setEquipped(BF.Platformer.hasGun());
        var lv = localRec && localRec.state && localRec.state.velocity;
        var hs2 = lv ? Math.sqrt((lv.x || 0) * (lv.x || 0) + (lv.z || 0) * (lv.z || 0)) : 0;
        if (weapon) weapon.update(Math.min(0.05, frameMs / 1000));
        if (weapon && ejecta) {
          var wph = weapon.state().phase;
          if (wph !== _lastReloadPhase) {
            if (wph === 'magIn') gunSound('mag_in');
            if (wph === 'rack') gunSound('slide_rack');
            _lastReloadPhase = wph;
          }
          ejecta.step(Math.min(0.05, frameMs / 1000), {
            groundAt: function (x, z, fromY, depth) {
              var hit = BF.Physics && BF.Physics.findGround
                ? BF.Physics.findGround(new BF.Vector3(x, fromY, z), getParts(), depth, { sizeY: 0.2 }) : null;
              return hit === null || hit === undefined ? null : fromY - hit;
            }
          });
          renderer._ejecta = ejecta;
        }
        viewModel.update(Math.min(0.05, frameMs / 1000), {
          speed: hs2, jumping: !!(localRec && localRec.state && !localRec.state.grounded),
          yawVel: lookVel[0], pitchVel: lookVel[1],
          reload: weapon ? weapon.state() : null
        });
        renderer._viewModel = viewModel;
        if (playingFP && rigs[localRec.id] && rigs[localRec.id].group) {
          rigs[localRec.id].group.visible = false;
          rigs[localRec.id]._headVisible = false; // also suppress the name sprite
        }
      }
      if (localRec && localRec.state) {
        if (renderer.updatePlayerCamera) {
          // Renderer conventions (render.js header, final): yaw is ALWAYS camera yaw;
          // 'first' pitch = look pitch (up positive); 'third' pitch = ELEVATION (0.35 - pitch,
          // so mouse-up still looks up). Character facing yaw is separate: atan2(vx, vz).
          var camDist = (BF.ViewModel && BF.ViewModel.adsDist)
            ? BF.ViewModel.adsDist(cam.dist, aimBlend) : cam.dist;
          if (cam.firstPerson) renderer.updatePlayerCamera(localRec.state.position, cam.yaw, cam.pitch, 'first', camDist);
          else renderer.updatePlayerCamera(localRec.state.position, cam.yaw, 0.35 - cam.pitch, 'third', camDist);
          if (renderer.camera && renderer.camera.fov) {
            renderer.camera.fov = (BF.ViewModel && BF.ViewModel.adsFov)
              ? BF.ViewModel.adsFov(aimBlend) : ADS.baseFov;
            if (renderer.camera.updateProjectionMatrix) renderer.camera.updateProjectionMatrix();
          }
        }
        // Transient weapon shake: additive only, never changes cam.yaw/pitch.
        if (shake) {
          shake.setIntensity((BF.ViewModel && BF.ViewModel.adsShake)
            ? BF.ViewModel.adsShake(aimBlend) : 1);
          shake.update(Math.min(0.05, frameMs / 1000));
          var sh = shake.sample(), camObj = renderer.camera;
          if (camObj && camObj.position) {
            camObj.position.x += sh.pos[0]; camObj.position.y += sh.pos[1]; camObj.position.z += sh.pos[2];
            if (camObj.rotation) {
              camObj.rotation.y += sh.rot[0]; camObj.rotation.x += sh.rot[1]; camObj.rotation.z += sh.rot[2];
            }
          }
        }
      }
      if (renderer.syncGui) {
        try { renderer.syncGui(allScreenGuis(), function () {}); } catch (e) {}
      }
      hudTimer -= frameMs;
      if (hudTimer <= 0) { hudTimer = 250; updateHud(); syncChat(); }
    } else {
      studioCameraKeys(Math.min(0.05, frameMs / 1000));
      if (renderer.updateStudioCamera) renderer.updateStudioCamera();
      if (renderer.syncGui) { try { renderer.syncGui([]); } catch (e) {} } // no player GUI in Studio
    }

    if (renderer.sync) { try { renderer.sync(); } catch (e) { console.error('sync', e); } }
    applyPerfCulling();

    // dynamic resolution (hysteresis inside BF.Perf.DynamicRes)
    dynTimer -= frameMs;
    if (dynResOn && BF.Perf && BF.Perf.DynamicRes && dynTimer <= 0) {
      dynTimer = 400;
      var s = BF.Perf.DynamicRes.update(frameMs);
      if (s && Math.abs(s - lastScale) > 0.02) {
        lastScale = s;
        if (renderer.setRenderScale) renderer.setRenderScale(s);
      }
    }

    if (renderer.render) renderer.render();

    perfTimer -= frameMs;
    if (perfTimer <= 0) {
      perfTimer = 500;
      var chip = $('perfChip');
      if (chip) {
        var st = (BF.Perf && BF.Perf.Stats && BF.Perf.Stats.report) ? BF.Perf.Stats.report() : null;
        var fps = st ? Math.round(st.fps) : 0;
        var tierTxt = '';
        if (renderer.getStats) { try { var rs = renderer.getStats(); if (rs && rs.tierCounts) tierTxt = ' · LOD ' + rs.tierCounts.join('/'); } catch (e) {} }
        chip.textContent = fps + ' fps · ' + (st ? st.frameMs.toFixed(1) : '?') + ' ms' + tierTxt + (mode === 'play' ? '' : ' · MENU');
      }
    }
  }

  /* ---------------- Wire UI ---------------- */
  function readStartOptions() {
    playerName = ($('playerNameInput').value || 'Builder').trim().slice(0, 20) || 'Builder';
    withBotsWanted = parseInt($('botCountSelect').value, 10) || 0;
    qualityPreset = $('qualitySelect').value || 'balanced';
    shadowsOn = $('shadowsChk').checked; dynResOn = $('dynResChk').checked;
    applyQuality(qualityPreset); applyShadows();
  }
  $('btnPlaySolo').addEventListener('click', function () { readStartOptions(); withBotsWanted = 0; startPlay(0); });
  $('btnPlayBots').addEventListener('click', function () { readStartOptions(); if (!withBotsWanted) withBotsWanted = 3; startPlay(withBotsWanted); });
  $('btnLeave').addEventListener('click', function () { stopPlay(false); });
  $('btnCamMode').addEventListener('click', function () { cam.firstPerson = !cam.firstPerson; });
  $('qualitySelect').addEventListener('change', function () { qualityPreset = this.value; applyQuality(qualityPreset); });
  $('qualitySelectHud').addEventListener('change', function () { qualityPreset = this.value; applyQuality(qualityPreset); });
  $('shadowsChk').addEventListener('change', function () { shadowsOn = this.checked; applyShadows(); });
  $('dynResChk').addEventListener('change', function () { dynResOn = this.checked; if (BF.Perf && BF.Perf.configure) BF.Perf.configure({ dynamicResolution: dynResOn }); if (!dynResOn && renderer.setRenderScale) renderer.setRenderScale(1); });

  window.addEventListener('error', function (e) { output('error', (e.message || 'script error')); });

  /* ---------------- Boot ---------------- */
  applyQuality('balanced');
  applyShadows();
  bootstrapPlace();
  bindCanvas();
  if (BF.Platformer && BF.Platformer.attach) {
    try { BF.Platformer.attach(engine); }
    catch (e) { output('warn', 'Platformer host glue skipped: ' + (e && e.message)); }
  }
  /* Local pistol slot (gitignored; CC BY 4.0, credit if shipped). A missing
     script is silent; the procedural pistol is the fallback. */
  if (BF.Models && BF.Models.injectAsset) {
    try {
      // Local CC BY 4.0 9mm pistol GLB asset (gitignored). Fallback = boxes.
      BF.Models.injectAsset('assets/models/pistol.js', function () {
        var asset = BF.Models.Pistol;
        if (!asset) {
          var names = BF.Models.assetNames ? BF.Models.assetNames() : [];
          for (var i = 0; i < names.length; i++) if (BF.Models[names[i]] && BF.Models[names[i]].kind === 'weapon') asset = BF.Models[names[i]];
        }
        if (asset && viewModel && BF.ViewModel.useModel && renderer._gl) {
          try { BF.ViewModel.useModel(viewModel, asset, renderer._gl); output('info', '🎀 Imported pistol model loaded.'); }
          catch (e) { output('warn', 'Pistol model failed to load: ' + (e && e.message)); }
        }
      });
    } catch (e) {}
  }
  if (BF.Chat && BF.Chat.MessageReceived && BF.Chat.MessageReceived.connect) {
    BF.Chat.MessageReceived.connect(function () { syncChat(); });
  }
  if (renderer.sync) renderer.sync();
  requestAnimationFrame(loop);
  output('info', 'Project Eclipse ready. Pick Play.');
})();

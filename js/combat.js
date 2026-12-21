/* Project Eclipse — M1 combat (BF.Combat): capsule hitboxes, a hitscan pistol,
   bot fire, damage and killfeed events. Pure logic over the authoritative
   server's records (server.getPlayers, server._colliders) and BF.Physics, with
   no DOM, so the Node tests drive it directly. Load after network.js.

   PLACEHOLDER numbers (pistol damage and range, all bot timing and accuracy)
   stand in until the user's gun stats arrive and a hands-on playtest on the PC
   tunes them. */
(function (global) {
'use strict';
var BF = global.BF || (global.BF = {});

function num(v, d) { return typeof v === 'number' && isFinite(v) ? v : d; }
function unit(v) {
  var l = Math.sqrt(v.x * v.x + v.y * v.y + v.z * v.z);
  return l > 1e-12 ? { x: v.x / l, y: v.y / l, z: v.z / l } : null;
}
function cross(a, b) {
  return { x: a.y * b.z - a.z * b.y, y: a.z * b.x - a.x * b.z, z: a.x * b.y - a.y * b.x };
}
function nameOf(rec) { return rec.name || (rec.player && rec.player.Name) || ('Player' + rec.id); }
function healthOf(rec) {
  var h = rec && rec.humanoid ? Number(rec.humanoid.Health) : 0;
  return isFinite(h) ? h : 0;
}
function isAlive(rec) { return !!(rec && rec.state && healthOf(rec) > 0); }

var TUNING = {
  capsuleRadius: 0.6,   // character is 2 wide, 1 deep, 5 tall: 0.6-stud capsule covers the body
  eyeOffset: 1.8,       // bot eye height above the character centre (the feet are 2.5 below it)
  // PLACEHOLDER bot behaviour; replace after the playtest
  botPickInterval: 0.25, // seconds between target picks
  botReaction: 0.35,     // seconds a bot waits after picking a new target
  botFireInterval: 0.9,  // seconds between bot shots
  botFireJitter: 0.4,    // +/-40% randomness on that interval
  botSpreadDeg: 4        // aim error cone, half angle
};

var WEAPONS = {
  // PLACEHOLDER damage and range: replace with the user's pistol stats
  pistol: { name: 'Pistol', damage: 25, range: 64 },
  bot: { name: 'Pistol', damage: 10, range: 40 }
};

/* Vertical capsule for a character: the centre is state.position (the AABB
   centre) and the total height is state.size.y. */
function capsuleOf(rec) {
  var p = rec.state.position, s = rec.state.size;
  var halfH = Math.abs(num(s && s.y, 5)) / 2;
  var r = Math.min(TUNING.capsuleRadius, halfH);
  var reach = halfH - r;
  return { x: p.x, z: p.z, cy: p.y, y0: p.y - reach, y1: p.y + reach, r: r };
}

function eyeOf(rec) {
  var p = rec.state.position;
  return { x: p.x, y: p.y + TUNING.eyeOffset, z: p.z };
}

/* Ray (unit d) against a sphere: distance to the near side, or Infinity. */
function raySphere(o, d, cx, cy, cz, r) {
  var ox = o.x - cx, oy = o.y - cy, oz = o.z - cz;
  var b = ox * d.x + oy * d.y + oz * d.z;
  var c = ox * ox + oy * oy + oz * oz - r * r;
  var disc = b * b - c;
  if (disc < 0) return Infinity;
  var t = -b - Math.sqrt(disc);
  return t >= 0 ? t : Infinity;
}

/* Distance along unit ray d from origin o to the first contact with a vertical
   capsule, or null if none within maxT. Returns 0 when o is already inside.
   Every boundary point is either on the cylinder side (height within y0..y1)
   or on a cap sphere, and every cap-sphere point lies inside the capsule, so
   the minimum over those candidates is the first contact. */
function rayCapsule(o, d, cap, maxT) {
  var ox = o.x - cap.x, oz = o.z - cap.z;
  var yc = o.y < cap.y0 ? cap.y0 : (o.y > cap.y1 ? cap.y1 : o.y);
  var iy = o.y - yc;
  if (ox * ox + iy * iy + oz * oz <= cap.r * cap.r) return 0;
  var best = Infinity;
  var A = d.x * d.x + d.z * d.z;
  if (A > 1e-12) {
    var B = 2 * (ox * d.x + oz * d.z), C = ox * ox + oz * oz - cap.r * cap.r;
    var disc = B * B - 4 * A * C;
    if (disc >= 0) {
      var sq = Math.sqrt(disc), ts = [(-B - sq) / (2 * A), (-B + sq) / (2 * A)];
      for (var i = 0; i < 2; i++) {
        var t = ts[i], y = o.y + t * d.y;
        if (t >= 0 && t < best && y >= cap.y0 && y <= cap.y1) best = t;
      }
    }
  }
  var s1 = raySphere(o, d, cap.x, cap.y0, cap.z, cap.r);
  var s2 = raySphere(o, d, cap.x, cap.y1, cap.z, cap.r);
  if (s1 < best) best = s1;
  if (s2 < best) best = s2;
  return best !== Infinity && best <= maxT ? best : null;
}

/* Hitscan: the nearest living enemy capsule along a ray, unless world geometry
   stops the ray first. opts: range, shooter (never hits itself), colliders. */
function traceShot(server, origin, dir, opts) {
  opts = opts || {};
  var d = unit(dir), range = num(opts.range, 64);
  if (!d || !origin) return { target: null, distance: 0, wall: null };
  var cols = opts.colliders || server._colliders();
  var wall = BF.Physics.raycast(origin, d, cols, { maxDistance: range });
  var limit = wall ? wall.distance : range;
  var best = null, bestT = Infinity, recs = server.getPlayers();
  for (var i = 0; i < recs.length; i++) {
    var rec = recs[i];
    if (rec === opts.shooter || !isAlive(rec)) continue;
    var t = rayCapsule(origin, d, capsuleOf(rec), limit);
    if (t !== null && t < bestT) { best = rec; bestT = t; }
  }
  if (best) return { target: best, distance: bestT, wall: null };
  return { target: null, distance: limit, wall: wall ? wall.part : null };
}

/* Combat controller for one Play session. */
function Combat(server, opts) {
  opts = opts || {};
  this.server = server;
  this.rng = typeof opts.rng === 'function' ? opts.rng : Math.random;
  this._kills = [];
  this._cols = null;
  this._colsAge = 1e9;
}
Combat.prototype.onKill = function (fn) {
  var self = this;
  if (typeof fn !== 'function') return function () {};
  this._kills.push(fn);
  return function () { var i = self._kills.indexOf(fn); if (i >= 0) self._kills.splice(i, 1); };
};
Combat.prototype._emitKill = function (ev) {
  var list = this._kills.slice();
  for (var i = 0; i < list.length; i++) {
    try { list[i](ev); } catch (e) { /* a broken listener must not stop the match */ }
  }
};

/* One shot from origin along dir. Returns null when the shooter is dead,
   otherwise {target, distance, killed}. */
Combat.prototype.fire = function (shooter, origin, dir, weapon) {
  if (!isAlive(shooter)) return null;
  weapon = weapon || WEAPONS.pistol;
  var res = traceShot(this.server, origin, dir, { range: weapon.range, shooter: shooter });
  var out = { target: res.target, distance: res.distance, killed: false };
  if (res.target) {
    var h = res.target.humanoid, before = healthOf(res.target);
    if (h && typeof h.TakeDamage === 'function') h.TakeDamage(weapon.damage);
    else if (h) h.Health = Math.max(0, before - weapon.damage);
    out.killed = before > 0 && healthOf(res.target) <= 0;
    if (out.killed) this._emitKill({ killer: nameOf(shooter), victim: nameOf(res.target), weapon: weapon.name });
  }
  return out;
};

/* World colliders, re-read at most every 0.1 s during bot updates. */
Combat.prototype._world = function () {
  if (!this._cols || this._colsAge >= 0.1) { this._cols = this.server._colliders(); this._colsAge = 0; }
  return this._cols;
};

/* Nearest living enemy within bot range that has a clear line of sight. Checks
   the three nearest candidates at most, to keep the cost bounded. */
Combat.prototype._pickTarget = function (rec) {
  var eye = eyeOf(rec), range = WEAPONS.bot.range;
  var recs = this.server.getPlayers(), cands = [];
  for (var i = 0; i < recs.length; i++) {
    var other = recs[i];
    if (other === rec || !isAlive(other)) continue;
    var cap = capsuleOf(other), dx = cap.x - eye.x, dy = cap.cy - eye.y, dz = cap.z - eye.z;
    var dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
    if (dist > 0.01 && dist <= range) cands.push({ rec: other, dist: dist, dir: { x: dx, y: dy, z: dz } });
  }
  cands.sort(function (a, b) { return a.dist - b.dist; });
  var cols = this._world();
  for (var k = 0; k < cands.length && k < 3; k++) {
    var wall = BF.Physics.raycast(eye, cands[k].dir, cols, { maxDistance: cands[k].dist });
    if (!wall || wall.distance >= cands[k].dist - 0.05) return cands[k].rec;
  }
  return null;
};

/* Bot shot at the target's centre, with a random aim error inside the cone. */
Combat.prototype._botShoot = function (rec, target) {
  var eye = eyeOf(rec), cap = capsuleOf(target);
  var d = unit({ x: cap.x - eye.x, y: cap.cy - eye.y, z: cap.z - eye.z });
  if (!d) return null;
  var up = Math.abs(d.y) > 0.99 ? { x: 1, y: 0, z: 0 } : { x: 0, y: 1, z: 0 };
  var r = unit(cross(d, up));
  if (!r) return null;
  var u = cross(r, d);
  var s = Math.tan(TUNING.botSpreadDeg * Math.PI / 180);
  var a = (this.rng() * 2 - 1) * s, b = (this.rng() * 2 - 1) * s;
  var dir = { x: d.x + r.x * a + u.x * b, y: d.y + r.y * a + u.y * b, z: d.z + r.z * a + u.z * b };
  return this.fire(rec, eye, dir, WEAPONS.bot);
};

/* Advance the bots by dt seconds: re-pick targets, wait out the reaction time
   and fire cooldown, then shoot through the same hitscan path the player uses.
   Call once per simulation step. */
Combat.prototype.update = function (dt) {
  dt = num(dt, 0);
  if (dt <= 0) return;
  this._colsAge += dt;
  var recs = this.server.getPlayers();
  for (var i = 0; i < recs.length; i++) {
    var rec = recs[i];
    if (!rec.bot || !isAlive(rec)) continue;
    var st = rec._combat || (rec._combat = { pick: 0, cool: 0, target: null });
    st.pick -= dt;
    st.cool -= dt;
    if (st.pick <= 0) {
      st.pick = TUNING.botPickInterval;
      var t = this._pickTarget(rec);
      if (t && t !== st.target) st.cool = Math.max(st.cool, TUNING.botReaction);
      st.target = t;
    }
    if (st.target && isAlive(st.target) && st.cool <= 0) {
      this._botShoot(rec, st.target);
      st.cool = TUNING.botFireInterval * (1 + (this.rng() * 2 - 1) * TUNING.botFireJitter);
    }
  }
};

BF.Combat = {
  TUNING: TUNING,
  WEAPONS: WEAPONS,
  capsuleOf: capsuleOf,
  rayCapsule: rayCapsule,
  traceShot: traceShot,
  Controller: Combat,
  create: function (server, opts) { return new Combat(server, opts); }
};

if (typeof module !== 'undefined' && module.exports) module.exports = BF.Combat;
})(typeof globalThis !== 'undefined' ? globalThis : this);

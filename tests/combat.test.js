'use strict';
/* Project Eclipse M1 combat tests: capsule hitboxes, hitscan with world
   occlusion, damage and kill events, bot targeting and fire. node tests/combat.test.js */
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const jsDir = path.join(__dirname, '..', 'js');
function load(name) {
  const p = path.join(jsDir, name);
  assert.ok(fs.existsSync(p), 'missing dependency file: ' + p);
  vm.runInThisContext(fs.readFileSync(p, 'utf8'), { filename: p });
}
load('core.js');
load('physics.js');
load('network.js');
load('combat.js');

const BF = globalThis.BF;
const C = BF.Combat;
assert.ok(C && C.rayCapsule && C.traceShot && C.Controller, 'BF.Combat loaded');

function vec(x, y, z) {
  const V = BF.Vector3;
  try { return new V(x, y, z); } catch (e) {}
  if (V && typeof V.new === 'function') return V.new(x, y, z);
  return V(x, y, z);
}
function svc(game, name) { return game[name] || (typeof game.GetService === 'function' ? game.GetService(name) : null); }
function setPart(inst, props) { for (const [k, v] of Object.entries(props)) { try { inst[k] = v; } catch (e) {} } return inst; }
function P(x, y, z) { return { x, y, z }; }
function near(a, b, eps, msg) {
  assert.ok(Math.abs(a - b) <= (eps === undefined ? 1e-6 : eps), (msg || 'value') + ': ' + a + ' vs ' + b);
}
function lcg(seed) {
  let a = seed >>> 0;
  return () => { a = (Math.imul(a, 1664525) + 1013904223) >>> 0; return a / 4294967296; };
}
/* Baseplate (top at y=0) plus optional walls: [{p:[x,y,z], s:[sx,sy,sz]}]. */
function arena(walls) {
  const game = BF.createDataModel();
  const ws = svc(game, 'Workspace');
  setPart(BF.Instance.new('Part', ws), { Name: 'Baseplate', Anchored: true, CanCollide: true, Position: vec(0, -0.5, 0), Size: vec(200, 1, 200) });
  for (const w of walls || []) {
    setPart(BF.Instance.new('Part', ws), { Name: 'Wall', Anchored: true, CanCollide: true, Position: vec(w.p[0], w.p[1], w.p[2]), Size: vec(w.s[0], w.s[1], w.s[2]) });
  }
  const server = new BF.Network.Server(game);
  return { game, ws, server };
}
function place(server, rec, x, y, z) { rec.state.position = vec(x, y, z); server._syncCharacterParts(rec); return rec; }

let passed = 0;
const ok = (name) => { passed++; console.log('ok -', name); };

(function main() {
  // --- capsule geometry: analytic cases ---
  const cap = { x: 0, z: 0, cy: 0, y0: -1.9, y1: 1.9, r: 0.6 };
  near(C.rayCapsule(P(-5, 0, 0), P(1, 0, 0), cap, 100), 4.4, 1e-9, 'side hit');
  near(C.rayCapsule(P(0, 10, 0), P(0, -1, 0), cap, 100), 7.5, 1e-9, 'top cap from above');
  near(C.rayCapsule(P(0, -10, 0), P(0, 1, 0), cap, 100), 7.5, 1e-9, 'bottom cap from below');
  assert.equal(C.rayCapsule(P(-5, 0, 1), P(1, 0, 0), cap, 100), null, 'side miss past the radius');
  assert.equal(C.rayCapsule(P(-5, 0, 0), P(1, 0, 0), cap, 4), null, 'hit beyond maxT is a miss');
  assert.equal(C.rayCapsule(P(-5, 3, 0), P(1, 0, 0), cap, 100), null, 'ray passing above the top misses');
  assert.equal(C.rayCapsule(P(0, 0, 0), P(1, 0, 0), cap, 100), 0, 'origin inside is distance 0');
  ok('rayCapsule: side, top and bottom caps, misses, maxT, origin inside');

  // --- capsule geometry: agrees with brute-force marching, and hits lie on the surface ---
  const rnd = lcg(12345);
  let hits = 0, rays = 0;
  for (let i = 0; i < 600; i++) {
    const o = P(rnd() * 20 - 10, rnd() * 16 - 8, rnd() * 20 - 10);
    // Half the rays aim at a point near the capsule (hits and near misses); half are random.
    let d = i % 2 === 0
      ? P(cap.x + rnd() * 2.4 - 1.2 - o.x, rnd() * 6 - 3, cap.z + rnd() * 2.4 - 1.2 - o.z)
      : P(rnd() * 2 - 1, rnd() * 2 - 1, rnd() * 2 - 1);
    const l = Math.hypot(d.x, d.y, d.z);
    if (l < 1e-6) continue;
    d = P(d.x / l, d.y / l, d.z / l);
    const maxT = 25;
    const got = C.rayCapsule(o, d, cap, maxT);
    let want = null;
    for (let t = 0; t <= maxT; t += 0.002) {
      const px = o.x + d.x * t, py = o.y + d.y * t, pz = o.z + d.z * t;
      const yc = Math.max(cap.y0, Math.min(cap.y1, py));
      if (Math.hypot(px - cap.x, py - yc, pz - cap.z) <= cap.r) { want = t; break; }
    }
    rays++;
    if (want === null) { assert.equal(got, null, 'brute force misses, ray ' + i); continue; }
    hits++;
    assert.ok(got !== null, 'brute force hits at ' + want + ', ray ' + i);
    near(got, want, 0.0025, 'entry distance, ray ' + i);
    const px = o.x + d.x * got, py = o.y + d.y * got, pz = o.z + d.z * got;
    const yc = Math.max(cap.y0, Math.min(cap.y1, py));
    near(Math.hypot(px - cap.x, py - yc, pz - cap.z), cap.r, 1e-6, 'entry point on the surface, ray ' + i);
  }
  assert.ok(hits > 40, 'enough hits to mean something: ' + hits + '/' + rays);
  ok('rayCapsule agrees with brute-force marching (' + hits + ' hits in ' + rays + ' rays)');

  // --- character capsule derives from the AABB centre and size ---
  {
    const game = BF.createDataModel();
    const server = new BF.Network.Server(game);
    const rec = place(server, server.spawnPlayer('Cap'), 0, 2.5, 0);
    const c = C.capsuleOf(rec);
    near(c.y0, 0.6, 1e-9, 'bottom cap centre'); near(c.y1, 4.4, 1e-9, 'top cap centre');
    near(c.r, 0.6, 1e-9, 'radius'); near(c.cy, 2.5, 1e-9, 'centre');
    ok('capsuleOf: 5-stud body centred on state.position, 0.6 radius');
  }

  // --- world occlusion: a wall stops the shot; a clear line hits at the capsule surface ---
  {
    const { server } = arena([{ p: [0, 3, -3], s: [2, 8, 1] }]);
    const shooter = place(server, server.spawnPlayer('Shooter'), 0, 2.5, 0);
    const blocked = place(server, server.spawnPlayer('Blocked'), 0, 2.5, -6);
    const combat = C.create(server);
    const eye = P(0, 2.5, 0);
    const shot = combat.fire(shooter, eye, P(0, 0, -1), C.WEAPONS.pistol);
    assert.equal(shot.target, null, 'wall blocks the straight shot');
    near(shot.distance, 2.5, 1e-6, 'stopped at the wall face');
    assert.equal(blocked.humanoid.Health, 100, 'nothing behind the wall is hurt');
    const clear = place(server, server.spawnPlayer('Clear'), 6, 2.5, -6);
    const shot2 = combat.fire(shooter, eye, P(6, 0, -6), C.WEAPONS.pistol);
    assert.equal(shot2.target, clear, 'clear line hits');
    near(shot2.distance, Math.hypot(6, 6) - 0.6, 1e-6, 'entry on the capsule surface');
    assert.equal(clear.humanoid.Health, 75, '25 damage from the pistol placeholder');
    ok('traceShot: wall occludes; clear line deals 25 and stops at the capsule surface');
  }

  // --- nearest target wins; kill emits a killfeed event; dead shooters and dead targets do nothing ---
  {
    const { server } = arena();
    const me = place(server, server.spawnPlayer('Me'), 0, 2.5, 0);
    const near1 = place(server, server.spawnPlayer('Near'), 0, 2.5, -4);
    const far1 = place(server, server.spawnPlayer('Far'), 0, 2.5, -8);
    const combat = C.create(server);
    const events = [];
    const off = combat.onKill((ev) => events.push(ev));
    const r1 = combat.fire(me, P(0, 2.5, 0), P(0, 0, -1), C.WEAPONS.pistol);
    assert.equal(r1.target, near1, 'nearest target wins');
    assert.equal(far1.humanoid.Health, 100, 'the farther one behind it is untouched');
    near1.humanoid.Health = 25;
    const r2 = combat.fire(me, P(0, 2.5, 0), P(0, 0, -1), C.WEAPONS.pistol);
    assert.equal(r2.target, near1);
    assert.equal(r2.killed, true, 'shot kills');
    assert.deepEqual(events, [{ killer: 'Me', victim: 'Near', weapon: 'Pistol' }]);
    const r3 = combat.fire(me, P(0, 2.5, 0), P(0, 0, -1), C.WEAPONS.pistol);
    assert.equal(r3.target, far1, 'dead targets are skipped');
    off();
    me.humanoid.Health = 0;
    assert.equal(combat.fire(me, P(0, 2.5, 0), P(0, 0, -1), C.WEAPONS.pistol), null, 'dead shooter gets no shot');
    assert.equal(far1.humanoid.Health, 75, 'and no damage');
    ok('nearest target, kill event, unsubscribe, dead shooter and dead target handling');
  }

  // --- bots: pick the nearest VISIBLE enemy, wait out the reaction time, never fire through walls ---
  {
    const { server } = arena([{ p: [0, 3, -3], s: [2, 8, 1] }]);
    const bot = place(server, server.attachBots(1)[0], 0, 2.5, 0);
    const behind = place(server, server.spawnPlayer('Behind'), 0, 2.5, -4);
    const open = place(server, server.spawnPlayer('Open'), 6, 2.5, -4);
    const combat = C.create(server, { rng: lcg(7) });
    assert.equal(combat._pickTarget(bot), open, 'picks the visible target, not the nearer blocked one');
    ok('bot target pick skips a nearer enemy hidden behind a wall');
    let firstHitAt = null;
    for (let i = 0; i < 360; i++) {
      combat.update(1 / 60);
      if (firstHitAt === null && open.humanoid.Health < 100) firstHitAt = (i + 1) / 60;
    }
    assert.ok(open.humanoid.Health < 100, 'bot hit the open target');
    assert.equal(behind.humanoid.Health, 100, 'nothing through the wall');
    assert.ok(firstHitAt !== null && firstHitAt >= 0.34, 'reaction time respected, first hit at ' + firstHitAt);
    ok('bot fires at the visible target only, after its reaction time (first hit at ' + firstHitAt.toFixed(2) + ' s)');
  }

  // --- bots ignore targets beyond their range ---
  {
    const { server } = arena();
    const bot = place(server, server.attachBots(1)[0], 0, 2.5, 0);
    const far = place(server, server.spawnPlayer('Far'), 0, 2.5, -45);
    const combat = C.create(server, { rng: lcg(3) });
    for (let i = 0; i < 300; i++) combat.update(1 / 60);
    assert.equal(far.humanoid.Health, 100, 'nothing beyond bot range ' + C.WEAPONS.bot.range + ' studs');
    assert.equal(bot.humanoid.Health, 100);
    ok('bots ignore targets beyond their range');
  }

  // --- only bots fire automatically: human players never shoot from update() ---
  {
    const { server } = arena();
    const a = place(server, server.spawnPlayer('HumanA'), 0, 2.5, 0);
    const b = place(server, server.spawnPlayer('HumanB'), 0, 2.5, -5);
    const combat = C.create(server, { rng: lcg(9) });
    for (let i = 0; i < 300; i++) combat.update(1 / 60);
    assert.equal(a.humanoid.Health, 100);
    assert.equal(b.humanoid.Health, 100);
    ok('human players never fire automatically');
  }

  // --- a bot kill goes to the killfeed with the bot as killer ---
  {
    const { server } = arena();
    const bot = place(server, server.attachBots(1)[0], 0, 2.5, 0);
    const victim = place(server, server.spawnPlayer('Victim'), 0, 2.5, -6);
    victim.humanoid.Health = 10;
    const combat = C.create(server, { rng: lcg(5) });
    const evs = [];
    combat.onKill((e) => evs.push(e));
    for (let i = 0; i < 240; i++) combat.update(1 / 60);
    assert.equal(victim.humanoid.Health, 0, 'victim killed');
    assert.equal(evs.length, 1, 'one kill event, no more shots at a dead target');
    assert.equal(evs[0].killer, bot.name);
    assert.equal(evs[0].victim, 'Victim');
    ok('bot kill emits one killfeed event naming the bot as killer');
  }

  // --- bots spread across one spawn pad instead of stacking ---
  {
    const game = BF.createDataModel();
    const ws = svc(game, 'Workspace');
    setPart(BF.Instance.new('SpawnLocation', ws), { Name: 'Spawn', Anchored: true, CanCollide: true, Position: vec(0, 0.5, 0), Size: vec(8, 1, 8) });
    const server = new BF.Network.Server(game);
    const bots = server.attachBots(11);
    let minGap = Infinity;
    for (let i = 0; i < bots.length; i++) {
      for (let j = i + 1; j < bots.length; j++) {
        const a = bots[i].state.position, b = bots[j].state.position;
        minGap = Math.min(minGap, Math.hypot(a.x - b.x, a.z - b.z));
      }
    }
    assert.ok(minGap > 0.5, 'bots do not stack, min gap ' + minGap);
    ok('11 bots spread across one spawn pad (min gap ' + minGap.toFixed(2) + ' studs)');
  }

  // --- integration: real server movement plus combat for 20 s of simulated time ---
  {
    const { server } = arena();
    server.attachBots(3);
    const combat = C.create(server, { rng: lcg(11) });
    let shots = 0;
    const realFire = combat.fire.bind(combat);
    combat.fire = (...args) => { shots++; return realFire(...args); };
    for (let i = 0; i < 60 * 20; i++) { server.step(1 / 60); combat.update(1 / 60); }
    assert.ok(shots > 0, 'bots fired during the run (shots=' + shots + ')');
    for (const r of server.getPlayers()) {
      const h = r.humanoid.Health;
      assert.ok(Number.isFinite(h) && h >= 0 && h <= 100, 'health stays in range: ' + h);
    }
    ok('server movement + bot combat for 20 s without errors (' + shots + ' shots)');
  }

  console.log('\nAll combat tests passed (' + passed + ' groups).');
})();

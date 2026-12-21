# Simulation physics — solids, liquids, gases (`js/sim.js`)

`js/sim.js` is BloxIt’s unified simulation module (`BF.Sim`), loaded after
`js/physics.js`. It is DOM-free (runs in Node tests and in the browser).

Units follow the engine: studs, seconds, default gravity **60 studs/s²**.
Densities are water-relative (water = 1000): wood 600 floats, stone 2400
sinks, ice 917 barely floats.

## 1. Cellular grid (liquids, gases, fire, heat)

A 3D grid of 1-stud cells. Types (`Sim.Cell`): `Empty, Solid, Wood,
Water, Lava, Gas, Fire, Ice, Sand`.

```js
var grid = Sim.createGrid(w, h, d, { origin: {x,y,z}, wind: {x,y,z}, random: fn });
grid.set(x, y, z, Sim.Cell.Water);
grid.fillBox(x0,y0,z0, x1,y1,z1, Sim.Cell.Sand);
grid.fillBox(..., { hollow: true });          // tank shell
grid.step(1/60);                              // one cellular tick
grid.count(Sim.Cell.Water);
grid.sampleAt(worldPos);                      // {type,name,density,temp,liquid...}
grid.topSolidAt(worldX, worldZ, fromY);       // ground height lookup
grid.serialize();  Sim.deserializeGrid(data); // 'bloxit-grid-1' format
```

Behaviour (each `step` at a fixed rate, e.g. 60 Hz):

- **Liquids** fall, flow diagonally, then level sideways (dispersion:
  water 6 cells/step, lava 3). Moving into gas swaps (bubbles rise).
- **Powders (sand)** fall and pile, sink through liquids by swapping.
- **Gases** rise, diffuse sideways, drift with `wind`, and dissipate
  after their lifetime. Gas under water bubbles up.
- **Fire** needs fuel + heat: flames heat neighbouring wood until it
  ignites (ignition ≈ 520 °C), burn for a while, then become smoke/gas.
  Touching water turns fire to steam.
- **Reactions:** lava + water → stone + steam; water ≥ 100 °C → steam;
  water ≤ 0 °C → ice; ice ≥ ~3 °C → water.
- **Heat conducts** between neighbouring cells every tick, which is how
  fire, lava and freezing fronts spread.

## 2. Rigid bodies (solids)

```js
var world = Sim.createWorld({ gravity: 60, grid: grid, wind: {x:0,y:0,z:0} });
var ball = world.addBody({ shape:'sphere', radius:1.2, density:90,
                           restitution:0.55, friction:0.3,
                           position:{x:0,y:12,z:0} });
var crate = world.addBody({ shape:'box', size:{x:2,y:2,z:2}, density:420,
                            position:{x:6,y:10,z:12} });
world.addSpring(a, b, { restLength:4, stiffness:60, damping:4 });
world.addDistanceJoint(a, b);
world.onContact = function (a, b, contact) { /* {normal, penetration, point, relativeSpeed} */ };
world.step(1/60);            // substepped internally, grid stepped once
world.advance(frameDt);      // fixed-timestep accumulator for game loops
```

Shapes: `sphere`, `box`, `capsule` (vertical capsule, yaw convention like
`js/physics.js` AABBs). Bodies have mass (from density × volume),
friction, restitution (no bounce below 0.6 stud/s impact — resting
contacts stay calm), angular spin (spheres roll from friction; boxes
pick up yaw spin), fluid drag, and sleeping (slow + grounded → asleep
until woken by a contact, spring, or `world.wake(body)`).

Link a body to a real Part and it stays in sync every step:

```js
var body = world.addBody({ shape:'sphere', radius:1, part: myPart, position:{x:0,y:4,z:0} });
```

An explicit `position` in `addBody` wins over the part’s current spot;
omit it to start exactly where the Part is.

## 3. Buoyancy & swimming

Attach a grid (`world.setGrid(grid)` or the `grid` option): every body
samples the fluid at 6 points. Buoyancy acceleration is Archimedes —
`gravity × (fluidDensity/bodyDensity) × submergedShare` — smoothed and
capped so floaters settle instead of porpoising, with strong fluid drag.
A density-420 crate floats ~42 % submerged in water; a 2400-density rock
sinks to the bottom.

```js
var info = Sim.swimInfo(grid, pos, bodyDensity);
// { accel:{x,y,z}, submerged:0..1, density, temp, swimming, headUnder }
```

## 4. Particles & ropes

```js
var particles = Sim.createParticles({ max: 600 });
particles.emit({ position:{x,y,z}, velocity:{x,y,z}, count:20,
                 spread:4, life:1.2, type:'spark' });   // spark|fire|smoke|steam|splash|debris|magic
particles.step(dt, world);   // or set world.particles and step the world

var rope = Sim.createRope({x:0,y:10,z:0}, {x:8,y:10,z:0}, 8, { pinBoth:false, sag:1 });
rope.step(dt, world);
var cloth = Sim.createCloth(cols, rows, { origin:{x,y,z}, spacing:1 });
```

Particles interact with grid solids/liquids and with bodies, and die of
old age (pooled, never exceeds `max`).

## 5. Demo scene & the Physics Lab template

`Sim.createDemoScene({ origin })` builds a ready tank: stone basin,
west water pool, sand pile, wood stack, gas pocket, and four bodies
(floating crate, sinking rock, beach ball, buoy) — used by the **Physics Lab** template, which visualises the grid on coarse 2-stud
parts while the script runs the sim. In scripts, `Sim` and `Physics`
are sandbox globals (appended after `Enum`):

```js
// inside a creator Script:
var scene = Sim.createDemoScene({ origin: { x: 0, y: 1, z: 0 } });
scene.bodies.crate.part = script.Parent;   // drive a Part with a body
while (true) { scene.world.step(1/60); await wait(1/60); }
```

Tests: `node tests/sim.test.js` (includes an end-to-end run of the
Physics Lab template script through the real scheduler);
The native C++ mirror was dropped in Project Eclipse.

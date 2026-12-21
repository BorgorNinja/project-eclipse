(function (global) {
'use strict';
/*
 * BloxIt unified simulation (js/sim.js) — solid + liquid + gas + particle +
 * verlet physics in one dependency-free, DOM-free module.
 *
 * Layers (all fixed-timestep friendly, all unit-testable in plain Node):
 *   1. Grid    — a 3D cellular grid (empty / stone / wood / water / lava /
 *                gas / fire / ice / sand). Liquids flow & level, powders
 *                pile, gases rise & diffuse & dissipate, fire spreads over
 *                fuel, heat conducts, water<->ice and lava+water reactions
 *                happen. This is the "fluids are made of cells" layer, like
 *                falling-sand games, scaled to BloxIt's blocky world.
 *   2. Bodies  — rigid bodies ('sphere' | 'box' | 'capsule') with mass,
 *                friction, restitution, springs/joints, sleeping, angular
 *                spin (spheres roll, boxes yaw — same yaw-only convention as
 *                js/physics.js AABBs), and optional links to real BloxIt
 *                Parts (body.part is kept in sync every step).
 *   3. Fluids on bodies — a body samples the grid it overlaps: buoyancy
 *                (Archimedes: fluidDensity/bodyDensity x submerged share),
 *                fluid drag, swimmers average several sample points.
 *   4. Particles — a pooled particle system (sparks, spray, smoke puffs)
 *                that interacts with the grid and with bodies.
 *   5. Verlet  — ropes and cloth from distance constraints, pinned ends,
 *                floor/grid collision. Great first soft-body toy.
 *
 * The C++ native mirror was removed in Project Eclipse. Grid serialisation
 * ({format:'bloxit-grid-1'}) is unchanged.
 *
 * Units follow the rest of the engine: studs, seconds, default gravity
 * 60 studs/s^2 (BF.Physics.DEFAULT_GRAVITY). Densities are kg/m^3-like:
 * water 1000, ice 917, wood 600, stone 2400, sand 1600, lava 2600, air 1.2.
 * A body with density < water's floats; denser sinks.
 */
var BF = global.BF || (global.BF = {});

/* Tables are declared before the early return below so a second load of
   this file (browser + test harness) re-uses the same singletons. */
var Cell = {
  Empty: 0, Solid: 1, Wood: 2, Water: 3, Lava: 4,
  Gas: 5, Fire: 6, Ice: 7, Sand: 8
};

var Materials = {};
Materials[Cell.Empty] = { name: 'Empty', density: 0, temp: 20 };
Materials[Cell.Solid] = { name: 'Stone', density: 2400, temp: 20, solid: true };
Materials[Cell.Wood] = { name: 'Wood', density: 600, temp: 20, solid: true, flammable: true, fuel: 240, ignition: 520 };
Materials[Cell.Water] = { name: 'Water', density: 1000, temp: 20, liquid: true, dispersion: 6 };
Materials[Cell.Lava] = { name: 'Lava', density: 2600, temp: 1100, liquid: true, dispersion: 3, hot: true };
Materials[Cell.Gas] = { name: 'Gas', density: 1.2, temp: 40, gas: true, life: 360 };
Materials[Cell.Fire] = { name: 'Fire', density: 0.6, temp: 900, gas: true, life: 40, fire: true };
Materials[Cell.Ice] = { name: 'Ice', density: 917, temp: -5, solid: true };
Materials[Cell.Sand] = { name: 'Sand', density: 1600, temp: 20, powder: true };

/* Under the include guard we still want the namespace populated once. */
var Sim = BF.Sim || (BF.Sim = {});
Sim.Cell = Cell;
Sim.Materials = Materials;
Sim.DEFAULT_GRAVITY = 60;
Sim.WATER_DENSITY = 1000;

function isNum(v) { return typeof v === 'number' && isFinite(v); }
function num(v, d) { return isNum(v) ? v : d; }
function clamp(v, lo, hi) { return v < lo ? lo : (v > hi ? hi : v); }
function v3(x, y, z) { return { x: num(x, 0), y: num(y, 0), z: num(z, 0) }; }
function cloneV(v, dflt) {
  if (v && isNum(v.x) && isNum(v.y) && isNum(v.z)) return v3(v.x, v.y, v.z);
  return dflt ? cloneV(dflt) : v3(0, 0, 0);
}
function lenV(v) { return Math.sqrt(v.x * v.x + v.y * v.y + v.z * v.z); }
function crossV(a, b) { return v3(a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x); }

/* ===================================================================== */
/* 1. Cellular grid: liquids, gases, powders, fire, heat                 */
/* ===================================================================== */

function Grid(w, h, d, opts) {
  opts = opts || {};
  this.w = Math.max(1, w | 0); this.h = Math.max(1, h | 0); this.d = Math.max(1, d | 0);
  this.cellSize = isNum(opts.cellSize) && opts.cellSize > 0 ? opts.cellSize : 1;
  // World position of grid cell (0,0,0)'s min corner. Bodies/particles are
  // in world (stud) coordinates; the grid converts via this origin.
  this.origin = cloneV(opts.origin, v3(0, 0, 0));
  this.random = typeof opts.random === 'function' ? opts.random : Math.random;
  this.wind = cloneV(opts.wind, v3(0, 0, 0)); // cells/second-ish drift for gas
  this.ambientTemp = isNum(opts.ambientTemp) ? opts.ambientTemp : 20;
  var n = this.w * this.h * this.d;
  this.type = new Uint8Array(n);
  this.temp = new Float32Array(n).fill(this.ambientTemp);
  this.life = new Float32Array(n);      // fire/gas lifetime, fuel, ...
  this.frame = new Uint32Array(n);      // "already moved this step" stamps
  this.stepCount = 0;
}
Grid.prototype.idx = function (x, y, z) { return x + this.w * (y + this.h * z); };
Grid.prototype.inBounds = function (x, y, z) {
  return x >= 0 && y >= 0 && z >= 0 && x < this.w && y < this.h && z < this.d;
};
Grid.prototype.getType = function (x, y, z) {
  if (!this.inBounds(x, y, z)) return Cell.Solid; // walls of the world
  return this.type[this.idx(x, y, z)];
};
Grid.prototype.isPassable = function (x, y, z) { // can fluid/powder enter?
  if (!this.inBounds(x, y, z)) return false;
  var t = this.type[this.idx(x, y, z)];
  return t === Cell.Empty || t === Cell.Gas || t === Cell.Fire;
};
Grid.prototype.get = function (x, y, z) {
  if (!this.inBounds(x, y, z)) return { type: Cell.Solid, material: Materials[Cell.Solid], temp: this.ambientTemp, life: 0, x: x, y: y, z: z };
  var i = this.idx(x, y, z), t = this.type[i];
  return { type: t, material: Materials[t], temp: this.temp[i], life: this.life[i], x: x, y: y, z: z };
};
Grid.prototype.set = function (x, y, z, type, opts) {
  if (!this.inBounds(x, y, z)) return false;
  opts = opts || {};
  var i = this.idx(x, y, z), m = Materials[type] || Materials[Cell.Empty];
  this.type[i] = type;
  this.temp[i] = isNum(opts.temp) ? opts.temp : (type === Cell.Empty ? this.ambientTemp : m.temp);
  this.life[i] = isNum(opts.life) ? opts.life : num(m.life, 0);
  this.frame[i] = this.stepCount;
  return true;
};
Grid.prototype.clear = function (x, y, z) { return this.set(x, y, z, Cell.Empty); };
/* Fill an inclusive cell box. opts: {temp, life, hollow} — hollow fills
   only the shell (walls of a tank). Returns cells written. */
Grid.prototype.fillBox = function (x0, y0, z0, x1, y1, z1, type, opts) {
  opts = opts || {};
  var written = 0;
  for (var z = Math.min(z0, z1); z <= Math.max(z0, z1); z++)
    for (var y = Math.min(y0, y1); y <= Math.max(y0, y1); y++)
      for (var x = Math.min(x0, x1); x <= Math.max(x0, x1); x++) {
        if (opts.hollow) {
          var shell = x === Math.min(x0, x1) || x === Math.max(x0, x1) ||
                      y === Math.min(y0, y1) || y === Math.max(y0, y1) ||
                      z === Math.min(z0, z1) || z === Math.max(z0, z1);
          if (!shell) continue;
        }
        if (this.set(x, y, z, type, opts)) written++;
      }
  return written;
};
/* World<->cell helpers (cell centres are at origin + (i+0.5)*cellSize). */
Grid.prototype.worldToCell = function (p) {
  var cs = this.cellSize;
  return {
    x: Math.floor((p.x - this.origin.x) / cs),
    y: Math.floor((p.y - this.origin.y) / cs),
    z: Math.floor((p.z - this.origin.z) / cs)
  };
};
Grid.prototype.cellToWorld = function (x, y, z) {
  var cs = this.cellSize;
  return v3(this.origin.x + (x + 0.5) * cs, this.origin.y + (y + 0.5) * cs, this.origin.z + (z + 0.5) * cs);
};
/* Fluid sample at a world point: {type,name,density,temp,cell,material}. */
Grid.prototype.sampleAt = function (p) {
  var c = this.worldToCell(p);
  var cell = this.get(c.x, c.y, c.z);
  return {
    type: cell.type, name: cell.material.name, material: cell.material,
    density: cell.material.density, temp: cell.temp, liquid: !!cell.material.liquid,
    gas: !!cell.material.gas, solid: !!cell.material.solid, cell: c, life: cell.life
  };
};
/* Highest solid top (in world Y) in a column, scanning down from fromY
   (world). Returns null when the column has no solid at/below fromY. */
Grid.prototype.topSolidAt = function (wx, wz, fromWorldY) {
  var cs = this.cellSize;
  var cx = Math.floor((wx - this.origin.x) / cs);
  var cz = Math.floor((wz - this.origin.z) / cs);
  if (cx < 0 || cz < 0 || cx >= this.w || cz >= this.d) return null;
  var topCell = Math.floor((fromWorldY - this.origin.y) / cs);
  if (topCell >= this.h) topCell = this.h - 1;
  for (var y = topCell; y >= 0; y--) {
    var t = this.type[this.idx(cx, y, cz)];
    if (t === Cell.Solid || t === Cell.Wood || t === Cell.Ice) {
      return this.origin.y + (y + 1) * cs;
    }
  }
  return null;
};
Grid.prototype.count = function (type) {
  var n = 0;
  for (var i = 0; i < this.type.length; i++) if (this.type[i] === type) n++;
  return n;
};
Grid.prototype.counts = function () {
  var out = {};
  for (var i = 0; i < this.type.length; i++) {
    var t = this.type[i];
    if (t !== Cell.Empty) out[Materials[t].name] = (out[Materials[t].name] || 0) + 1;
  }
  return out;
};
Grid.prototype.serialize = function () {
  var temps = new Array(this.temp.length);
  for (var i = 0; i < this.temp.length; i++) temps[i] = Math.round(this.temp[i] * 10) / 10;
  return {
    format: 'bloxit-grid-1', w: this.w, h: this.h, d: this.d, cellSize: this.cellSize,
    origin: cloneV(this.origin), ambientTemp: this.ambientTemp,
    types: Array.prototype.slice.call(this.type), temps: temps
  };
};
Grid.fromData = function (data) {
  if (!data || data.format !== 'bloxit-grid-1') return null;
  var g = new Grid(data.w, data.h, data.d, { cellSize: data.cellSize, origin: data.origin, ambientTemp: data.ambientTemp });
  var n = Math.min(g.type.length, (data.types || []).length);
  for (var i = 0; i < n; i++) {
    g.type[i] = data.types[i] || 0;
    g.temp[i] = data.temps && isNum(data.temps[i]) ? data.temps[i] : g.ambientTemp;
    var m = Materials[g.type[i]];
    g.life[i] = m && isNum(m.life) ? m.life : 0;
  }
  return g;
};
Sim.Grid = Grid;
Sim.deserializeGrid = function (data) { return Grid.fromData(data); };
Sim.createGrid = function (w, h, d, opts) { return new Grid(w, h, d, opts); };

/* Move cell contents from a to b (marks both so nothing moves twice a
   frame — the classic falling-sand stamp trick). */
function gridMove(g, ax, ay, az, bx, by, bz) {
  var ai = g.idx(ax, ay, az), bi = g.idx(bx, by, bz);
  g.type[bi] = g.type[ai]; g.temp[bi] = g.temp[ai]; g.life[bi] = g.life[ai];
  g.type[ai] = Cell.Empty; g.temp[ai] = g.ambientTemp; g.life[ai] = 0;
  g.frame[ai] = g.frame[bi] = g.stepCount;
}
/* Move into a gas cell by swapping instead: the gas bubbles to the source
   cell rather than being destroyed (mass conservation for liquids,
   powders and gas-into-gas diffusion). */
function gridMoveOrSwap(g, ax, ay, az, bx, by, bz) {
  var dt = g.type[g.idx(bx, by, bz)];
  if (dt === Cell.Gas) gridSwap(g, ax, ay, az, bx, by, bz);
  else gridMove(g, ax, ay, az, bx, by, bz);
}
function gridSwap(g, ax, ay, az, bx, by, bz) {
  var ai = g.idx(ax, ay, az), bi = g.idx(bx, by, bz);
  var t = g.type[ai]; g.type[ai] = g.type[bi]; g.type[bi] = t;
  t = g.temp[ai]; g.temp[ai] = g.temp[bi]; g.temp[bi] = t;
  t = g.life[ai]; g.life[ai] = g.life[bi]; g.life[bi] = t;
  g.frame[ai] = g.frame[bi] = g.stepCount;
}
var SIDE_DIRS = [[1, 0], [-1, 0], [0, 1], [0, -1]]; // x,z pairs
function randSide(g) { return SIDE_DIRS[(g.random() * 4) | 0]; }

/* One cellular step. dt is accepted for API symmetry (the grid is a
   per-step automaton; call at a fixed rate, e.g. every 1/60s simulation
   tick — faster = faster flow). Returns per-type counts snapshot. */
Grid.prototype.step = function (dt) {
  this.stepCount++;
  var g = this, W = g.w, H = g.h, D = g.d, R = g.random;
  var x, y, z, i, t;

  /* --- heat conduction (in place; small factor keeps it stable) --- */
  for (z = 0; z < D; z++) for (y = 0; y < H; y++) for (x = 0; x < W; x++) {
    i = g.idx(x, y, z); t = g.type[i];
    if (t === Cell.Empty) continue;
    var sum = 0, cnt = 0;
    if (x > 0) { sum += g.temp[g.idx(x - 1, y, z)]; cnt++; }
    if (x < W - 1) { sum += g.temp[g.idx(x + 1, y, z)]; cnt++; }
    if (y > 0) { sum += g.temp[g.idx(x, y - 1, z)]; cnt++; }
    if (y < H - 1) { sum += g.temp[g.idx(x, y + 1, z)]; cnt++; }
    if (z > 0) { sum += g.temp[g.idx(x, y, z - 1)]; cnt++; }
    if (z < D - 1) { sum += g.temp[g.idx(x, y, z + 1)]; cnt++; }
    if (cnt) g.temp[i] += (sum / cnt - g.temp[i]) * 0.06;
  }

  /* --- reactions & lifetimes ---------------------------------------- */
  var dirs = [[1, 0, 0], [-1, 0, 0], [0, 1, 0], [0, -1, 0], [0, 0, 1], [0, 0, -1]];
  for (z = 0; z < D; z++) for (y = 0; y < H; y++) for (x = 0; x < W; x++) {
    i = g.idx(x, y, z); t = g.type[i];
    if (t === Cell.Empty || t === Cell.Solid || t === Cell.Sand) continue;
    var temp = g.temp[i];
    if (t === Cell.Water) {
      if (temp <= 0) g.set(x, y, z, Cell.Ice);
      else if (temp >= 100 && R() < 0.25) g.set(x, y, z, Cell.Gas, { temp: 110, life: 260 });
      continue;
    }
    if (t === Cell.Ice) { if (temp > 3 && R() < 0.3) g.set(x, y, z, Cell.Water, { temp: 1 }); continue; }
    if (t === Cell.Wood) {
      if (temp >= Materials[Cell.Wood].ignition) g.set(x, y, z, Cell.Fire, { temp: 900, life: Materials[Cell.Wood].fuel });
      continue;
    }
    if (t === Cell.Gas) {
      g.life[i] -= 1;
      if (temp > g.ambientTemp) g.temp[i] += (g.ambientTemp - temp) * 0.08;
      if (g.life[i] <= 0) g.set(x, y, z, Cell.Empty);
      continue;
    }
    if (t === Cell.Fire) {
      g.life[i] -= 1;
      var extinguished = false;
      for (var di = 0; di < 6; di++) {
        var nx = x + dirs[di][0], ny = y + dirs[di][1], nz = z + dirs[di][2];
        if (!g.inBounds(nx, ny, nz)) continue;
        var nt = g.type[g.idx(nx, ny, nz)], ni = g.idx(nx, ny, nz);
        if (nt === Cell.Wood) {
          g.temp[ni] += 170; // heat soak: wood next to flame catches fast
          if (g.temp[ni] >= Materials[Cell.Wood].ignition) g.set(nx, ny, nz, Cell.Fire, { temp: 900, life: Materials[Cell.Wood].fuel });
        } else if (nt === Cell.Water) {
          g.set(x, y, z, Cell.Gas, { temp: 120, life: 300 }); extinguished = true; break;
        }
      }
      if (extinguished) continue;
      if (g.life[i] <= 0) g.set(x, y, z, R() < 0.45 ? Cell.Gas : Cell.Empty, { temp: 90, life: 240 });
      continue;
    }
    if (t === Cell.Lava) {
      for (var dj = 0; dj < 6; dj++) {
        var mx = x + dirs[dj][0], my = y + dirs[dj][1], mz = z + dirs[dj][2];
        if (!g.inBounds(mx, my, mz)) continue;
        var mt = g.type[g.idx(mx, my, mz)];
        if (mt === Cell.Water) {
          // lava + water -> stone skin + steam puff
          g.set(x, y, z, Cell.Solid);
          g.set(mx, my, mz, Cell.Gas, { temp: 130, life: 320 });
          t = Cell.Solid;
          break;
        } else if (mt === Cell.Wood && R() < 0.12) {
          var wi = g.idx(mx, my, mz); g.temp[wi] = Math.max(g.temp[wi], 800);
        }
      }
      continue;
    }
  }

  /* --- movement pass 1: liquids + powders, bottom-up ---------------- */
  for (z = 0; z < D; z++) for (y = H - 1; y >= 0; y--) for (x = 0; x < W; x++) {
    i = g.idx(x, y, z); t = g.type[i];
    if (g.frame[i] === g.stepCount) continue;
    var mat = Materials[t];
    if (mat.liquid) {
      // straight down (swap with gas bubbles it upward)
      if (y > 0) {
        var bt = g.type[g.idx(x, y - 1, z)];
        if (bt === Cell.Empty || bt === Cell.Fire) { gridMove(g, x, y, z, x, y - 1, z); continue; }
        if (bt === Cell.Gas) { gridSwap(g, x, y, z, x, y - 1, z); continue; }
      }
      // diagonal down (random side first)
      var side = randSide(g), moved = false;
      for (var sTry = 0; sTry < 2 && !moved; sTry++) {
        var sx = side[0], sz = side[1];
        if (sTry === 1) { sx = -sx; sz = -sz; }
        if (y > 0 && g.isPassable(x + sx, y, z + sz) && g.isPassable(x + sx, y - 1, z + sz) &&
            g.inBounds(x + sx, y, z + sz)) {
          gridMoveOrSwap(g, x, y, z, x + sx, y - 1, z + sz); moved = true;
        }
      }
      if (moved) continue;
      // sideways dispersion: pools level out (pressure, falling-sand style).
      // Scan up to `dispersion` cells; land only where supported from below
      // or at the far end of the run, so water spreads instead of leaking
      // through thin air visually.
      var disp = mat.dispersion || 4;
      var dir = randSide(g);
      if (g.wind.x > 0.3 && dir[0] === 0) dir = [1, 0];
      else if (g.wind.x < -0.3 && dir[0] === 0) dir = [-1, 0];
      var run = 0, cx = x, cz = z;
      while (run < disp) {
        var tx = cx + dir[0], tz = cz + dir[1];
        if (!g.inBounds(tx, y, tz) || !g.isPassable(tx, y, tz)) break;
        cx = tx; cz = tz; run++;
        var belowT = y > 0 ? g.type[g.idx(cx, y - 1, cz)] : Cell.Solid;
        var belowM = Materials[belowT];
        if (belowT !== Cell.Empty && belowT !== Cell.Gas && belowT !== Cell.Fire) break;
        if (y === 0) break;
        run = run; // keep scanning toward a supported landing
        continue;
      }
      if (run > 0 && (cx !== x || cz !== z)) {
        var landBelow = y > 0 ? g.type[g.idx(cx, y - 1, cz)] : Cell.Solid;
        if (landBelow !== Cell.Empty && landBelow !== Cell.Gas && landBelow !== Cell.Fire) {
          gridMoveOrSwap(g, x, y, z, cx, y, cz);
          continue;
        }
        // Even unsupported far cells may be taken one step if the cell we
        // would vacate stays "plugged" by neighbours — simpler: move 1.
        if (g.isPassable(x + dir[0], y, z + dir[1])) gridMoveOrSwap(g, x, y, z, x + dir[0], y, z + dir[1]);
      }
      continue;
    }
    if (mat.powder) {
      if (y > 0) {
        var pt = g.type[g.idx(x, y - 1, z)];
        if (pt === Cell.Empty || pt === Cell.Fire) { gridMove(g, x, y, z, x, y - 1, z); continue; }
        if (pt === Cell.Water || pt === Cell.Lava || pt === Cell.Gas) { gridSwap(g, x, y, z, x, y - 1, z); continue; }
      }
      var pSide = randSide(g);
      for (var pTry = 0; pTry < 2; pTry++) {
        var px = pSide[0], pz = pSide[1];
        if (pTry === 1) { px = -px; pz = -pz; }
        if (y > 0 && g.inBounds(x + px, y, z + pz)) {
          var dBelow = g.type[g.idx(x + px, y - 1, z + pz)];
          var dHere = g.type[g.idx(x + px, y, z + pz)];
          if (dBelow === Cell.Empty || dBelow === Cell.Water || dBelow === Cell.Lava || dBelow === Cell.Gas) {
            if (dHere === Cell.Empty || dHere === Cell.Gas || dHere === Cell.Fire || dHere === Cell.Water || dHere === Cell.Lava) {
              if (dHere === Cell.Water || dHere === Cell.Lava) gridSwap(g, x, y, z, x + px, y - 1, z + pz);
              else gridMoveOrSwap(g, x, y, z, x + px, y - 1, z + pz);
              break;
            }
          }
        }
      }
      continue;
    }
  }

  /* --- movement pass 2: gases + fire, top-down ---------------------- */
  for (z = 0; z < D; z++) for (y = 0; y < H; y++) for (x = 0; x < W; x++) {
    i = g.idx(x, y, z); t = g.type[i];
    if (g.frame[i] === g.stepCount) continue;
    var mat2 = Materials[t];
    if (!mat2.gas) continue;
    var isFire = t === Cell.Fire;
    if (isFire) {
      // Flames anchor to their fuel (they spread by ignition in the
      // reaction pass, not by wandering). Occasionally a flame tip
      // flickers one cell upward; rarely an ember drifts sideways.
      if (y < H - 1 && g.type[g.idx(x, y + 1, z)] === Cell.Empty && R() < 0.06) {
        var ti = g.idx(x, y + 1, z);
        g.type[ti] = Cell.Fire; g.temp[ti] = 750; g.life[ti] = g.life[i] * 0.55; g.frame[ti] = g.stepCount;
      } else if (R() < 0.02) {
        var fSide = randSide(g);
        if (g.inBounds(x + fSide[0], y, z + fSide[1]) && g.type[g.idx(x + fSide[0], y, z + fSide[1])] === Cell.Empty) {
          var ei = g.idx(x + fSide[0], y, z + fSide[1]);
          g.type[ei] = Cell.Fire; g.temp[ei] = 700; g.life[ei] = g.life[i] * 0.5; g.frame[ei] = g.stepCount;
        }
      }
      continue;
    }
    // wind advection: sideways drift with the wind (probability ~ strength)
    if (g.wind.x !== 0 || g.wind.z !== 0) {
      var wx = g.wind.x > 0 ? 1 : (g.wind.x < 0 ? -1 : 0);
      var wz = g.wind.z > 0 ? 1 : (g.wind.z < 0 ? -1 : 0);
      if ((wx === 0 || wz === 0) && R() < Math.abs(wx ? g.wind.x : g.wind.z) * 0.7 &&
          g.inBounds(x + wx, y, z + wz) && g.isPassable(x + wx, y, z + wz)) {
        gridMoveOrSwap(g, x, y, z, x + wx, y, z + wz); continue;
      }
    }
    // rise
    if (y < H - 1) {
      var at = g.type[g.idx(x, y + 1, z)];
      if (!isFire && at === Cell.Empty) { gridMove(g, x, y, z, x, y + 1, z); continue; }
      if (isFire && at === Cell.Empty && R() < 0.18) { gridMove(g, x, y, z, x, y + 1, z); continue; }
      if (!isFire && at === Cell.Water) { gridSwap(g, x, y, z, x, y + 1, z); continue; } // bubbles up
    }
    // diagonal rise
    var gSide = randSide(g), gMoved = false;
    if (y < H - 1) {
      for (var gTry = 0; gTry < 2 && !gMoved; gTry++) {
        var gx = gSide[0], gz = gSide[1];
        if (gTry === 1) { gx = -gx; gz = -gz; }
        if (g.inBounds(x + gx, y, z + gz) && g.isPassable(x + gx, y, z + gz) &&
            g.inBounds(x + gx, y + 1, z + gz) && g.type[g.idx(x + gx, y + 1, z + gz)] === Cell.Empty) {
          gridMoveOrSwap(g, x, y, z, x + gx, y + 1, z + gz); gMoved = true;
        }
      }
      if (gMoved) continue;
    }
    // sideways diffusion
    var dSide = randSide(g);
    if (g.inBounds(x + dSide[0], y, z + dSide[1]) && g.isPassable(x + dSide[0], y, z + dSide[1])) {
      if (!isFire || R() < 0.12) gridMoveOrSwap(g, x, y, z, x + dSide[0], y, z + dSide[1]);
    }
  }
  return g.counts();
};

/* ===================================================================== */
/* 2+3. Rigid bodies, springs, buoyancy, body<->part sync                */
/* ===================================================================== */

var _nextBodyId = 1;

function bodySize(body) {
  if (body.shape === 'sphere') { var r = body.radius; return v3(r * 2, r * 2, r * 2); }
  if (body.shape === 'capsule') { var rr = body.radius; return v3(rr * 2, body.length + rr * 2, rr * 2); }
  return cloneV(body.size, v3(2, 2, 2));
}
function bodyVolume(body) {
  var s = bodySize(body);
  if (body.shape === 'sphere') return 4 / 3 * Math.PI * body.radius * body.radius * body.radius;
  if (body.shape === 'capsule') {
    return Math.PI * body.radius * body.radius * body.length +
           4 / 3 * Math.PI * body.radius * body.radius * body.radius;
  }
  return s.x * s.y * s.z;
}
function bodyAABB(body) {
  var s = bodySize(body), p = body.position;
  var yaw = body.yaw || 0, c = Math.cos(yaw), sn = Math.sin(yaw);
  var hx = s.x / 2, hy = s.y / 2, hz = s.z / 2;
  var ex = Math.abs(hx * c) + Math.abs(hz * sn);
  var ez = Math.abs(hx * sn) + Math.abs(hz * c);
  return {
    min: v3(p.x - ex, p.y - hy, p.z - ez), max: v3(p.x + ex, p.y + hy, p.z + ez),
    size: v3(ex * 2, s.y, ez * 2), center: cloneV(p)
  };
}
function partPositionRef(part) {
  if (!part) return null;
  try { var p = part.Position; if (p && isNum(p.x) && isNum(p.y) && isNum(p.z)) return p; } catch (e) {}
  try {
    var cf = part.CFrame;
    if (cf && cf.position && isNum(cf.position.x)) return cf.position;
  } catch (e2) {}
  return null;
}
function syncBodyToPart(body) {
  var part = body.part;
  if (!part) return;
  var p = partPositionRef(part);
  if (p) { p.x = body.position.x; p.y = body.position.y; p.z = body.position.z; }
  else { try { part.Position = v3(body.position.x, body.position.y, body.position.z); p = part.Position; } catch (e) {} }
  try {
    var cf = part.CFrame;
    if (cf && cf.position && cf.position !== p) { cf.position.x = body.position.x; cf.position.y = body.position.y; cf.position.z = body.position.z; }
    if (cf && isNum(cf.yaw)) cf.yaw = body.yaw || 0;
  } catch (e2) {}
}
function syncPartToBody(body) {
  var p = partPositionRef(body.part);
  if (p) { body.position.x = p.x; body.position.y = p.y; body.position.z = p.z; }
}

function createWorld(opts) {
  opts = opts || {};
  var world = {
    gravity: isNum(opts.gravity) ? opts.gravity : Sim.DEFAULT_GRAVITY,
    wind: cloneV(opts.wind, v3(0, 0, 0)),
    grid: opts.grid || null,
    bodies: [], springs: [], ropes: [], particles: null,
    time: 0, stepCount: 0,
    onContact: typeof opts.onContact === 'function' ? opts.onContact : null,
    fixedStep: isNum(opts.fixedStep) && opts.fixedStep > 0 ? opts.fixedStep : 1 / 60,
    _acc: 0, _contacts: []
  };
  if (world.grid) world.grid.wind = cloneV(world.wind, world.grid.wind);

  world.addBody = function (o) {
    o = o || {};
    var shape = o.shape === 'sphere' || o.shape === 'capsule' ? o.shape : 'box';
    var size = cloneV(o.size, v3(2, 2, 2));
    var radius = isNum(o.radius) ? o.radius : (isNum(o.size && o.size.x) ? o.size.x : 1);
    if (shape === 'sphere' && !isNum(o.radius) && o.size) radius = Math.max(size.x, size.y, size.z) / 2;
    if (shape === 'capsule' && !isNum(o.radius)) radius = Math.max(size.x, size.z) / 2;
    if (shape !== 'box' && !(radius > 0)) radius = 1;
    var body = {
      id: _nextBodyId++, name: o.name || (shape === 'sphere' ? 'Ball' : 'Body'),
      shape: shape, radius: radius,
      length: shape === 'capsule' ? Math.max(0, (isNum(o.length) ? o.length : Math.max(0, size.y - radius * 2))) : 0,
      size: size,
      position: cloneV(o.position || o.pos, v3(0, 5, 0)),
      prevPosition: v3(0, 0, 0),
      velocity: cloneV(o.velocity, v3(0, 0, 0)),
      angularVelocity: cloneV(o.angularVelocity, v3(0, 0, 0)),
      yaw: num(o.yaw, 0), yawVelocity: num(o.yawVelocity, 0),
      anchored: !!o.anchored,
      friction: clamp(num(o.friction, 0.4), 0, 1),
      restitution: clamp(num(o.restitution, 0.2), 0, 1),
      linearDamping: Math.max(0, num(o.linearDamping, 0.01)),
      angularDamping: Math.max(0, num(o.angularDamping, 0.4)),
      buoyancyScale: isNum(o.buoyancyScale) ? o.buoyancyScale : 1,
      fluidDrag: isNum(o.fluidDrag) ? o.fluidDrag : 4.5,
      collideGrid: o.collideGrid !== false,
      affectByWind: !!o.affectByWind,
      part: o.part || null,
      grounded: false, sleeping: !!o.anchored, _sleepTimer: 0,
      _fluid: null, _force: v3(0, 0, 0), _torqueY: 0,
      onContact: typeof o.onContact === 'function' ? o.onContact : null,
      userData: o.userData || null
    };
    body.volume = bodyVolume(body);
    body.density = isNum(o.density) ? o.density :
      (isNum(o.mass) && body.volume > 0 ? o.mass / body.volume : 1000);
    body.mass = isNum(o.mass) ? o.mass : body.density * body.volume;
    body.invMass = body.anchored || !(body.mass > 0) ? 0 : 1 / body.mass;
    body.density = body.mass > 0 && body.volume > 0 ? body.mass / body.volume : body.density;
    body.prevPosition = cloneV(body.position);
    // An explicit position wins over the part's current one (the part is
    // driven BY the body); only adopt the part's position when the caller
    // gave none.
    if (body.part && !o.position && !o.pos) syncPartToBody(body);
    if (body.part) syncBodyToPart(body);
    world.bodies.push(body);
    return body;
  };
  world.removeBody = function (body) {
    var i = world.bodies.indexOf(body);
    if (i >= 0) world.bodies.splice(i, 1);
    world.springs = world.springs.filter(function (s) { return s.a !== body && s.b !== body; });
    return i >= 0;
  };
  world.getBody = function (id) {
    for (var i = 0; i < world.bodies.length; i++) if (world.bodies[i].id === id) return world.bodies[i];
    return null;
  };
  world.wake = function (body) { if (body) { body.sleeping = false; body._sleepTimer = 0; } };
  world.wakeAll = function () { for (var i = 0; i < world.bodies.length; i++) world.wake(world.bodies[i]); };
  /* Spring (or rubber-band joint): pulls a and b toward restLength. */
  world.addSpring = function (a, b, o) {
    o = o || {};
    var s = {
      a: a, b: b, restLength: isNum(o.restLength) ? o.restLength : isNum(o.rest) ? o.rest : 4,
      stiffness: isNum(o.stiffness) ? o.stiffness : 60,
      damping: isNum(o.damping) ? o.damping : 4,
      broken: false
    };
    world.springs.push(s);
    world.wake(a); world.wake(b);
    return s;
  };
  world.addDistanceJoint = function (a, b, o) {
    o = o || {};
    var dist = Math.sqrt(
      Math.pow(a.position.x - b.position.x, 2) +
      Math.pow(a.position.y - b.position.y, 2) +
      Math.pow(a.position.z - b.position.z, 2));
    return world.addSpring(a, b, {
      restLength: isNum(o.restLength) ? o.restLength : dist,
      stiffness: isNum(o.stiffness) ? o.stiffness : 4000,
      damping: isNum(o.damping) ? o.damping : 40
    });
  };
  world.addRope = function (rope) { world.ropes.push(rope); return rope; };

  /* Sample fluid around a body: centre + bottom-centre + 4 bottom-ish
     points. Returns {submerged 0..1, density (avg fluid), temp, any}. */
  function sampleFluid(body) {
    var g = world.grid;
    if (!g) return null;
    var s = bodySize(body), p = body.position;
    var pts = [
      p,
      v3(p.x, p.y - s.y / 2 + 0.25, p.z),
      v3(p.x - s.x / 4, p.y - s.y / 4, p.z - s.z / 4),
      v3(p.x + s.x / 4, p.y - s.y / 4, p.z + s.z / 4),
      v3(p.x + s.x / 4, p.y - s.y / 4, p.z - s.z / 4),
      v3(p.x - s.x / 4, p.y - s.y / 4, p.z + s.z / 4)
    ];
    var dens = 0, tempSum = 0, wet = 0, liquidWet = 0;
    for (var i = 0; i < pts.length; i++) {
      var sm = g.sampleAt(pts[i]);
      if (sm.liquid) { wet++; liquidWet++; dens += sm.density; tempSum += sm.temp; }
      else if (sm.gas && sm.density > 0) { dens += sm.density * 0.02; }
    }
    var submerged = liquidWet / pts.length;
    return {
      submerged: submerged,
      density: liquidWet ? dens / Math.max(1, liquidWet) : 0,
      temp: liquidWet ? tempSum / Math.max(1, liquidWet) : g.ambientTemp,
      any: wet > 0
    };
  }
  world.sampleFluid = sampleFluid;

  function resolvePair(a, b, contact) {
    var invSum = a.invMass + b.invMass;
    if (!(invSum > 0)) return;
    var n = contact.normal, pen = contact.penetration, point = contact.point;
    // positional correction (slop keeps resting stacks calm)
    var corr = Math.max(0, pen - 0.01) / invSum;
    a.position.x -= n.x * corr * a.invMass; a.position.y -= n.y * corr * a.invMass; a.position.z -= n.z * corr * a.invMass;
    b.position.x += n.x * corr * b.invMass; b.position.y += n.y * corr * b.invMass; b.position.z += n.z * corr * b.invMass;
    var rvx = b.velocity.x - a.velocity.x, rvy = b.velocity.y - a.velocity.y, rvz = b.velocity.z - a.velocity.z;
    var vn = rvx * n.x + rvy * n.y + rvz * n.z;
    if (vn >= 0) return;
    var e = Math.max(a.restitution, b.restitution);
    if (-vn < 0.6) e = 0; // resting contacts don't bounce
    var j = -(1 + e) * vn / invSum;
    // apply normal impulse (with simple angular kick for spheres/yaw)
    b.velocity.x += n.x * j * b.invMass; b.velocity.y += n.y * j * b.invMass; b.velocity.z += n.z * j * b.invMass;
    a.velocity.x -= n.x * j * a.invMass; a.velocity.y -= n.y * j * a.invMass; a.velocity.z -= n.z * j * a.invMass;
    // friction: damp tangential relative velocity, Coulomb-clamped
    var tx = rvx - vn * n.x, ty = rvy - vn * n.y, tz = rvz - vn * n.z;
    var tl = Math.sqrt(tx * tx + ty * ty + tz * tz);
    if (tl > 1e-9) {
      var mu = Math.sqrt(Math.max(0, a.friction * b.friction));
      var jt = Math.min(j * mu, tl / invSum);
      var ux = tx / tl, uy = ty / tl, uz = tz / tl;
      b.velocity.x -= ux * jt * b.invMass; b.velocity.y -= uy * jt * b.invMass; b.velocity.z -= uz * jt * b.invMass;
      a.velocity.x += ux * jt * a.invMass; a.velocity.y += uy * jt * a.invMass; a.velocity.z += uz * jt * a.invMass;
      // spin: torque from friction at the contact point (spheres roll,
      // boxes pick up a little yaw spin). r x Jt.
      applyFrictionTorque(a, point, ux * jt, uy * jt, uz * jt, -1);
      applyFrictionTorque(b, point, ux * jt, uy * jt, uz * jt, 1);
    }
    if (n.y > 0.55) { if (b.invMass > 0) b.grounded = true; }
    if (n.y < -0.55) { if (a.invMass > 0) a.grounded = true; }
    world.wake(a); world.wake(b);
    contact.relativeSpeed = vn;
    contact.impulse = j;
    world._contacts.push({ a: a, b: b, normal: cloneV(n), penetration: pen, point: cloneV(point), relativeSpeed: vn });
    if (typeof a.onContact === 'function') { try { a.onContact(b, contact); } catch (e2) {} }
    if (typeof b.onContact === 'function') { try { b.onContact(a, contact); } catch (e3) {} }
    if (typeof world.onContact === 'function') { try { world.onContact(a, b, contact); } catch (e4) {} }
  }
  function applyFrictionTorque(body, point, jx, jy, jz, sign) {
    if (body.invMass === 0) return;
    var rx = point.x - body.position.x, ry = point.y - body.position.y, rz = point.z - body.position.z;
    var tq = crossV({ x: rx, y: ry, z: rz }, { x: jx * sign, y: jy * sign, z: jz * sign });
    if (body.shape === 'sphere') {
      var inertia = 0.4 * body.mass * body.radius * body.radius;
      if (inertia > 0) {
        body.angularVelocity.x += tq.x / inertia; body.angularVelocity.y += tq.y / inertia; body.angularVelocity.z += tq.z / inertia;
      }
    } else {
      var s = bodySize(body);
      var iy = body.mass * (s.x * s.x + s.z * s.z) / 12;
      if (iy > 0) body.yawVelocity += tq.y / iy;
    }
  }

  /* --- collision narrow phases (returns contact or null) ------------ */
  function contactSphereSphere(a, b) {
    var dx = b.position.x - a.position.x, dy = b.position.y - a.position.y, dz = b.position.z - a.position.z;
    var rr = a.radius + b.radius;
    var d2 = dx * dx + dy * dy + dz * dz;
    if (d2 >= rr * rr) return null;
    var d = Math.sqrt(d2) || 1e-6;
    var n = v3(dx / d, dy / d, dz / d);
    if (d2 < 1e-12) n = v3(0, 1, 0);
    return {
      normal: n, penetration: rr - d,
      point: v3(a.position.x + n.x * (a.radius - (rr - d) / 2), a.position.y + n.y * (a.radius - (rr - d) / 2), a.position.z + n.z * (a.radius - (rr - d) / 2))
    };
  }
  function contactSphereBox(sph, box, flip) {
    // flip=true means `sph` is body b and `box` is body a (normal a->b = box->sph)
    var p = sph.position, abb = bodyAABB(box);
    var cx = clamp(p.x, abb.min.x, abb.max.x), cy = clamp(p.y, abb.min.y, abb.max.y), cz = clamp(p.z, abb.min.z, abb.max.z);
    var dx = p.x - cx, dy = p.y - cy, dz = p.z - cz;
    var d2 = dx * dx + dy * dy + dz * dz;
    if (d2 < 1e-12) {
      // centre inside (or exactly on) the box: push out along the
      // smallest-penetration axis so the sphere escapes cleanly.
      var pens = [
        { axis: 'x', pen: Math.min(p.x - abb.min.x, abb.max.x - p.x), dir: (p.x - abb.center.x) >= 0 ? 1 : -1 },
        { axis: 'y', pen: Math.min(p.y - abb.min.y, abb.max.y - p.y), dir: (p.y - abb.center.y) >= 0 ? 1 : -1 },
        { axis: 'z', pen: Math.min(p.z - abb.min.z, abb.max.z - p.z), dir: (p.z - abb.center.z) >= 0 ? 1 : -1 }
      ];
      pens.sort(function (u, v) { return u.pen - v.pen; });
      var best = pens[0], nrm = v3(0, 0, 0); nrm[best.axis] = best.dir * (flip ? 1 : -1);
      return { normal: nrm, penetration: sph.radius + best.pen, point: cloneV(p) };
    }
    if (d2 >= sph.radius * sph.radius) return null; // truly separated
    var d = Math.sqrt(d2);
    var nBoxToSphere = v3(dx / d, dy / d, dz / d);
    var point = v3(cx, cy, cz);
    if (flip) return { normal: nBoxToSphere, penetration: sph.radius - d, point: point };
    return { normal: v3(-nBoxToSphere.x, -nBoxToSphere.y, -nBoxToSphere.z), penetration: sph.radius - d, point: point };
  }
  function contactBoxBox(a, b) {
    var A = bodyAABB(a), B = bodyAABB(b);
    var dx = B.center.x - A.center.x, dy = B.center.y - A.center.y, dz = B.center.z - A.center.z;
    var px = (A.size.x + B.size.x) / 2 - Math.abs(dx);
    var py = (A.size.y + B.size.y) / 2 - Math.abs(dy);
    var pz = (A.size.z + B.size.z) / 2 - Math.abs(dz);
    if (px <= 0 || py <= 0 || pz <= 0) return null;
    var axis = 'x', pen = px, diff = dx;
    if (py < pen) { axis = 'y'; pen = py; diff = dy; }
    if (pz < pen) { axis = 'z'; pen = pz; diff = dz; }
    var n = v3(0, 0, 0); n[axis] = diff >= 0 ? 1 : -1;
    var point = cloneV(A.center); point[axis] = diff >= 0 ? A.max[axis] : A.min[axis];
    return { normal: n, penetration: pen, point: point };
  }
  function contactCapsuleSphere(cap, sph, flip) {
    // Segment is vertical (yaw only convention): centre +/- halfLength in Y.
    var half = cap.length / 2, p = cap.position;
    var cy = clamp(sph.position.y, p.y - half, p.y + half);
    var dx = sph.position.x - p.x, dy = sph.position.y - cy, dz = sph.position.z - p.z;
    var rr = cap.radius + sph.radius;
    var d2 = dx * dx + dy * dy + dz * dz;
    if (d2 >= rr * rr) return null;
    var d = Math.sqrt(d2) || 1e-6;
    var nCapToSph = v3(dx / d, dy / d, dz / d);
    var point = v3(p.x + nCapToSph.x * cap.radius, cy + nCapToSph.y * cap.radius, p.z + nCapToSph.z * cap.radius);
    if (flip) return { normal: nCapToSph, penetration: rr - d, point: point };
    return { normal: v3(-nCapToSph.x, -nCapToSph.y, -nCapToSph.z), penetration: rr - d, point: point };
  }
  function narrowPhase(a, b) {
    var as = a.shape === 'capsule' ? 'box' : a.shape, bs = b.shape === 'capsule' ? 'box' : b.shape;
    if (a.shape === 'capsule' && b.shape === 'sphere') return contactCapsuleSphere(a, b, true);
    if (b.shape === 'capsule' && a.shape === 'sphere') return contactCapsuleSphere(b, a, false);
    if (as === 'sphere' && bs === 'sphere') return contactSphereSphere(a, b);
    if (as === 'sphere' && bs === 'box') return contactSphereBox(a, b, false);
    if (as === 'box' && bs === 'sphere') return contactSphereBox(b, a, true);
    return contactBoxBox(a, b);
  }

  function stepSub(h) {
    var i, body;
    // springs first (forces), then integrate
    for (i = 0; i < world.bodies.length; i++) {
      body = world.bodies[i];
      body._force = v3(0, 0, 0); body._torqueY = 0; body.grounded = false;
      if (body.part) syncPartToBody(body);
    }
    for (i = 0; i < world.springs.length; i++) {
      var s = world.springs[i];
      if (s.broken || !s.a || !s.b) continue;
      var dx = s.b.position.x - s.a.position.x, dy = s.b.position.y - s.a.position.y, dz = s.b.position.z - s.a.position.z;
      var dist = Math.sqrt(dx * dx + dy * dy + dz * dz) || 1e-6;
      var ux = dx / dist, uy = dy / dist, uz = dz / dist;
      var rvx = s.b.velocity.x - s.a.velocity.x, rvy = s.b.velocity.y - s.a.velocity.y, rvz = s.b.velocity.z - s.a.velocity.z;
      var force = s.stiffness * (dist - s.restLength) + s.damping * (rvx * ux + rvy * uy + rvz * uz);
      s.a._force.x += ux * force; s.a._force.y += uy * force; s.a._force.z += uz * force;
      s.b._force.x -= ux * force; s.b._force.y -= uy * force; s.b._force.z -= uz * force;
      world.wake(s.a); world.wake(s.b);
    }
    for (i = 0; i < world.bodies.length; i++) {
      body = world.bodies[i];
      if (body.invMass === 0 || body.sleeping) { body._fluid = null; continue; }
      // gravity (+ wind on light stuff, on by request)
      body.velocity.y -= world.gravity * h;
      if (body.affectByWind) {
        body.velocity.x += world.wind.x * h * 2;
        body.velocity.z += world.wind.z * h * 2;
      }
      var fl = sampleFluid(body);
      body._fluid = fl;
      if (fl && fl.density > 0 && body.density > 0) {
        // Smooth the submerged fraction (binary cell samples otherwise make
        // floaters porpoise) and cap buoyancy accel at 2.5g.
        if (!isNum(body._fluidSmooth)) body._fluidSmooth = 0;
        body._fluidSmooth += (fl.submerged - body._fluidSmooth) * Math.min(1, 8 * h);
        var sub = body._fluidSmooth;
        var buoy = Math.min(world.gravity * 2.5,
          world.gravity * (fl.density / body.density) * sub * body.buoyancyScale);
        body.velocity.y += buoy * h;
        // fluid drag (strong in liquid, ~% per second)
        var dragK = Math.exp(-body.fluidDrag * Math.max(0.15, sub) * h);
        body.velocity.x *= dragK; body.velocity.z *= dragK;
        body.velocity.y *= Math.exp(-body.fluidDrag * 1.1 * Math.max(0.15, sub) * h);
      }
      // spring forces
      body.velocity.x += body._force.x * body.invMass * h;
      body.velocity.y += body._force.y * body.invMass * h;
      body.velocity.z += body._force.z * body.invMass * h;
      // air damping
      var dk = Math.exp(-body.linearDamping * h);
      body.velocity.x *= dk; body.velocity.y *= dk; body.velocity.z *= dk;
      var adk = Math.exp(-body.angularDamping * h);
      body.angularVelocity.x *= adk; body.angularVelocity.y *= adk; body.angularVelocity.z *= adk;
      body.yawVelocity *= adk;
      // integrate
      body.prevPosition = cloneV(body.position);
      body.position.x += body.velocity.x * h;
      body.position.y += body.velocity.y * h;
      body.position.z += body.velocity.z * h;
      body.yaw += body.yawVelocity * h;
      // grid ground: rest/support on solid cells under the footprint
      if (world.grid && body.collideGrid) resolveGridGround(body);
    }
    // collisions (naive broadphase via AABBs; fine for sim-world body counts)
    var boxes = world.bodies.map(bodyAABB);
    for (i = 0; i < world.bodies.length; i++) {
      for (var j = i + 1; j < world.bodies.length; j++) {
        var A = world.bodies[i], B = world.bodies[j];
        if (A.invMass === 0 && B.invMass === 0) continue;
        var ba = boxes[i], bb = boxes[j];
        if (ba.max.x < bb.min.x || ba.min.x > bb.max.x ||
            ba.max.y < bb.min.y || ba.min.y > bb.max.y ||
            ba.max.z < bb.min.z || ba.min.z > bb.max.z) continue;
        var contact = narrowPhase(A, B);
        if (contact) resolvePair(A, B, contact);
      }
    }
    // sleeping: slow + grounded -> sleep; fast -> wake counter resets
    for (i = 0; i < world.bodies.length; i++) {
      body = world.bodies[i];
      if (body.invMass === 0) continue;
      var sp2 = body.velocity.x * body.velocity.x + body.velocity.y * body.velocity.y + body.velocity.z * body.velocity.z;
      var aSp2 = body.angularVelocity.x * body.angularVelocity.x + body.angularVelocity.y * body.angularVelocity.y + body.angularVelocity.z * body.angularVelocity.z;
      if (body.grounded && sp2 < 0.04 && aSp2 < 0.01 && Math.abs(body.yawVelocity) < 0.01) {
        body._sleepTimer += h;
        if (body._sleepTimer > 0.6) { body.sleeping = true; body.velocity = v3(0, 0, 0); body.angularVelocity = v3(0, 0, 0); body.yawVelocity = 0; }
      } else body._sleepTimer = 0;
    }
    for (i = 0; i < world.ropes.length; i++) world.ropes[i].step(h, world);
    if (world.particles) world.particles.step(h, world);
    for (i = 0; i < world.bodies.length; i++) syncBodyToPart(world.bodies[i]);
  }

  function resolveGridGround(body) {
    var g = world.grid;
    var s = bodySize(body);
    var halfY = s.y / 2;
    var footY = body.position.y - halfY;
    var samples = [
      [body.position.x, body.position.z],
      [body.position.x - s.x / 4, body.position.z - s.z / 4],
      [body.position.x + s.x / 4, body.position.z + s.z / 4],
      [body.position.x + s.x / 4, body.position.z - s.z / 4],
      [body.position.x - s.x / 4, body.position.z + s.z / 4]
    ];
    var bestTop = null;
    for (var i = 0; i < samples.length; i++) {
      var top = g.topSolidAt(samples[i][0], samples[i][1], body.position.y + halfY);
      if (top === null) continue;
      if (top > footY - 0.001 && top < body.position.y + halfY * 0.5) {
        if (bestTop === null || top > bestTop) bestTop = top;
      }
    }
    if (bestTop !== null && footY < bestTop) {
      body.position.y += (bestTop - footY);
      if (body.velocity.y < 0) {
        var impact = -body.velocity.y;
        body.velocity.y = impact > 1.2 ? impact * body.restitution : 0;
        body.grounded = true;
        if (impact > 4) world.wake(body);
      }
    }
  }

  /* Advance by dt with internal substeps (each substep <= fixedStep). */
  world.step = function (dt) {
    dt = isNum(dt) ? dt : 0;
    if (dt < 0) dt = 0; if (dt > 0.25) dt = 0.25;
    if (dt <= 0) return [];
    world._contacts = [];
    var n = Math.max(1, Math.ceil(dt / world.fixedStep));
    var h = dt / n;
    for (var s = 0; s < n; s++) { world.time += h; stepSub(h); }
    world.stepCount++;
    if (world.grid) world.grid.step(1 / 60);
    return world._contacts.slice();
  };
  /* Fixed-timestep accumulator for game loops: feed frame dt, returns
     how many fixed steps ran. */
  world.advance = function (frameDt) {
    frameDt = isNum(frameDt) ? frameDt : 0;
    if (frameDt < 0) frameDt = 0; if (frameDt > 0.25) frameDt = 0.25;
    world._acc += frameDt;
    var steps = 0, guard = 0;
    while (world._acc >= world.fixedStep && guard < 8) {
      world.step(world.fixedStep);
      world._acc -= world.fixedStep; steps++; guard++;
    }
    if (guard >= 8) world._acc = 0; // drop backlog instead of spiralling
    return steps;
  };
  world.contacts = function () { return world._contacts.slice(); };
  world.bodiesInBox = function (center, size) {
    var out = [], s = cloneV(size, v3(1, 1, 1)), c = cloneV(center);
    for (var i = 0; i < world.bodies.length; i++) {
      var bb = bodyAABB(world.bodies[i]);
      if (Math.abs(bb.center.x - c.x) <= (bb.size.x + s.x) / 2 &&
          Math.abs(bb.center.y - c.y) <= (bb.size.y + s.y) / 2 &&
          Math.abs(bb.center.z - c.z) <= (bb.size.z + s.z) / 2) out.push(world.bodies[i]);
    }
    return out;
  };
  world.setGrid = function (grid) {
    world.grid = grid;
    if (grid) grid.wind = cloneV(world.wind, grid.wind);
    return grid;
  };
  return world;
}
Sim.createWorld = createWorld;
Sim.bodyAABB = bodyAABB;
Sim.bodySize = bodySize;
Sim.bodyVolume = bodyVolume;

/* ===================================================================== */
/* 4. Particles (pooled)                                                  */
/* ===================================================================== */

var PARTICLE_COLORS = {
  spark: [255, 180, 60], fire: [255, 110, 40], smoke: [140, 140, 150],
  steam: [220, 230, 240], splash: [90, 170, 255], debris: [150, 120, 90], magic: [190, 120, 255]
};
function createParticles(opts) {
  opts = opts || {};
  var max = Math.max(16, (opts.max || 1000) | 0);
  var list = [];
  var system = { list: list, max: max, time: 0 };
  system.emit = function (o) {
    o = o || {};
    var count = Math.max(1, (isNum(o.count) ? o.count : 1) | 0);
    var pos = o.position || o.pos || v3(0, 0, 0);
    var vel = o.velocity || v3(0, 0, 0);
    var spread = isNum(o.spread) ? o.spread : 2;
    var life = isNum(o.life) ? o.life : 1.2;
    var color = o.color || PARTICLE_COLORS[o.type || 'spark'] || PARTICLE_COLORS.spark;
    var emitted = 0;
    for (var k = 0; k < count; k++) {
      if (list.length >= max) break;
      list.push({
        position: v3(pos.x + (Math.random() - 0.5) * (o.area || 0), pos.y + (Math.random() - 0.5) * (o.area || 0), pos.z + (Math.random() - 0.5) * (o.area || 0)),
        velocity: v3(vel.x + (Math.random() - 0.5) * spread, vel.y + (Math.random() - 0.5) * spread, vel.z + (Math.random() - 0.5) * spread),
        life: life * (0.6 + Math.random() * 0.7), maxLife: life,
        size: isNum(o.size) ? o.size : 0.25,
        color: [color[0], color[1], color[2]],
        gravityFactor: isNum(o.gravityFactor) ? o.gravityFactor : 0.6,
        drag: isNum(o.drag) ? o.drag : 0.4,
        type: o.type || 'spark',
        dead: false
      });
      emitted++;
    }
    return emitted;
  };
  system.burst = function (pos, o) { o = o || {}; o.position = pos; return system.emit(o); };
  system.step = function (dt, world) {
    dt = isNum(dt) && dt > 0 ? Math.min(dt, 0.05) : 0;
    if (dt <= 0) return;
    system.time += dt;
    var g = world && world.grid ? world.grid : ((world && world.sampleAt) ? world : null);
    var gravity = world && isNum(world.gravity) ? world.gravity : Sim.DEFAULT_GRAVITY;
    var wind = world && world.wind ? world.wind : v3(0, 0, 0);
    for (var i = list.length - 1; i >= 0; i--) {
      var p = list[i];
      p.life -= dt;
      if (p.life <= 0) { list[i] = list[list.length - 1]; list.pop(); continue; }
      p.velocity.y -= gravity * p.gravityFactor * dt;
      p.velocity.x += wind.x * dt * 1.5 * (p.type === 'smoke' || p.type === 'steam' ? 1 : 0.2);
      p.velocity.z += wind.z * dt * 1.5 * (p.type === 'smoke' || p.type === 'steam' ? 1 : 0.2);
      var dk = Math.exp(-p.drag * dt);
      p.velocity.x *= dk; p.velocity.y *= dk; p.velocity.z *= dk;
      if (g) {
        var sm = g.sampleAt(p.position);
        if (sm.solid) { p.life = Math.min(p.life, 0.05); }
        if (sm.liquid) {
          p.velocity.x *= Math.exp(-3 * dt); p.velocity.z *= Math.exp(-3 * dt);
          p.velocity.y *= Math.exp(-2.2 * dt);
        }
      }
      p.position.x += p.velocity.x * dt;
      p.position.y += p.velocity.y * dt;
      p.position.z += p.velocity.z * dt;
      if (world && world.bodies) {
        for (var bi = 0; bi < world.bodies.length; bi++) {
          var b = world.bodies[bi];
          if (b.invMass === 0) continue;
          var bb = bodyAABB(b);
          if (p.position.x > bb.min.x && p.position.x < bb.max.x &&
              p.position.y > bb.min.y && p.position.y < bb.max.y &&
              p.position.z > bb.min.z && p.position.z < bb.max.z) {
            p.life = Math.min(p.life, 0.08);
            break;
          }
        }
      }
    }
  };
  system.clear = function () { list.length = 0; };
  system.count = function () { return list.length; };
  return system;
}
Sim.createParticles = createParticles;
Sim.PARTICLE_COLORS = PARTICLE_COLORS;

/* ===================================================================== */
/* 5. Verlet ropes & cloth                                                */
/* ===================================================================== */

function createVerletChain(points, constraints, opts) {
  opts = opts || {};
  var chain = { points: points, constraints: constraints, iterations: opts.iterations || 4 };
  chain.step = function (dt, world) {
    dt = isNum(dt) && dt > 0 ? Math.min(dt, 0.033) : 0;
    if (dt <= 0) return;
    var gravity = world && isNum(world.gravity) ? world.gravity : Sim.DEFAULT_GRAVITY;
    var grid = world && world.grid ? world.grid : null;
    var floorY = isNum(opts.floorY) ? opts.floorY : null;
    var i, p;
    for (i = 0; i < points.length; i++) {
      p = points[i];
      if (p.pinned) { p.prev = cloneV(p.position); continue; }
      var vx = (p.position.x - p.prev.x), vy = (p.position.y - p.prev.y), vz = (p.position.z - p.prev.z);
      p.prev = cloneV(p.position);
      p.position.x += vx * 0.985; p.position.y += vy * 0.985 - gravity * dt * dt; p.position.z += vz * 0.985;
    }
    for (var it = 0; it < chain.iterations; it++) {
      for (i = 0; i < constraints.length; i++) {
        var c = constraints[i], a = points[c.a], b = points[c.b];
        var dx = b.position.x - a.position.x, dy = b.position.y - a.position.y, dz = b.position.z - a.position.z;
        var dist = Math.sqrt(dx * dx + dy * dy + dz * dz) || 1e-9;
        var diff = (dist - c.rest) / dist;
        var wa = a.pinned ? 0 : 1, wb = b.pinned ? 0 : 1, wsum = wa + wb;
        if (!wsum) continue;
        a.position.x += dx * diff * (wa / wsum); a.position.y += dy * diff * (wa / wsum); a.position.z += dz * diff * (wa / wsum);
        b.position.x -= dx * diff * (wb / wsum); b.position.y -= dy * diff * (wb / wsum); b.position.z -= dz * diff * (wb / wsum);
      }
      for (i = 0; i < points.length; i++) {
        p = points[i];
        if (p.pinned) continue;
        if (floorY !== null && p.position.y < floorY) { p.position.y = floorY; p.prev.y = floorY; p.prev.x += (p.position.x - p.prev.x) * -0.2; }
        if (grid) {
          var cell = grid.worldToCell(p.position);
          var tt = grid.getType(cell.x, cell.y, cell.z);
          if (tt === Cell.Solid || tt === Cell.Wood || tt === Cell.Ice) {
            var top = grid.topSolidAt(p.position.x, p.position.z, p.position.y + grid.cellSize);
            if (top !== null) p.position.y = Math.max(p.position.y, top + 0.05);
          }
        }
      }
    }
  };
  return chain;
}
/* Rope from start to end with `segments` links. Pins start (and end if
   opts.pinBoth). restLength per link overridable via opts.segmentLength. */
Sim.createRope = function (start, end, segments, opts) {
  opts = opts || {};
  segments = Math.max(1, (segments || 8) | 0);
  start = cloneV(start, v3(0, 10, 0)); end = cloneV(end, v3(segments, 10, 0));
  var total = Math.sqrt(Math.pow(end.x - start.x, 2) + Math.pow(end.y - start.y, 2) + Math.pow(end.z - start.z, 2));
  var link = isNum(opts.segmentLength) ? opts.segmentLength : total / segments;
  var sag = opts.sag || 0;
  var points = [], constraints = [];
  for (var i = 0; i <= segments; i++) {
    var f = i / segments;
    var pos = v3(
      start.x + (end.x - start.x) * f,
      start.y + (end.y - start.y) * f - Math.sin(f * Math.PI) * sag,
      start.z + (end.z - start.z) * f);
    points.push({ position: pos, prev: cloneV(pos), pinned: i === 0 || (opts.pinBoth && i === segments) });
    if (i > 0) constraints.push({ a: i - 1, b: i, rest: link });
  }
  return createVerletChain(points, constraints, opts);
};
/* Hanging cloth in the XY plane: cols x rows points, top row optionally
   pinned (default). spacing in studs. */
Sim.createCloth = function (cols, rows, opts) {
  opts = opts || {};
  cols = Math.max(2, (cols || 8) | 0); rows = Math.max(2, (rows || 8) | 0);
  var spacing = isNum(opts.spacing) ? opts.spacing : 1;
  var origin = cloneV(opts.origin, v3(0, 12, 0));
  var points = [], constraints = [];
  function idf(c, r) { return r * cols + c; }
  for (var r = 0; r < rows; r++) {
    for (var c = 0; c < cols; c++) {
      var pos = v3(origin.x + c * spacing, origin.y - r * spacing, origin.z);
      points.push({
        position: pos, prev: cloneV(pos),
        pinned: r === 0 && opts.pinTop !== false
      });
    }
  }
  for (var r2 = 0; r2 < rows; r2++) {
    for (var c2 = 0; c2 < cols; c2++) {
      if (c2 < cols - 1) constraints.push({ a: idf(c2, r2), b: idf(c2 + 1, r2), rest: spacing });
      if (r2 < rows - 1) constraints.push({ a: idf(c2, r2), b: idf(c2, r2 + 1), rest: spacing });
    }
  }
  var chain = createVerletChain(points, constraints, opts);
  chain.cols = cols; chain.rows = rows; chain.pointAt = function (c, r) { return points[idf(c, r)]; };
  return chain;
};

/* ===================================================================== */
/* Helpers: swimming, demo scene, fixed stepper                            */
/* ===================================================================== */

/* Buoyancy/drag acceleration a swimmer at `pos` feels in `grid`.
   Returns {accel:{x,y,z} (without gravity), submerged, density, temp,
   swimming:boolean, headUnder}. Caller adds gravity itself. */
Sim.swimInfo = function (grid, pos, bodyDensity) {
  if (!grid || !pos) return null;
  var sm = grid.sampleAt(pos);
  var head = grid.sampleAt(v3(pos.x, pos.y + 1.6, pos.z));
  var density = isNum(bodyDensity) && bodyDensity > 0 ? bodyDensity : 1000;
  var sub = sm.liquid ? 1 : 0;
  return {
    accel: v3(0, sm.liquid ? Sim.DEFAULT_GRAVITY * (sm.density / density) * sub : 0, 0),
    submerged: sub, density: sm.density, temp: sm.temp,
    swimming: !!sm.liquid, headUnder: !!head.liquid, type: sm.type, name: sm.name
  };
};

/* FixedStepper: accumulate frame time, call fn(fixedDt) n times. */
Sim.createFixedStepper = function (fn, fixedDt) {
  var fixed = isNum(fixedDt) && fixedDt > 0 ? fixedDt : 1 / 60;
  var acc = 0;
  return {
    advance: function (frameDt) {
      frameDt = isNum(frameDt) ? frameDt : 0;
      if (frameDt < 0) frameDt = 0; if (frameDt > 0.25) frameDt = 0.25;
      acc += frameDt;
      var steps = 0;
      while (acc >= fixed && steps < 8) { fn(fixed); acc -= fixed; steps++; }
      if (steps >= 8) acc = 0;
      return steps;
    },
    reset: function () { acc = 0; },
    fixedDt: fixed
  };
};

/* A ready-made playground used by the Studio template and the tests:
   a glass-bottomed tank (grid + anchored wall bodies) pre-filled with
   water, a sand pile, a wood block, a pocket of gas, a few balls & boxes
   (some light enough to float once the water settles). Grid cell = 1 stud;
   `origin` is the world position of the tank's inner min corner. */
Sim.createDemoScene = function (opts) {
  opts = opts || {};
  var origin = cloneV(opts.origin, v3(0, 0, 0));
  var W = 24, H = 18, D = 24;
  var grid = new Grid(W, H, D, { origin: origin, random: opts.random });
  var world = createWorld({ gravity: isNum(opts.gravity) ? opts.gravity : Sim.DEFAULT_GRAVITY, grid: grid, wind: opts.wind });
  // tank floor + walls as anchored bodies (visual tank parts mirror these)
  var cx = origin.x + W / 2, cz = origin.z + D / 2;
  var walls = [
    world.addBody({ name: 'TankFloor', shape: 'box', anchored: true, friction: 0.7, position: v3(cx, origin.y - 0.5, cz), size: v3(W + 2, 1, D + 2) }),
    world.addBody({ name: 'TankWallN', shape: 'box', anchored: true, position: v3(cx, origin.y + H / 2, origin.z - 0.5), size: v3(W + 2, H, 1) }),
    world.addBody({ name: 'TankWallS', shape: 'box', anchored: true, position: v3(cx, origin.y + H / 2, origin.z + D + 0.5), size: v3(W + 2, H, 1) }),
    world.addBody({ name: 'TankWallW', shape: 'box', anchored: true, position: v3(origin.x - 0.5, origin.y + H / 2, cz), size: v3(1, H, D + 2) }),
    world.addBody({ name: 'TankWallE', shape: 'box', anchored: true, position: v3(origin.x + W + 0.5, origin.y + H / 2, cz), size: v3(1, H, D + 2) })
  ];
  // stone basin inside the grid so fluids/cells have somewhere to sit
  grid.fillBox(0, 0, 0, W - 1, 0, D - 1, Cell.Solid);
  // pool of water on the west half, sand pile east, wood bricks to burn,
  // and a breath of gas above the water line.
  grid.fillBox(1, 1, 2, 11, 6, 21, Cell.Water);
  grid.fillBox(15, 1, 3, 20, 3, 8, Cell.Sand);
  grid.fillBox(15, 1, 14, 20, 2, 19, Cell.Wood);
  grid.fillBox(2, 10, 2, 9, 11, 9, Cell.Gas, { life: 900 });
  // floaters & sinkers & a bouncy ball
  var bodies = {
    crate: world.addBody({ name: 'Crate', shape: 'box', density: 420, friction: 0.6, position: v3(origin.x + 6, origin.y + 10, origin.z + 12), size: v3(2, 2, 2) }),
    rock: world.addBody({ name: 'Rock', shape: 'box', density: 2400, friction: 0.8, position: v3(origin.x + 8, origin.y + 12, origin.z + 18), size: v3(2, 2, 2) }),
    ball: world.addBody({ name: 'BeachBall', shape: 'sphere', radius: 1.2, density: 90, restitution: 0.55, friction: 0.3, position: v3(origin.x + 15, origin.y + 13, origin.z + 15) }),
    buoy: world.addBody({ name: 'Buoy', shape: 'sphere', radius: 0.9, density: 300, restitution: 0.3, position: v3(origin.x + 18, origin.y + 9, origin.z + 6) })
  };
  var particles = createParticles({ max: 600 });
  world.particles = particles;
  return {
    grid: grid, world: world, walls: walls, bodies: bodies, particles: particles,
    origin: cloneV(origin), size: { w: W, h: H, d: D }
  };
};

if (typeof module !== 'undefined' && module.exports) module.exports = Sim;
})(typeof globalThis !== 'undefined' ? globalThis : this);

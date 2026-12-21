# 07 — Performance & Settings (Built for 4 GB School Laptops)

BloxIt was designed to run smoothly on weak school laptops with 4 GB of
RAM and integrated graphics. This page explains, in plain English, the
tricks the engine uses — with the real numbers from `js/perf.js`,
`js/main.js` and `js/render.js` — and how you can help by building
kindly. The renderer itself is BloxIt's own raw WebGL1 code (`js/gl.js`
core + `js/render.js`) — zero dependencies, runs offline, no external
3D library to download or fail to load.

## 1. Quality presets

3 presets, selectable on the start screen and in the Play HUD
(`main.js:77-80`, applied via `BF.Perf.configure`):

| Setting | Performance | Balanced (default) | Ultra |
|---|---|---|---|
| `renderDistance` (studs) | 140 | 260 | 420 |
| `lodNear` (studs) | 28 | 45 | 70 |
| `lodMid` (studs) | 75 | 110 | 190 |
| `shadowDistance` (studs) | 45 | 70 | 130 |
| `maxPixelRatio` | 1 | 1.25 | 2 |
| `minRenderScale` | 0.45 | 0.5 | 0.6 |

**Performance** is the 4 GB-laptop preset: you see less far, distant
shapes are simpler, and dynamic resolution may shrink the picture to
45% to hold frame rate. **Balanced** is the default everywhere.
**Ultra** is for strong machines. There is also a **Shadows** checkbox
(start screen): turning shadows off sets the shadow
distance to ~0, the single biggest visual shortcut available. And a
**Dynamic resolution** checkbox (on by default) enables §8 below.

## 2. Frustum culling — behind you isn't drawn

Drawing a part costs the same whether you can see it or not, so BloxIt
tests each part against the camera view. `Perf.inView` is one dot
product (sphere vs viewing cone): if the part is behind the camera or
well outside the view, it's skipped. In practice the culler applies
this to mid/far tiers, where the savings matter. Turn around in a big
world and the machine stops wasting work on what's behind you.

## 3. Distance culling + fog masking pop-in

Anything beyond `renderDistance` isn't drawn at all. That would normally
cause visible pop-in as things appear, so the renderer **clamps the
effective fog end to the current render distance** (`render.js:1222-1232`):
distant parts fade into fog just before they'd vanish. You rarely notice
the cut — you just notice the world ends in mist. (Your Lighting
`FogStart`/`FogEnd`/`FogColor` still control the look; the
*effective* end is `min(FogEnd, renderDistance)`.)

## 4. LOD tiers — far things get simpler shapes

Balls and cylinders are built from radial segments, in 3 visible tiers
(`perf.js:110-117`):

| Tier | When | Segments |
|---|---|---|
| FULL | within `lodNear` | 24 |
| NEAR | within `lodMid` | 14 |
| MID | within `renderDistance` | 8 |
| CULLED | beyond | not drawn |

Blocks and wedges stay at 1 segment regardless (they have no curve to
simplify). A moving (unanchored) part is never distance-culled before
**twice** the render distance — it degrades to MID instead — so a
falling ball doesn't vanish mid-air.

## 5. Shadow distance — only nearby things cast

A shadow is only drawn if the part is in the FULL tier **and** within
`shadowDistance` studs (`perf.js:118`), and fairly transparent parts
(Transparency ≥ 0.5) don't cast either. On Balanced that's 70 studs —
shadows simply stop being computed across the map. Turning the Shadows
checkbox off removes the cost entirely. Underneath, our shadow mapping
renders the scene from the light into a depth texture — 1024×1024 by
default, stepping up to 2048×2048 on the Ultra preset — so the cost
stays bounded and nearby.

## 6. Chunked world — 32-stud neighbourhoods

The world is organised into a spatial hash of **32-stud chunks**
(`ChunkGrid`/`SpatialHash`, `perf.js`). Static parts live in their
chunk; queries ("what's near the camera/player?")
only look at nearby chunks instead of scanning every part in the world.
This keeps both rendering and physics broadphase costs tied to your
neighbourhood, not your whole city.

## 7. Physics sleep + distant bodies step slower

Two classic tricks (`perf.js:257-298`, used in the Play loop
`main.js:586-597`):

- **Sleep:** an unanchored part that has been moving slower than
  0.08 studs/sec for at least **0.5 seconds** falls asleep — its
  velocity is zeroed and it's skipped until something wakes it
  (speed > 0.12 wakes it again). A pile of settled crates costs
  nothing.
- **Far-body thinning:** bodies beyond `lodMid` are physics-stepped
  every **2nd** frame, beyond `renderDistance` every **4th**, staggered
  by id so they don't all spike on the same frame. Near things stay
  perfectly smooth.

## 8. Time-sliced culling + dynamic resolution

- **Time-sliced culling:** instead of re-checking every object every
  frame, the culler processes at most **`cullPerFrame` = 200** entries,
  rotating a cursor through the list like dealing cards. No giant
  one-frame hitches in huge worlds; far LODs update over a few frames
  instead.
- **Dynamic resolution:** the engine watches frame times. If frames
  average slower than ~19 ms, render scale steps down (×0.9); if they're
  fast (< ~13 ms), it steps back up (×1.08) — clamped between the
  preset's `minRenderScale` (0.45 / 0.5 / 0.6) and 1 (`perf.js:240-255`).
  A slightly softer picture beats a slideshow. Toggle it off in
  Settings if you prefer a fixed sharp image and accept the frame risk.

## 9. Pooled geometry & materials, tiny textures

The renderer shares resources instead of making a new copy per part
(`js/render.js`, drawn through the `js/gl.js` WebGL core):

- **One shared unit geometry per shape + tier** — every ball of the same
  LOD tier reuses the same mesh data, scaled per part.
- **Material cache, FIFO-capped at 256** materials — identical
  colour/material/transparency combos share one material; the oldest
  unused entry is evicted, never growing without bound.
- **128 px procedural textures** for materials (Plastic, Brick, Grass…)
  generated once on a small canvas, not downloaded.
- Shared caches are deliberately **not** disposed when a part is
  deleted; they belong to the pool and get reused/evicted.

The engine's working-set target is **≤ 512 MB** of your 4 GB
(`Perf.memoryReport`, `perf.js:422-429`) — leaving room for the browser
and everything else on a school laptop.

## 10. Fixed timestep physics (and the spiral-of-death clamp)

Play physics runs at a fixed **60 Hz** (`STEP = 1/60`, `main.js:12`).
Each frame adds elapsed time (capped at 0.25 s) to an accumulator and
steps physics/scripts in fixed slices — at most **5 steps per frame**.
If the machine falls so far behind that debt would remain, the debt is
**dropped** (`if (acc >= STEP) acc = 0`, `main.js:602`). That prevents
the "spiral of death" where slow frames cause more steps cause slower
frames. The game may slow down briefly under extreme load, but it never
locks up chasing its own tail. Scripts' `wait()`/Heartbeat ride on this
same 60 Hz step.

## 11. Advice for builders (keep it fast)

- **Part counts:** hundreds of parts are fine on school laptops. Start
  worrying somewhere past **2,000–3,000 parts** in one place — and
  remember Play also simulates physics for unanchored parts.
- **Anchor static scenery.** Anchored parts skip gravity/physics
  entirely; they're the cheapest thing in the world. Walls, floors,
  decorations, trees: anchor them.
- **Unanchored resting parts are nearly free** (they sleep, §7) — but
  hundreds of *tumbling* balls are not. If it doesn't need to fall,
  anchor it.
- **Decorations:** `CanCollide = false` removes collision cost;
  high `Transparency` parts are culled from shadow-casting far away
  anyway. Pure-eye-candy parts that nobody stands on should usually be
  non-colliding.
- **Spread out, don't stack physics:** a 3,000-part world is fine if
  most of it is anchored scenery; 300 loose parts in a pile being
  stepped every frame is the expensive shape.
- **Mind the far field:** if players can see 400 studs on Ultra but
  your distant mountains are 2,000 unanchored parts, Performance/
  Balanced users won't draw them — but unanchored physics still steps
  them (thinned, §7). Build distant scenery anchored.

## 12. Reading the FPS chip

The tiny readout in the corner (the perf chip, always visible) shows
something like:

```
60 fps · 16.7 ms · LOD 120/40/8/0 · MENU
        └─ frame time   └─ tier counts   └─ mode (menu or play)
```

- **fps / ms:** frames per second and average frame time. 60 fps /
  16.7 ms is perfect; under ~30 fps is where it feels choppy.
- **LOD counts:** parts in FULL / NEAR / MID / CULLED tiers right now.
  A huge CULLED number is normal in a big world — it's the savings
  working.
- **MENU:** appended when you're on the menu rather than playing.

**If it's laggy:** (1) switch the Quality preset down to Performance,
(2) untick **Shadows**, (3) make sure Dynamic resolution is on,
(4) anchor static scenery / turn off collisions on decorations,
(5) reduce loose unanchored props. In that order — each step is
cheaper than rebuilding your world.

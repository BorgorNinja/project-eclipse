# Chibi Platformer & rigs

The **Chibi Platformer** is a complete playable demo: jump 12 platforms
(3 moving), grab 12 coins/gems, hit 3 checkpoints, reach the goal, dance on
win. HUD shows coins/score/timer/deaths; Restart button resets. It is built by `BF.Templates.build('platformer', game)`; the menu does not list it.

## Play

| Control | Action |
|---|---|
| WASD / arrows | move (camera-locked to world −Z by `Platformer.attach`) |
| Space | jump (`jumpPower` 30, apex ≈ 7.5 studs) |
| Shift | sprint |
| **V** | toggle first-person (client-only pistol viewmodel; no hands drawn) |
| **G** | equip / holster the pistol (independent of pickup) |
| Click (first person, equipped) | fire (flash, sparks, smoke, intense damped camera shake; aim unchanged) |
| **R** | reload (15 rounds, ~1.35 s, auto-reload when empty) |
| **Right mouse (hold)** | ADS aim: gun centered/raised, FOV 70→52, camera dist ×0.70, reduced sway/shake |
| B / win | dancing (8-beat 120 BPM `dance` clip) |

Collectibles/checkpoints/goal are AABB overlap checks in the embedded
Script (the character controller doesn't fire `Touched`). Checkpoints
replace the `SpawnLocation`; falling below `bounds.minY` damages the
Humanoid and the existing server respawns you at the checkpoint after its
normal 2-second death timer. Moving platforms use slow sines (period ≥ 3 s),
so the axis-separated character controller resolves them without explicit
platform-carry authority.

## Architecture

| File | Role |
|---|---|
| `js/rig.js` | `BF.Rig`: canonical 32-bone chibi skeleton, `bloxit-rig-1` validator, FK, sparse clips (idle/walk/jump/dance), blending animator, verlet cloth rig on `BF.Sim`, glTF/GLB bone-name retargeting |
| `js/platformer.js` | `BF.Platformer`: `bloxit-platformer-1` level, pure rules, Part/Script/GUI builders, model slot, host glue |
| `js/templates.js` | `build('platformer')` case (template `list` unchanged) |
| `js/main.js` | `engine.setCamera` + `BF.Platformer.attach(engine)` |
| `assets/rigs/chibi-placeholder.rig.json` | reference rig (JSON.stringify of `Rig.placeholder()`) |

`Rig`/`Platformer` are appended to scripting sandbox globals (after `Enum`).
The generated Scripts pass `BF.Scripts.compileCheck`; no DOM/fetch use.

## First-person viewmodel & pistol (client-only)

`js/viewmodel.js` (`BF.ViewModel`) draws an equipped pistol in front of the camera (gun-only; no hands).
It is strictly client-side: the
local skinned rig is hidden only for the local renderer, while remote
players keep their full rigs. The pistol is a small box model (frame, slide, grip, sight); camera-
relative offsets keep them aligned when looking up/down, with walking bob,
look sway and firing recoil (depth is cleared before the viewmodel pass, so
hands/gun occlude each other correctly but never clip into the world).

The Platformer level contains a **Pistol pickup** (`Pistol01`). Touching it
emits an `equip` event; `Platformer.equipGun(true)` / `toggleGun()` /
`hasGun()` / `onGunChange()` are sandbox globals. **G** equips/holsters
independently of pickup. In third person the pistol parts are placed by
`main.js` from the **rendered skinned right hand** (`rig.handWorld()`), the
single source of truth that also skins the character — no floating gun. In first
person the same gun is a camera-anchored viewmodel. Restart/Stop reset the
equip state.

**Aim pose:** when equipped, `main.js` calls `rig.setAimPose(true)`
and the skinned rig blends its right arm into a one-handed pistol hold over
0.15 s (`BF.Models.AIM_POSE`, verified against the real PMX FK). The left arm
relaxes; two-handed IK to the foregrip is a planned upgrade. The gun follows `rig.handWorld('handR')` —
including its bone **axes** — with a π-flip about the hand X axis so the
gun's up is world up and the grip drops into the palm (verified: grip center
≈0.05 studs from the hand bone). While right-mouse aiming in third person
the character faces the camera forward and the gun pitch follows your look.

**Slide rack:** each shot cocks the slide back over 0.12 s (`VM.SLIDE`:
`restZ=-0.16`, `travel=0.075`); first person offsets the slide box / imported
GLB mesh, third person moves the `Weapon_Slide` part from the gun CFrame.
The reload `rack` phase also cycles the slide.

**Shooting feel:** each shot fires a seeded 0.13 s muzzle flash (bright core,
3 rotating cross spikes, 9 sparks, delayed smoke), a damped 0.35 s camera
shake (pos+rot, muzzle climb, never changes your aim; honors reduced motion),
and recoil kick. **R** reloads a 15-round magazine through
`magOut (0.45s) → magIn (0.55s) → rack (0.35s)` with magazine drop/rack
viewmodel animation and auto-reload when empty; fire is blocked while
reloading. `BFEngine.fireGun()/reloadGun()/gunState()/setAiming()/isAiming()/getAimBlend()`
are host helpers. ADS is eased 0.12 s in/out, auto-releases on holster,
pointer-unlock, window blur and Stop, and reduces sway by 70% and shake by 60%.

**Real gun model:** `scripts/import-glb.js` converts a locally downloaded
CC BY 4.0 pistol GLB (vinish.dev) into a gitignored `assets/models/pistol.js`
with separate slide/magazine groups and textures; the viewmodel draws it
when present and falls back to procedural boxes otherwise.

## Lady-like gait

`walk` and `run` use shorter strides (±0.32/±0.52 vs ±0.55/±0.95), knees
drawn inward, gently pumping arms tucked near the ribs (never reaching the
`armCap`), subtle hip sway, a level head and soft ear/tail/skirt follow-through.

## Fully rigged chibi, dancing & clothing physics

The playable character is driven by the existing engine character
(`network.Server` → `Physics.stepCharacter`). Its visible body is a skeleton
of `Anchored, CanCollide=false` parts driven by `Rig.forwardKinematics` +
`Rig.createAnimator`:

- **32 bones**: root → spine → chest → neck → head (ears, hair, ribbon),
  arms (upper/lower/hand ×2), skirt root + 4 panels, legs (upper/lower/foot
  ×2), tail chain.
- **Clips**: `idle` (breathing/ears), `walk` (leg+arm swing, spine bob),
  `jump` (arms up, hair flick), `dance` (8-beat root sway, chest/head tilt,
  alternating arm poses, ear/tail/skirt groove). `createAnimator` blends
  between clips in 0.15 s; `selectClip` priority dance > jump > walk > idle.
- **Clothing physics**: real verlet chains from `BF.Sim.createCloth` /
  `createRope` registered in a `Sim.createWorld({gravity:60})`. Top-row
  points are pinned to the skirt bone FK each frame; gravity, wind and
  spherical leg colliders come from `Rig.createClothRig`. Panels
  (`Rig.clothPanels`) are written as `CFrame`/`Size` onto ~60 visual parts —
  a 9×3 skirt plus ponytail, twin hair locks, ribbon and tail ropes.

## `bloxit-rig-1` format (model slot)

```json
{
  "format": "bloxit-rig-1", "name": "My Chibi", "license": "...",
  "units": "studs", "up": "y", "forward": "+z", "height": 5, "scale": 1,
  "boneMap": { "root": ["Hips", "センター"], "head": ["Head", "頭"] },
  "bones": [
    { "name": "root", "parent": null, "offset": [0, 2.5, 0],
      "size": [1.2, 0.6, 0.8], "color": [80, 90, 180], "visible": false },
    { "name": "head", "parent": "neck", "offset": [0, 0.35, 0],
      "size": [1.5, 1.4, 1.4], "color": [255, 220, 190], "shape": "Ball" }
  ],
  "clips": {
    "dance": { "loop": true, "duration": 4, "beats": 8,
      "tracks": { "upperArmL": [
        { "t": 0, "r": [0, 0, -0.4] },
        { "t": 0.5, "r": [0, 0, -2.6] },
        { "t": 4, "r": [0, 0, -0.4] }
      ]}}
  },
  "dance": { "clip": "dance", "bpm": 120, "beats": 8 },
  "cloth": [
    { "id": "skirt", "kind": "cloth", "bone": "skirtRoot", "cols": 9,
      "rows": 3, "spacing": 0.3, "pinTop": true,
      "colliders": [{"type": "sphere", "bone": "upperLegL", "radius": 0.45}],
      "visual": { "prefix": "SkirtCell", "size": [0.34, 0.34, 0.12], "color": [245, 130, 180] } }
  ],
  "model": { "source": "procedural", "path": null, "format": "bloxit-rig-1",
             "boneNamespace": "bloxit", "scale": 1 }
}
```

Rules: bones parents-first, acyclic, exactly one root, canonical names
(`Rig.CANONICAL_BONES`); offsets in studs; angles radians `[yaw,pitch,roll]`
(Ry·Rx·Rz); keyframes ascending within `duration`, sparse tracks allowed
(missing channels = rest); `boneMap` aliases map glTF/VRM/PMX names onto the
canonical skeleton (`Rig.mapExternalBones`, `Rig.fromGLTF`, `Rig.fromGLB`).
`Rig.validate(rig)` returns `{ok,errors}`.

**Swappable today:** skeleton/animation/cloth data + bone-name retargeting
(`🎀 Load rig JSON…`). **Not imported:** skinned meshes, textures, morphs,
IK, VRM spring bones — for that see `scripts/import-model.js` (local PMX
importer + CPU skinning path).

## Tests

`node tests/rig.test.js` — validator, FK, clips/dance, cloth stability,
external mapping. `node tests/platformer.test.js` — level rules, motion
scripts, physics integration, template build, scheduler integration (coin
hidden, HUD, checkpoint spawn, win, cloth stepping).

# Project Eclipse

**Fight. Reclaim. Shine.**

A free, browser-only anime-operator FPS built on [BloxIt](https://github.com/BorgorNinja/BloxIt) (MIT). No ads, donations, sales, or paid cosmetics.

**Status:** Milestone M0 (setup). The engine runs, but gameplay is still BloxIt's sandbox.

## Run

Serve this folder over HTTP and open the page:

```
python3 -m http.server 8000
```

Then open http://localhost:8000 in a WebGL-capable browser. The target is 4 GB laptops with integrated graphics.

## Check

```
npm run check       # unit tests and asset validator (what CI runs)
npm test            # Node test suites only
npm run validate    # operator budgets, ledger, excluded content
```

Requires Node 20 or newer. No npm dependencies.

## Layout

| Path | What it is |
|---|---|
| `index.html`, `css/`, `js/` | Browser build: menu, HUD, and engine |
| `js/gl.js`, `js/render.js` | Raw WebGL1 renderer |
| `js/model.js`, `js/rig.js`, `js/cloth.js` | Skinned characters, rigs, and cloth |
| `js/platformer.js`, `js/viewmodel.js` | Movement, the pistol placeholder, first-person view |
| `js/network.js` | Authoritative `Server` (online play is M5) |
| `assets/operators/<id>/` | Operator packages: `operator.json` plus a GLB |
| `assets/LEDGER.json` | Source and license for each shipped asset |
| `scripts/validate-assets.js` | Budget, ledger, and exclusion checks |
| `scripts/make-placeholder-operator.js` | Regenerates the placeholder GLB |
| `scripts/import-glb.js`, `scripts/import-model.js` | Importers (see `assets/models/README.md`) |
| `tests/` | Node tests; no browser needed |

## Credits and licenses

- **Code:** MIT, see [`LICENSE`](LICENSE). The engine started as **BloxIt** (© BorgorNinja, MIT).
- **Excluded:** the Mambo PMX model (a fan port of a Cygames character) and all PMX, PMD, and VMD files. The validator fails if it finds them in shipped files.
- **Local only, not committed:** the 9mm pistol by vinish.dev (CC BY 4.0). Credit it if it ever ships.
- **Art and other non-code assets:** no license yet, and none are in this repo.

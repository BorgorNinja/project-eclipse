# Local model imports

Files in this folder are gitignored, except this README. Use it only for models you have the right to use, on your own machine.

- **Excluded from the project:** the Mambo PMX model and any PMX, PMD, or VMD file. Never commit or ship them. The validator fails the check if they appear in shipped files.
- **Pistol placeholder** (`pistol.js`, optional): a CC BY 4.0 9mm pistol by vinish.dev. It loads at boot if the file is present. Credit it if it ever ships. Milestone M2 replaces it with a Project Eclipse gun.

Importers:

```
npm run import:glb -- <args>        # static GLB to a loadable model script (arguments: see the script header)
npm run import:model -- --pmx <file.pmx> --out assets/models/character.js --name Character   # PMX importer (engine tool, not for shipped content)
```

Models load at runtime with `BF.Models.injectAsset(path)`, which adds a classic `<script>`. Missing files are ignored.

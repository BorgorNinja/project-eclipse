# Project Eclipse — native (Java/LWJGL)

Native port of Project Eclipse: **Java 21 + LWJGL 3.3.3** (GLFW window,
OpenGL 3.3 core, OpenAL audio, NanoVG), built with Gradle (Groovy DSL).
Main class: `eclipse.Main`. This directory (`native/`) is a standalone
Gradle project; the original JS/WebGL game in the repo root is untouched
and remains fully usable from `index.html`.

> Status: the native port is under active development. The build is
> configured (see `build.gradle`) but there is no installer package yet,
> and — at the time of writing — no Gradle wrapper is committed yet
> (generate one as described below, or use the launcher scripts, which
> handle its absence).

## Layout

```
<repo>/
  index.html, js/, css/, ...     JS version (untouched)
  assets/operators/**/*.glb      operator models (shared by JS + native)
  native/
    build.gradle                 Java 21, LWJGL, `run` + fat-jar config
    settings.gradle              rootProject.name = 'project-eclipse-native'
    gradle.properties            lwjglVersion=3.3.3
    run-linux.sh                 Linux launcher (wrapper → fat jar → help)
    run-windows.bat              Windows launcher (wrapper → fat jar → help)
    src/main/java/eclipse/       Java sources (package eclipse)
```

## Prerequisites: JDK 21

A **JDK 21** is required to build (the Gradle toolchain in `build.gradle`
asks for language version 21; there is no toolchain auto-download
configured, so install a JDK 21 and make sure `java -version` reports 21).

**Linux** (pick your distro's package; examples):

```bash
# Debian / Ubuntu
sudo apt update && sudo apt install -y openjdk-21-jdk

# Fedora
sudo dnf install -y java-21-openjdk-devel

java -version   # should report 21.x
```

You also need a system OpenGL driver (e.g. Mesa on Linux) — LWJGL/GLFW
handle the rest. LWJGL ships its own OpenAL natives.

**Windows** (examples):

- Eclipse Temurin JDK 21 installer from <https://adoptium.net>, or
  `winget install EclipseAdoptium.Temurin.21.JDK`
- then, in a new terminal so `PATH` updates apply:

```bat
java -version
```

## Gradle wrapper

The wrapper (`gradlew`, `gradlew.bat`, `gradle/wrapper/`) makes the build
reproducible without a system Gradle. If it is not present yet, generate
it **once** with any installed Gradle (≥ 8 recommended), from this
directory:

```bash
# Linux                          # Windows (cmd)
gradle wrapper                   gradle wrapper
chmod +x gradlew                 (already executable via gradlew.bat)
```

After that, always prefer `./gradlew` (Linux) / `gradlew.bat` (Windows)
over a system `gradle`.

## Running from source

### Linux

```bash
cd native
./run-linux.sh                # wrapper → fat jar → help message, in that order
# equivalent to:
./gradlew run
```

### Windows (cmd or PowerShell)

```bat
cd native
run-windows.bat               :: wrapper → fat jar → help message, in that order
:: equivalent to:
gradlew.bat run
```

`gradle run` is configured in `build.gradle` to launch with the **repo
root** as the working directory and to pass two system properties:

| Property              | Value                     |
| --------------------- | ------------------------- |
| `eclipse.repoRoot`    | absolute path of `<repo>` |
| `eclipse.assetsDir`   | absolute path of `<repo>/assets` |

Extra program arguments can be forwarded with `./gradlew run --args="..."`
(Linux) / `gradlew.bat run --args="..."` (Windows), or simply passed to
the launcher scripts (`./run-linux.sh <args>`).

## Fat jar

`gradle jar` is configured to produce a single runnable **fat jar** with
all runtime dependencies (including the host-platform LWJGL natives)
unpacked inside, `Main-Class: eclipse.Main` in the manifest.
`gradle fatJar` is an alias for the same task.

```bash
# Linux
cd native
./gradlew jar        # or: ./gradlew fatJar
java -jar build/libs/project-eclipse-native-1.0.0-all.jar
```

```bat
:: Windows
cd native
gradlew.bat jar
java -jar build\libs\project-eclipse-native-1.0.0-all.jar
```

Notes:

- The exact file name follows `rootProject.name` + `version`
  (`project-eclipse-native` / `1.0.0`); the launcher scripts glob
  `build/libs/*-all.jar` so they keep working if the version changes.
- A JRE/JDK 21 is still needed at runtime (`java` on `PATH`).
- The fat jar contains natives **for the OS/arch it was built on only**
  (see “Natives” below) — rebuild on the target OS; do not copy a Linux
  fat jar to Windows or vice versa.
- Assets are **not** inside the jar (see “Asset paths”): keep the repo
  layout, or point `eclipse.assetsDir` at your assets folder.

## Natives (LWJGL platform handling)

`build.gradle` derives the LWJGL natives classifier from the **build
machine's** `os.name` / `os.arch` and adds it as `runtimeOnly`
(`natives-linux`, `natives-windows`, plus `-arm64` / `-x86` variants).
LWJGL extracts the matching `.so`/`.dll` at startup. Consequences:

- `gradle run` / `gradle jar` must be executed **on the OS (and
  architecture) you intend to run on**. There is no cross-compilation
  of natives in this build.
- A jar built on Linux will fail on Windows with an
  `UnsatisfiedLinkError` / missing-native error, and vice versa. Rebuild
  on the target machine — that is the fix, not a configuration tweak.
- 64-bit is the expected target (x86_64 / aarch64); a 32-bit Windows
  classifier exists in the build script but is untested.

## Packaging with jpackage (per-OS, manual for now)

There is **no jpackage Gradle task yet**; the notes below describe the
intended manual flow once the game builds and runs from the fat jar.
`jpackage` ships with JDK 21.

Critical constraint: **jpackage is host-bound.** An app-image, `.msi`,
`.deb`, or `.rpm` can only be produced on the OS it targets, and it
must bundle a fat jar built on that same OS (for the natives). You
cannot build a Windows `.msi` on Linux or a Linux app-image on Windows
with this setup.

Illustrative commands (run from `native/`, after `./gradlew jar`):

```bash
# Linux build machine → Linux app-image
jpackage \
  --type app-image \
  --name project-eclipse \
  --input build/libs \
  --main-jar project-eclipse-native-1.0.0-all.jar \
  --main-class eclipse.Main \
  --dest dist
```

```bat
:: Windows build machine → Windows app-image
jpackage --type app-image --name project-eclipse ^
  --input build\libs --main-jar project-eclipse-native-1.0.0-all.jar ^
  --main-class eclipse.Main --dest dist

:: Windows build machine → .msi (requires the WiX Toolset 3.x on PATH)
jpackage --type msi --name project-eclipse ^
  --input build\libs --main-jar project-eclipse-native-1.0.0-all.jar ^
  --main-class eclipse.Main --dest dist --win-shortcut --win-menu
```

Linux `.deb`/`.rpm` output additionally requires the distro packaging
tools (`dpkg` / `rpmbuild`) and extra jpackage flags (maintainer,
license file, etc.); treat app-image as the baseline Linux package.
Whatever the format, the distributed app must still be able to find
the `assets/` tree (ship it next to the app, or pass
`-Declipse.assetsDir=...` / `--java-options`).

## Asset paths

Operator models live in the repo, shared with the JS version:

```
<repo>/assets/operators/<operator>/*.glb     e.g. assets/operators/placeholder/placeholder.glb
```

Resolution, in practice:

- `gradle run` → working directory is `<repo>`, system properties
  `eclipse.repoRoot` / `eclipse.assetsDir` are set (see table above).
- From inside `native/` (e.g. an IDE run, or the fat-jar fallback in the
  launcher scripts, which sets the same properties): `../assets/operators/...`
  relative to `native/` resolves to the same files.
- If you deploy the fat jar / a jpackage app outside the repo, either
  keep an `assets/` folder in the expected layout next to it or set
  `-Declipse.assetsDir=<path-to-assets>` (launcher scripts already do
  this for the fat-jar path, based on the script's location).

## Current scope & limitations

- **Scope:** Java 21 / LWJGL 3.3.3 port in `native/` (GLFW + OpenGL 3.3
  core + OpenAL + NanoVG), reusing the existing GLB operator assets.
  The JS version at the repo root is untouched.
- No installer (`.msi` / `.deb` / app-image) is produced by the build
  yet — jpackage is manual (see above).
- Natives are per-OS/per-arch: build on the machine you ship to.
- The fat jar is the only single-file artifact, and it still needs an
  external `assets/` tree (or `eclipse.assetsDir`) plus Java 21.
- The Gradle wrapper may need one-time generation
  (`gradle wrapper`) if your checkout predates it; the launcher scripts
  detect this and print these instructions instead of failing obscurely.
- Not yet compiled/tested on every OS/arch combination — if startup
  fails with a native-link error, rebuild on that machine first
  (see “Natives”), and check `java -version` is 21.

## Troubleshooting

| Symptom | Likely cause / fix |
| --- | --- |
| `UnsupportedClassVersionError` | `java` is < 21 — install JDK 21 |
| `UnsatisfiedLinkError` / LWJGL native load failure | jar built on a different OS/arch — rebuild on this machine |
| Assets not found | run via `./gradlew run` (repo-root working dir), or set `-Declipse.assetsDir=...` |
| `./gradlew: Permission denied` | `chmod +x gradlew run-*.sh` in `native/` |
| Windows `.msi` build fails in jpackage | install WiX Toolset 3.x and ensure it is on `PATH` |
| Black window / GL errors on Linux | check Mesa/OpenGL drivers are installed and up to date |

## Quick reference

```text
Linux:    cd native && ./run-linux.sh
Windows:  cd native && run-windows.bat
Build:    ./gradlew jar            (Windows: gradlew.bat jar)
Run jar:  java -jar build/libs/project-eclipse-native-1.0.0-all.jar
```

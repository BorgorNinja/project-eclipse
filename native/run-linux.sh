#!/usr/bin/env bash
# Project Eclipse — native launcher (Linux).
#
# Preference order:
#   1. ./gradlew run            (Gradle wrapper, if present)
#   2. java -jar build/libs/*-all.jar   (fat jar, if already built)
#   3. Explanatory error (no wrapper and no fat jar found)
#
# Usage: ./run-linux.sh [args...]   (args are forwarded to the game)

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]:-$0}")" && pwd)"
cd "$SCRIPT_DIR" || exit 1

# 1) Gradle wrapper (preferred): `gradle run` already sets the working
#    directory to the repo root and passes eclipse.repoRoot /
#    eclipse.assetsDir (see build.gradle), so asset paths resolve.
if [ -x ./gradlew ]; then
    exec ./gradlew run "$@"
fi
if [ -f ./gradlew ]; then
    # Wrapper present but not executable: sh still runs it.
    exec sh ./gradlew run "$@"
fi

# 2) Fat-jar fallback: build/libs/*-all.jar (see `jar`/`fatJar` in
#    build.gradle). The jar carries the host-platform LWJGL natives it
#    was built with, so only use jars built on this OS/arch.
for jar in build/libs/*-all.jar; do
    [ -f "$jar" ] || continue
    echo "run-linux.sh: gradlew not found; launching fat jar: $jar" >&2
    if ! command -v java >/dev/null 2>&1; then
        echo "run-linux.sh: 'java' not found on PATH. Install JDK 21 (see native/README.md)." >&2
        exit 1
    fi
    REPO_ROOT="$(cd -- "$SCRIPT_DIR/.." && pwd)"
    exec java "-Declipse.repoRoot=$REPO_ROOT" "-Declipse.assetsDir=$REPO_ROOT/assets" -jar "$jar" "$@"
done

# 3) Fallback message: nothing runnable yet.
cat >&2 <<'EOF'
run-linux.sh: no Gradle wrapper (gradlew) and no fat jar (build/libs/*-all.jar) found.

To build and run from source you need JDK 21, then either:

  # If the wrapper is missing, generate it once with a system Gradle:
  gradle wrapper
  ./gradlew run

  # Or, once a wrapper exists:
  ./gradlew run

  # Or build the runnable fat jar and launch it directly:
  ./gradlew jar
  java -jar build/libs/project-eclipse-native-1.0.0-all.jar

See native/README.md for JDK 21 installation on Linux and Windows,
asset paths, and packaging notes.
EOF
exit 1

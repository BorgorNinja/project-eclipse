#!/usr/bin/env python3
"""Check rigged human GLB models and their animation clips (stdlib only).

Scans ``assets/humans-cc0/`` (recursively) for ``.glb`` files, polling for
up to 3 minutes (180 seconds by default) so it can run while another job is
still downloading/unpacking a CC0 model pack. For each GLB it parses the
glTF JSON chunk and reports rig stats (skin/joint counts, vertex counts,
mesh/primitive counts) plus, per required gameplay state, whether an
animation clip with a matching name exists.

Required states (fuzzy name match, one PASS/MISSING line each):
idle, walk, run, crouch, jump, melee, gun/fire-or-shoot, reload, death.
Matching tokenises each animation name (split on separators and camelCase)
and accepts a synonym when a token equals it or starts with it (longer
synonyms also match inside a token), e.g. "Idle01", "running",
"GunFire" and "crouch_idle" all match their states. Exact synonym
lists are in REQUIRED_STATES below.

Exit codes: 0 only if at least one rigged skinned model is found (a GLB
with a non-empty ``skins[]`` array whose joints total > 0). Missing
animation states are warnings (listed as WARNING lines), not failures,
when a rigged model is present. Exit 1 when no GLB is found, no GLB
parses, or no rigged skinned model is found.

Usage:
  python3 scripts/check-human-animations.py [--root DIR] [--dir DIR]
      [--wait-seconds N | --timeout N] [--poll-interval SECONDS] [--no-wait]
Defaults: root = parent of scripts/, dir = <root>/assets/humans-cc0,
wait = 180s (poll up to 3 min), interval = 2s.
"""

from __future__ import annotations

import argparse
import json
import re
import struct
import sys
import time
from pathlib import Path

DEFAULT_WAIT_SECONDS = 180.0  # poll up to 3 minutes for GLBs to appear
DEFAULT_POLL_INTERVAL = 2.0

CHUNK_JSON = b"JSON"

# (key, printed label, fuzzy synonyms). "gun" is printed as
# "gun/fire-or-shoot": either family of clip names satisfies it.
REQUIRED_STATES: list[tuple[str, str, tuple[str, ...]]] = [
    ("idle", "idle", ("idle", "stand", "breathing", "breathe", "standby")),
    ("walk", "walk", ("walk",)),
    ("run", "run", ("run", "jog", "sprint")),
    ("crouch", "crouch", ("crouch", "sneak", "duck", "squat")),
    ("jump", "jump", ("jump", "leap", "hop")),
    ("melee", "melee", ("melee", "punch", "fist", "attack", "strike", "kick", "unarmed", "barehand")),
    ("gun", "gun/fire-or-shoot", ("gun", "fire", "shoot", "shot", "rifle", "pistol")),
    ("reload", "reload", ("reload",)),
    ("death", "death", ("death", "die", "dead", "dying", "fall")),
]


def _tokens(name: str) -> list[str]:
    """Split an animation name into lowercase alphanumeric tokens."""
    spaced = re.sub(r"(?<=[a-z0-9])(?=[A-Z])", " ", name)
    spaced = re.sub(r"(?<=[A-Z])(?=[A-Z][a-z])", " ", spaced)
    return [t.lower() for t in re.split(r"[^A-Za-z0-9]+", spaced) if t]


def _token_matches(token: str, synonym: str) -> bool:
    if token == synonym or token.startswith(synonym):
        return True
    # Longer synonyms may match inside a glued token ("gunfire" etc.);
    # short ones (die, hop, run) require a token boundary/start so names
    # like "soldier" do not falsely match "die".
    return len(synonym) >= 4 and synonym in token


def animation_matches(name: str, synonyms: tuple[str, ...]) -> bool:
    """Fuzzy-match one animation name against a state's synonyms."""
    tokens = _tokens(name)
    if not tokens:
        return False
    return any(
        _token_matches(token, synonym)
        for token in tokens
        for synonym in synonyms
    )


def match_states(animation_names: list[str]) -> dict[str, str | None]:
    """Map each required state key to the first matching clip name."""
    matched: dict[str, str | None] = {}
    for key, _label, synonyms in REQUIRED_STATES:
        hit = None
        for name in animation_names:
            if animation_matches(name, synonyms):
                hit = name
                break
        matched[key] = hit
    return matched


def parse_glb(data: bytes) -> dict:
    """Return the glTF JSON object from GLB bytes (or a .gltf JSON text).

    Tolerant about the BIN chunk: only the JSON chunk is needed here.
    Raises ValueError on malformed input.
    """
    if len(data) >= 4 and data[:4] == b"glTF":
        if len(data) < 12:
            raise ValueError("file too small for a GLB header")
        _magic, _version, declared = struct.unpack_from("<4sII", data, 0)
        if declared != len(data):
            raise ValueError(
                f"GLB header length {declared} does not match file size {len(data)}"
            )
        offset = 12
        while offset < len(data):
            if offset + 8 > len(data):
                raise ValueError(f"truncated chunk header at offset {offset}")
            chunk_len, chunk_type = struct.unpack_from("<I4s", data, offset)
            body_start = offset + 8
            if body_start + chunk_len > len(data):
                raise ValueError(
                    f"chunk at offset {offset} length {chunk_len} "
                    f"overruns file ({len(data)} bytes)"
                )
            if chunk_type == CHUNK_JSON:
                try:
                    gltf = json.loads(
                        data[body_start : body_start + chunk_len]
                        .rstrip(b"\x00")
                        .decode("utf-8")
                    )
                except (UnicodeDecodeError, json.JSONDecodeError) as exc:
                    raise ValueError(f"JSON chunk does not parse: {exc}") from exc
                if not isinstance(gltf, dict):
                    raise ValueError("JSON chunk is not a glTF object")
                return gltf
            offset = body_start + chunk_len
        raise ValueError("no JSON chunk in GLB")
    # Fall back to a plain-text .gltf JSON document.
    try:
        gltf = json.loads(data.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise ValueError(f"not a GLB (bad magic) and not .gltf JSON: {exc}") from exc
    if not isinstance(gltf, dict):
        raise ValueError("glTF JSON is not an object")
    return gltf


def _is_int(value: object) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def _accessor_count(gltf: dict, index: object) -> int:
    """Accessor element count, or 0 when the reference is unusable."""
    accessors = gltf.get("accessors")
    if not _is_int(index) or not isinstance(accessors, list):
        return 0
    if not 0 <= index < len(accessors):
        return 0
    accessor = accessors[index]
    if not isinstance(accessor, dict):
        return 0
    count = accessor.get("count")
    return count if _is_int(count) and count >= 0 else 0


def rig_stats(gltf: dict) -> dict:
    """Skin/joint/mesh/animation stats for one parsed glTF document."""
    skins = gltf.get("skins") if isinstance(gltf.get("skins"), list) else []
    joint_set: set[int] = set()
    for skin in skins:
        if isinstance(skin, dict) and isinstance(skin.get("joints"), list):
            joint_set.update(j for j in skin["joints"] if _is_int(j))

    nodes = gltf.get("nodes") if isinstance(gltf.get("nodes"), list) else []
    joint_names: list[str] = []
    for idx in sorted(joint_set):
        node = nodes[idx] if 0 <= idx < len(nodes) else None
        if isinstance(node, dict) and isinstance(node.get("name"), str):
            joint_names.append(node["name"])
        else:
            joint_names.append(f"node{idx}")

    meshes = gltf.get("meshes") if isinstance(gltf.get("meshes"), list) else []
    vertices = indices = triangles = 0
    primitives = 0
    joints0_primitives = 0
    weights0_primitives = 0
    for mesh in meshes:
        if not isinstance(mesh, dict):
            continue
        prim_list = mesh.get("primitives")
        if not isinstance(prim_list, list):
            continue
        for prim in prim_list:
            if not isinstance(prim, dict):
                continue
            primitives += 1
            attrs = prim.get("attributes")
            if not isinstance(attrs, dict):
                attrs = {}
            if "JOINTS_0" in attrs:
                joints0_primitives += 1
            if "WEIGHTS_0" in attrs:
                weights0_primitives += 1
            vert_count = _accessor_count(gltf, attrs.get("POSITION"))
            vertices += vert_count
            if prim.get("indices") is not None:
                idx_count = _accessor_count(gltf, prim["indices"])
                indices += idx_count
                triangles += idx_count // 3
            else:
                indices += vert_count
                triangles += vert_count // 3

    animations = (
        gltf.get("animations") if isinstance(gltf.get("animations"), list) else []
    )
    animation_names: list[str] = []
    for i, anim in enumerate(animations):
        if isinstance(anim, dict) and isinstance(anim.get("name"), str) and anim["name"]:
            animation_names.append(anim["name"])
        else:
            animation_names.append(f"<unnamed #{i}>")

    rigged = len(skins) > 0 and len(joint_set) > 0
    return {
        "skins": len([s for s in skins if isinstance(s, dict)]),
        "joints": len(joint_set),
        "joint_names": joint_names,
        "meshes": len([m for m in meshes if isinstance(m, dict)]),
        "primitives": primitives,
        "joints0_primitives": joints0_primitives,
        "weights0_primitives": weights0_primitives,
        "verts": vertices,
        "indices": indices,
        "triangles": triangles,
        "animations": animation_names,
        "rigged": rigged,
    }


def find_glbs(search_dir: Path) -> list[Path]:
    """All .glb files under search_dir (recursive), sorted by path."""
    if not search_dir.is_dir():
        return []
    return sorted(
        (
            p
            for p in search_dir.rglob("*")
            if p.is_file() and p.suffix.lower() == ".glb"
        ),
        key=lambda p: str(p),
    )


def poll_for_glbs(
    search_dir: Path, wait_seconds: float, poll_interval: float
) -> list[Path]:
    """Poll until a non-empty .glb appears or the wait budget expires."""
    deadline = time.monotonic() + max(wait_seconds, 0.0)
    while True:
        found = find_glbs(search_dir)
        # Ignore zero-byte placeholders from an in-progress download.
        usable = [p for p in found if _file_size(p) > 0]
        chosen = usable or found
        if chosen:
            return chosen
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return []
        time.sleep(min(max(poll_interval, 0.05), remaining))


def _file_size(path: Path) -> int:
    try:
        return path.stat().st_size
    except OSError:
        return 0


def _display_path(path: Path, root: Path) -> str:
    try:
        return path.relative_to(root).as_posix()
    except ValueError:
        return str(path)


def print_state_lines(matched: dict[str, str | None], indent: str = "") -> None:
    for key, label, _synonyms in REQUIRED_STATES:
        hit = matched.get(key)
        if hit is not None:
            print(f"{indent}PASS     {label} (animation: {hit!r})")
        else:
            print(f"{indent}MISSING  {label} (warning: no matching animation)")


def evaluate_glb(path: Path, root: Path) -> dict:
    """Parse and report one GLB; return its stats and state matches."""
    rel = _display_path(path, root)
    print(f"=== {rel} ===")
    result: dict = {
        "path": rel,
        "rigged": False,
        "parse_ok": False,
        "matched": {key: None for key, _l, _s in REQUIRED_STATES},
        "stats": None,
    }
    try:
        data = path.read_bytes()
    except OSError as exc:
        print(f"ERROR cannot read GLB: {exc}")
        return result
    try:
        gltf = parse_glb(data)
    except ValueError as exc:
        print(f"ERROR GLB does not parse: {exc}")
        return result

    stats = rig_stats(gltf)
    result["parse_ok"] = True
    result["stats"] = stats
    result["rigged"] = bool(stats["rigged"])
    matched = match_states(stats["animations"])
    result["matched"] = matched

    print(
        f"rig stats: joints={stats['joints']} verts={stats['verts']} "
        f"meshes={stats['meshes']} primitives={stats['primitives']} "
        f"skins={stats['skins']} indices={stats['indices']} "
        f"triangles={stats['triangles']}"
    )
    print(
        f"skinned: {'yes' if stats['rigged'] else 'no'} "
        f"(JOINTS_0 primitives={stats['joints0_primitives']}, "
        f"WEIGHTS_0 primitives={stats['weights0_primitives']})"
    )
    if stats["rigged"] and stats["joints0_primitives"] == 0:
        print(
            "WARNING skins/joints present but no primitive has JOINTS_0 "
            "attributes (mesh may not actually skin)"
        )
    if stats["joint_names"]:
        preview = ", ".join(stats["joint_names"][:10])
        suffix = ", ..." if len(stats["joint_names"]) > 10 else ""
        print(f"joint names: {preview}{suffix}")
    anims = stats["animations"]
    print(f"animations ({len(anims)}): {', '.join(anims) if anims else '(none)'}")
    print_state_lines(matched)
    print()
    return result


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description=(
            "Verify rigged human GLBs under assets/humans-cc0/ and check "
            "required animation states (idle/walk/run/crouch/jump/melee/"
            "gun-fire/reload/death) by fuzzy name match."
        )
    )
    parser.add_argument(
        "--root",
        type=Path,
        default=None,
        help="project root containing assets/ (default: parent of scripts/)",
    )
    parser.add_argument(
        "--dir",
        "--search-dir",
        dest="search_dir",
        type=Path,
        default=None,
        help=(
            "directory to search recursively for .glb files "
            "(default: <root>/assets/humans-cc0; relative paths are "
            "interpreted relative to --root)"
        ),
    )
    parser.add_argument(
        "--wait-seconds",
        "--timeout",
        "--poll-timeout",
        dest="wait_seconds",
        type=float,
        default=DEFAULT_WAIT_SECONDS,
        help=(
            "seconds to poll for GLBs to appear before giving up "
            f"(default: {DEFAULT_WAIT_SECONDS:g} = 3 minutes)"
        ),
    )
    parser.add_argument(
        "--poll-interval",
        type=float,
        default=DEFAULT_POLL_INTERVAL,
        help=f"seconds between polls (default: {DEFAULT_POLL_INTERVAL:g})",
    )
    parser.add_argument(
        "--no-wait",
        action="store_true",
        help="do not poll; check once and exit (equivalent to --wait-seconds 0)",
    )
    args = parser.parse_args(argv)

    root = (
        args.root.resolve()
        if args.root is not None
        else Path(__file__).resolve().parent.parent
    )
    if args.search_dir is not None:
        search_dir = (
            args.search_dir
            if args.search_dir.is_absolute()
            else root / args.search_dir
        )
    else:
        search_dir = root / "assets" / "humans-cc0"

    wait = 0.0 if args.no_wait else max(float(args.wait_seconds), 0.0)
    interval = float(args.poll_interval) if float(args.poll_interval) > 0 else 0.05

    print(
        f"Searching for GLBs under {search_dir} "
        f"(polling up to {wait:g}s every {interval:g}s)"
    )
    glbs = poll_for_glbs(search_dir, wait, interval)
    if not glbs:
        print(f"No .glb files found under {search_dir} after polling up to {wait:g}s.")
        print()
        print("=== OVERALL (rigged models) ===")
        print_state_lines({key: None for key, _l, _s in REQUIRED_STATES})
        print()
        for _key, label, _syn in REQUIRED_STATES:
            print(f"WARNING missing animation for state {label!r} (no GLB found)")
        print()
        print(
            "RESULT: FAIL no GLB found under assets/humans-cc0/ "
            "(no rigged skinned model)"
        )
        return 1

    print(f"Found {len(glbs)} GLB(s):")
    for path in glbs:
        print(f"  - {_display_path(path, root)}")
    print()

    results = [evaluate_glb(path, root) for path in glbs]
    rigged_results = [r for r in results if r["rigged"]]
    overall: dict[str, str | None] = {}
    for key, _label, _syn in REQUIRED_STATES:
        hit = None
        for r in rigged_results:
            if r["matched"].get(key) is not None:
                hit = r["matched"][key]
                break
        overall[key] = hit

    print("=== OVERALL (rigged models) ===")
    if rigged_results:
        print_state_lines(overall)
    else:
        print("No rigged skinned model found; overall states are MISSING:")
        print_state_lines({key: None for key, _l, _s in REQUIRED_STATES})
    print()

    warnings: list[str] = []
    for r in results:
        if not r["parse_ok"]:
            warnings.append(f"{r['path']}: GLB does not parse (see ERROR above)")
        elif not r["rigged"]:
            warnings.append(
                f"{r['path']}: not a rigged skinned model "
                "(no skins[] with joints)"
            )
    for key, label, _syn in REQUIRED_STATES:
        if overall.get(key) is None:
            warnings.append(f"missing animation for state {label!r}")
    for warning in warnings:
        print(f"WARNING {warning}")
    if warnings:
        print()

    if rigged_results:
        missing = [label for key, label, _s in REQUIRED_STATES if overall.get(key) is None]
        if missing:
            print(
                f"RESULT: PASS rigged skinned model found in "
                f"{len(rigged_results)} GLB(s); {len(missing)} required "
                f"animation state(s) missing (warnings above): "
                f"{', '.join(missing)}"
            )
        else:
            print(
                f"RESULT: PASS rigged skinned model found in "
                f"{len(rigged_results)} GLB(s); all required animation "
                "states present"
            )
        return 0

    print(
        "RESULT: FAIL no rigged skinned model found "
        "(need skins[] with joints > 0 in a parseable GLB)"
    )
    return 1


if __name__ == "__main__":
    sys.exit(main())

#!/usr/bin/env python3
"""Analyze run/walk/punch motion in a KayKit-style GLB (stdlib only).

Parses a binary glTF (.glb) file, samples three animation clips
(Running_A, Walking_A, Unarmed_Melee_Attack_Punch_A by default) and prints
a concise motion report:

* per-joint angular-velocity peaks (deg/s) from successive rotation keys
* hips Y range (world, meters in GLB units)
* hand.r forward reach over time: world Z and Z relative to hips,
  obtained by forward kinematics over the node hierarchy using the
  clip's TRS channels (bind TRS where a channel is absent). Front is +Z.
* punch impact time = time of maximum hand.r Z relative to hips
  (parabolically refined), plus hand-speed peak and the time reach first
  exceeds 90% of its maximum
* run/walk cadence from leg-swing zero crossings: foot.r/foot.l world Z
  relative to hips crosses zero once per forward swing per leg; steps/s
  sums both legs' forward crossings over the clip duration.

Usage:
    python3 scripts/analyze-run-punch.py [GLB_PATH] [--samples N]
                                           [--all-joints] [--clip NAME ...]

GLB_PATH defaults to assets/humans-cc0/kaykit-adventurers-1.0/characters/
Knight.glb, resolved against the current directory first and then the
project root (parent of scripts/). Reach/Y values are raw GLB meters;
the game scales the Knight by ~0.756 to 1.75 m, hence the scaled reach
shown for the punch clip.
"""

from __future__ import annotations

import argparse
import bisect
import json
import math
import struct
import sys
from pathlib import Path

DEFAULT_CLIPS = ("Running_A", "Walking_A", "Unarmed_Melee_Attack_Punch_A")
DEFAULT_REL = "assets/humans-cc0/kaykit-adventurers-1.0/characters/Knight.glb"
GAME_SCALE = 0.756  # Knight scaled to 1.75 m in game (see project context)
MELEE_WINDOW_S = 0.55  # Bots MELEE_ANIM_TIME truncation window, for reference

CHARS = {5120: ("b", 1), 5121: ("B", 1), 5122: ("h", 2),
         5123: ("H", 2), 5125: ("I", 4), 5126: ("f", 4)}
TYPE_COUNT = {"SCALAR": 1, "VEC2": 2, "VEC3": 3, "VEC4": 4,
              "MAT2": 4, "MAT3": 9, "MAT4": 16}


# ---------------------------------------------------------------- GLB I/O

def load_glb(path: Path):
    data = path.read_bytes()
    if len(data) < 12 or data[:4] != b"glTF":
        raise ValueError(f"{path}: not a binary glTF file (bad magic)")
    version, _total = struct.unpack_from("<II", data, 4)
    if version != 2:
        raise ValueError(f"{path}: unsupported glTF version {version}")
    gltf, bin_chunk, off = None, b"", 12
    while off + 8 <= len(data):
        clen, ctype = struct.unpack_from("<I4s", data, off)
        payload = data[off + 8:off + 8 + clen]
        if ctype == b"JSON":
            gltf = json.loads(payload.decode("utf-8"))
        elif ctype == b"BIN\x00":
            bin_chunk = payload
        off += 8 + clen
    if gltf is None:
        raise ValueError(f"{path}: missing JSON chunk")
    buffers = gltf.get("buffers", [])
    if buffers and buffers[0].get("uri"):
        raise ValueError("external buffer URI not supported (expected BIN chunk)")
    return gltf, bin_chunk


def read_accessor(gltf, bin_chunk, idx):
    """Return list of tuples (or floats for SCALAR) for an accessor."""
    acc = gltf["accessors"][idx]
    if "sparse" in acc:
        raise ValueError(f"accessor {idx}: sparse accessors not supported")
    comp_fmt, comp_size = CHARS[acc["componentType"]]
    ncomp = TYPE_COUNT[acc["type"]]
    count = acc["count"]
    bv = gltf["bufferViews"][acc["bufferView"]]
    base = bv.get("byteOffset", 0) + acc.get("byteOffset", 0)
    stride = bv.get("byteStride", comp_size * ncomp)
    normalized = acc.get("normalized", False)
    fmt = "<" + comp_fmt * ncomp
    out = []
    for i in range(count):
        vals = struct.unpack_from(fmt, bin_chunk, base + i * stride)
        if normalized and acc["componentType"] != 5126:
            bits = {5120: 127, 5121: 255, 5122: 32767, 5123: 65535, 5125: 4294967295}[acc["componentType"]]
            signed_unsigned = acc["componentType"] in (5121, 5123, 5125)
            vals = tuple(max(v / bits, -1.0) if not signed_unsigned else v / bits for v in vals)
        out.append(vals[0] if ncomp == 1 else vals)
    return out


# ---------------------------------------------------------------- math

def quat_norm(q):
    n = math.sqrt(sum(c * c for c in q))
    if n < 1e-12:
        return (0.0, 0.0, 0.0, 1.0)
    return tuple(c / n for c in q)


def quat_to_mat3(q):
    x, y, z, w = quat_norm(q)
    return [
        [1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w)],
        [2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w)],
        [2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)],
    ]


def mat_mul(a, b):
    return [[sum(a[i][k] * b[k][j] for k in range(4)) for j in range(4)] for i in range(4)]


def mat_point(m, v):
    return tuple(m[i][0] * v[0] + m[i][1] * v[1] + m[i][2] * v[2] + m[i][3] for i in range(3))


def local_mat(t, r, s):
    rot = quat_to_mat3(r)
    m = [[rot[i][j] * s[j] for j in range(3)] + [t[i]] for i in range(3)]
    m.append([0.0, 0.0, 0.0, 1.0])
    return m


def matrix_node_mat(vals):
    """glTF node matrix is column-major -> row-major 4x4."""
    return [[vals[j * 4 + i] for j in range(4)] for i in range(4)]


def slerp(q0, q1, f):
    a, b = quat_norm(q0), quat_norm(q1)
    dot = sum(x * y for x, y in zip(a, b))
    if dot < 0:
        b = tuple(-c for c in b)
        dot = -dot
    if dot > 0.9995:
        return quat_norm(tuple(a[i] + f * (b[i] - a[i]) for i in range(4)))
    theta = math.acos(min(1.0, dot))
    sin_t = math.sin(theta)
    wa, wb = math.sin((1 - f) * theta) / sin_t, math.sin(f * theta) / sin_t
    return tuple(wa * a[i] + wb * b[i] for i in range(4))


# ---------------------------------------------------------------- clip model

class Channel:
    __slots__ = ("times", "values", "interp", "is_quat")

    def __init__(self, times, values, interp, is_quat):
        self.times, self.values, self.interp, self.is_quat = times, values, interp, is_quat

    def sample(self, t):
        times, values = self.times, self.values
        if t <= times[0]:
            return values[0]
        if t >= times[-1]:
            return values[-1]
        i = bisect.bisect_right(times, t) - 1
        if self.interp == "STEP" or times[i + 1] == times[i]:
            return values[i]
        f = (t - times[i]) / (times[i + 1] - times[i])
        if self.is_quat:
            return slerp(values[i], values[i + 1], f)
        return tuple(values[i][k] + f * (values[i + 1][k] - values[i][k])
                     for k in range(len(values[i])))


class Rig:
    def __init__(self, gltf, bin_chunk):
        self.gltf, self.bin = gltf, bin_chunk
        self.nodes = gltf.get("nodes", [])
        self.parent = {}
        for i, n in enumerate(self.nodes):
            for c in n.get("children", []):
                self.parent[c] = i
        self._depth = {}
        self.name_to_idx = {}
        for i, n in enumerate(self.nodes):
            if n.get("name"):
                self.name_to_idx.setdefault(n["name"], i)
        self.joints = set()
        for skin in gltf.get("skins", []):
            self.joints.update(skin.get("joints", []))

    def depth(self, idx):
        if idx not in self._depth:
            p = self.parent.get(idx)
            self._depth[idx] = 0 if p is None else self.depth(p) + 1
        return self._depth[idx]

    def bind_trs(self, idx):
        n = self.nodes[idx]
        t = tuple(n.get("translation", (0.0, 0.0, 0.0)))
        r = tuple(n.get("rotation", (0.0, 0.0, 0.0, 1.0)))
        s = tuple(n.get("scale", (1.0, 1.0, 1.0)))
        return t, quat_norm(r), s

    def ancestors(self, idx):
        chain = []
        cur = idx
        while cur is not None:
            chain.append(cur)
            cur = self.parent.get(cur)
        return chain[::-1]

    def world_positions(self, pose, targets):
        """pose: {node_idx: (t, r, s) or None-for-bind}. Returns {idx: (x,y,z)}."""
        needed = set()
        for tg in targets:
            needed.update(self.ancestors(tg))
        world = {}
        for idx in sorted(needed, key=self.depth):
            style = pose.get(idx)
            if style is None and "matrix" in self.nodes[idx]:
                local = matrix_node_mat(self.nodes[idx]["matrix"])
            else:
                t, r, s = style if style is not None else self.bind_trs(idx)
                local = local_mat(t, r, s)
            p = self.parent.get(idx)
            world[idx] = mat_mul(world[p], local) if p in world else local
        return {tg: mat_point(world[tg], (0.0, 0.0, 0.0)) for tg in targets}


def build_clip(rig, anim):
    """channels: {(node,path): Channel}; duration; max key count."""
    channels, duration, max_keys = {}, 0.0, 0
    for ch in anim.get("channels", []):
        node, path = ch["target"]["node"], ch["target"]["path"]
        sampler = anim["samplers"][ch["sampler"]]
        times = read_accessor(rig.gltf, rig.bin, sampler["input"])
        values = read_accessor(rig.gltf, rig.bin, sampler["output"])
        interp = sampler.get("interpolation", "LINEAR")
        if interp == "CUBICSPLINE" and len(values) == 3 * len(times):
            values = values[1::3]  # value keys sit between tangents
            interp = "LINEAR"      # simplified Hermite -> linear between keys
        if not times or not values:
            continue
        channels[(node, path)] = Channel([float(x) for x in times], values,
                                         interp, path == "rotation")
        duration = max(duration, float(times[-1]))
        max_keys = max(max_keys, len(times))
    return {"name": anim.get("name", "?"), "channels": channels,
            "duration": duration, "max_keys": max_keys}


def pose_at(rig, clip, t):
    """Fully resolved (t,r,s) per animated node at time t; bind elsewhere."""
    animated = {}
    for (node, path), ch in clip["channels"].items():
        animated.setdefault(node, {})[path] = ch.sample(t)
    pose = {}
    for node, parts in animated.items():
        bt, br, bs = rig.bind_trs(node)
        pose[node] = (parts.get("translation", bt),
                      quat_norm(parts.get("rotation", br)) if "rotation" in parts else br,
                      parts.get("scale", bs))
    return pose


# ---------------------------------------------------------------- analysis

def angular_peaks(rig, clip):
    """{joint_name: (peak_deg_s, t_mid)} from successive rotation keys."""
    peaks = {}
    for (node, path), ch in clip["channels"].items():
        if path != "rotation" or len(ch.times) < 2:
            continue
        best, best_t = 0.0, 0.0
        for i in range(len(ch.times) - 1):
            dt = ch.times[i + 1] - ch.times[i]
            if dt <= 0:
                continue
            a, b = quat_norm(ch.values[i]), quat_norm(ch.values[i + 1])
            dot = min(1.0, abs(sum(x * y for x, y in zip(a, b))))
            vel = math.degrees(2.0 * math.acos(dot)) / dt
            if vel > best:
                best, best_t = vel, 0.5 * (ch.times[i] + ch.times[i + 1])
        name = rig.nodes[node].get("name", f"node{node}")
        if name not in peaks or best > peaks[name][0]:
            peaks[name] = (best, best_t)
    return peaks


def zero_crossings(times, signal):
    """[(t, direction)] direction +1 = neg->pos (forward swing), -1 = pos->neg."""
    out, prev_i, prev_s = [], None, 0.0
    for i, s in enumerate(signal):
        if s == 0.0:
            continue
        if prev_i is not None and (prev_s < 0) != (s < 0):
            f = prev_s / (prev_s - s)
            out.append((times[prev_i] + f * (times[i] - times[prev_i]),
                        1 if s > 0 else -1))
        prev_i, prev_s = i, s
    return out


def refine_peak(times, values, idx):
    """Parabolic refinement of a sampled maximum; returns (t, value)."""
    if 0 < idx < len(values) - 1:
        y0, y1, y2 = values[idx - 1], values[idx], values[idx + 1]
        den = y0 - 2 * y1 + y2
        if den < 0:
            off = 0.5 * (y0 - y2) / den  # in samples, clamp to [-1, 1]
            off = max(-1.0, min(1.0, off))
            dt = times[idx + 1] - times[idx]
            t = times[idx] + off * dt
            return t, y1 - 0.25 * (y0 - y2) * off
    return times[idx], values[idx]


def fmt_list(xs, prec=2):
    return "[" + ", ".join(f"{x:.{prec}f}" for x in xs) + "]"


def analyze_clip(rig, clip, n_samples, all_joints):
    name, dur = clip["name"], clip["duration"]
    peaks = angular_peaks(rig, clip)

    wanted = {n: rig.name_to_idx[n] for n in
              ("hips", "hand.r", "hand.l", "foot.r", "foot.l") if n in rig.name_to_idx}
    targets = list(wanted.values())
    n = max(9, n_samples)
    times = [dur * i / (n - 1) for i in range(n)] if dur > 0 else [0.0]
    series = {k: [] for k in wanted}
    for t in times:
        pos = rig.world_positions(pose_at(rig, clip, t), targets)
        for k, idx in wanted.items():
            series[k].append(pos[idx])

    hips = series.get("hips", [])
    hand_r = series.get("hand.r", [])
    hips_y = [p[1] for p in hips]
    hand_zrel = [h[2] - hp[2] for h, hp in zip(hand_r, hips)]
    hand_zabs = [p[2] for p in hand_r]

    print(f"\n== {name}  dur={dur:.3f}s  max_keys={clip['max_keys']}  "
          f"channels={len(clip['channels'])} ==")
    if hips_y:
        print(f"  hips Y: min={min(hips_y):.3f} max={max(hips_y):.3f} "
              f"range={max(hips_y) - min(hips_y):.3f} m (GLB)")
    if hand_zrel and times:
        imax = max(range(len(hand_zrel)), key=lambda i: hand_zrel[i])
        print(f"  hand.r Z rel hips: min={min(hand_zrel):.3f} max={max(hand_zrel):.3f} m "
              f"@t={times[imax]:.3f}s | abs Z max={max(hand_zabs):.3f} m")
        step = max(1, (len(times) - 1) // 12)
        pts = [(times[i], hand_zrel[i]) for i in range(0, len(times), step)]
        if pts[-1][0] != times[-1]:
            pts.append((times[-1], hand_zrel[-1]))
        print("  hand.r Zrel(t): " + " ".join(f"{t:.2f}:{z:+.2f}" for t, z in pts))

    # Angular velocity peaks: focused joints, plus overall top-3.
    focused = ["hips", "spine", "chest", "upperarm.r", "lowerarm.r",
               "upperarm.l", "lowerarm.l", "upperleg.r", "lowerleg.r",
               "upperleg.l", "lowerleg.l"]
    top = sorted(peaks.items(), key=lambda kv: -kv[1][0])[:3]
    print("  angular vel peaks (deg/s):")
    print("    top: " + "; ".join(f"{n} {v:.0f} @t={t:.2f}" for n, (v, t) in top))
    shown = focused if not all_joints else sorted(peaks)
    parts = [f"{n}={peaks[n][0]:.0f}@{peaks[n][1]:.2f}" for n in shown if n in peaks]
    if parts:
        print(f"    {'all joints' if all_joints else 'key joints'}: " + "; ".join(parts))

    low = name.lower()
    if "punch" in low and hand_zrel:
        imax = max(range(len(hand_zrel)), key=lambda i: hand_zrel[i])
        t_hit, z_hit = refine_peak(times, hand_zrel, imax)
        t90 = next((times[i] for i, z in enumerate(hand_zrel) if z >= 0.9 * z_hit), None)
        # Hand world speed from sampled FK positions (central differences).
        speed = [0.0] * len(times)
        for i in range(len(times)):
            a, b = max(0, i - 1), min(len(times) - 1, i + 1)
            if times[b] > times[a]:
                d = math.dist(hand_r[a], hand_r[b])
                speed[i] = d / (times[b] - times[a])
        ispeed = max(range(len(speed)), key=lambda i: speed[i])
        print(f"  PUNCH impact: t={t_hit:.3f}s ({100 * t_hit / dur if dur else 0:.1f}% of clip), "
              f"max hand.r Zrel={z_hit:.3f} m GLB ({z_hit * GAME_SCALE:.3f} m in-game x{GAME_SCALE:g})")
        print(f"    hand speed peak={speed[ispeed]:.2f} m/s GLB @t={times[ispeed]:.3f}s | "
              f"reach>=90% max from t={t90 if t90 is None else round(t90, 3)}s | "
              f"inside {MELEE_WINDOW_S:g}s melee window: "
              f"{'YES' if t_hit <= MELEE_WINDOW_S else 'NO'}")
    if "run" in low or "walk" in low:
        fwd_total = 0
        for side in ("r", "l"):
            foot, key = series.get(f"foot.{side}"), f"foot.{side}"
            if not foot or not hips:
                continue
            sig = [f[2] - h[2] for f, h in zip(foot, hips)]
            crossings = zero_crossings(times, sig)
            fwd = [t for t, d in crossings if d > 0]
            rev = [t for t, d in crossings if d < 0]
            fwd_total += len(fwd)
            print(f"  cadence {key}: Zrel zero-x fwd={fmt_list(fwd)} rev={fmt_list(rev)}")
        if dur > 0 and fwd_total:
            steps_s = fwd_total / dur
            print(f"  CADENCE: {fwd_total} forward swings in {dur:.3f}s -> "
                  f"{steps_s:.2f} steps/s (step period {1 / steps_s:.3f}s), "
                  f"{steps_s / 2:.2f} gait cycles/s")
        elif dur > 0:
            print(f"  CADENCE: no forward zero-crossing in {dur:.3f}s "
                  f"(clip may start/end mid-swing; inspect crossings above)")


def resolve_default():
    rel = Path(DEFAULT_REL)
    cwd_cand = Path.cwd() / rel
    if cwd_cand.exists():
        return cwd_cand
    root_cand = Path(__file__).resolve().parents[1] / rel
    return root_cand if root_cand.exists() else cwd_cand


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("glb", nargs="?", default=None,
                    help=f"GLB path (default: {DEFAULT_REL})")
    ap.add_argument("--samples", type=int, default=241,
                    help="FK sample points per clip (default 241)")
    ap.add_argument("--all-joints", action="store_true",
                    help="print angular-velocity peaks for every joint")
    ap.add_argument("--clip", action="append", dest="clips", metavar="NAME",
                    help="clip to analyze (repeat; default: the 3 run/walk/punch clips)")
    args = ap.parse_args(argv)

    path = Path(args.glb) if args.glb else resolve_default()
    if not path.exists():
        print(f"error: GLB not found: {path}", file=sys.stderr)
        return 2
    try:
        gltf, bin_chunk = load_glb(path)
    except (ValueError, struct.error, KeyError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2
    rig = Rig(gltf, bin_chunk)
    anims = {a.get("name"): a for a in gltf.get("animations", [])}
    print(f"File: {path}  nodes={len(rig.nodes)} joints={len(rig.joints)} "
          f"animations={len(anims)}")

    wanted_names = args.clips or list(DEFAULT_CLIPS)
    found = 0
    for cname in wanted_names:
        anim = anims.get(cname)
        if anim is None:
            print(f"\n== {cname}: MISSING ==", file=sys.stderr)
            continue
        found += 1
        analyze_clip(rig, build_clip(rig, anim), args.samples, args.all_joints)
    if not found:
        print("error: none of the requested clips were found", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())

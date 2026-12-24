#!/usr/bin/env python3
"""Analyze the embedded PNG texture atlas of a (KayKit) Knight .glb.

Stdlib only: GLB container parsing + PNG decoding via zlib.

Reports:
  * alpha histogram buckets
  * RGB mean for texels with alpha < 128 vs >= 128
  * per-group (Head / Body / ArmLeft / LegLeft) UV-rectangle texel stats:
    mean RGBA over all texels in the rect, and mean RGB over the
    alpha>=128 subset (the rect is a bounding box, so it also covers
    unused / transparent atlas gaps between UV islands)
  * simulated mip bleed: box-downsample the atlas 4x and 16x, then
    re-sample the downsampled texture at the level-0 opaque Head texels
    and compare their mean luminance against level 0. Transparent-black
    neighbours outside the Head islands drag the mip mean down.

glTF UVs have v=0 at the top of the image, and the decoded PNG's first
row is the top row, so image row = v * height directly (no flip here;
any flip is the renderer's upload choice).

Usage: analyze-textures.py [path-to-Knight.glb]
"""

import argparse
import json
import math
import struct
import sys
import zlib
from pathlib import Path

DEFAULT_REL = Path("assets/humans-cc0/kaykit-adventurers-1.0/characters/Knight.glb")
GROUPS = [
    ("Head", "Knight_Head"),
    ("Body", "Knight_Body"),
    ("ArmLeft", "Knight_ArmLeft"),
    ("LegLeft", "Knight_LegLeft"),
]


# ---------------------------------------------------------------- PNG decode

_CHANNELS = {0: 1, 2: 3, 3: 1, 4: 2, 6: 4}
_ADAM7 = [(0, 0, 8, 8), (4, 0, 8, 8), (0, 4, 4, 8), (2, 0, 4, 4),
          (0, 2, 2, 4), (1, 0, 2, 2), (0, 1, 1, 2)]


def _paeth(a, b, c):
    p = a + b - c
    pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
    if pa <= pb and pa <= pc:
        return a
    if pb <= pc:
        return b
    return c


def decode_png(data):
    """Decode an 8-bit (or sub-byte / 16-bit-high-byte) PNG to RGBA bytes.

    Returns (width, height, bytearray RGBA row-major, info-string).
    Supports color types 0/2/3/4/6 and Adam7 interlacing.
    """
    if data[:8] != b"\x89PNG\r\n\x1a\n":
        raise ValueError("not a PNG file")
    pos = 8
    idat = bytearray()
    plte = trns = None
    trns_rgb = None
    width = height = bit_depth = color_type = interlace = None
    while pos + 8 <= len(data):
        length, ctype = struct.unpack_from(">I4s", data, pos)
        chunk = data[pos + 8:pos + 8 + length]
        pos += 12 + length
        if ctype == b"IHDR":
            (width, height, bit_depth, color_type,
             _comp, _filt, interlace) = struct.unpack(">IIBBBBB", chunk)
        elif ctype == b"PLTE":
            plte = chunk
        elif ctype == b"tRNS":
            trns = chunk
        elif ctype == b"IDAT":
            idat += chunk
        elif ctype == b"IEND":
            break
    if width is None:
        raise ValueError("PNG missing IHDR")
    if color_type == 3 and plte is None:
        raise ValueError("palette PNG missing PLTE")
    if color_type == 2 and trns is not None and len(trns) == 6:
        trns_rgb = struct.unpack(">HHH", trns)
    raw = zlib.decompress(bytes(idat))
    channels = _CHANNELS[color_type]
    out = bytearray(width * height * 4)
    passes = [(0, 0, 1, 1, width, height)] if not interlace else []
    if interlace:
        for x0, y0, dx, dy in _ADAM7:
            pw = max(0, (width - x0 + dx - 1) // dx) if width > x0 else 0
            ph = max(0, (height - y0 + dy - 1) // dy) if height > y0 else 0
            passes.append((x0, y0, dx, dy, pw, ph))
    cursor = 0
    for x0, y0, dx, dy, pw, ph in passes:
        if pw == 0 or ph == 0:
            continue
        bpp = max(1, (channels * bit_depth + 7) // 8)
        rowbytes = (pw * channels * bit_depth + 7) // 8
        # Unfilter this pass.
        filt = bytearray(ph * rowbytes)
        for y in range(ph):
            f = raw[cursor]
            cursor += 1
            line = raw[cursor:cursor + rowbytes]
            cursor += rowbytes
            start = y * rowbytes
            prev = start - rowbytes
            if f == 0:
                filt[start:start + rowbytes] = line
            elif f == 1:
                for i in range(rowbytes):
                    a = filt[start + i - bpp] if i >= bpp else 0
                    filt[start + i] = (line[i] + a) & 0xFF
            elif f == 2:
                for i in range(rowbytes):
                    b = filt[prev + i] if y else 0
                    filt[start + i] = (line[i] + b) & 0xFF
            elif f == 3:
                for i in range(rowbytes):
                    a = filt[start + i - bpp] if i >= bpp else 0
                    b = filt[prev + i] if y else 0
                    filt[start + i] = (line[i] + ((a + b) // 2)) & 0xFF
            elif f == 4:
                for i in range(rowbytes):
                    a = filt[start + i - bpp] if i >= bpp else 0
                    b = filt[prev + i] if y else 0
                    c = filt[prev + i - bpp] if (y and i >= bpp) else 0
                    filt[start + i] = (line[i] + _paeth(a, b, c)) & 0xFF
            else:
                raise ValueError(f"bad PNG filter {f}")
        # Expand samples to RGBA.
        maxval = (1 << bit_depth) - 1
        for py in range(ph):
            row_start = py * rowbytes
            oy = y0 + py * dy
            for px in range(pw):
                ox = x0 + px * dx
                if bit_depth == 8:
                    base = row_start + px * channels
                    vals = filt[base:base + channels]
                elif bit_depth == 16:
                    base = row_start + px * channels * 2
                    vals = [filt[base + 2 * i] for i in range(channels)]
                else:  # sub-byte, single channel (gray / palette)
                    bitpos = px * bit_depth
                    byte = filt[row_start + bitpos // 8]
                    shift = 8 - bit_depth - (bitpos % 8)
                    v = (byte >> shift) & maxval
                    vals = [v * 255 // maxval]
                o = (oy * width + ox) * 4
                if color_type == 6:
                    out[o:o + 4] = vals
                elif color_type == 2:
                    out[o:o + 3] = vals
                    out[o + 3] = 0 if (trns_rgb and tuple(vals) ==
                                       tuple(v >> 8 if bit_depth == 16 else v
                                             for v in trns_rgb)) else 255
                elif color_type == 4:
                    out[o] = out[o + 1] = out[o + 2] = vals[0]
                    out[o + 3] = vals[1]
                elif color_type == 0:
                    out[o] = out[o + 1] = out[o + 2] = vals[0]
                    out[o + 3] = 0 if (trns is not None and len(trns) == 2 and
                                       bit_depth == 8 and
                                       vals[0] == trns[1]) else 255
                else:  # palette (sub-byte vals were scaled to 0..255 above)
                    idx = vals[0] * maxval // 255 if bit_depth < 8 else vals[0]
                    out[o] = plte[idx * 3]
                    out[o + 1] = plte[idx * 3 + 1]
                    out[o + 2] = plte[idx * 3 + 2]
                    out[o + 3] = trns[idx] if (trns and idx < len(trns)) else 255
    info = f"color_type={color_type} bit_depth={bit_depth} interlaced={interlace}"
    return width, height, out, info


# ------------------------------------------------------------------- GLB read

def load_glb(path):
    data = Path(path).read_bytes()
    if data[:4] != b"glTF":
        raise ValueError(f"{path}: not a GLB (bad magic)")
    _ver, _len = struct.unpack_from("<II", data, 4)
    off = 12
    gltf = bin_data = None
    while off + 8 <= len(data):
        clen, ctype = struct.unpack_from("<II", data, off)
        off += 8
        chunk = data[off:off + clen]
        off += clen
        if ctype == 0x4E4F534A:  # JSON
            gltf = json.loads(chunk.decode("utf-8").rstrip("\x00"))
        elif ctype == 0x004E4942:  # BIN\0
            bin_data = chunk
    if gltf is None or bin_data is None:
        raise ValueError(f"{path}: GLB missing JSON or BIN chunk")
    return gltf, bin_data


def embedded_image(gltf, bin_data):
    # Prefer the material's baseColorTexture source, else images[0].
    src = None
    for mat in gltf.get("materials", []):
        tex = (mat.get("pbrMetallicRoughness") or {}).get("baseColorTexture")
        if tex is not None:
            src = gltf["textures"][tex["index"]].get("source")
            break
    if src is None and gltf.get("images"):
        src = 0
    img = gltf["images"][src]
    if "bufferView" not in img:
        raise ValueError(f"image {src} is external / data-URI, unsupported")
    bv = gltf["bufferViews"][img["bufferView"]]
    off = bv.get("byteOffset", 0)
    return bin_data[off:off + bv["byteLength"]], img.get("name", "?")


_COMP = {5120: ("b", 1), 5121: ("B", 1), 5122: ("h", 2),
         5123: ("H", 2), 5125: ("I", 4), 5126: ("f", 4)}
_TYPE_N = {"SCALAR": 1, "VEC2": 2, "VEC3": 3, "VEC4": 4, "MAT4": 16}


def read_accessor(gltf, bin_data, idx):
    acc = gltf["accessors"][idx]
    bv = gltf["bufferViews"][acc["bufferView"]]
    fmt_char, esize = _COMP[acc["componentType"]]
    ncomp = _TYPE_N[acc["type"]]
    stride = bv.get("byteStride") or esize * ncomp
    base = bv.get("byteOffset", 0) + acc.get("byteOffset", 0)
    fmt = "<" + fmt_char * ncomp
    return [struct.unpack_from(fmt, bin_data, base + i * stride)
            for i in range(acc["count"])]


# ------------------------------------------------------------------ statistics

def rect_stats(pix, w, x0, x1, y0, y1, acc):
    """Accumulate rect texels into acc dict (in place)."""
    for y in range(y0, y1):
        row = y * w * 4
        for x in range(x0, x1):
            i = row + x * 4
            r, g, b, a = pix[i], pix[i + 1], pix[i + 2], pix[i + 3]
            acc["n"] += 1
            acc["sr"] += r; acc["sg"] += g; acc["sb"] += b; acc["sa"] += a
            if a >= 128:
                acc["on"] += 1
                acc["osr"] += r; acc["osg"] += g; acc["osb"] += b; acc["osa"] += a


def new_acc():
    return dict(n=0, sr=0, sg=0, sb=0, sa=0, on=0, osr=0, osg=0, osb=0, osa=0)


def means(acc):
    if acc["n"] == 0:
        return None
    all_rgba = (acc["sr"] / acc["n"], acc["sg"] / acc["n"],
                acc["sb"] / acc["n"], acc["sa"] / acc["n"])
    opaque_rgb = None
    if acc["on"]:
        opaque_rgb = (acc["osr"] / acc["on"], acc["osg"] / acc["on"],
                      acc["osb"] / acc["on"], acc["osa"] / acc["on"])
    return all_rgba, opaque_rgb


def fmt4(t):
    return "(" + ", ".join(f"{v:.1f}" for v in t) + ")" if t else "n/a"


def luminance(rgb):
    return 0.299 * rgb[0] + 0.587 * rgb[1] + 0.114 * rgb[2]


def box_downsample(pix, w, h, factor):
    w2, h2 = w // factor, h // factor
    out = [0.0] * (w2 * h2 * 4)
    area = factor * factor
    for by in range(h2):
        for bx in range(w2):
            sr = sg = sb = sa = 0
            for fy in range(factor):
                row = ((by * factor + fy) * w + bx * factor) * 4
                for fx in range(factor):
                    i = row + fx * 4
                    sr += pix[i]; sg += pix[i + 1]; sb += pix[i + 2]; sa += pix[i + 3]
            o = (by * w2 + bx) * 4
            out[o] = sr / area; out[o + 1] = sg / area
            out[o + 2] = sb / area; out[o + 3] = sa / area
    return w2, h2, out


# ------------------------------------------------------------------------ main

def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("path", nargs="?", default=None,
                    help="Knight.glb path (default: assets/.../Knight.glb)")
    args = ap.parse_args(argv)
    if args.path:
        path = Path(args.path)
    else:
        candidates = [Path(__file__).resolve().parent.parent / DEFAULT_REL,
                      Path.cwd() / DEFAULT_REL]
        path = next((c for c in candidates if c.exists()), candidates[0])
    if not path.exists():
        print(f"error: not found: {path}", file=sys.stderr)
        return 2

    gltf, bin_data = load_glb(path)
    png_bytes, img_name = embedded_image(gltf, bin_data)
    w, h, pix, info = decode_png(png_bytes)
    total = w * h
    print(f"Knight atlas: {path}")
    print(f"image '{img_name}': {w}x{h} PNG {info} ({len(png_bytes)} bytes)")

    # Alpha histogram + alpha-split RGB means (single pass).
    buckets = [(0, 0), (1, 63), (64, 127), (128, 191), (192, 254), (255, 255)]
    hist = [0] * len(buckets)
    lo = new_acc()   # alpha < 128
    hi = new_acc()   # alpha >= 128
    for i in range(0, total * 4, 4):
        a = pix[i + 3]
        for bi, (blo, bhi) in enumerate(buckets):
            if blo <= a <= bhi:
                hist[bi] += 1
                break
        acc = hi if a >= 128 else lo
        acc["n"] += 1
        acc["sr"] += pix[i]; acc["sg"] += pix[i + 1]; acc["sb"] += pix[i + 2]
        acc["sa"] += a
    print("alpha histogram: " + " | ".join(
        f"{blo if blo == bhi else f'{blo}-{bhi}'}: {c} ({100.0 * c / total:.1f}%)"
        for (blo, bhi), c in zip(buckets, hist)))
    for label, acc in (("alpha<128 ", lo), ("alpha>=128", hi)):
        if acc["n"]:
            print(f"mean RGB {label}: "
                  f"({acc['sr']/acc['n']:.1f}, {acc['sg']/acc['n']:.1f}, "
                  f"{acc['sb']/acc['n']:.1f}) alpha_mean={acc['sa']/acc['n']:.1f} "
                  f"n={acc['n']} ({100.0*acc['n']/total:.1f}%)")
        else:
            print(f"mean RGB {label}: n/a (n=0, no texels in this range)")

    # Per-group UV-rect stats.
    nodes = {n.get("name"): n for n in gltf.get("nodes", [])}
    group_rects = {}   # label -> list[(x0,x1,y0,y1)]
    group_acc = {}
    print("per-group UV-rect texel means (rect = prim UV bounding box; "
          "boxes overlap and include non-island texels between islands):")
    for label, exact in GROUPS:
        node = nodes.get(exact)
        if node is None:  # fallback: any node ending in _<label>
            node = next((n for name, n in nodes.items()
                         if name and name.endswith("_" + label)), None)
        if node is None or "mesh" not in node:
            print(f"  {label}: NODE NOT FOUND")
            continue
        mesh = gltf["meshes"][node["mesh"]]
        acc = new_acc()
        rects = []
        uv_all = [float("inf"), float("-inf"), float("inf"), float("-inf")]
        nprim = 0
        for prim in mesh["primitives"]:
            uv_idx = prim.get("attributes", {}).get("TEXCOORD_0")
            if uv_idx is None:
                continue
            uvs = read_accessor(gltf, bin_data, uv_idx)
            umin = min(u[0] for u in uvs); umax = max(u[0] for u in uvs)
            vmin = min(u[1] for u in uvs); vmax = max(u[1] for u in uvs)
            uv_all = [min(uv_all[0], umin), max(uv_all[1], umax),
                      min(uv_all[2], vmin), max(uv_all[3], vmax)]
            x0 = max(0, min(w, int(umin * w)))
            x1 = max(x0 + 1, min(w, math.ceil(umax * w)))
            y0 = max(0, min(h, int(vmin * h)))
            y1 = max(y0 + 1, min(h, math.ceil(vmax * h)))
            rects.append((x0, x1, y0, y1))
            nprim += 1
            rect_stats(pix, w, x0, x1, y0, y1, acc)
        group_rects[label] = rects
        group_acc[label] = acc
        m = means(acc)
        if m is None:
            print(f"  {label}: no TEXCOORD_0 primitives")
            continue
        all_rgba, opaque_rgb = m
        print(f"  {label} (node={node.get('name')}, prims={nprim}, "
              f"u[{uv_all[0]:.3f},{uv_all[1]:.3f}] v[{uv_all[2]:.3f},{uv_all[3]:.3f}], "
              f"texels={acc['n']} ({100.0*acc['n']/total:.1f}% atlas), "
              f"opaque_frac={acc['on']/acc['n']:.2f}): "
              f"all RGBA={fmt4(all_rgba)} opaque RGBA={fmt4(opaque_rgb)}")

    # Simulated mip bleed on the Head group.
    print("mip bleed (box downsample; sampled at level-0 opaque Head texels):")
    head_acc = group_acc.get("Head")
    if head_acc and head_acc["on"]:
        _all, head_opaque0 = means(head_acc)
        lum0 = luminance(head_opaque0)
        print(f"  level0 opaque Head RGB={fmt4(head_opaque0[:3])} lum={lum0:.1f}")
        for factor in (4, 16):
            w2, h2, down = box_downsample(pix, w, h, factor)
            sr = sg = sb = sa = 0.0
            cnt = 0
            for (x0, x1, y0, y1) in group_rects.get("Head", []):
                for y in range(y0, y1):
                    row = y * w * 4
                    drow = (y // factor) * w2 * 4
                    for x in range(x0, x1):
                        if pix[row + x * 4 + 3] >= 128:
                            di = drow + (x // factor) * 4
                            sr += down[di]; sg += down[di + 1]
                            sb += down[di + 2]; sa += down[di + 3]
                            cnt += 1
            mip_rgb = (sr / cnt, sg / cnt, sb / cnt)
            lum = luminance(mip_rgb)
            dark = 100.0 * (lum / lum0 - 1.0) if lum0 > 0 else float("nan")
            if round(dark, 1) == 0:
                dark = 0.0  # avoid "-0.0%"
            # Literal rect-all mean at this mip level (edge blocks included).
            ra = new_acc()
            for (x0, x1, y0, y1) in group_rects.get("Head", []):
                bx0, bx1 = x0 // factor, min(w2, -(-x1 // factor))
                by0, by1 = y0 // factor, min(h2, -(-y1 // factor))
                for by in range(by0, by1):
                    drow = by * w2 * 4
                    for bx in range(bx0, bx1):
                        di = drow + bx * 4
                        ra["n"] += 1
                        ra["sr"] += down[di]; ra["sg"] += down[di + 1]
                        ra["sb"] += down[di + 2]; ra["sa"] += down[di + 3]
            rect_all = (ra["sr"] / ra["n"], ra["sg"] / ra["n"], ra["sb"] / ra["n"])
            print(f"  mip{factor}x ({w2}x{h2}): opaque-sample RGB={fmt4(mip_rgb)} "
                  f"alpha={sa/cnt:.1f} lum={lum:.1f} ({dark:+.1f}% vs level0) | "
                  f"rect-all RGB={fmt4(rect_all)} "
                  f"lum {100.0*(luminance(rect_all)/luminance(head_acc_all(head_acc))-1.0):+.1f}%")
    else:
        print("  Head opaque texels: none found")
    return 0


def head_acc_all(acc):
    m = means(acc)
    return m[0][:3] if m else (0.0, 0.0, 0.0)


if __name__ == "__main__":
    raise SystemExit(main())

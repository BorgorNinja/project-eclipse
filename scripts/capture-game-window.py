#!/usr/bin/env python3
"""Capture a single X11 window DIRECTLY to a PNG file.

Why direct: ``XGetImage`` on the window's own drawable reads that window's
contents and therefore bypasses the root-window pixmap / compositor path
that can yield black frames for (e.g. OpenGL) windows.  No root-window
screenshot, no compositor, no launching or killing of the target program.

How the window is found (in order):
  1. ``--window-id`` if given.
  2. python-xlib EWMH: ``_NET_CLIENT_LIST_STACKING`` (topmost first) then
     ``_NET_CLIENT_LIST`` on the root window, matching ``_NET_WM_NAME``
     (UTF8_STRING, falling back to ``WM_NAME`` via ``get_wm_name()``).
     Exact title match wins, then substring, then case-insensitive substring.
  3. Fallback: ``wmctrl -lGJ`` (JSON, newer wmctrl); if that is unsupported
     (e.g. wmctrl 1.07 has no ``-J``), ``wmctrl -lG`` and then ``wmctrl -l``.

Capture: the window is mapped if it is not already viewable, then
``get_image(0, 0, width, height, ZPixmap, ZPixmapMask)`` is issued on the
window drawable.  In C terms this is
``XGetImage(dpy, win, 0, 0, w, h, AllPlanes /* ZPixmapMask */, ZPixmap)``;
python-xlib takes ``(x, y, width, height, format, plane_mask)``, so the
plane mask is the Card32 all-planes value ``0xFFFFFFFF`` (``ZPixmapMask``
below).  Depth 24/32 pixels arrive as BGRX and are converted to RGB.

The PNG is written with a minimal stdlib encoder (``zlib`` + CRC32 chunks);
no Pillow or other third-party imaging library is required.

Requires: python3, python-xlib (``import Xlib``), a running X11 ``$DISPLAY``
(``wmctrl`` only for the fallback path).

Examples:
    # Default: capture the game window
    scripts/capture-game-window.py --out /tmp/opencode/game.png

    # Any window by title, or by id (decimal or 0x...):
    scripts/capture-game-window.py --title Terminal --out /tmp/opencode/capture-test.png
    scripts/capture-game-window.py --window-id 0x04a00003 --out /tmp/opencode/win.png

    # Just list candidate windows/titles and exit:
    scripts/capture-game-window.py --list
"""

import argparse
import binascii
import json
import struct
import subprocess
import sys
import zlib
from pathlib import Path

# C's AllPlanes / ZPixmapMask ("every plane") as a CARD32 plane_mask for
# python-xlib's Window.get_image(x, y, w, h, format, plane_mask).
ZPixmapMask = 0xFFFFFFFF

DEFAULT_TITLE = "Project Eclipse"


# --------------------------------------------------------------------------
# Minimal PNG encoder (stdlib zlib only)
# --------------------------------------------------------------------------

def _png_chunk(chunk_type: bytes, data: bytes) -> bytes:
    crc = binascii.crc32(chunk_type + data) & 0xFFFFFFFF
    return struct.pack(">I", len(data)) + chunk_type + data + struct.pack(">I", crc)


def write_png(path, width: int, height: int, rgb: bytes) -> None:
    """Write 8-bit RGB pixels (row-major, 3 bytes/pixel, no padding) as PNG."""
    if len(rgb) != width * height * 3:
        raise ValueError(
            f"RGB buffer is {len(rgb)} bytes, expected {width * height * 3} "
            f"for {width}x{height}"
        )
    # One scanline per row, filter type 0 (None) -- simple and valid.
    row_len = width * 3
    raw = b"".join(b"\x00" + rgb[y * row_len:(y + 1) * row_len] for y in range(height))
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)  # color type 2 = RGB
    png = (
        b"\x89PNG\r\n\x1a\n"
        + _png_chunk(b"IHDR", ihdr)
        + _png_chunk(b"IDAT", zlib.compress(raw, level=6))
        + _png_chunk(b"IEND", b"")
    )
    path = Path(path)
    if path.parent and str(path.parent) not in ("", "."):
        path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(png)


# --------------------------------------------------------------------------
# Pixel conversion: X ZPixmap BGRX (depth 24/32) -> RGB
# --------------------------------------------------------------------------

def bgrx_to_rgb(data: bytes, width: int, height: int, depth: int) -> bytes:
    """Convert XGetImage ZPixmap data to packed RGB.

    Depth 24 and 32 are both normally delivered as 4 bytes/pixel (B,G,R,X);
    a packed 3 bytes/pixel stream is also accepted.  Rows padded to a
    4-byte boundary are handled by deriving the stride from the buffer
    length.  Anything else is rejected rather than silently mis-decoded.
    """
    if depth not in (24, 32):
        raise ValueError(f"unsupported window depth {depth} (expected 24 or 32)")

    npixels = width * height
    if len(data) == npixels * 4:
        bpp, stride = 4, width * 4
    elif len(data) == npixels * 3:
        bpp, stride = 3, width * 3
    else:
        # Scanline-padded variants: 4bpp needs no padding; packed 3bpp rows
        # are padded up to a multiple of 4 bytes by X.
        padded3 = ((width * 3 + 3) // 4) * 4
        if len(data) == padded3 * height:
            bpp, stride = 3, padded3
        else:
            raise ValueError(
                f"unexpected image data length {len(data)} for {width}x{height} "
                f"depth {depth} (expected {npixels * 4} or {npixels * 3} bytes)"
            )

    rgb = bytearray(npixels * 3)
    for y in range(height):
        row_src = data[y * stride:(y + 1) * stride]
        row_dst_start = y * width * 3
        rgb[row_dst_start + 0:row_dst_start + width * 3:3] = row_src[2::bpp]  # R <- byte 2
        rgb[row_dst_start + 1:row_dst_start + width * 3:3] = row_src[1::bpp]  # G <- byte 1
        rgb[row_dst_start + 2:row_dst_start + width * 3:3] = row_src[0::bpp]  # B <- byte 0
    return bytes(rgb)


# --------------------------------------------------------------------------
# Window discovery
# --------------------------------------------------------------------------

def pick_match(candidates, title):
    """candidates: iterable of (window_id:int, name:str).

    Preference order: exact match, substring, case-insensitive substring --
    each in the caller's priority order (e.g. topmost window first).
    Returns the winning (id, name) or None.
    """
    cands = list(candidates)
    for pred in (
        lambda n: n == title,
        lambda n: title in n,
        lambda n: title.lower() in n.lower(),
    ):
        for wid, name in cands:
            if name and pred(name):
                return wid, name
    return None


def _decode_prop_value(value):
    if value is None:
        return ""
    if isinstance(value, bytes):
        return value.decode("utf-8", errors="replace")
    return str(value)


def xlib_window_candidates(display):
    """[(id, title), ...] topmost-first, via EWMH client-list properties."""
    from Xlib import X

    root = display.screen().root
    ordered_ids = []
    seen = set()
    # _NET_CLIENT_LIST_STACKING is bottom-to-top; reversed = topmost first.
    for atom_name, reverse in (
        ("_NET_CLIENT_LIST_STACKING", True),
        ("_NET_CLIENT_LIST", True),
    ):
        try:
            atom = display.intern_atom(atom_name)
            prop = root.get_full_property(atom, X.AnyPropertyType)
            ids = list(prop.value) if prop is not None and prop.value else []
        except Exception:
            ids = []
        if reverse:
            ids.reverse()
        for wid in ids:
            if wid not in seen:
                seen.add(wid)
                ordered_ids.append(wid)

    utf8_atom = display.intern_atom("UTF8_STRING")
    net_wm_name_atom = display.intern_atom("_NET_WM_NAME")
    candidates = []
    for wid in ordered_ids:
        win = display.create_resource_object("window", wid)
        name = ""
        try:
            prop = win.get_full_property(net_wm_name_atom, utf8_atom)
            if prop is not None:
                name = _decode_prop_value(prop.value)
        except Exception:
            pass
        if not name:
            try:
                name = win.get_wm_name() or ""
            except Exception:
                name = ""
        candidates.append((wid, name))
    return candidates


def _parse_window_id(text):
    return int(str(text).strip(), 0)


def wmctrl_window_candidates():
    """[(id, title), ...] via wmctrl; tries -lGJ, then -lG, then -l."""
    def run(args):
        try:
            r = subprocess.run(
                ["wmctrl"] + args, capture_output=True, text=True, timeout=10
            )
        except (OSError, subprocess.TimeoutExpired):
            return None
        return r.stdout if r.returncode == 0 else None

    # Preferred: JSON listing (wmctrl >= newer than 1.07).
    out = run(["-lGJ"])
    if out:
        try:
            entries = json.loads(out)
            cands = []
            for e in entries:
                wid_raw = e.get("id", e.get("window", e.get("win")))
                title = e.get("title", e.get("name", ""))
                if wid_raw is not None:
                    try:
                        cands.append((_parse_window_id(wid_raw), str(title)))
                    except (ValueError, TypeError):
                        continue
            if cands:
                return cands
        except (ValueError, TypeError, AttributeError):
            pass

    # Fallback: -lG  ->  id desktop x y width height host title...
    out = run(["-lG"])
    if out:
        cands = []
        for line in out.splitlines():
            parts = line.split(None, 7)
            if len(parts) < 8:
                continue
            try:
                cands.append((_parse_window_id(parts[0]), parts[7]))
            except ValueError:
                continue
        if cands:
            return cands

    # Last resort: -l  ->  id desktop host title...
    out = run(["-l"])
    if out:
        cands = []
        for line in out.splitlines():
            parts = line.split(None, 3)
            if len(parts) < 4:
                continue
            try:
                cands.append((_parse_window_id(parts[0]), parts[3]))
            except ValueError:
                continue
        return cands
    return []


def find_window(display, title):
    """Return (window_id, actual_title, xlib_candidates) or (None, '', cands)."""
    candidates = xlib_window_candidates(display)
    hit = pick_match(candidates, title)
    if hit:
        return hit[0], hit[1], candidates
    # EWMH found nothing matching -- try the wmctrl fallback before giving up.
    wm_cands = wmctrl_window_candidates()
    hit = pick_match(wm_cands, title)
    merged, seen = [], set()
    for wid, name in candidates + wm_cands:
        if wid not in seen:
            seen.add(wid)
            merged.append((wid, name))
    if hit:
        return hit[0], hit[1], merged
    return None, "", merged


# --------------------------------------------------------------------------
# Capture
# --------------------------------------------------------------------------

def parse_window_id(text):
    return int(text, 0)  # accepts decimal and 0x... hex


def capture_window(display, window_id):
    """Return (width, height, depth, rgb_bytes) captured directly from the window."""
    from Xlib import X

    win = display.create_resource_object("window", window_id)

    # Map the window if it is not already viewable, so XGetImage has a
    # drawable with contents; already-mapped windows are left untouched.
    try:
        if win.get_attributes().map_state != X.IsViewable:
            win.map()
            display.sync()
    except Exception as exc:  # pragma: no cover - proceed and let get_image judge
        print(f"warning: could not map window {window_id:#x}: {exc}", file=sys.stderr)

    geo = win.get_geometry()
    width, height, depth = int(geo.width), int(geo.height), int(geo.depth)
    if width <= 0 or height <= 0:
        raise RuntimeError(f"window {window_id:#x} has invalid geometry {width}x{height}")

    try:
        image = win.get_image(0, 0, width, height, X.ZPixmap, ZPixmapMask)
    except Exception:
        # Window may have been resized between get_geometry and get_image;
        # re-read geometry once and retry before failing.
        geo = win.get_geometry()
        width, height, depth = int(geo.width), int(geo.height), int(geo.depth)
        image = win.get_image(0, 0, width, height, X.ZPixmap, ZPixmapMask)

    img_depth = int(getattr(image, "depth", depth) or depth)
    rgb = bgrx_to_rgb(bytes(image.data), width, height, img_depth)
    return width, height, img_depth, rgb


def actual_title(display, window_id):
    win = display.create_resource_object("window", window_id)
    try:
        prop = win.get_full_property(
            display.intern_atom("_NET_WM_NAME"), display.intern_atom("UTF8_STRING")
        )
        name = _decode_prop_value(prop.value) if prop is not None else ""
    except Exception:
        name = ""
    if not name:
        try:
            name = win.get_wm_name() or ""
        except Exception:
            name = ""
    return name


# --------------------------------------------------------------------------
# CLI
# --------------------------------------------------------------------------

def main(argv=None):
    parser = argparse.ArgumentParser(
        description="Capture an X11 window directly via XGetImage (no root pixmap)."
    )
    parser.add_argument(
        "--title", default=DEFAULT_TITLE,
        help=f"window title to find (default: {DEFAULT_TITLE!r})",
    )
    parser.add_argument(
        "--out", default="project-eclipse-capture.png",
        help="output PNG path (default: project-eclipse-capture.png)",
    )
    parser.add_argument(
        "--window-id", type=parse_window_id, default=None,
        help="capture this window id directly (decimal or 0x...), skipping title search",
    )
    parser.add_argument(
        "--list", action="store_true",
        help="list candidate windows (EWMH, then wmctrl) and exit",
    )
    args = parser.parse_args(argv)

    try:
        from Xlib import display as xdisplay
    except ImportError:
        print(
            "error: python-xlib not found (import Xlib failed); "
            "install it, e.g. `pip install python-xlib` / distro python3-xlib",
            file=sys.stderr,
        )
        return 2

    try:
        disp = xdisplay.Display()
    except Exception as exc:
        print(f"error: cannot open DISPLAY ({exc}); is an X server running?", file=sys.stderr)
        return 2

    if args.list:
        for wid, name in xlib_window_candidates(disp):
            print(f"{wid:#010x}\t{name}")
        return 0

    if args.window_id is not None:
        window_id = args.window_id
        title = actual_title(disp, window_id)
    else:
        window_id, title, candidates = find_window(disp, args.title)
        if window_id is None:
            print(f"error: no window matching title {args.title!r}", file=sys.stderr)
            print("available windows:", file=sys.stderr)
            for wid, name in candidates:
                print(f"  {wid:#010x}\t{name}", file=sys.stderr)
            return 2

    try:
        width, height, depth, rgb = capture_window(disp, window_id)
        write_png(args.out, width, height, rgb)
    except Exception as exc:
        print(f"error: capture failed for window {window_id:#x}: {exc}", file=sys.stderr)
        return 1

    print(
        f"captured window {window_id:#x} {title!r} {width}x{height} "
        f"depth={depth} -> {args.out}"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())

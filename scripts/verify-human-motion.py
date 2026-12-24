#!/usr/bin/env python3
"""Verify that bots visibly move in the native Project Eclipse game.

Launches the fat jar as a subprocess with
``-Declipse.assetsDir=<repo>/assets``, waits for the "Project Eclipse"
window (polling ``wmctrl -l``), activates that window, then waits until
the window title/geometry are stable for consecutive polls and at least
``ACTIVATE_SETTLE_SECONDS`` (4 s, and never less than the 3 s minimum
post-activation wait) have elapsed since activation. It then captures
three frames of the centre crop of the game window, at t, t+0.6 s and
t+1.2 s, and prints every pairwise mean absolute per-channel pixel
difference (A-B, A-C, B-C); the maximum pairwise difference decides,
which reduces idle-stop / gait-phase false negatives where two frames
0.6 s apart happen to look alike. A maximum strictly greater than 2.0
counts as motion.

Primary capture is *direct*: per frame this script subprocess-invokes
the sibling ``scripts/capture-game-window.py --window-id <id> --out
<frame.png>`` (``XGetImage`` on the window's own drawable, bypassing
the root-window pixmap / compositor path that can yield black frames
for OpenGL windows), loads the PNG, and centre-crops it in-process to
the window-local centre 50% x 50%. If any direct frame is black
(all-zero RGB) or the direct capture fails, fallback trios are tried
in order at the same t / t+0.6 s / t+1.2 s spacing: (1)
``xfce4-screenshooter -f -s <file>`` (full screen, centre-cropped
in-process), then (2) the legacy Gdk root-window pixbuf capture. The
first fully non-black trio wins; if no trio is fully non-black but
some method produced a non-black frame, the method with the most
non-black frames is used for the diff. A distinct ``CAPTURE_BLACK``
diagnostic (exit 2) is printed only when *every* method is all-black
or failed, i.e. no method yielded any non-black frame.

Frames are saved so they can be eyeballed afterwards:

* ``/tmp/opencode/bot-frames-a.png`` (first frame, centre crop)
* ``/tmp/opencode/bot-frames-b.png`` (second frame, centre crop)
* ``/tmp/opencode/bot-frames-c.png`` (third frame, centre crop)

The game process group is always terminated on exit (normal, error, or
Ctrl-C), so no game instance is left running.

Requirements: ``java`` and ``wmctrl`` on PATH, an X11 session (``DISPLAY``
set; direct capture, wmctrl and the Gdk fallback are X11-oriented),
the sibling ``capture-game-window.py`` (plus python-xlib for it), and
Python 3 with PyGObject (``gi``) providing Gdk 3.0 / GdkPixbuf 2.0.
GdkPixbuf is still used to load/centre-crop/diff the direct PNGs and
for the tertiary Gdk root-window fallback. The ``gi`` import is done
lazily inside this script, after argument parsing and the jar/tool
prechecks, so ``--help`` and the missing-jar/tool errors work even on
a machine without PyGObject.

Exit codes: 0 = PASS (motion detected), 1 = FAIL (max pairwise mean abs
diff <= 2.0), 2 = harness error (missing jar/tools/gi, game exited early,
window not found within the wait budget, capture/save failure, or
CAPTURE_BLACK when every capture method -- direct, xfce4-screenshooter
and Gdk -- is all-zero/black or failed with no non-black frame).

Usage:
  python3 scripts/verify-human-motion.py
  python3 scripts/verify-human-motion.py --jar native/build/libs/project-eclipse-native-1.0.0-all.jar --wait-seconds 20
  python3 scripts/verify-human-motion.py --wait-seconds 30

Defaults: jar = <repo>/native/build/libs/project-eclipse-native-1.0.0-all.jar
(derived from this script's location, so cwd does not matter),
wait = 20 s for the window to appear.
"""

from __future__ import annotations

import argparse
import os
import shutil
import signal
import subprocess
import sys
import time
from pathlib import Path

WINDOW_TITLE = "Project Eclipse"
DEFAULT_WAIT_SECONDS = 20.0
DEFAULT_JAR_NAME = "project-eclipse-native-1.0.0-all.jar"
POLL_INTERVAL_SECONDS = 0.25
FRAME_INTERVAL_SECONDS = 0.6  # frames at t, t+0.6s, t+1.2s (motion-check protocol)
ACTIVATE_SETTLE_SECONDS = 4.0  # let the WM raise the window / first frames paint
MIN_POST_ACTIVATION_WAIT_SECONDS = 3.0  # hard floor after activation, even if stable
STABLE_POLL_REQUIRED = 2  # consecutive identical title+geometry polls = stable
STABLE_WAIT_TIMEOUT_SECONDS = 10.0  # give up waiting for stability after this
SCREENSHOOTER_TOOL = "xfce4-screenshooter"
SCREENSHOOTER_TIMEOUT_SECONDS = 15.0
CAPTURE_SCRIPT_NAME = "capture-game-window.py"  # sibling direct-capture script
DIRECT_CAPTURE_TIMEOUT_SECONDS = 15.0
DIFF_THRESHOLD = 2.0
FRAME_A_PATH = Path("/tmp/opencode/bot-frames-a.png")
FRAME_B_PATH = Path("/tmp/opencode/bot-frames-b.png")
FRAME_C_PATH = Path("/tmp/opencode/bot-frames-c.png")
FRAME_PATHS = (FRAME_A_PATH, FRAME_B_PATH, FRAME_C_PATH)
FRAME_LABELS = ("A", "B", "C")
# Native window size (Main.WINDOW_WIDTH/WINDOW_HEIGHT); only used to
# estimate the window geometry if `wmctrl -l -G` cannot be parsed.
FALLBACK_WINDOW_WIDTH = 1280
FALLBACK_WINDOW_HEIGHT = 720


class MotionCheckError(Exception):
    """Harness/setup failure (as opposed to a motion FAIL verdict)."""


class CaptureBlackError(MotionCheckError):
    """Every capture method was all-zero/black (or failed); no usable frame."""


def repo_root() -> Path:
    return Path(__file__).resolve().parent.parent


def capture_script_path() -> Path:
    """Sibling direct-capture script (scripts/capture-game-window.py)."""
    return Path(__file__).resolve().parent / CAPTURE_SCRIPT_NAME


def default_jar() -> Path:
    return (
        repo_root()
        / "native"
        / "build"
        / "libs"
        / DEFAULT_JAR_NAME
    )


def require_tool(name: str, hint: str) -> str:
    path = shutil.which(name)
    if path is None:
        raise MotionCheckError(f"required tool {name!r} not found on PATH. {hint}")
    return path


def init_gdk():
    """Import gi/Gdk lazily and initialise the default display.

    Returns ``(Gdk, GdkPixbuf, display, root_window)``. Raises MotionCheckError with
    an install hint when PyGObject/Gdk/Pixbuf or a display is unavailable.
    Doing this before launching the game means a broken capture setup
    fails fast instead of stranding a running game.
    """
    try:
        import gi

        gi.require_version("Gdk", "3.0")
        gi.require_version("GdkPixbuf", "2.0")
        from gi.repository import Gdk, GdkPixbuf
    except Exception as exc:  # ImportError, ValueError (missing namespace), ...
        raise MotionCheckError(
            "Python gi (PyGObject) with Gdk 3.0 / GdkPixbuf 2.0 is required "
            "to capture frames but could not be imported "
            f"({type(exc).__name__}: {exc}). Install your distro's "
            "PyGObject + GdkPixbuf packages (e.g. python3-gi and "
            "gir1.2-gdkpixbuf-2.0 on Debian/Ubuntu, python-gobject and "
            "gdk-pixbuf2 on Arch), then re-run."
        ) from exc

    try:
        Gdk.init([])
        display = Gdk.Display.get_default()
        if display is None:
            raise MotionCheckError(
                "no default Gdk display (is DISPLAY set and an X11 session "
                "running?)"
            )
        screen = display.get_default_screen()
        if screen is None:
            screen = Gdk.Screen.get_default()
        if screen is None:
            raise MotionCheckError("no default Gdk screen available")
        root_window = screen.get_root_window()
        if root_window is None:
            raise MotionCheckError("no Gdk root window available")
    except MotionCheckError:
        raise
    except Exception as exc:
        raise MotionCheckError(
            f"failed to initialise Gdk display ({type(exc).__name__}: {exc}); "
            "check DISPLAY and that an X11 session is running"
        ) from exc
    return Gdk, GdkPixbuf, display, root_window


def run_wmctrl(args: list[str]) -> subprocess.CompletedProcess:
    try:
        return subprocess.run(
            ["wmctrl", *args],
            capture_output=True,
            text=True,
            timeout=10,
            check=False,
        )
    except (OSError, subprocess.SubprocessError) as exc:
        raise MotionCheckError(f"failed to run 'wmctrl {' '.join(args)}': {exc}") from exc


def find_window_id() -> str | None:
    """Window id of the exact-titled game window, or None (polls via wmctrl -l)."""
    result = run_wmctrl(["-l"])
    if result.returncode != 0:
        detail = (result.stderr or result.stdout or "").strip()
        raise MotionCheckError(
            f"'wmctrl -l' failed (exit {result.returncode})"
            + (f": {detail}" if detail else "")
            + "; is a window manager running on DISPLAY?"
        )
    for line in result.stdout.splitlines():
        # wmctrl -l: "<id> <desktop> <hostname> <title...>"
        parts = line.split(None, 3)
        if len(parts) < 4:
            continue
        window_id, title = parts[0], parts[3].strip()
        if title == WINDOW_TITLE:
            return window_id
    return None


def wait_for_window(proc: subprocess.Popen, wait_seconds: float) -> str:
    """Poll `wmctrl -l` for the game window until the wait budget expires."""
    deadline = time.monotonic() + max(wait_seconds, 0.0)
    while True:
        exit_code = proc.poll()
        if exit_code is not None:
            raise MotionCheckError(
                f"game process exited (code {exit_code}) before the "
                f"{WINDOW_TITLE!r} window appeared; see the Java output above"
            )
        window_id = find_window_id()
        if window_id is not None:
            return window_id
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise MotionCheckError(
                f"window {WINDOW_TITLE!r} not found via 'wmctrl -l' within "
                f"{wait_seconds:g}s of launching the game"
            )
        time.sleep(min(POLL_INTERVAL_SECONDS, remaining))


def activate_window(window_id: str) -> None:
    """Raise/activate the game window (`wmctrl -a`), by id then by title."""
    attempts = (
        ["wmctrl", "-i", "-a", window_id],
        ["wmctrl", "-a", WINDOW_TITLE],
    )
    last_detail = ""
    for argv in attempts:
        try:
            result = subprocess.run(
                argv, capture_output=True, text=True, timeout=10, check=False
            )
        except (OSError, subprocess.SubprocessError) as exc:
            last_detail = str(exc)
            continue
        if result.returncode == 0:
            return
        last_detail = (result.stderr or result.stdout or "").strip()
    raise MotionCheckError(
        f"failed to activate window {window_id} ({WINDOW_TITLE!r}) with wmctrl"
        + (f": {last_detail}" if last_detail else "")
    )


def fallback_geometry(root_window) -> tuple[int, int, int, int]:
    """1280x720 game window centred on the screen (Main centres it there)."""
    _x, _y, screen_w, screen_h = root_window.get_geometry()
    width = min(FALLBACK_WINDOW_WIDTH, int(screen_w))
    height = min(FALLBACK_WINDOW_HEIGHT, int(screen_h))
    x = (int(screen_w) - width) // 2
    y = (int(screen_h) - height) // 2
    return x, y, width, height


def window_title(window_id: str) -> str | None:
    """Title of the window with this id via `wmctrl -l`, or None if absent."""
    result = run_wmctrl(["-l"])
    if result.returncode != 0:
        return None
    for line in result.stdout.splitlines():
        parts = line.split(None, 3)
        if len(parts) < 4:
            continue
        if parts[0] == window_id:
            return parts[3].strip()
    return None


def parse_window_geometry(window_id: str) -> tuple[int, int, int, int] | None:
    """(x, y, w, h) via `wmctrl -l -G` (quiet), or None if unparsable."""
    try:
        result = run_wmctrl(["-l", "-G"])
    except (OSError, subprocess.SubprocessError):
        return None
    if result.returncode != 0:
        return None
    for line in result.stdout.splitlines():
        # wmctrl -l -G: "<id> <desktop> <x> <y> <w> <h> <host> <title...>"
        parts = line.split(None, 7)
        if len(parts) < 8 or parts[0] != window_id:
            continue
        try:
            x, y, w, h = (int(parts[i]) for i in range(2, 6))
        except ValueError:
            return None
        if w > 0 and h > 0:
            return x, y, w, h
        return None
    return None


def window_geometry(window_id: str, root_window) -> tuple[int, int, int, int]:
    """(x, y, w, h) of the game window via `wmctrl -l -G`, with fallback."""
    geometry = parse_window_geometry(window_id)
    if geometry is not None:
        return geometry
    print(
        "warning: could not parse window geometry from 'wmctrl -l -G'; "
        "falling back to a centred 1280x720 window",
        file=sys.stderr,
    )
    try:
        return fallback_geometry(root_window)
    except Exception as exc:
        raise MotionCheckError(
            f"could not determine the game window geometry ({exc})"
        ) from exc


def wait_for_stable_window(
    proc: subprocess.Popen,
    window_id: str,
    root_window,
    activated_at: float,
) -> tuple[int, int, int, int]:
    """Wait until title+geometry are stable, >= ACTIVATE_SETTLE after activation.

    Polls `wmctrl` every POLL_INTERVAL_SECONDS. The window counts as
    stable once the same (title == WINDOW_TITLE, geometry) state is seen
    for STABLE_POLL_REQUIRED consecutive polls AND at least
    max(ACTIVATE_SETTLE_SECONDS, MIN_POST_ACTIVATION_WAIT_SECONDS) has
    elapsed since activation (the game stdout line "[Main] loaded
    skinned human model" is not visible to this script, so elapsed time
    plus a stable window is the readiness signal). On timeout after
    STABLE_WAIT_TIMEOUT_SECONDS, warn and proceed with the last known /
    fallback geometry so a flaky wmctrl cannot hang the check forever.
    """
    min_wait = max(ACTIVATE_SETTLE_SECONDS, MIN_POST_ACTIVATION_WAIT_SECONDS)
    deadline = activated_at + max(STABLE_WAIT_TIMEOUT_SECONDS, min_wait)
    last_state = None
    stable_polls = 0
    last_geometry = None
    while True:
        exit_code = proc.poll()
        if exit_code is not None:
            raise MotionCheckError(
                f"game process exited (code {exit_code}) while waiting "
                "for the window to stabilise"
            )
        title = window_title(window_id)
        geometry = parse_window_geometry(window_id)
        if geometry is not None:
            last_geometry = geometry
        state = (title, geometry) if title == WINDOW_TITLE and geometry else None
        if state is not None and state == last_state:
            stable_polls += 1
        elif state is not None:
            last_state = state
            stable_polls = 1
        else:
            last_state = None
            stable_polls = 0
        elapsed = time.monotonic() - activated_at
        if stable_polls >= STABLE_POLL_REQUIRED and elapsed >= min_wait:
            print(
                f"window stable (title+geometry unchanged for "
                f"{stable_polls} polls, {elapsed:.2f}s after activation); capturing"
            )
            return geometry
        now = time.monotonic()
        if now >= deadline:
            print(
                "warning: window did not stabilise within "
                f"{STABLE_WAIT_TIMEOUT_SECONDS:g}s of activation "
                f"(stable polls={stable_polls}, elapsed={elapsed:.2f}s); "
                "proceeding with the last known/fallback geometry",
                file=sys.stderr,
            )
            if last_geometry is not None:
                return last_geometry
            return window_geometry(window_id, root_window)
        time.sleep(min(POLL_INTERVAL_SECONDS, max(0.0, deadline - now)))


def center_crop(geometry: tuple[int, int, int, int]) -> tuple[int, int, int, int]:
    """Central 50% x 50% crop of the window (640x360 for the 1280x720 window)."""
    x, y, w, h = geometry
    crop_w = max(1, w // 2)
    crop_h = max(1, h // 2)
    crop_x = x + (w - crop_w) // 2
    crop_y = y + (h - crop_h) // 2
    # Clamp a partially off-screen window back into view.
    if crop_x < 0:
        crop_w += crop_x
        crop_x = 0
    if crop_y < 0:
        crop_h += crop_y
        crop_y = 0
    if crop_w <= 0 or crop_h <= 0:
        raise MotionCheckError(
            f"invalid centre crop {(crop_x, crop_y, crop_w, crop_h)} "
            f"for window geometry {geometry}"
        )
    return crop_x, crop_y, crop_w, crop_h


def capture_crop(display, root_window, gdk, crop) -> object:
    """Capture one Gdk pixbuf of the crop region from the root window."""
    x, y, w, h = crop
    try:
        display.sync()  # flush queued X requests so we snapshot fresh pixels
    except Exception:
        pass
    pixbuf = gdk.pixbuf_get_from_window(root_window, x, y, w, h)
    if pixbuf is None:
        raise MotionCheckError(
            f"Gdk.pixbuf_get_from_window returned None for crop {crop}; "
            "the X server/display may be unavailable"
        )
    return pixbuf


def save_frame(pixbuf, path: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    try:
        ok = pixbuf.savev(str(path), "png")
    except Exception as exc:
        raise MotionCheckError(f"failed to save frame {path}: {exc}") from exc
    if not ok:
        raise MotionCheckError(f"failed to save frame {path} (savev returned False)")


def _comparable_row(row: bytes, width: int, step: int, channels: int) -> bytes:
    """RGB bytes for one pixbuf row (alpha, if any, dropped consistently)."""
    if channels == step:
        return row[: width * step]
    if step == 4 and channels == 3:
        # Same channel permutation for both frames, so the diff sum is exact.
        return row[0::4] + row[1::4] + row[2::4]
    out = bytearray(width * channels)
    pos = 0
    for px in range(width):
        base = px * step
        for c in range(channels):
            out[pos] = row[base + c]
            pos += 1
    return bytes(out)


def mean_abs_diff(a, b) -> float:
    """Mean absolute per-channel (RGB) pixel difference between two pixbufs."""
    wa, ha, wb, hb = (
        a.get_width(),
        a.get_height(),
        b.get_width(),
        b.get_height(),
    )
    if (wa, ha) != (wb, hb):
        raise MotionCheckError(
            f"frame size mismatch: {wa}x{ha} vs {wb}x{hb}; cannot diff"
        )
    if a.get_bits_per_sample() != 8 or b.get_bits_per_sample() != 8:
        raise MotionCheckError("expected 8-bit pixbufs for the pixel diff")
    step_a, step_b = a.get_n_channels(), b.get_n_channels()
    channels = min(3, step_a, step_b)
    if channels <= 0 or wa <= 0 or ha <= 0:
        raise MotionCheckError("empty or channel-less frames; cannot diff")
    data_a = a.read_pixel_bytes().get_data()
    data_b = b.read_pixel_bytes().get_data()
    stride_a, stride_b = a.get_rowstride(), b.get_rowstride()
    total = 0
    for row_y in range(ha):
        start_a = row_y * stride_a
        start_b = row_y * stride_b
        row_a = _comparable_row(
            data_a[start_a : start_a + wa * step_a], wa, step_a, channels
        )
        row_b = _comparable_row(
            data_b[start_b : start_b + wb * step_b], wb, step_b, channels
        )
        total += sum(abs(x - y) for x, y in zip(row_a, row_b))
    return total / (wa * ha * channels)


def is_black_pixbuf(pixbuf) -> bool:
    """True iff every RGB byte of the pixbuf is zero (all-black capture).

    Row padding bytes are ignored (only width*step per row is inspected,
    via _comparable_row), and the scan exits at the first non-zero byte.
    """
    width, height = pixbuf.get_width(), pixbuf.get_height()
    if width <= 0 or height <= 0:
        raise MotionCheckError("empty frame; cannot test for black capture")
    if pixbuf.get_bits_per_sample() != 8:
        raise MotionCheckError("expected 8-bit pixbuf for the black test")
    step = pixbuf.get_n_channels()
    channels = min(3, step)
    if channels <= 0:
        raise MotionCheckError("channel-less frame; cannot test for black capture")
    data = pixbuf.read_pixel_bytes().get_data()
    stride = pixbuf.get_rowstride()
    for row_y in range(height):
        start = row_y * stride
        row = _comparable_row(data[start : start + width * step], width, step, channels)
        if any(row):
            return False
    return True


def crop_pixbuf_to_region(pixbuf, crop) -> object:
    """Centre-crop a full-screen pixbuf to `crop` (absolute screen coords).

    The crop is intersected with the image bounds; a subpixbuf of the
    intersection is returned (it shares the parent stride, which both
    save_frame and mean_abs_diff already handle). Falls back to the full
    pixbuf if subpixbuf creation fails, as long as all fallback frames
    do so consistently.
    """
    x, y, w, h = crop
    img_w, img_h = pixbuf.get_width(), pixbuf.get_height()
    cx, cy = max(x, 0), max(y, 0)
    cw, ch = min(w, img_w - cx), min(h, img_h - cy)
    if cw <= 0 or ch <= 0:
        raise MotionCheckError(
            f"crop {crop} does not intersect screenshot {img_w}x{img_h}"
        )
    try:
        return pixbuf.new_subpixbuf(cx, cy, cw, ch)
    except Exception as exc:
        print(
            f"warning: could not crop screenshot to {crop} ({exc}); "
            "using the full-screen fallback frame",
            file=sys.stderr,
        )
        return pixbuf


def capture_screenshooter_frame(path: Path, crop, gdkpixbuf) -> object:
    """Capture one fallback frame via `xfce4-screenshooter -f -s <file>`.

    The full-screen screenshot is saved to `path`, loaded back, centre-
    cropped to `crop` and re-saved over `path` so the artefacts on disk
    match the pixbuf used for diffing. Raises MotionCheckError if the
    tool is missing/fails or produces no readable file.
    """
    tool = shutil.which(SCREENSHOOTER_TOOL)
    if tool is None:
        raise MotionCheckError(
            f"{SCREENSHOOTER_TOOL!r} not found on PATH; cannot capture "
            "fallback frames (install xfce4-screenshooter)"
        )
    path.parent.mkdir(parents=True, exist_ok=True)
    try:
        path.unlink()  # so a stale file cannot mask a failed capture
    except FileNotFoundError:
        pass
    try:
        result = subprocess.run(
            [tool, "-f", "-s", str(path)],
            capture_output=True,
            text=True,
            timeout=SCREENSHOOTER_TIMEOUT_SECONDS,
            check=False,
        )
    except (OSError, subprocess.SubprocessError) as exc:
        raise MotionCheckError(
            f"failed to run '{SCREENSHOOTER_TOOL} -f -s {path}': {exc}"
        ) from exc
    if result.returncode != 0 or not path.is_file():
        detail = (result.stderr or result.stdout or "").strip()
        raise MotionCheckError(
            f"'{SCREENSHOOTER_TOOL} -f -s {path}' failed "
            f"(exit {result.returncode})" + (f": {detail}" if detail else "")
        )
    try:
        full = gdkpixbuf.Pixbuf.new_from_file(str(path))
    except Exception as exc:
        raise MotionCheckError(
            f"could not load fallback screenshot {path}: {exc}"
        ) from exc
    frame = crop_pixbuf_to_region(full, crop)
    save_frame(frame, path)
    return frame


def capture_screenshooter_trio(crop, gdkpixbuf) -> list:
    """Fallback frames at t, t+FRAME_INTERVAL, t+2*FRAME_INTERVAL."""
    frames = []
    for index, path in enumerate(FRAME_PATHS):
        if index:
            time.sleep(FRAME_INTERVAL_SECONDS)
        frames.append(capture_screenshooter_frame(path, crop, gdkpixbuf))
        print(f"saved fallback frame {FRAME_LABELS[index]}: {path}")
    return frames


def capture_gdk_trio(display, root_window, gdk, crop) -> list:
    """Legacy tertiary frames via Gdk root-window pixbuf capture."""
    frames = []
    for index, path in enumerate(FRAME_PATHS):
        if index:
            time.sleep(FRAME_INTERVAL_SECONDS)
        frame = capture_crop(display, root_window, gdk, crop)
        save_frame(frame, path)
        print(f"saved gdk frame {FRAME_LABELS[index]}: {path}")
        frames.append(frame)
    return frames


def capture_direct_frame(path: Path, window_id: str, gdkpixbuf) -> object:
    """Capture one frame directly from the game window (primary method).

    Subprocess-invokes the sibling ``capture-game-window.py`` with
    ``--window-id <window_id> --out <path>`` (XGetImage on the window
    drawable; subprocess rather than import so that script's Xlib /
    CLI handling stays isolated and failures surface as a nonzero
    exit). The returned PNG is the *full window* in window-local
    coordinates, so it is centre-cropped to the image-local centre
    50% x 50% (not the absolute screen crop used for root/screenshooter
    captures) and re-saved over ``path`` so the artefacts on disk match
    the pixbuf used for diffing. Raises MotionCheckError if the capture
    script is missing/fails or produces no readable file.
    """
    capture_script = capture_script_path()
    if not capture_script.is_file():
        raise MotionCheckError(
            f"direct capture script not found: {capture_script}; "
            "cannot capture direct window frames"
        )
    path.parent.mkdir(parents=True, exist_ok=True)
    try:
        path.unlink()  # so a stale file cannot mask a failed capture
    except FileNotFoundError:
        pass
    argv = [
        sys.executable,
        str(capture_script),
        "--window-id",
        str(window_id),
        "--out",
        str(path),
    ]
    try:
        result = subprocess.run(
            argv,
            capture_output=True,
            text=True,
            timeout=DIRECT_CAPTURE_TIMEOUT_SECONDS,
            check=False,
        )
    except (OSError, subprocess.SubprocessError) as exc:
        raise MotionCheckError(
            f"failed to run direct capture {' '.join(argv)!r}: {exc}"
        ) from exc
    if result.returncode != 0 or not path.is_file():
        detail = (result.stderr or result.stdout or "").strip()
        raise MotionCheckError(
            f"direct capture '{' '.join(argv)}' failed "
            f"(exit {result.returncode})" + (f": {detail}" if detail else "")
        )
    try:
        full = gdkpixbuf.Pixbuf.new_from_file(str(path))
    except Exception as exc:
        raise MotionCheckError(
            f"could not load direct-capture screenshot {path}: {exc}"
        ) from exc
    # Full-window image: crop is window-local, centred on the image.
    local_crop = center_crop((0, 0, full.get_width(), full.get_height()))
    frame = crop_pixbuf_to_region(full, local_crop)
    save_frame(frame, path)
    return frame


def capture_direct_trio(window_id: str, gdkpixbuf) -> list:
    """Primary direct frames at t, t+FRAME_INTERVAL, t+2*FRAME_INTERVAL."""
    frames = []
    for index, path in enumerate(FRAME_PATHS):
        if index:
            time.sleep(FRAME_INTERVAL_SECONDS)
        frames.append(capture_direct_frame(path, window_id, gdkpixbuf))
        print(f"saved direct frame {FRAME_LABELS[index]}: {path}")
    return frames


def stop_process_group(proc: subprocess.Popen | None) -> None:
    """Terminate the game's process group (SIGTERM, then SIGKILL)."""
    if proc is None or proc.poll() is not None:
        return
    try:
        pgid = os.getpgid(proc.pid)
    except (ProcessLookupError, PermissionError):
        pgid = None
    if pgid is not None:
        try:
            os.killpg(pgid, signal.SIGTERM)
        except (ProcessLookupError, PermissionError):
            return
    try:
        proc.wait(timeout=5)
        return
    except subprocess.TimeoutExpired:
        pass
    if pgid is not None:
        try:
            os.killpg(pgid, signal.SIGKILL)
        except (ProcessLookupError, PermissionError):
            pass
    try:
        proc.wait(timeout=5)
    except subprocess.TimeoutExpired:
        print(
            f"warning: game process {proc.pid} did not exit after SIGKILL",
            file=sys.stderr,
        )


def run_check(jar: Path, wait_seconds: float) -> int:
    root = repo_root()
    assets_dir = root / "assets"
    if not jar.is_file():
        raise MotionCheckError(
            f"fat jar not found: {jar}\n"
            "Build it first (cd native && ./gradlew jar), or pass --jar PATH."
        )
    if not assets_dir.is_dir():
        raise MotionCheckError(
            f"assets directory not found: {assets_dir} "
            f"(expected -Declipse.assetsDir={assets_dir})"
        )
    require_tool("java", "Install JDK 21 (see native/README.md).")
    require_tool(
        "wmctrl",
        "Install wmctrl (e.g. apt install wmctrl / pacman -S wmctrl); "
        "it is used to find and activate the game window.",
    )
    if not os.environ.get("DISPLAY"):
        raise MotionCheckError(
            "DISPLAY is not set; this check needs an X11 session "
            "(wmctrl + direct/Gdk pixbuf capture)"
        )

    # Fail fast on capture setup before launching the game.
    gdk, gdkpixbuf, display, root_window = init_gdk()

    cmd = [
        "java",
        f"-Declipse.assetsDir={assets_dir}",
        "-jar",
        str(jar),
    ]
    print(f"Launching: {' '.join(cmd)}")
    print(f"Waiting up to {wait_seconds:g}s for the {WINDOW_TITLE!r} window...")
    # start_new_session: the game gets its own process group so cleanup
    # can killpg() it without touching this script's group. Java's
    # stdout/stderr are inherited so launch errors stay visible.
    try:
        proc = subprocess.Popen(cmd, cwd=str(root), start_new_session=True)
    except OSError as exc:
        raise MotionCheckError(f"failed to launch the game ({exc}): {' '.join(cmd)}") from exc
    try:
        window_id = wait_for_window(proc, wait_seconds)
        print(f"Found window {window_id} ({WINDOW_TITLE!r}); activating it...")
        activate_window(window_id)
        activated_at = time.monotonic()
        # Poll until title/geometry are stable AND the minimum
        # post-activation wait has elapsed (ACTIVATE_SETTLE_SECONDS=4s,
        # floor MIN_POST_ACTIVATION_WAIT_SECONDS=3s). The game's stdout
        # ("[Main] loaded skinned human model") is not piped to this
        # script, so a stable raised window + elapsed settle time is
        # the readiness signal instead of a log line.
        geometry = wait_for_stable_window(proc, window_id, root_window, activated_at)
        crop = center_crop(geometry)
        print(
            f"window geometry: x={geometry[0]} y={geometry[1]} "
            f"w={geometry[2]} h={geometry[3]}"
        )
        print(
            f"centre crop: x={crop[0]} y={crop[1]} w={crop[2]} h={crop[3]} "
            f"(capturing at t, t+{FRAME_INTERVAL_SECONDS:g}s, "
            f"t+{2 * FRAME_INTERVAL_SECONDS:g}s)"
        )

        # Capture methods in preference order, each a trio at
        # t, t+0.6s, t+1.2s: (1) direct window capture via the sibling
        # capture-game-window.py subprocess, (2) xfce4-screenshooter
        # full-screen fallback, (3) legacy Gdk root-window capture.
        # The first fully non-black trio wins. A method is only
        # attempted when every previous method was black/failed, and
        # CAPTURE_BLACK is raised only if no method yielded any
        # non-black frame (all methods black or failed).
        capture_methods = [
            ("direct", lambda: capture_direct_trio(window_id, gdkpixbuf)),
            (
                "screenshooter",
                lambda: capture_screenshooter_trio(crop, gdkpixbuf),
            ),
            ("gdk", lambda: capture_gdk_trio(display, root_window, gdk, crop)),
        ]
        attempted: list[tuple[str, list | None, list[bool] | None, str]] = []
        frames = None
        chosen_method = ""
        for method_name, capture_method in capture_methods:
            try:
                method_frames = capture_method()
            except MotionCheckError as exc:
                attempted.append((method_name, None, None, str(exc)))
                print(
                    f"warning: {method_name} capture failed: {exc}; "
                    "trying next capture method ...",
                    file=sys.stderr,
                )
                continue
            method_black = [is_black_pixbuf(f) for f in method_frames]
            attempted.append((method_name, method_frames, method_black, ""))
            print(
                f"{method_name}_black_frames="
                + ",".join(
                    f"{FRAME_LABELS[i]}={'black' if b else 'ok'}"
                    for i, b in enumerate(method_black)
                )
            )
            if not any(method_black):
                frames = method_frames
                chosen_method = method_name
                break
            print(
                f"warning: {method_name} frame(s) "
                + ",".join(
                    FRAME_LABELS[i] for i, b in enumerate(method_black) if b
                )
                + " are all-zero/black; trying next capture method ...",
                file=sys.stderr,
            )

        if frames is None:
            usable = [
                (name, method_frames, method_black)
                for name, method_frames, method_black, _err in attempted
                if method_frames is not None
                and method_black is not None
                and not all(method_black)
            ]
            if not usable:
                detail = "; ".join(
                    f"{name}: {err}"
                    if method_frames is None
                    else f"{name}: all frames all-zero/black"
                    for name, method_frames, _black, err in attempted
                )
                raise CaptureBlackError(
                    "all capture methods (direct, xfce4-screenshooter, "
                    f"Gdk) are all-zero/black or failed ({detail}); "
                    f"frames saved under {FRAME_PATHS[0].parent}/bot-frames-?.png"
                )
            # No fully clean trio: use the method with the most
            # non-black frames (earliest method wins ties).
            chosen_method, frames, chosen_black = max(
                usable, key=lambda item: sum(not b for b in item[2])
            )
            print(
                f"warning: no fully non-black trio; proceeding with "
                f"{chosen_method} frames (black flags "
                + ",".join(
                    f"{FRAME_LABELS[i]}={'black' if b else 'ok'}"
                    for i, b in enumerate(chosen_black)
                )
                + ")",
                file=sys.stderr,
            )
        print(f"using {chosen_method} frames for the diff")
        # Later (failed/black) attempts overwrite FRAME_PATHS on disk;
        # re-save the chosen trio so artefacts match what is diffed.
        for chosen_frame, frame_path in zip(frames, FRAME_PATHS):
            save_frame(chosen_frame, frame_path)

        diffs: dict[tuple[int, int], float] = {}
        for i, j in ((0, 1), (0, 2), (1, 2)):
            pair = f"{FRAME_LABELS[i]}{FRAME_LABELS[j]}"
            diffs[(i, j)] = mean_abs_diff(frames[i], frames[j])
            print(
                f"mean_abs_diff_{pair}={diffs[(i, j)]:.4f} "
                f"threshold={DIFF_THRESHOLD:.1f}"
            )
        (best_i, best_j), max_diff = max(diffs.items(), key=lambda item: item[1])
        best_pair = f"{FRAME_LABELS[best_i]}{FRAME_LABELS[best_j]}"
        # Back-compat alias for the original two-frame protocol name.
        print(f"mean_abs_diff={diffs[(0, 1)]:.4f} (A-B)")
        print(
            f"max_mean_abs_diff={max_diff:.4f} pair={best_pair} "
            f"threshold={DIFF_THRESHOLD:.1f}"
        )
        if max_diff > DIFF_THRESHOLD:
            print(
                f"PASS motion detected (max_mean_abs_diff {max_diff:.4f} "
                f"pair={best_pair} > {DIFF_THRESHOLD:g})"
            )
            return 0
        print(
            f"FAIL no significant motion (max_mean_abs_diff {max_diff:.4f} "
            f"pair={best_pair} <= {DIFF_THRESHOLD:g})"
        )
        return 1
    finally:
        stop_process_group(proc)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description=(
            "Launch the native game, capture three centre-crop frames at "
            f"t, t+{FRAME_INTERVAL_SECONDS:g}s and "
            f"t+{2 * FRAME_INTERVAL_SECONDS:g}s, and PASS if the maximum "
            f"pairwise mean absolute pixel diff is > {DIFF_THRESHOLD:g} "
            "(bots visibly moving). Frames are captured directly from "
            "the game window via the sibling capture-game-window.py, "
            "falling back to xfce4-screenshooter then Gdk root capture; "
            "exits 2 with CAPTURE_BLACK only if every method is black "
            "or failed (no non-black frame from any method)."
        )
    )
    parser.add_argument(
        "--jar",
        type=Path,
        default=default_jar(),
        help=(
            "path to the fat jar "
            f"(default: {default_jar()}; relative paths are resolved "
            "against the current working directory)"
        ),
    )
    parser.add_argument(
        "--wait-seconds",
        type=float,
        default=DEFAULT_WAIT_SECONDS,
        help=(
            "seconds to poll 'wmctrl -l' for the game window after launch "
            f"(default: {DEFAULT_WAIT_SECONDS:g})"
        ),
    )
    args = parser.parse_args(argv)

    if args.wait_seconds < 0:
        parser.error("--wait-seconds must be >= 0")

    jar = args.jar.expanduser()
    if not jar.is_absolute():
        jar = Path.cwd() / jar
    jar = jar.resolve()

    try:
        return run_check(jar, float(args.wait_seconds))
    except CaptureBlackError as exc:
        print(f"CAPTURE_BLACK {exc}", file=sys.stderr)
        return 2
    except MotionCheckError as exc:
        print(f"ERROR {exc}", file=sys.stderr)
        return 2
    except KeyboardInterrupt:
        print("ERROR interrupted (game process group terminated)", file=sys.stderr)
        return 2
    except Exception as exc:  # unexpected harness failure: still exit cleanly
        print(
            f"ERROR unexpected failure ({type(exc).__name__}: {exc})",
            file=sys.stderr,
        )
        return 2


if __name__ == "__main__":
    sys.exit(main())

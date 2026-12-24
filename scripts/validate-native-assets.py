#!/usr/bin/env python3
"""Project Eclipse native asset validator (Python 3 standard library only).

Native-port counterpart of ``scripts/validate-assets.js``: it follows the
same budget *spirit* (LOD0 triangle / texture / download budgets from the
JS validator) but matches what the v1 native loader can actually consume
(``native/src/main/java/eclipse/GlbLoader.java`` — static meshes only,
flat tint, one embedded BIN buffer).

Checks, per ``assets/operators/<id>/``:

- ``operator.json`` exists, parses as JSON, and (if it names an ``id``)
  that id matches the folder name;
- the GLB named by ``files.model`` (or a bare ``model``, per GlbLoader)
  exists inside the operator folder;
- the GLB header/chunks are sane: ``glTF`` magic, version 2, declared
  length == file size, no chunk overrunning the file, a parseable JSON
  chunk, and an embedded BIN chunk (the only buffer kind v1 supports);
- geometry accessors referenced by triangle primitives are in range.

Reported (not gated): vertex / index / triangle counts and every texture
image's dimensions and byte size.

Warnings, not failures (v1 loader limitations — see GlbLoader class docs):
skins/joints (renders bind pose only), textures/materials (ignored, flat
Lambert tint), morph targets, animations, ``extensionsRequired``,
non-triangle primitives (skipped), and JS budget overruns (triangles >
60000, texture side > 2048 or non-power-of-two, > 8 textures, download
> 12 MiB, > 32 joints).  The JS validator errors on most of these; the
native loader deliberately tolerates them statically, so this script
warns and still passes.

Failures: missing/unparseable ``operator.json``, missing referenced GLB,
malformed GLB header/chunks/accessors, no triangle primitives, and
excluded extensions (``.pmx`` / ``.pmd`` / ``.vmd``, plus ``.vpd`` as in
the JS validator) anywhere under ``assets/``.

Usage: ``python3 scripts/validate-native-assets.py [--root DIR]``
(exit code 1 on any error; root defaults to this script's parent dir).
"""

from __future__ import annotations

import argparse
import base64
import binascii
import json
import struct
import sys
from pathlib import Path
from urllib.parse import unquote

# Budgets carried over from scripts/validate-assets.js (BUDGET), applied
# here as warnings because the v1 native loader is static/flat-tinted.
TRIANGLES_MAX = 60000
BONES_MAX = 32
TEXTURE_MAX_SIZE = 2048
TEXTURES_MAX = 8
DOWNLOAD_MAX_BYTES = 12 * 1024 * 1024

EXCLUDED_EXTENSIONS = {".pmx", ".pmd", ".vmd", ".vpd"}

CHUNK_JSON = b"JSON"
CHUNK_BIN = b"BIN\x00"


class GlbError(ValueError):
    """Malformed GLB / glTF structure the v1 loader would reject."""


def parse_glb(data: bytes) -> tuple[dict, bytes | None]:
    """Validate the GLB header/chunks; return (glTF JSON, BIN chunk)."""
    if len(data) < 12:
        raise GlbError("file too small for a GLB header")
    magic, version, declared = struct.unpack_from("<4sII", data, 0)
    if magic != b"glTF":
        raise GlbError("bad GLB magic (expected 'glTF')")
    if version != 2:
        raise GlbError(f"unsupported GLB version {version} (expected 2)")
    if declared != len(data):
        raise GlbError(
            f"header length {declared} does not match file size {len(data)}"
        )

    gltf: dict | None = None
    bin_chunk: bytes | None = None
    offset = 12
    while offset < len(data):
        if offset + 8 > len(data):
            raise GlbError(f"truncated chunk header at offset {offset}")
        chunk_len, chunk_type = struct.unpack_from("<I4s", data, offset)
        body_start = offset + 8
        if body_start + chunk_len > len(data):
            raise GlbError(
                f"chunk at {offset} ({chunk_type!r}) length {chunk_len} "
                f"overruns file ({len(data)} bytes)"
            )
        body = data[body_start:body_start + chunk_len]
        if chunk_type == CHUNK_JSON:
            if gltf is not None:
                raise GlbError("duplicate JSON chunk")
            try:
                gltf = json.loads(body.rstrip(b"\x00").decode("utf-8"))
            except (UnicodeDecodeError, json.JSONDecodeError) as exc:
                raise GlbError(f"JSON chunk does not parse: {exc}") from exc
            if not isinstance(gltf, dict):
                raise GlbError("JSON chunk is not a glTF object")
        elif chunk_type == CHUNK_BIN:
            if bin_chunk is None:
                bin_chunk = body
            # Duplicate BIN chunks are ignored (spec allows one).
        # Unknown chunk types are skipped per spec.
        offset = body_start + chunk_len

    if gltf is None:
        raise GlbError("no JSON chunk")
    if bin_chunk is None:
        raise GlbError(
            "no BIN chunk (only embedded-buffer GLBs are supported by the "
            "v1 native loader)"
        )
    return gltf, bin_chunk


def image_size(data: bytes) -> tuple[int, int, str] | None:
    """(width, height, format) for PNG/JPEG bytes, else None.

    Port of ``imageSize()`` in scripts/validate-assets.js.
    """
    if len(data) >= 24 and data[:4] == b"\x89PNG":
        width, height = struct.unpack_from(">II", data, 16)
        return width, height, "png"
    if len(data) > 4 and data[0] == 0xFF and data[1] == 0xD8:
        i = 2
        while i + 4 <= len(data):
            if data[i] != 0xFF:
                return None
            marker = data[i + 1]
            if marker == 0xFF:
                i += 1
                continue
            if marker == 0xD8 or marker == 0x01 or 0xD0 <= marker <= 0xD9:
                i += 2
                continue
            if 0xC0 <= marker <= 0xCF and marker not in (0xC4, 0xC8, 0xCC):
                height, width = struct.unpack_from(">HH", data, i + 5)
                return width, height, "jpeg"
            seg_len = struct.unpack_from(">H", data, i + 2)[0]
            if seg_len < 2:
                return None
            i += 2 + seg_len
    return None


def _is_int(value: object) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def _accessor_count(gltf: dict, index: object, what: str) -> int:
    """Validated accessor count for index POSITION/indices accessors."""
    if not _is_int(index):
        raise GlbError(f"{what} accessor index is not an integer: {index!r}")
    accessors = gltf.get("accessors")
    if not isinstance(accessors, list) or not 0 <= index < len(accessors):
        raise GlbError(f"{what} accessor index {index} out of range")
    accessor = accessors[index]
    if not isinstance(accessor, dict):
        raise GlbError(f"{what} accessor {index} is not an object")
    if "bufferView" not in accessor:
        raise GlbError(
            f"{what} accessor {index} has no bufferView "
            "(sparse/external buffers unsupported by the v1 loader)"
        )
    views = gltf.get("bufferViews")
    view_index = accessor["bufferView"]
    if (
        not isinstance(views, list)
        or not _is_int(view_index)
        or not 0 <= view_index < len(views)
    ):
        raise GlbError(
            f"{what} accessor {index} bufferView {view_index!r} out of range"
        )
    count = accessor.get("count")
    if not _is_int(count) or count < 0:
        raise GlbError(f"{what} accessor {index} has bad count {count!r}")
    return count


def mesh_counts(gltf: dict) -> dict:
    """Vertex/index/triangle totals over mode-4 (TRIANGLES) primitives.

    Mirrors GlbLoader: non-triangle primitives are skipped, and a
    primitive without indices uses sequential indices (vertex count).
    """
    meshes = gltf.get("meshes")
    if not isinstance(meshes, list) or not meshes:
        raise GlbError('no "meshes" array in glTF JSON')
    vertices = indices = triangles = 0
    skipped = morph_primitives = triangle_primitives = 0
    for mesh in meshes:
        if not isinstance(mesh, dict):
            raise GlbError("mesh entry is not an object")
        primitives = mesh.get("primitives")
        if not isinstance(primitives, list):
            continue
        for prim in primitives:
            if not isinstance(prim, dict):
                raise GlbError("primitive entry is not an object")
            if prim.get("targets"):
                morph_primitives += 1
            mode = prim.get("mode", 4)
            if not _is_int(mode):
                raise GlbError(f"primitive mode is not an integer: {mode!r}")
            if mode != 4:
                skipped += 1
                continue
            attributes = prim.get("attributes")
            if not isinstance(attributes, dict) or "POSITION" not in attributes:
                raise GlbError("triangle primitive without POSITION attribute")
            vert_count = _accessor_count(gltf, attributes["POSITION"], "POSITION")
            vertices += vert_count
            triangle_primitives += 1
            if prim.get("indices") is not None:
                idx_count = _accessor_count(gltf, prim["indices"], "indices")
                indices += idx_count
                triangles += idx_count // 3
            else:
                indices += vert_count
                triangles += vert_count // 3
    if triangle_primitives == 0:
        suffix = (
            f" ({skipped} non-triangle primitive(s) skipped)" if skipped else ""
        )
        raise GlbError(f"no triangle primitives found{suffix}")
    return {
        "vertices": vertices,
        "indices": indices,
        "triangles": triangles,
        "skipped_non_triangle": skipped,
        "morph_primitives": morph_primitives,
    }


def texture_records(
    gltf: dict, bin_chunk: bytes | None, glb_path: Path
) -> tuple[list[dict], list[str], int]:
    """Per-image size records, warnings, and external byte total.

    Texture problems are warnings (the v1 loader ignores textures), but
    sizes are still reported.  Embedded images are read from the BIN
    chunk via their bufferView, as in validate-assets.js.
    """
    records: list[dict] = []
    warnings: list[str] = []
    external_bytes = 0
    images = gltf.get("images")
    if images is None:
        return records, warnings, external_bytes
    if not isinstance(images, list):
        warnings.append('"images" is not an array; ignoring textures')
        return records, warnings, external_bytes

    for i, image in enumerate(images):
        if not isinstance(image, dict):
            warnings.append(f"image {i} is not an object; skipped")
            continue
        name = image.get("name") or image.get("uri") or f"image{i}"
        data: bytes | None = None
        source = "embedded"
        uri = image.get("uri")
        if image.get("bufferView") is not None:
            views = gltf.get("bufferViews")
            view_index = image["bufferView"]
            if (
                not isinstance(views, list)
                or not _is_int(view_index)
                or not 0 <= view_index < len(views)
            ):
                warnings.append(f"texture {name}: bufferView {view_index!r} out of range")
            elif bin_chunk is None:
                warnings.append(f"texture {name}: no BIN chunk to read image data from")
            else:
                view = views[view_index]
                start = view.get("byteOffset", 0) if isinstance(view, dict) else 0
                length = view.get("byteLength", 0) if isinstance(view, dict) else 0
                if (
                    not _is_int(start)
                    or not _is_int(length)
                    or start < 0
                    or length < 0
                    or start + length > len(bin_chunk)
                ):
                    warnings.append(f"texture {name}: bufferView range outside BIN chunk")
                else:
                    data = bin_chunk[start:start + length]
        elif isinstance(uri, str) and uri.startswith("data:"):
            source = "data URI"
            payload = uri.split(",", 1)[1] if "," in uri else ""
            try:
                data = base64.b64decode(payload, validate=False)
            except (binascii.Error, ValueError) as exc:
                warnings.append(f"texture {name}: bad data URI ({exc})")
        elif isinstance(uri, str) and uri:
            source = "external"
            if "://" in uri:
                warnings.append(f"texture {name}: remote texture not fetched: {uri}")
            else:
                external = glb_path.parent / unquote(uri.split("?", 1)[0])
                if not external.is_file():
                    warnings.append(f"texture {name}: external file not found: {uri}")
                else:
                    data = external.read_bytes()
                    external_bytes += len(data)
        else:
            warnings.append(f"texture {name}: no image data (no bufferView or uri)")

        record: dict = {
            "name": str(name),
            "bytes": len(data) if data is not None else 0,
            "source": source,
            "width": None,
            "height": None,
            "format": None,
        }
        if data is not None:
            size = image_size(data)
            if size is None:
                warnings.append(
                    f"texture {name}: unknown image format (PNG or JPEG only)"
                )
            else:
                record["width"], record["height"], record["format"] = size
        records.append(record)
    return records, warnings, external_bytes


def is_pow2(value: int) -> bool:
    return value > 0 and (value & (value - 1)) == 0


def scan_excluded(assets_dir: Path, root: Path, errors: list[str]) -> None:
    """Fail on pmx/pmd/vmd (and vpd, matching the JS validator) under assets/."""
    for path in sorted(p for p in assets_dir.rglob("*") if p.is_file()):
        if path.suffix.lower() in EXCLUDED_EXTENSIONS:
            try:
                rel = path.relative_to(root).as_posix()
            except ValueError:
                rel = str(path)
            errors.append(
                f"excluded file under assets/: {rel} "
                f"({path.suffix.lower()} content must not ship)"
            )


def validate_operator(
    op_dir: Path,
    root: Path,
    errors: list[str],
    warnings: list[str],
    report: list[dict],
) -> None:
    op_id = op_dir.name
    err = lambda msg: errors.append(f"{op_id}: {msg}")  # noqa: E731
    warn = lambda msg: warnings.append(f"{op_id}: {msg}")  # noqa: E731

    manifest_path = op_dir / "operator.json"
    if not manifest_path.is_file():
        err("operator.json missing (assets/operators/*/operator.json required)")
        return
    try:
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    except (OSError, UnicodeDecodeError, json.JSONDecodeError) as exc:
        err(f"operator.json does not parse: {exc}")
        return
    if not isinstance(manifest, dict):
        err("operator.json is not a JSON object")
        return
    if manifest.get("id") is not None and manifest["id"] != op_id:
        warn(
            f'manifest id "{manifest["id"]}" does not match folder name "{op_id}"'
        )

    # Referenced GLB: files.model (validate-assets.js), else bare model
    # (GlbLoader), else first *.glb in the folder (GlbLoader fallback).
    files = manifest.get("files")
    rel_model = files.get("model") if isinstance(files, dict) else None
    if rel_model is None:
        rel_model = manifest.get("model")
    if rel_model is None:
        glbs = sorted(
            (p for p in op_dir.iterdir() if p.is_file() and p.suffix.lower() == ".glb"),
            key=lambda p: p.name,
        )
        if not glbs:
            err("operator.json references no model (files.model) and no .glb found")
            return
        warn(f"no files.model in operator.json; falling back to {glbs[0].name}")
        glb_path = glbs[0]
    elif not isinstance(rel_model, str) or not rel_model.lower().endswith(".glb"):
        err(f"files.model must name a .glb file: {rel_model!r}")
        return
    else:
        candidate = Path(rel_model)
        glb_path = candidate if candidate.is_absolute() else op_dir / candidate
        resolved_dir = op_dir.resolve()
        resolved = glb_path.resolve()
        if not resolved.is_relative_to(resolved_dir):
            err(f"model not inside the operator folder: {rel_model}")
            return
        glb_path = resolved
        if not glb_path.is_file():
            err(f"referenced GLB not found: {rel_model}")
            return

    try:
        data = glb_path.read_bytes()
    except OSError as exc:
        err(f"cannot read GLB {glb_path.name}: {exc}")
        return
    try:
        gltf, bin_chunk = parse_glb(data)
        counts = mesh_counts(gltf)
    except GlbError as exc:
        err(f"GLB {glb_path.name}: {exc}")
        return

    textures, texture_warnings, external_bytes = texture_records(
        gltf, bin_chunk, glb_path
    )
    for msg in texture_warnings:
        warn(msg)

    # --- warn-not-fail: v1 loader limitations + JS budget spirit --------
    skins = gltf.get("skins")
    if isinstance(skins, list) and skins:
        joints: set[int] = set()
        for skin in skins:
            if isinstance(skin, dict) and isinstance(skin.get("joints"), list):
                joints.update(j for j in skin["joints"] if _is_int(j))
        warn(
            f"{len(skins)} skin(s), {len(joints)} joint(s) present — v1 loader "
            "is static (bind pose only); skinning not supported yet"
        )
        if len(joints) > BONES_MAX:
            warn(f"{len(joints)} deforming bones (budget max {BONES_MAX})")
    if textures:
        warn(
            f"{len(textures)} texture(s) present — v1 loader ignores "
            "materials/textures (flat tint)"
        )
    if counts["morph_primitives"]:
        warn(
            f"morph targets in {counts['morph_primitives']} primitive(s) — "
            "v1 loader ignores blendshapes"
        )
    if gltf.get("animations"):
        warn("animations present — v1 loader does not play animations")
    if gltf.get("extensionsRequired"):
        warn(
            "extensionsRequired present ("
            + ", ".join(str(x) for x in gltf["extensionsRequired"])
            + ") — v1 loader ignores extensions"
        )
    if counts["skipped_non_triangle"]:
        warn(
            f"{counts['skipped_non_triangle']} non-triangle primitive(s) "
            "skipped — v1 loader draws mode 4 (TRIANGLES) only"
        )
    if counts["triangles"] > TRIANGLES_MAX:
        warn(
            f"LOD0 has {counts['triangles']} triangles "
            f"(budget max {TRIANGLES_MAX})"
        )
    if len(textures) > TEXTURES_MAX:
        warn(f"{len(textures)} textures (budget max {TEXTURES_MAX})")
    for tex in textures:
        if tex["width"] is None:
            continue
        dims = f'{tex["width"]}x{tex["height"]}'
        if not is_pow2(tex["width"]) or not is_pow2(tex["height"]):
            warn(f'texture {tex["name"]} is {dims} (sides should be powers of two)')
        elif max(tex["width"], tex["height"]) > TEXTURE_MAX_SIZE:
            warn(
                f'texture {tex["name"]} is {dims} '
                f"(budget max side {TEXTURE_MAX_SIZE})"
            )
    total_bytes = len(data) + external_bytes
    if total_bytes > DOWNLOAD_MAX_BYTES:
        warn(
            f"download is {total_bytes / (1024 * 1024):.2f} MB "
            f"(budget max {DOWNLOAD_MAX_BYTES / (1024 * 1024):.0f} MB)"
        )

    report.append(
        {
            "id": op_id,
            "vertices": counts["vertices"],
            "indices": counts["indices"],
            "triangles": counts["triangles"],
            "textures": textures,
            "kb": round(total_bytes / 1024),
        }
    )


def run_all(root: Path) -> tuple[list[str], list[str], list[dict]]:
    errors: list[str] = []
    warnings: list[str] = []
    report: list[dict] = []
    assets_dir = root / "assets"
    operators_dir = assets_dir / "operators"

    if not assets_dir.is_dir():
        errors.append(f"assets/ not found under root: {root}")
        return errors, warnings, report
    scan_excluded(assets_dir, root, errors)

    if not operators_dir.is_dir():
        errors.append("assets/operators/ not found")
        return errors, warnings, report
    op_dirs = sorted(
        (p for p in operators_dir.iterdir() if p.is_dir()), key=lambda p: p.name
    )
    if not op_dirs:
        warnings.append("no operators found in assets/operators/")
    for op_dir in op_dirs:
        validate_operator(op_dir, root, errors, warnings, report)
    return errors, warnings, report


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument(
        "--root",
        type=Path,
        default=None,
        help="project root containing assets/ (default: parent of scripts/)",
    )
    args = parser.parse_args(argv)
    root = (
        args.root.resolve()
        if args.root is not None
        else Path(__file__).resolve().parent.parent
    )

    errors, warnings, report = run_all(root)
    for row in report:
        print(
            f'  {row["id"]:<14} verts {row["vertices"]:>7} '
            f'indices {row["indices"]:>7} tris {row["triangles"]:>7}  '
            f'textures {len(row["textures"])}  {row["kb"]} KB'
        )
        for tex in row["textures"]:
            size = (
                f'{tex["width"]}x{tex["height"]} {tex["format"]}'
                if tex["width"] is not None
                else "unknown size"
            )
            print(
                f'    texture: {tex["name"]} {size} '
                f'{tex["bytes"]} bytes ({tex["source"]})'
            )
    for warning in warnings:
        print(f"WARN  {warning}")
    for error in errors:
        print(f"ERROR {error}")
    ok = not errors
    print(
        f'native asset validation passed ({len(report)} operator'
        f'{"s" if len(report) != 1 else ""})'
        if ok
        else f"native asset validation FAILED: {len(errors)} error(s)"
    )
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())

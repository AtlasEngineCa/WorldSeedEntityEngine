#!/usr/bin/env python3
"""Export compiled WorldSeed model geometry as a runtime-map model contract.

This is a read-only exporter: it consumes the resource files emitted by the
engine's existing pack compiler and writes a deterministic JSON description of
the rig, per-face mesh vertices, UVs, mappings, and source textures.
"""
from __future__ import annotations

import argparse
import json
import math
import re
import struct
from pathlib import Path
from typing import Any


FACES: dict[str, tuple[tuple[int, int, int], ...]] = {
    "down": ((0, 0, 1), (0, 0, 0), (1, 0, 0), (1, 0, 1)),
    "up": ((0, 1, 0), (0, 1, 1), (1, 1, 1), (1, 1, 0)),
    "north": ((1, 1, 0), (1, 0, 0), (0, 0, 0), (0, 1, 0)),
    "south": ((0, 1, 1), (0, 0, 1), (1, 0, 1), (1, 1, 1)),
    "west": ((0, 1, 0), (0, 0, 0), (0, 0, 1), (0, 1, 1)),
    "east": ((1, 1, 1), (1, 0, 1), (1, 0, 0), (1, 1, 0)),
}
FACE_ORDER = tuple(FACES)
UV_CORNERS = ((0, 0), (0, 1), (1, 1), (1, 0))


class ExportError(ValueError):
    """Input assets cannot be represented by the runtime-map contract."""


def _read_json(path: Path) -> Any:
    try:
        with path.open(encoding="utf-8") as stream:
            return json.load(stream)
    except OSError as exc:
        raise ExportError(f"Cannot read {path}: {exc}") from exc
    except json.JSONDecodeError as exc:
        raise ExportError(f"Invalid JSON in {path}: {exc}") from exc


def _vec(value: Any, where: str) -> tuple[float, float, float]:
    if not isinstance(value, list) or len(value) != 3:
        raise ExportError(f"{where}: expected a three component vector")
    result = tuple(float(v) for v in value)
    if not all(math.isfinite(v) for v in result):
        raise ExportError(f"{where}: non-finite vector")
    return result  # type: ignore[return-value]


def _png_size(path: Path) -> tuple[int, int]:
    try:
        with path.open("rb") as stream:
            head = stream.read(24)
    except OSError as exc:
        raise ExportError(f"Cannot read texture {path}: {exc}") from exc
    if len(head) != 24 or head[:8] != b"\x89PNG\r\n\x1a\n" or head[12:16] != b"IHDR":
        raise ExportError(f"Texture is not a supported PNG: {path}")
    width, height = struct.unpack(">II", head[16:24])
    if width <= 0 or height <= 0:
        raise ExportError(f"Invalid PNG dimensions: {path}")
    return width, height


def _texture_animation(root: Path, texture: dict[str, Any]) -> dict[str, Any]:
    """Validate resource-pack animation metadata using vanilla's frame-grid rules."""
    image_path = root / texture["path"]
    metadata_path = image_path.with_name(image_path.name + ".mcmeta")
    if not metadata_path.is_file():
        return {"frame_count": 1, "animated": False}
    metadata = _read_json(metadata_path)
    if not isinstance(metadata, dict):
        raise ExportError(f"{metadata_path}: metadata root must be an object")
    unsupported_sections = set(metadata) - {"animation"}
    if unsupported_sections:
        raise ExportError(f"{metadata_path}: unsupported texture metadata sections {sorted(unsupported_sections)}")
    animation = metadata.get("animation")
    if animation is None:
        return {"frame_count": 1, "animated": False}
    if not isinstance(animation, dict):
        raise ExportError(f"{metadata_path}: animation section must be an object")
    allowed_fields = {"frames", "width", "height", "frametime", "interpolate"}
    extra_fields = set(animation) - allowed_fields
    if extra_fields:
        raise ExportError(f"{metadata_path}: unsupported animation fields {sorted(extra_fields)}")
    width, height = texture["width"], texture["height"]

    def dimension(name: str, fallback: int | None) -> int | None:
        value = animation.get(name)
        if value is None:
            return fallback
        if isinstance(value, bool) or not isinstance(value, int) or value <= 0:
            raise ExportError(f"{metadata_path}: animation {name} must be a positive integer")
        return value

    explicit_width = animation.get("width")
    explicit_height = animation.get("height")
    if explicit_width is not None:
        frame_width = dimension("width", None)
        frame_height = dimension("height", height)
    elif explicit_height is not None:
        frame_width = width
        frame_height = dimension("height", None)
    else:
        frame_width = frame_height = min(width, height)
    assert frame_width is not None and frame_height is not None
    if width % frame_width or height % frame_height:
        raise ExportError(f"{metadata_path}: texture dimensions are not multiples of its animation frame size")
    physical_frame_count = (width // frame_width) * (height // frame_height)
    frame_time = animation.get("frametime", 1)
    if isinstance(frame_time, bool) or not isinstance(frame_time, int) or frame_time <= 0:
        raise ExportError(f"{metadata_path}: animation frametime must be a positive integer")
    interpolate = animation.get("interpolate", False)
    if not isinstance(interpolate, bool):
        raise ExportError(f"{metadata_path}: animation interpolate must be boolean")
    frames = animation.get("frames")
    if frames is None:
        sequence = list(range(physical_frame_count))
    else:
        if not isinstance(frames, list):
            raise ExportError(f"{metadata_path}: animation frames must be an array")
        sequence = []
        for index, frame in enumerate(frames):
            if isinstance(frame, int) and not isinstance(frame, bool):
                frame_index = frame
            elif isinstance(frame, dict):
                frame_index = frame.get("index")
                if isinstance(frame_index, bool) or not isinstance(frame_index, int) or frame_index < 0:
                    raise ExportError(f"{metadata_path}: frame {index} has invalid index")
                frame_duration = frame.get("time", frame_time)
                if isinstance(frame_duration, bool) or not isinstance(frame_duration, int) or frame_duration <= 0:
                    raise ExportError(f"{metadata_path}: frame {index} has invalid time")
            else:
                raise ExportError(f"{metadata_path}: frame {index} must be an integer or object")
            if frame_index < 0 or frame_index >= physical_frame_count:
                raise ExportError(f"{metadata_path}: frame {index} index is outside the texture frame grid")
            sequence.append(frame_index)
    if physical_frame_count != 1 or len(sequence) != 1 or sequence[0] != 0:
        raise ExportError(
            f"{metadata_path}: multi-frame texture grids/sequences are unsupported by the static runtime shader"
        )
    return {"frame_count": 1, "animated": False}


def _rotate_xyz(point: tuple[float, float, float], degrees: tuple[float, float, float]) -> tuple[float, float, float]:
    """Apply the same extrinsic XYZ element rotation used by the GPU pack builder."""
    x, y, z = point
    ax, ay, az = (math.radians(v) for v in degrees)
    cy, sy = math.cos(ax), math.sin(ax)
    y, z = y * cy - z * sy, y * sy + z * cy
    cx, sx = math.cos(ay), math.sin(ay)
    x, z = x * cx + z * sx, -x * sx + z * cx
    cz, sz = math.cos(az), math.sin(az)
    x, y = x * cz - y * sz, x * sz + y * cz
    return x, y, z


def _pack_index(root: Path) -> tuple[dict[str, Any], dict[int, Path]]:
    """The model mappings, and the item model file of every custom model data number.

    PackBuilder renames models, states and bones whose names are not legal resource
    locations (capitals, spaces, accents, two names that clean up to the same text), so the
    pack's own dispatch table is the only reliable way from a bone to its file.
    """
    key = str(root)
    if key not in _PACK_INDEX:
        mapping_path = root / "model_mappings.json"
        mapping = _read_json(mapping_path) if mapping_path.is_file() else {}
        files: dict[int, Path] = {}
        items = root / "resourcepack/assets/minecraft/items"
        for item in sorted(items.glob("*.json")) if items.is_dir() else []:
            model = _read_json(item).get("model")
            if not isinstance(model, dict) or model.get("type") != "range_dispatch":
                continue
            for entry in model.get("entries", []):
                reference = entry.get("model", {}).get("model") if isinstance(entry, dict) else None
                if not isinstance(reference, str) or ":" not in reference:
                    continue
                namespace, path = reference.split(":", 1)
                files[int(entry["threshold"])] = (
                    root / "resourcepack/assets" / namespace / "models" / (path + ".json"))
        _PACK_INDEX[key] = (mapping if isinstance(mapping, dict) else {}, files)
    return _PACK_INDEX[key]


# Read once per export; export_model drops its root's entry before it starts.
_PACK_INDEX: dict[str, tuple[dict[str, Any], dict[int, Path]]] = {}


def _bone_model_path(root: Path, model_id: str, bone_name: str) -> Path:
    """The ``normal`` item model file of a bone (it may not exist: a bone without cubes has none)."""
    mapping, files = _pack_index(root)
    entry = mapping.get(f"{model_id}/{bone_name}")
    ids = entry.get("id") if isinstance(entry, dict) else None
    number = ids.get("normal") if isinstance(ids, dict) else None
    if number is not None and int(number) in files:
        return files[int(number)]
    # A tree without the dispatch table (hand-made, or older than the renaming).
    legacy = re.sub(r"[^a-z0-9._-]", "_", bone_name.lower()) + ".json"
    return root / "resourcepack/assets/worldseed/models/mobs" / model_id / "normal" / legacy


def _normal_geometry(root: Path, model_id: str, bone_name: str) -> tuple[Path, dict[str, Any]] | None:
    path = _bone_model_path(root, model_id, bone_name)
    if not path.is_file():
        return None
    return path, _read_json(path)


def _resolve_texture(root: Path, resourcepack: Path, aliases: dict[str, Any], slot: str,
                     where: str) -> dict[str, Any]:
    current = slot
    visited: set[str] = set()
    while True:
        if current in visited:
            raise ExportError(f"{where}: texture alias cycle at {current!r}")
        visited.add(current)
        if current not in aliases:
            raise ExportError(f"{where}: unresolved texture alias {current!r}")
        value = aliases[current]
        if not isinstance(value, str) or not value:
            raise ExportError(f"{where}: invalid texture alias value for {current!r}")
        if value.startswith("#"):
            current = value[1:]
            continue
        resource = value
        if ":" in resource:
            namespace, texture_path = resource.split(":", 1)
        else:
            namespace, texture_path = "minecraft", resource
        if not namespace or not texture_path or ".." in Path(texture_path).parts:
            raise ExportError(f"{where}: invalid texture resource {resource!r}")
        texture_path = texture_path.removesuffix(".png")
        if not texture_path.startswith("textures/"):
            texture_path = "textures/" + texture_path
        rel_path = resourcepack / "assets" / namespace / Path(texture_path + ".png")
        actual = root / rel_path
        width, height = _png_size(actual)
        return {"resource": resource, "path": rel_path.as_posix(), "width": width, "height": height}


def _special_dispatch(name: str, locator: bool) -> str | None:
    """Mirror GenericModelImpl.registerBoneSuppliers dispatch predicates."""
    if locator:
        return "locator"
    if name in ("nametag", "tag_name"):
        return "nametag"
    if "hitbox" in name:
        return "hitbox"
    if "vfx" in name:
        return "vfx"
    if "seat" in name:
        return "seat"
    return None


def _parse_faces(faces: Any, where: str) -> dict[str, dict[str, Any]]:
    if not isinstance(faces, dict) or set(faces) != set(FACE_ORDER):
        missing = sorted(set(FACE_ORDER) - set(faces or {})) if isinstance(faces, dict) else list(FACE_ORDER)
        extra = sorted(set(faces) - set(FACE_ORDER)) if isinstance(faces, dict) else []
        raise ExportError(f"{where}: expected all six cube faces; missing={missing}, extra={extra}")
    parsed: dict[str, dict[str, Any]] = {}
    for face in FACE_ORDER:
        data = faces[face]
        if not isinstance(data, dict):
            raise ExportError(f"{where}/{face}: face must be an object")
        unsupported = set(data) - {"uv", "texture", "rotation", "tintindex", "cullface"}
        if unsupported:
            raise ExportError(f"{where}/{face}: unsupported face appearance fields {sorted(unsupported)}")
        tint_index = data.get("tintindex", -1)
        if isinstance(tint_index, bool) or not isinstance(tint_index, int) or tint_index != -1:
            raise ExportError(f"{where}/{face}: tinted faces are unsupported")
        if data.get("cullface") is not None:
            raise ExportError(f"{where}/{face}: cullface is unsupported")
        uv = data.get("uv")
        if not isinstance(uv, list) or len(uv) != 4:
            raise ExportError(f"{where}/{face}: expected a four-coordinate UV rectangle")
        uv = tuple(float(v) for v in uv)
        if not all(math.isfinite(v) for v in uv):
            raise ExportError(f"{where}/{face}: non-finite UV rectangle")
        rotation = data.get("rotation", 0)
        if isinstance(rotation, bool) or not isinstance(rotation, (int, float)) or rotation % 90 != 0:
            raise ExportError(f"{where}/{face}: UV rotation must be a multiple of 90 degrees")
        texture = data.get("texture")
        if not isinstance(texture, str) or not texture:
            raise ExportError(f"{where}/{face}: missing texture identifier")
        parsed[face] = {"uv": uv, "rotation": int(rotation) % 360, "texture": texture}
    return parsed


def _bone_mesh(root: Path, model_id: str, bone_name: str,
               textures: dict[str, dict[str, Any]]) -> list[dict[str, Any]]:
    found = _normal_geometry(root, model_id, bone_name)
    if found is None:
        return []
    path, model = found
    unsupported_model_fields = set(model) - {"textures", "elements", "display", "texture_size"}
    if unsupported_model_fields:
        raise ExportError(f"{path}: unsupported item-model appearance fields {sorted(unsupported_model_fields)}")
    elements = model.get("elements")
    if not isinstance(elements, list):
        raise ExportError(f"{path}: missing elements array")
    texture_aliases = model.get("textures")
    if not isinstance(texture_aliases, dict):
        raise ExportError(f"{path}: missing texture aliases")
    display = model.get("display", {}).get("fixed", {})
    if not isinstance(display, dict):
        raise ExportError(f"{path}: invalid fixed display transform")
    fixed_rotation = display.get("rotation", [0, 0, 0])
    if _vec(fixed_rotation, f"{path}: display.fixed.rotation") != (0.0, 0.0, 0.0):
        raise ExportError(f"{path}: fixed display rotation is unsupported")
    fixed_translation = _vec(display.get("translation", [0, 0, 0]), f"{path}: display.fixed.translation")
    fixed_scale = _vec(display.get("scale", [1, 1, 1]), f"{path}: display.fixed.scale")
    result: list[dict[str, Any]] = []
    for element_index, element in enumerate(elements):
        where = f"{path}: element {element_index}"
        unsupported = set(element) - {"from", "to", "faces", "rotation", "shade", "light_emission"}
        if unsupported:
            raise ExportError(f"{where}: unsupported element appearance fields {sorted(unsupported)}")
        shade = element.get("shade", True)
        if not isinstance(shade, bool):
            raise ExportError(f"{where}: invalid shade flag")
        light_emission = element.get("light_emission", 0)
        if not isinstance(light_emission, int) or isinstance(light_emission, bool) or not (0 <= light_emission <= 15):
            raise ExportError(f"{where}: invalid light_emission value")
        lo = _vec(element.get("from"), where + ".from")
        hi = _vec(element.get("to"), where + ".to")
        rotation = element.get("rotation", {})
        if not isinstance(rotation, dict):
            raise ExportError(f"{where}: invalid element rotation")
        rotation_fields = set(rotation) - {"x", "y", "z", "origin", "rescale"}
        if rotation_fields:
            raise ExportError(f"{where}: unsupported element rotation fields {sorted(rotation_fields)}")
        if rotation.get("rescale", False) is not False:
            raise ExportError(f"{where}: rescaled element rotations are unsupported")
        angles = tuple(float(rotation.get(axis, 0)) for axis in "xyz")
        if not all(math.isfinite(v) for v in angles):
            raise ExportError(f"{where}: non-finite element rotation")
        origin = _vec(rotation.get("origin", [8, 8, 8]), where + ".rotation.origin")
        faces = _parse_faces(element.get("faces"), where)
        for face in FACE_ORDER:
            face_data = faces[face]
            texture_id = face_data["texture"].removeprefix("#")
            if texture_id not in texture_aliases:
                raise ExportError(f"{where}/{face}: texture slot {texture_id!r} is not declared by this bone model")
            if texture_id not in textures:
                raise ExportError(f"{where}/{face}: texture {texture_id!r} is not compiled for this model")
            width, height = textures[texture_id]["width"], textures[texture_id]["height"]
            u0, v0, u1, v1 = face_data["uv"]
            if min(u0, u1) < 0 or max(u0, u1) > 16 or min(v0, v1) < 0 or max(v0, v1) > 16:
                raise ExportError(f"{where}/{face}: UV rectangle extends outside the source texture")
            for vertex_index, corner in enumerate(FACES[face]):
                item_vertex = tuple(hi[i] if corner[i] else lo[i] for i in range(3))
                rotated = _rotate_xyz(tuple(item_vertex[i] - origin[i] for i in range(3)), angles)
                item_vertex = tuple(rotated[i] + origin[i] for i in range(3))
                # Same fixed-display to engine-space conversion as build_gpu_animation_pack.py.
                local_vertex = tuple(
                    (((item_vertex[i] / 16.0) - 0.5) * fixed_scale[i] + fixed_translation[i] / 16.0)
                    * (-1.0 if i in (0, 2) else 1.0)
                    for i in range(3)
                )
                # Preserve the builder's face-vertex UV corner ordering and face rotation.
                old_index = (vertex_index + face_data["rotation"] // 90) % 4
                old_u, old_v = UV_CORNERS[old_index]
                u_px = face_data["uv"][2 if old_u else 0] / 16.0 * width
                v_px = face_data["uv"][3 if old_v else 1] / 16.0 * height
                if not all(math.isfinite(v) for v in (*local_vertex, u_px, v_px)):
                    raise ExportError(f"{where}/{face}: non-finite exported vertex or UV")
                result.append({
                    "bone": bone_name,
                    "localVertex": list(local_vertex),
                    "visualPixelUV": [u_px, v_px],
                    "face": face,
                    "vertex": vertex_index,
                    "texture": texture_id,
                    "textureResource": textures[texture_id]["resource"],
                    "element": element_index,
                })
    return result


def export_model(root: Path, model_id: str, scale: float) -> dict[str, Any]:
    if not model_id or model_id.startswith("/") or ".." in Path(model_id).parts:
        raise ExportError("Model ID must be a relative compiled model path")
    if not math.isfinite(scale) or scale <= 0:
        raise ExportError("Scale must be finite and positive")
    root = root.resolve()
    _PACK_INDEX.pop(str(root), None)
    geo_path = root / "models" / model_id / "model.geo.json"
    map_path = root / "model_mappings.json"
    geometry = _read_json(geo_path)
    mapping = _read_json(map_path)
    try:
        bones = geometry["minecraft:geometry"][0]["bones"]
    except (KeyError, IndexError, TypeError) as exc:
        raise ExportError(f"{geo_path}: missing minecraft geometry bones") from exc
    if not isinstance(bones, list) or not bones:
        raise ExportError(f"{geo_path}: bones must be a nonempty array")
    by_name: dict[str, dict[str, Any]] = {}
    for bone in bones:
        name = bone.get("name") if isinstance(bone, dict) else None
        if not isinstance(name, str) or not name or name in by_name:
            raise ExportError(f"{geo_path}: missing or duplicate bone name {name!r}")
        parent = bone.get("parent")
        if parent is not None and (not isinstance(parent, str) or parent not in {b.get("name") for b in bones}):
            raise ExportError(f"{geo_path}: bone {name!r} has missing parent {parent!r}")
        by_name[name] = bone

    resourcepack_root = Path("resourcepack")
    resource_base = Path("assets/worldseed")
    model_resource = resourcepack_root / resource_base / "models/mobs" / model_id
    # Item-model texture dictionaries are repeated on each bone; use the first
    # rendered standard bone model and validate every face reference below.
    first_model = None
    first_model_path = None
    for bone in bones:
        name = bone["name"]
        if _special_dispatch(name, bool(bone.get("locator"))):
            continue
        candidate = _bone_model_path(root, model_id, name)
        if candidate.is_file() and _read_json(candidate).get("elements"):
            first_model = _read_json(candidate)
            first_model_path = candidate
            break
    if first_model is None:
        raise ExportError(f"No rendered standard bone item model found under {root / model_resource}")
    texture_refs = first_model.get("textures")
    if not isinstance(texture_refs, dict) or not texture_refs:
        raise ExportError(f"{first_model_path}: missing texture dictionary")
    texture_ids = sorted(texture_refs, key=lambda s: (not str(s).isdigit(), int(s) if str(s).isdigit() else str(s)))
    textures: dict[str, dict[str, Any]] = {
        str(texture_id): _resolve_texture(root, resourcepack_root, texture_refs, str(texture_id),
                                          f"{first_model_path}: texture {texture_id!r}")
        for texture_id in texture_ids
    }
    for texture in textures.values():
        texture["animation"] = _texture_animation(root, texture)

    # Build mesh descriptors first, then retain their ancestors and assign stable
    # indices in compiled geo order. This keeps empty ancestors without exporting
    # special-part meshes.
    descriptors_by_name: dict[str, list[dict[str, Any]]] = {}
    render_names: set[str] = set()
    for bone in bones:
        name = bone["name"]
        if _special_dispatch(name, bool(bone.get("locator"))):
            continue
        geo_cubes = bone.get("cubes", [])
        if not isinstance(geo_cubes, list):
            raise ExportError(f"{geo_path}: {name}.cubes must be an array")
        if geo_cubes and not _bone_model_path(root, model_id, name).is_file():
            raise ExportError(f"Rendered standard bone {name!r} has compiled cubes but no normal item model")
        compiled = _normal_geometry(root, model_id, name)
        if compiled is not None and geo_cubes:
            item_textures = compiled[1].get("textures")
            if not isinstance(item_textures, dict):
                raise ExportError(f"{compiled[0]}: missing texture aliases")
            for slot, value in item_textures.items():
                resolved = _resolve_texture(root, resourcepack_root, item_textures, str(slot),
                                            f"{compiled[0]}: texture {slot!r}")
                expected = textures.get(str(slot))
                if expected is None or resolved["resource"] != expected["resource"]:
                    raise ExportError(f"{compiled[0]}: texture slot {slot!r} differs from the model texture table")
        mesh = _bone_mesh(root, model_id, name, textures)
        if mesh:
            descriptors_by_name[name] = mesh
            render_names.add(name)
    if not render_names:
        raise ExportError(f"{geo_path}: model has no renderable standard bone geometry")

    included = set(render_names)
    for name in tuple(render_names):
        parent = by_name[name].get("parent")
        visited: set[str] = set()
        while parent is not None:
            if parent in visited:
                raise ExportError(f"{geo_path}: parent cycle at {parent!r}")
            visited.add(parent)
            included.add(parent)
            parent = by_name[parent].get("parent")
    ordered = [bone for bone in bones if bone["name"] in included]
    indices = {bone["name"]: i for i, bone in enumerate(ordered)}
    output_bones: list[dict[str, Any]] = []
    descriptors: list[dict[str, Any]] = []
    for bone in ordered:
        name = bone["name"]
        parent = bone.get("parent")
        pivot_geo = _vec(bone.get("pivot", [0, 0, 0]), f"{geo_path}: {name}.pivot")
        # GenericModelImpl.loadBones mirrors only X when constructing ModelBoneImpl.pivot.
        pivot = [-pivot_geo[0], pivot_geo[1], pivot_geo[2]]
        geo_rotation = _vec(bone.get("rotation", [0, 0, 0]), f"{geo_path}: {name}.rotation")
        # GenericModelImpl.loadBones applies the same X/Y sign conversion to geo rotation.
        rotation = [-geo_rotation[0], -geo_rotation[1], geo_rotation[2]]
        mesh_descriptors = descriptors_by_name.get(name, [])
        mapping_entry = mapping.get(f"{model_id}/{name}")
        if mesh_descriptors:
            if not isinstance(mapping_entry, dict) or "offset" not in mapping_entry:
                raise ExportError(f"Missing model mapping offset for rendered bone {model_id}/{name}")
            offset = _vec(mapping_entry["offset"], f"mapping {model_id}/{name}.offset")
        else:
            # Empty/special hierarchy-only nodes carry no independently rendered mesh.
            offset = (0.0, 0.0, 0.0)
        probes: list[list[float]] = []
        if mesh_descriptors:
            points = [tuple(d["localVertex"][axis] * 4.0 + offset[axis] for axis in range(3))
                      for d in mesh_descriptors]
            low = [min(p[i] for p in points) for i in range(3)]
            high = [max(p[i] for p in points) for i in range(3)]
            probes = [[high[x] if bit & 1 else low[x] for x, bit in enumerate(bits)]
                      for bits in ((0, 0, 0), (0, 0, 1), (0, 1, 0), (0, 1, 1),
                                   (1, 0, 0), (1, 0, 1), (1, 1, 0), (1, 1, 1))]
        else:
            probes = [[0.0, 0.0, 0.0]]
        output_bones.append({
            "name": name,
            "parent": parent if parent in indices else None,
            "pivot": pivot,
            "rotation": rotation,
            "offset": list(offset),
            "probes": probes,
            "rendered": bool(mesh_descriptors),
            "special": _special_dispatch(name, bool(bone.get("locator"))),
        })
        for descriptor in mesh_descriptors:
            out = dict(descriptor)
            out["boneIndex"] = indices[name]
            descriptors.append(out)

    descriptors = _largest_cubes_first(descriptors)
    return {
        "version": 1,
        "model_id": model_id,
        "scale": scale,
        "source": {
            "geometry": (Path("models") / model_id / "model.geo.json").as_posix(),
            "mappings": "model_mappings.json",
            "resourcepack": resource_base.as_posix(),
        },
        "textures": textures,
        "bones": output_bones,
        "descriptors": descriptors,
    }


def _cube_area(cube: list[dict[str, Any]]) -> float:
    points = [d["localVertex"] for d in cube]
    size = [max(p[i] for p in points) - min(p[i] for p in points) for i in range(3)]
    return 2.0 * (size[0] * size[1] + size[1] * size[2] + size[0] * size[2])


def _largest_cubes_first(descriptors: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """Order whole cubes (24 vertices each) by surface area, largest first.

    The carrier draws vertices in this order, so a lower level of detail is simply a carrier
    with fewer vertices: it keeps the cubes that make up most of the visible surface.
    """
    if len(descriptors) % 24:
        raise ExportError("Mesh descriptors are not whole cubes")
    cubes = [descriptors[i:i + 24] for i in range(0, len(descriptors), 24)]
    for cube in cubes:
        if len({d["boneIndex"] for d in cube}) != 1:
            raise ExportError("A cube's vertices belong to more than one bone")
    order = sorted(range(len(cubes)), key=lambda i: (-_cube_area(cubes[i]), i))
    return [d for i in order for d in cubes[i]]


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", required=True, type=Path, help="Compiled resource root (for example build/resources/test)")
    parser.add_argument("--model", required=True, help="Compiled model ID (for example gem_golem.bbmodel)")
    parser.add_argument("--scale", required=True, type=float)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    try:
        result = export_model(args.root, args.model, args.scale)
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(result, separators=(",", ":")) + "\n", encoding="utf-8")
    except ExportError as exc:
        parser.error(str(exc))
    print(json.dumps({
        "output": str(args.output),
        "model_id": result["model_id"],
        "bones": len(result["bones"]),
        "rendered_bones": sum(b["rendered"] for b in result["bones"]),
        "descriptors": len(result["descriptors"]),
        "textures": {key: [value["width"], value["height"]] for key, value in result["textures"].items()},
    }))


if __name__ == "__main__":
    main()

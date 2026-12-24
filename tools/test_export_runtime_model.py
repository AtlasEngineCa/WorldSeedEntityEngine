#!/usr/bin/env python3
"""Focused tests for the compiled-model runtime exporter."""
from __future__ import annotations

import json
import math
import struct
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from export_runtime_model import ExportError, export_model


ROOT = Path(__file__).resolve().parent.parent
COMPILED = ROOT / "build/resources/test"


def _write_json(path: Path, value: object) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value), encoding="utf-8")


def _write_stub_png(path: Path, width: int, height: int) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    data = bytearray(24)
    data[:8] = b"\x89PNG\r\n\x1a\n"
    data[12:16] = b"IHDR"
    data[16:24] = struct.pack(">II", width, height)
    path.write_bytes(data)


def _rotated_down_vertex(item: dict, element_index: int) -> list[float]:
    """The first vertex of an element's down face as the client places it: rotated about x, then y, then z."""
    element = item["elements"][element_index]
    angle_x, angle_y, angle_z = (math.radians(element["rotation"].get(axis, 0)) for axis in "xyz")
    lo, hi = element["from"], element["to"]
    corner = (0, 0, 1)
    point = [hi[i] if corner[i] else lo[i] for i in range(3)]
    origin = element["rotation"]["origin"]
    x, y, z = (point[i] - origin[i] for i in range(3))
    y, z = y * math.cos(angle_x) - z * math.sin(angle_x), y * math.sin(angle_x) + z * math.cos(angle_x)
    x, z = x * math.cos(angle_y) + z * math.sin(angle_y), -x * math.sin(angle_y) + z * math.cos(angle_y)
    x, y = x * math.cos(angle_z) - y * math.sin(angle_z), x * math.sin(angle_z) + y * math.cos(angle_z)
    rotated = [origin[0] + x, origin[1] + y, origin[2] + z]
    fixed = item["display"]["fixed"]
    return [(((rotated[i] / 16 - .5) * fixed["scale"][i] + fixed["translation"][i] / 16)
             * (-1 if i in (0, 2) else 1)) for i in range(3)]


def _fixture(root: Path, model_id: str = "sample.bbmodel") -> tuple[Path, Path]:
    bones = [
        {
            "name": "body", "parent": "locator_parent", "pivot": [2, 3, 4],
            "rotation": [-10, -20, 30], "cubes": [{"origin": [0, 0, 0], "size": [1, 1, 1]}],
        },
        {
            "name": "locator_parent", "pivot": [-1, 2, 3], "rotation": [0, 0, 0],
            "locator": True, "cubes": [],
        },
    ]
    geo_path = root / "models" / model_id / "model.geo.json"
    _write_json(geo_path, {"minecraft:geometry": [{"bones": bones}]})
    _write_json(root / "model_mappings.json", {
        f"{model_id}/body": {"offset": [0.5, 1.0, -0.5], "diff": [9, 8, 7]},
    })
    faces = {
        name: {"uv": [0, 0, 16, 16], "texture": "0", "rotation": 90 if name == "north" else 0}
        for name in ("down", "up", "north", "south", "west", "east")
    }
    item = {
        "textures": {"0": "#skin", "skin": "worldseed:item/sample/normal/custom"},
        "elements": [{
            "from": [0, 0, 0], "to": [16, 16, 16], "faces": faces,
            "rotation": {"x": 0, "y": 0, "z": 90, "origin": [8, 8, 8]},
        }],
        "display": {"fixed": {"rotation": [0, 0, 0], "translation": [0, 0, 0], "scale": [-4, 4, -4]}},
    }
    _write_json(root / "resourcepack/assets/worldseed/models/mobs" / model_id / "normal/body.json", item)
    _write_stub_png(root / "resourcepack/assets/worldseed/textures/item/sample/normal/custom.png", 32, 16)
    return geo_path, root / "resourcepack/assets/worldseed/models/mobs" / model_id / "normal/body.json"


@unittest.skipUnless(
    all((COMPILED / "models" / f"{name}.bbmodel/model.geo.json").is_file()
        for name in ("gem_golem", "hootvalve", "marrowhound", "ticktick", "tuff_golem")),
    "compiled test resource set is not present",
)
class RealCompiledAssetTests(unittest.TestCase):
    def test_gem_golem_exports_render_mesh_and_required_empty_ancestors(self) -> None:
        data = export_model(COMPILED, "gem_golem.bbmodel", 1.0)
        self.assertEqual(len(data["bones"]), 20)
        self.assertEqual(sum(b["rendered"] for b in data["bones"]), 18)
        self.assertEqual(len(data["descriptors"]), 2016)
        self.assertTrue(any(abs(uv - round(uv)) > 1e-9
                            for descriptor in data["descriptors"]
                            for uv in descriptor["visualPixelUV"]))
        by_name = {b["name"]: b for b in data["bones"]}
        self.assertIn("body", by_name)
        self.assertIn("all", by_name)
        self.assertFalse(by_name["body"]["rendered"])
        self.assertEqual(by_name["body"]["offset"], [0.0, 0.0, 0.0])
        self.assertEqual(by_name["all"]["parent"], None)
        self.assertEqual(data["textures"]["0"]["width"], 128)
        self.assertEqual(data["textures"]["0"]["height"], 128)
        self.assertEqual(data["textures"]["0"]["animation"], {"frame_count": 1, "animated": False})
        forbidden = {"hitbox", "hit_vfx", "nametag", "seat"}
        self.assertFalse(any(d["bone"] in forbidden for d in data["descriptors"]))

    def test_bones_with_uppercase_names_find_their_lowercase_item_models(self) -> None:
        # PackBuilder writes "Head" as head.json; a player-shaped model must still export.
        result = export_model(COMPILED, "steve.bbmodel", 1.0)
        rendered = {bone["name"] for bone in result["bones"] if bone["rendered"]}
        self.assertEqual(rendered, {"Head", "Body", "RightArm", "LeftArm", "RightLeg", "LeftLeg"})

    def test_bones_use_java_mirror_pivot_and_rotation(self) -> None:
        # One model for each axis its bones are rotated about.
        for model_id, axis, bones, descriptors in (
            ("marrowhound.bbmodel", 0, 20, 816),
            ("ticktick.bbmodel", 1, 15, 912),
            ("hootvalve.bbmodel", 2, 11, 1416),
        ):
            with self.subTest(model=model_id):
                data = export_model(COMPILED, model_id, 1.0)
                self.assertEqual(len(data["bones"]), bones)
                self.assertEqual(sum(b["rendered"] for b in data["bones"]), bones)
                self.assertEqual(len(data["descriptors"]), descriptors)
                source = json.loads((COMPILED / "models" / model_id / "model.geo.json").read_text())
                source_bones = {b["name"]: b for b in source["minecraft:geometry"][0]["bones"]}
                self.assertTrue(any(b["rotation"][axis] for b in data["bones"]))
                self.assertTrue(any(b["pivot"][0] for b in data["bones"]))
                for bone in data["bones"]:
                    x, y, z = source_bones[bone["name"]]["pivot"]
                    self.assertEqual(bone["pivot"], [-x, y, z])
                    x, y, z = source_bones[bone["name"]].get("rotation", [0, 0, 0])
                    self.assertEqual(bone["rotation"], [-x, -y, z])
                self.assertNotIn("hitbox", {b["name"] for b in data["bones"]})

    def test_every_real_texture_is_exported(self) -> None:
        data = export_model(COMPILED, "tuff_golem.bbmodel", 1.0)
        self.assertEqual(len(data["bones"]), 9)
        self.assertEqual(sum(b["rendered"] for b in data["bones"]), 8)
        self.assertEqual(len(data["descriptors"]), 192)
        self.assertEqual(sorted((t["width"], t["height"]) for t in data["textures"].values()),
                         [(64, 64), (64, 64), (64, 192)])
        self.assertEqual(data["textures"]["1"]["resource"], "worldseed:item/tuff_golem.bbmodel/normal/1")

    def test_rotated_gem_cube_vertices_follow_compiled_element_transform(self) -> None:
        item_path = (COMPILED / "resourcepack/assets/worldseed/models/mobs/gem_golem.bbmodel"
                     / "normal/gems2.json")
        item = json.loads(item_path.read_text())
        element_index = next(i for i, e in enumerate(item["elements"])
                             if any(e.get("rotation", {}).get(axis, 0) for axis in "xyz"))
        element = item["elements"][element_index]
        angle = math.radians(element["rotation"]["z"])
        lo, hi = element["from"], element["to"]
        corner = (0, 0, 1)  # first vertex of the down face
        vertex = [hi[i] if corner[i] else lo[i] for i in range(3)]
        origin = element["rotation"]["origin"]
        dx, dy = vertex[0] - origin[0], vertex[1] - origin[1]
        rotated = [origin[0] + dx * math.cos(angle) - dy * math.sin(angle),
                   origin[1] + dx * math.sin(angle) + dy * math.cos(angle), vertex[2]]
        fixed = item["display"]["fixed"]
        expected = [(((rotated[i] / 16 - .5) * fixed["scale"][i] + fixed["translation"][i] / 16)
                     * (-1 if i in (0, 2) else 1)) for i in range(3)]
        data = export_model(COMPILED, "gem_golem.bbmodel", 1.0)
        actual = next(d["localVertex"] for d in data["descriptors"]
                      if d["bone"] == "gems2" and d["element"] == element_index
                      and d["face"] == "down" and d["vertex"] == 0)
        for a, b in zip(actual, expected):
            self.assertAlmostEqual(a, b, places=9)

    def test_compound_cube_rotation_matches_engine_item_geometry(self) -> None:
        data = export_model(COMPILED, "hootvalve.bbmodel", 1.0)
        for bone, axes in (("head", "xz"), ("tail", "xy")):
            with self.subTest(bone=bone):
                item = json.loads((COMPILED / "resourcepack/assets/worldseed/models/mobs/hootvalve.bbmodel"
                                   / f"normal/{bone}.json").read_text())
                element_index = next(i for i, e in enumerate(item["elements"])
                                     if all(e.get("rotation", {}).get(axis, 0) for axis in axes))
                actual = next(d["localVertex"] for d in data["descriptors"]
                              if d["bone"] == bone and d["element"] == element_index
                              and d["face"] == "down" and d["vertex"] == 0)
                for a, b in zip(actual, _rotated_down_vertex(item, element_index)):
                    self.assertAlmostEqual(a, b, places=9)


class MalformedAndConventionTests(unittest.TestCase):
    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.geo_path, self.item_path = _fixture(self.root)

    def tearDown(self) -> None:
        self.temp.cleanup()

    def test_aliases_empty_ancestor_cube_rotation_and_uv_rotation(self) -> None:
        data = export_model(self.root, "sample.bbmodel", 2.0)
        self.assertEqual(len(data["bones"]), 2)
        body, parent = data["bones"]
        self.assertEqual(body["parent"], "locator_parent")
        self.assertEqual(parent["offset"], [0.0, 0.0, 0.0])
        self.assertEqual(parent["special"], "locator")
        self.assertFalse(parent["rendered"])
        self.assertEqual(body["pivot"], [-2.0, 3.0, 4.0])
        self.assertEqual(body["rotation"], [10.0, 20.0, 30.0])
        self.assertEqual(data["textures"]["0"]["resource"], "worldseed:item/sample/normal/custom")
        self.assertEqual(data["textures"]["0"]["path"],
                         "resourcepack/assets/worldseed/textures/item/sample/normal/custom.png")
        self.assertEqual((data["textures"]["0"]["width"], data["textures"]["0"]["height"]), (32, 16))
        down = next(d for d in data["descriptors"] if d["face"] == "down" and d["vertex"] == 0)
        self.assertEqual(down["localVertex"], [2.0, -2.0, 2.0])
        north = next(d for d in data["descriptors"] if d["face"] == "north" and d["vertex"] == 0)
        self.assertEqual(north["visualPixelUV"], [0.0, 16.0])

    def test_cube_rotated_about_all_three_axes(self) -> None:
        item = json.loads(self.item_path.read_text())
        item["elements"][0].update({"from": [2, 3, 5], "to": [9, 14, 11]})
        item["elements"][0]["rotation"] = {"x": -30, "y": -25, "z": 50, "origin": [4, 8, 6]}
        _write_json(self.item_path, item)
        data = export_model(self.root, "sample.bbmodel", 1.0)
        actual = next(d["localVertex"] for d in data["descriptors"] if d["face"] == "down" and d["vertex"] == 0)
        for a, b in zip(actual, _rotated_down_vertex(item, 0)):
            self.assertAlmostEqual(a, b, places=9)

    def test_model_id_with_a_folder(self) -> None:
        _fixture(self.root, "family/sample.bbmodel")
        data = export_model(self.root, "family/sample.bbmodel", 1.0)
        self.assertEqual([bone["rendered"] for bone in data["bones"]], [True, False])
        self.assertEqual(data["textures"]["0"]["resource"], "worldseed:item/sample/normal/custom")

    def test_bone_file_is_taken_from_the_pack_dispatch_table(self) -> None:
        # PackBuilder renames what is not a legal resource path (and what would clash), so the
        # file of a bone is whatever the compiled pack says it is, not something derived from its name.
        renamed = self.root / "resourcepack/assets/worldseed/models/mobs/my_mob_.bbmodel/normal/left_leg_2.json"
        renamed.parent.mkdir(parents=True)
        self.item_path.rename(renamed)
        mapping_path = self.root / "model_mappings.json"
        mapping = json.loads(mapping_path.read_text())
        mapping["sample.bbmodel/body"]["id"] = {"hit": 1, "normal": 2}
        _write_json(mapping_path, mapping)
        _write_json(self.root / "resourcepack/assets/minecraft/items/magma_cream.json", {"model": {
            "type": "range_dispatch", "property": "custom_model_data", "entries": [
                {"threshold": 1, "model": {"type": "model", "model": "worldseed:mobs/my_mob_.bbmodel/hit/left_leg_2"}},
                {"threshold": 2, "model": {"type": "model", "model": "worldseed:mobs/my_mob_.bbmodel/normal/left_leg_2"}},
            ]}})
        data = export_model(self.root, "sample.bbmodel", 1.0)
        self.assertEqual([bone["rendered"] for bone in data["bones"]], [True, False])
        self.assertTrue(data["descriptors"])

    def test_missing_face_fails_closed(self) -> None:
        item = json.loads(self.item_path.read_text())
        del item["elements"][0]["faces"]["east"]
        _write_json(self.item_path, item)
        with self.assertRaisesRegex(ExportError, "all six cube faces"):
            export_model(self.root, "sample.bbmodel", 1.0)

    def test_non_quadrant_uv_rotation_fails_closed(self) -> None:
        item = json.loads(self.item_path.read_text())
        item["elements"][0]["faces"]["north"]["rotation"] = 45
        _write_json(self.item_path, item)
        with self.assertRaisesRegex(ExportError, "multiple of 90"):
            export_model(self.root, "sample.bbmodel", 1.0)

    def test_texture_alias_cycle_fails_closed(self) -> None:
        item = json.loads(self.item_path.read_text())
        item["textures"]["skin"] = "#0"
        _write_json(self.item_path, item)
        with self.assertRaisesRegex(ExportError, "alias cycle"):
            export_model(self.root, "sample.bbmodel", 1.0)

    def test_missing_parent_fails_closed(self) -> None:
        geo = json.loads(self.geo_path.read_text())
        geo["minecraft:geometry"][0]["bones"][0]["parent"] = "absent"
        _write_json(self.geo_path, geo)
        with self.assertRaisesRegex(ExportError, "missing parent"):
            export_model(self.root, "sample.bbmodel", 1.0)

    def test_unsupported_fixed_display_rotation_fails_closed(self) -> None:
        item = json.loads(self.item_path.read_text())
        item["display"]["fixed"]["rotation"] = [0, 90, 0]
        _write_json(self.item_path, item)
        with self.assertRaisesRegex(ExportError, "fixed display rotation"):
            export_model(self.root, "sample.bbmodel", 1.0)

    def test_single_frame_animation_metadata_is_allowed(self) -> None:
        texture = self.root / "resourcepack/assets/worldseed/textures/item/sample/normal/custom.png"
        texture.with_name(texture.name + ".mcmeta").write_text(
            json.dumps({"animation": {"frametime": 1, "interpolate": False,
                                      "width": 32, "height": 16, "frames": [0]}}),
            encoding="utf-8",
        )
        data = export_model(self.root, "sample.bbmodel", 1.0)
        self.assertEqual(data["textures"]["0"]["animation"], {"frame_count": 1, "animated": False})

    def test_implicit_multiframe_grid_is_rejected(self) -> None:
        texture = self.root / "resourcepack/assets/worldseed/textures/item/sample/normal/custom.png"
        _write_stub_png(texture, 16, 32)
        texture.with_name(texture.name + ".mcmeta").write_text(
            json.dumps({"animation": {"frametime": 2}}), encoding="utf-8")
        with self.assertRaisesRegex(ExportError, "multi-frame texture grids/sequences"):
            export_model(self.root, "sample.bbmodel", 1.0)

    def test_explicit_multiframe_grid_and_sequence_are_rejected(self) -> None:
        texture = self.root / "resourcepack/assets/worldseed/textures/item/sample/normal/custom.png"
        texture.with_name(texture.name + ".mcmeta").write_text(
            json.dumps({"animation": {"width": 16, "height": 16, "frames": [0, 1]}}),
            encoding="utf-8",
        )
        with self.assertRaisesRegex(ExportError, "multi-frame texture grids/sequences"):
            export_model(self.root, "sample.bbmodel", 1.0)

    def test_uv_outside_source_texture_is_rejected(self) -> None:
        item = json.loads(self.item_path.read_text())
        item["elements"][0]["faces"]["east"]["uv"] = [-0.01, 0, 16, 16]
        _write_json(self.item_path, item)
        with self.assertRaisesRegex(ExportError, "outside the source texture"):
            export_model(self.root, "sample.bbmodel", 1.0)

    def test_unshaded_and_emissive_elements_are_accepted(self) -> None:
        _, item_path = _fixture(self.root)
        item = json.loads(item_path.read_text())
        item["elements"][0]["shade"] = False
        item["elements"][0]["light_emission"] = 12
        _write_json(item_path, item)
        data = export_model(self.root, "sample.bbmodel", 1.0)
        self.assertGreater(len(data["descriptors"]), 0)

    def test_unsupported_appearance_modifiers_are_rejected(self) -> None:
        for field, value, message in (
            ("tintindex", 0, "tinted faces"),
            ("cullface", "north", "cullface is unsupported"),
        ):
            with self.subTest(field=field):
                _, item_path = _fixture(self.root)
                item = json.loads(item_path.read_text())
                item["elements"][0]["faces"]["north"][field] = value
                _write_json(item_path, item)
                with self.assertRaisesRegex(ExportError, message):
                    export_model(self.root, "sample.bbmodel", 1.0)

    def test_rescaled_element_rotation_is_rejected(self) -> None:
        item = json.loads(self.item_path.read_text())
        item["elements"][0]["rotation"]["rescale"] = True
        _write_json(self.item_path, item)
        with self.assertRaisesRegex(ExportError, "rescaled element rotations"):
            export_model(self.root, "sample.bbmodel", 1.0)


if __name__ == "__main__":
    unittest.main()

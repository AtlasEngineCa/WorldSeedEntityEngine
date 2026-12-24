#!/usr/bin/env python3
"""The bundle copies a model's files from the folder the compiled pack uses, not from its id."""
from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import build_gpu_native_bundle as bundle


def _write(path: Path, value: object) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value), encoding="utf-8")


class RenamedModelFolderTests(unittest.TestCase):
    MODEL = "Weird Mödel (v2)/My Mob!.bbmodel"
    FOLDER = "weird_m_del__v2_/my_mob_.bbmodel"

    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.pack = self.root / "resourcepack"
        _write(self.root / "model_mappings.json", {
            f"{self.MODEL}/Left Leg": {"id": {"normal": 2, "hit": 1}, "offset": [0, 0, 0], "diff": [0, 0, 0]},
            "other.bbmodel/body": {"id": {"normal": 3}, "offset": [0, 0, 0], "diff": [0, 0, 0]},
        })
        entries = [
            {"threshold": 1, "model": {"type": "model", "model": f"worldseed:mobs/{self.FOLDER}/hit/left_leg"}},
            {"threshold": 2, "model": {"type": "model", "model": f"worldseed:mobs/{self.FOLDER}/normal/left_leg"}},
            {"threshold": 3, "model": {"type": "model", "model": "worldseed:mobs/other.bbmodel/normal/body"}},
        ]
        _write(self.pack / bundle.CPU_ITEM_PATH, {"model": {
            "type": "range_dispatch", "property": "custom_model_data", "entries": entries}})
        for state in ("normal", "hit"):
            _write(self.pack / "assets/worldseed/models/mobs" / self.FOLDER / state / "left_leg.json", {})
            (self.pack / "assets/worldseed/textures/item" / self.FOLDER / state).mkdir(parents=True)
            (self.pack / "assets/worldseed/textures/item" / self.FOLDER / state / "0.png").write_bytes(b"png")
        _write(self.pack / "assets/worldseed/models/mobs/other.bbmodel/normal/body.json", {})

    def tearDown(self) -> None:
        self.temp.cleanup()

    def test_cpu_model_is_copied_from_its_renamed_folder(self) -> None:
        cpu_model = dict(model_id=self.MODEL, assets=self.root, pack=self.pack)
        mappings, entries = bundle.merge_cpu_mappings([], [cpu_model])
        self.assertEqual(cpu_model["folders"], [self.FOLDER])
        self.assertEqual(set(mappings), {f"{self.MODEL}/Left Leg"})

        out = self.root / "out"
        bundle.copy_cpu_model_resources(cpu_model, out)
        copied = sorted(p.relative_to(out).as_posix() for p in out.rglob("*") if p.is_file())
        self.assertEqual(copied, [
            f"assets/worldseed/models/mobs/{self.FOLDER}/hit/left_leg.json",
            f"assets/worldseed/models/mobs/{self.FOLDER}/normal/left_leg.json",
            f"assets/worldseed/textures/item/{self.FOLDER}/hit/0.png",
            f"assets/worldseed/textures/item/{self.FOLDER}/normal/0.png",
        ])
        for entry in entries:
            reference = entry["model"]["model"].split(":", 1)[1]
            self.assertTrue((out / "assets/worldseed/models" / (reference + ".json")).is_file())

    def test_model_folder_of_an_item_model_reference(self) -> None:
        self.assertEqual(bundle.model_folder({"model": "worldseed:mobs/a/b.bbmodel/normal/head"}), "a/b.bbmodel")
        self.assertIsNone(bundle.model_folder({"model": "minecraft:item/stick"}))


class PackExtrasTests(unittest.TestCase):
    def test_everything_but_models_and_generated_files_reaches_the_gpu_pack(self) -> None:
        import map_resident_bundle
        with tempfile.TemporaryDirectory() as temp:
            source, pack = Path(temp) / "in", Path(temp) / "out"
            kept = ["assets/customfx/font/sprites.json", "assets/customfx/textures/particle/sprite_e000.png",
                    "assets/minecraft/sounds.json", "assets/minecraft/textures/gui/sprites/hud/crosshair.png", "pack.png"]
            left_out = ["pack.mcmeta", "assets/minecraft/shaders/core/entity.vsh", str(bundle.CPU_ITEM_PATH),
                        "assets/worldseed/items/map_pose_g1.json", "assets/worldseed/models/mobs/a/normal/b.json",
                        "assets/worldseed/textures/item/a/normal/0.png"]
            for name in kept + left_out:
                _write(source / name, {})
            map_resident_bundle.copy_pack_extras(source, pack)
            self.assertEqual(sorted(p.relative_to(pack).as_posix() for p in pack.rglob("*") if p.is_file()), sorted(kept))


if __name__ == "__main__":
    unittest.main()

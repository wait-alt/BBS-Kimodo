"""Package a user-supplied Star reference as a separate, validated Kimodo FK model."""
from __future__ import annotations

import argparse
import copy
import hashlib
import json
from pathlib import Path
import shutil
import zipfile

ROOT = Path(__file__).resolve().parents[1]
FILES = ("model.bbs.json", "ASsteve.png", "config.json", "ik_presets.json",
         "constraints_presets.json", "physics_presets.json", "poses.json")
MODEL_NAME = "star_kimodo_fk_corrected"


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def write_json(path, data):
    path.write_text(json.dumps(data, ensure_ascii=True, indent=2, allow_nan=False) + "\n", encoding="utf-8")


def prepare(source, output, legacy_patch=True):
    source, output = Path(source).resolve(), Path(output).resolve()
    if output.exists():
        raise ValueError("Use a new output directory to preserve earlier deliveries")
    payloads = {name: (source / name).read_bytes() for name in FILES}
    parsed = {name: json.loads(data.decode("utf-8-sig")) for name, data in payloads.items() if name.endswith(".json")}
    model = parsed["model.bbs.json"]
    profile = read_json(ROOT / "bridge/profiles/star_welded_thick.json")
    groups = model["model"]["groups"]
    for name, bind in profile["bones"].items():
        group = groups.get(name, {})
        actual = {"parent": group.get("parent"), "origin": group.get("origin"),
                  "rotate": group.get("rotate", [0, 0, 0])}
        if actual != bind:
            raise ValueError(f"Reference bind differs from the importer profile: {name}")
    head = groups["head"]["cubes"][0]
    if head["uvs"]["front"] != [8, 8, 16, 16] or head["uvs"]["back"] != [24, 8, 32, 16]:
        raise ValueError("Reference does not use the calibrated Minecraft face UV")
    config = copy.deepcopy(parsed["config.json"])
    config.update(procedural=False, look_at={"head": ""},
                  sneaking_pose={"pose": {}}, default_pose={"pose": {}})
    controls = copy.deepcopy(parsed["ik_presets.json"]["IK"])
    for chain in controls.values():
        chain["enabled"] = False
    folder = output / "config/bbs/assets/models" / MODEL_NAME
    original = output / "reference_original"
    folder.mkdir(parents=True)
    original.mkdir()
    for name, data in payloads.items():
        (original / name).write_bytes(data)
    for name in ("model.bbs.json", "ASsteve.png"):
        (folder / name).write_bytes(payloads[name])
    write_json(folder / "config.json", config)
    write_json(folder / "ik_presets.json", {"Kimodo FK": controls})
    for name in ("constraints_presets.json", "physics_presets.json"):
        write_json(folder / name, {"Kimodo FK": {"bones": {}}})
    write_json(folder / "poses.json", {"Kimodo FK": {"pose": {}}})
    write_json(folder / "kimodo_provenance.json", {
        "source": "user-supplied reference files", "rig": profile["id"],
        "source_sha256": {name: hashlib.sha256(data).hexdigest() for name, data in payloads.items()},
        "changes": ["Geometry, skin, UVs, animations and bind pivots preserved byte-for-byte",
                    "Procedural/look-at/default/sneaking poses disabled",
                    "All IK chains disabled; neutral constraint/physics/pose presets"],
        "motion_coordinates": "Kimodo (+X left,+Z forward) -> Star (-X left,-Z forward)",
        "validation": "Static bind/asset checks only; in-game visual confirmation pending"})
    if legacy_patch:
        # Conversion now spans several modules; copying only star_bridge.py
        # into an older installation would leave rotation support incomplete.
        patch = output / "bridge_patch"
        patch.mkdir()
        for name in ("star_bridge.py", "rotation_retarget.py"):
            shutil.copy2(ROOT / "bridge" / name, patch / name)
        shutil.copytree(ROOT / "bridge/profiles", patch / "profiles")
        (patch / "README.txt").write_text("Copy all files and profiles in this folder into your existing bridge folder. Do not replace only star_bridge.py.\n", encoding="utf-8")
    examples = output / "examples"
    examples.mkdir()
    shutil.copy2(ROOT / "bridge/examples/star_diagnostic.json", examples / "star_diagnostic.json")
    return folder


def package(output):
    output = Path(output)
    manifest = {p.relative_to(output).as_posix(): hashlib.sha256(p.read_bytes()).hexdigest()
                for p in sorted(output.rglob("*")) if p.is_file() and p.name != "SHA256SUMS.json"}
    write_json(output / "SHA256SUMS.json", manifest)
    archive = output.with_suffix(".zip")
    if archive.exists():
        raise ValueError("Archive already exists")
    with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED) as z:
        for path in sorted(output.rglob("*")):
            if path.is_file():
                z.write(path, path.relative_to(output).as_posix())
    with zipfile.ZipFile(archive) as z:
        if z.testzip() is not None:
            raise ValueError("Archive CRC check failed")
        for name, digest in manifest.items():
            if hashlib.sha256(z.read(name)).hexdigest() != digest:
                raise ValueError(f"Archive hash mismatch: {name}")
    return archive


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source")
    parser.add_argument("output")
    parser.add_argument("--package-only", action="store_true")
    args = parser.parse_args()
    if args.package_only:
        print(package(args.output))
    else:
        print(prepare(args.source, args.output))

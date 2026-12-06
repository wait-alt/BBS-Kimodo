"""Export the shipped SOMA77 FK rest layout, without loading inference weights."""
import ast
import hashlib
import json
from pathlib import Path

import torch

ROOT = Path(__file__).resolve().parents[1]
asset = ROOT / "kimodo-main/kimodo/assets/skeletons/somaskel77/joints.p"
definition = ROOT / "kimodo-main/kimodo/skeleton/definitions.py"
tree = ast.parse(definition.read_text(encoding="utf-8"))
cls = next(n for n in tree.body if isinstance(n, ast.ClassDef) and n.name == "SOMASkeleton77")
hierarchy = next(ast.literal_eval(n.value) for n in cls.body if isinstance(n, ast.Assign)
                 and any(isinstance(t, ast.Name) and t.id == "bone_order_names_with_parents" for t in n.targets))
points = torch.load(asset, map_location="cpu", weights_only=True).squeeze().tolist()
assert len(points) == len(hierarchy) == 77
data = {"schema": "kimodo-soma77-fk-reference/1", "source": asset.relative_to(ROOT).as_posix(),
        "source_sha256": hashlib.sha256(asset.read_bytes()).hexdigest(),
        "definition_sha256": hashlib.sha256(definition.read_bytes()).hexdigest(),
        "convention": "Raw Kimodo global_rot_mats; FK uses neutral child minus parent in parent frame. Not BVH or standard-T-pose rotations.",
        "names": [n for n, _ in hierarchy], "parents": [p for _, p in hierarchy],
        "neutral_joints": points}
target = ROOT / "bridge/profiles/soma77_fk_reference.json"
target.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
print(target)

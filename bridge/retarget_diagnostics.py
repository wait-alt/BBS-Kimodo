"""Create deterministic, non-AI orientation fixtures and numerical comparisons."""
import argparse
import json
from pathlib import Path

import numpy as np
from scipy.spatial.transform import Rotation

from calibration import evaluate_frame, pivot_position
from rotation_retarget import AXES, REFERENCE
from star_bridge import MAPPING, convert_npz, convert_positions, load_profile, unit, write_json


def comparison(clip, legacy, positions, names):
    bind = clip["bind"]
    idx = {n: i for i, n in enumerate(names)}
    direction_error = 0.
    differences = {b: [] for b in MAPPING}
    first = None
    pelvis_error = 0.
    for i, (frame, old) in enumerate(zip(clip["frames"], legacy["frames"])):
        matrices = evaluate_frame(frame["bones"], bind)
        previous = evaluate_frame(old["bones"], bind)
        pelvis = pivot_position(matrices, bind, "torso_lower")
        if first is None:
            first = pelvis
        wanted_delta = AXES @ (positions[i, idx["Hips"]] - positions[0, idx["Hips"]]) * clip["units_per_meter"]
        pelvis_error = max(pelvis_error, float(np.linalg.norm(pelvis - first - wanted_delta)))
        for bone, (start, end, child) in MAPPING.items():
            rest = np.asarray(bind[child]["origin"]) - bind[bone]["origin"] if child else np.array([0., 1., 0.])
            actual = unit(matrices[bone][:3, :3] @ rest)
            expected = unit(AXES @ (positions[i, idx[end]] - positions[i, idx[start]]))
            direction_error = max(direction_error, float(np.linalg.norm(actual - expected)))
            diff = Rotation.from_matrix(matrices[bone][:3, :3] @ previous[bone][:3, :3].T).magnitude()
            differences[bone].append(float(np.degrees(diff)))
    steps = {}
    for bone in ("Move_X", *MAPPING):
        q = Rotation.from_quat([f["bones"][bone]["q"] for f in clip["frames"]])
        steps[bone] = float(np.max(np.degrees((q[1:] * q[:-1].inv()).magnitude())))
    return {"frames": len(clip["frames"]), "converter": clip["converter"],
            "max_direction_vector_error": direction_error, "max_pelvis_displacement_error_pixels": pelvis_error,
            "max_source_fk_error_m": clip["retarget"]["max_source_fk_error_m"],
            "orientation_difference_from_legacy_degrees": {b: {"mean": float(np.mean(v)), "max": max(v)} for b, v in differences.items()},
            "max_local_rotation_step_degrees": steps,
            "interpretation": "Orientation difference and frame step are observations, not quality scores or visual approval.",
            "in_game_visual_verified": False}


def fixtures(output):
    output = Path(output)
    reference = json.loads(REFERENCE.read_text())
    names, parents = reference["names"], reference["parents"]
    idx = {n: i for i, n in enumerate(names)}
    neutral = np.asarray(reference["neutral_joints"])
    profile = load_profile()
    for kind, joint, end, amplitude in (("forearm_twist", "LeftForeArm", "LeftHand", 100),
                                         ("head_turn", "Head", "HeadEnd", 65),
                                         ("chest_turn", "Chest", "Neck1", 45)):
        count = 81
        global_r = np.zeros((count, 77, 3, 3))
        positions = np.zeros((count, 77, 3))
        wave = np.sin(np.linspace(0, 2*np.pi, count)) * np.deg2rad(amplitude)
        for j, (name, parent) in enumerate(zip(names, parents)):
            local = np.tile(np.eye(3), (count, 1, 1))
            if name in ("LeftArm", "RightArm"):
                local[:] = Rotation.from_euler("z", -90 if name == "LeftArm" else 90, degrees=True).as_matrix()
            if name == joint:
                local = Rotation.from_rotvec(wave[:, None] * unit(neutral[idx[end]] - neutral[j])).as_matrix()
            if parent is None:
                global_r[:, j] = local
                positions[:, j] = neutral[j]
            else:
                p = idx[parent]
                global_r[:, j] = global_r[:, p] @ local
                positions[:, j] = positions[:, p] + np.einsum("tij,j->ti", global_r[:, p], neutral[j] - neutral[p])
        current = convert_positions(positions, names, 20, profile, global_rotations=global_r)
        legacy = convert_positions(positions, names, 20, profile)
        for mode, clip in (("rotations", current), ("positions", legacy)):
            clip["source"] = "synthetic-not-ai-" + kind
            write_json(output / f"star_{kind}_{mode}.json", clip)
        write_json(output / f"star_{kind}.comparison.json", comparison(current, legacy, positions, names))


def real_comparison(source, output):
    clip = convert_npz(source, retarget_mode="rotations")
    legacy = convert_npz(source, retarget_mode="positions")
    with np.load(source, allow_pickle=False) as data:
        points = data["posed_joints"]
    names = json.loads(REFERENCE.read_text())["names"]
    report = comparison(clip, legacy, points, names)
    report["source_npz_sha256"] = clip["source_npz_sha256"]
    write_json(output, report)
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--source", type=Path)
    args = parser.parse_args()
    fixtures(args.output)
    if args.source:
        print(json.dumps(real_comparison(args.source, args.output / "star_walk_rotation.comparison.json"), indent=2))

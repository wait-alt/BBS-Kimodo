"""Target-native fixtures and read-only BBS affine-transform direction audits."""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path

import numpy as np
from scipy.spatial.transform import Rotation

from star_bridge import (CONVERTER, COORDINATES, MAPPING, SCHEMA, convert_npz,
                         load_profile, soma_names, unit, write_json)


def evaluate_frame(values, bind):
    """BBS Model.applyPose(fix=1) + ICubicRenderer, in model pixels.

    Assumes the calibrated zero-bind-rotation rig, unit scale, no IK/overlays.
    Each group uses absolute pivots: parent @ T(channel*[-1,1,1]) @
    T(pivot) @ R(q) @ T(-pivot). Quaternion channels are not mirrored.
    """
    matrices, visiting = {}, set()

    def visit(name):
        if name in matrices:
            return matrices[name]
        if name in visiting:
            raise ValueError("Cyclic bind hierarchy")
        visiting.add(name)
        bone = bind[name]
        if np.linalg.norm(bone.get("rotate", [0, 0, 0])) > 1e-7:
            raise ValueError("Audit requires zero bind rotations")
        parent = np.eye(4) if bone["parent"] is None else visit(bone["parent"])
        value = values.get(name, {"q": [0, 0, 0, 1], "t": [0, 0, 0]})
        q, t = np.asarray(value["q"], float), np.asarray(value["t"], float)
        if q.shape != (4,) or t.shape != (3,) or not np.isfinite(q).all() or not np.isfinite(t).all():
            raise ValueError("Invalid quaternion/translation: " + name)
        if abs(np.dot(q, q) - 1) > .01 or np.max(np.abs(t)) > 4096:
            raise ValueError("Quaternion/translation exceeds import limits: " + name)
        pivot = np.asarray(bone["origin"], float)
        r = Rotation.from_quat(q).as_matrix()
        local = np.eye(4)
        local[:3, :3] = r
        local[:3, 3] = t * [-1, 1, 1] + pivot - r @ pivot
        matrices[name] = parent @ local
        visiting.remove(name)
        return matrices[name]

    for name in bind:
        visit(name)
    return matrices


def pivot_position(matrices, bind, bone):
    return (matrices[bone] @ np.r_[bind[bone]["origin"], 1.])[:3]


def calibration_clips(output):
    """Separate static / translation / yaw / reach, without invoking AI."""
    output = Path(output)
    profile = load_profile()
    bind = profile["bones"]
    results = []
    for kind, duration in (("neutral", 40), ("forward", 60), ("turn", 80), ("reach", 60)):
        frames = []
        for tick in range(duration + 1):
            values = {b: {"q": [0., 0., 0., 1.], "t": [0., 0., 0.]} for b in ["Move_X", *MAPPING]}
            if kind == "forward":
                values["Move_X"]["t"][2] = -16. * tick / duration
            elif kind == "turn":
                values["Move_X"]["q"] = Rotation.from_euler("y", np.pi * tick / duration).as_quat().tolist()
            elif kind == "reach":
                weight = np.sin(np.pi * tick / duration)
                parent = np.eye(3)
                for bone, child in (("left_arm", "left_elbow"), ("left_elbow", "left_arm_end")):
                    rest = np.asarray(bind[child]["origin"]) - bind[bone]["origin"]
                    desired = parent.T @ [0., 0., -1.]
                    swing, _ = Rotation.align_vectors([desired], [unit(rest)])
                    rotation = Rotation.from_rotvec(swing.as_rotvec() * weight)
                    values[bone]["q"] = rotation.as_quat().tolist()
                    parent = parent @ rotation.as_matrix()
            frames.append({"tick": float(tick), "bones": values})
        path = output / f"star_calibration_{kind}.json"
        write_json(path, {"schema": SCHEMA, "rig": profile["id"], "source": "calibration-not-ai-" + kind,
                          "fps": 20., "duration_ticks": float(duration), "bind": bind, "frames": frames})
        results.append(path)
    return results


def audit_motion(path, model=None, source=None, *, source_root_offset=None):
    path = Path(path)
    raw = path.read_bytes()
    if len(raw) > 16 * 1024 * 1024:
        raise ValueError("Motion exceeds 16 MB")
    clip = json.loads(raw.decode("utf-8-sig"))
    profile = load_profile()
    if clip["schema"] != SCHEMA or clip["rig"] != profile["id"] or clip["bind"] != profile["bones"]:
        raise ValueError("Motion does not match the calibrated Star rig")
    frames = clip["frames"]
    if not 2 <= len(frames) <= 108000:
        raise ValueError("Expected 2..108000 frames")
    ticks = np.array([f["tick"] for f in frames], float)
    if not np.isfinite(ticks).all() or ticks[0] != 0 or np.any(np.diff(ticks) <= 0) or ticks[-1] > 72000:
        raise ValueError("Invalid motion ticks")
    for frame in frames:
        if set(frame["bones"]) != {"Move_X", *MAPPING}:
            raise ValueError("Every frame must contain all 12 motion bones")
    model_check = {"provided": False, "face_local": [0, 0, -1], "basis": "calibrated Minecraft face UV assumption"}
    if model:
        model_raw = Path(model).read_bytes()
        groups = json.loads(model_raw.decode("utf-8-sig"))["model"]["groups"]
        for name, bind in profile["bones"].items():
            group = groups[name]
            if {"parent": group.get("parent"), "origin": group["origin"],
                "rotate": group.get("rotate", [0, 0, 0])} != bind:
                raise ValueError("Model bind differs: " + name)
        head = groups["head"]["cubes"][0]
        if head["uvs"]["front"] != [8, 8, 16, 16] or head["uvs"]["back"] != [24, 8, 32, 16]:
            raise ValueError("Head UV does not match the calibrated Minecraft face")
        model_check = {"provided": True, "sha256": hashlib.sha256(model_raw).hexdigest(),
                       "face_local": [0, 0, -1], "basis": "head front UV on BBS minZ quad"}
    matrices = [evaluate_frame(f["bones"], clip["bind"]) for f in frames]
    positions = np.array([pivot_position(m, clip["bind"], "torso_lower") for m in matrices])
    displacement = positions[-1] - positions[0]
    face = unit(matrices[0]["head"][:3, :3] @ [0., 0., -1.])
    cosine = float(np.dot(face, unit(displacement))) if np.linalg.norm(displacement) > 1e-7 else None
    report = {"motion_path": str(path.resolve()), "motion_sha256": hashlib.sha256(raw).hexdigest(),
              "frames": len(frames), "duration_ticks": float(ticks[-1]), "model": model_check,
              "converter": clip.get("converter", "unrecorded"),
              "coordinates_match": clip.get("coordinates") == COORDINATES,
              "initial_face_local": face.tolist(), "pelvis_displacement_pixels": displacement.tolist(),
              "face_vs_net_displacement_cosine": cosine,
              "interpretation": "Net displacement is an observation; backward/sideways motions can be valid.",
              "assumptions": "fix=1, zero bind rotations, unit scale, no pose overlays, IK, physics or form transforms",
              "validation": "source-derived matrix evaluation; not Minecraft visual verification"}
    if source:
        source_raw = Path(source).read_bytes()
        expected = convert_npz(source, fps=clip["fps"], units_per_meter=clip["units_per_meter"],
                               retarget_mode=clip.get("retarget", {}).get("mode", "positions"))
        same_sampling = len(expected["frames"]) == len(frames) and np.allclose(
            [f["tick"] for f in expected["frames"]], ticks, atol=1e-7)
        comparison = {"sha256": hashlib.sha256(source_raw).hexdigest(), "sampling_matches": bool(same_sampling)}
        if same_sampling:
            expected_matrices = [evaluate_frame(f["bones"], clip["bind"]) for f in expected["frames"]]
            error = max(float(np.max(np.abs(a[b] - e[b])))
                        for a, e in zip(matrices, expected_matrices) for b in profile["bones"])
            comparison.update(max_affine_error=error, matches_current_converter=error < 1e-6)
        else:
            comparison["matches_current_converter"] = False
        report["source_comparison"] = comparison
        comparison["matches_declared_pipeline"] = comparison["matches_current_converter"]
        if source_root_offset is not None:
            offset = np.asarray(source_root_offset, dtype=float)
            if offset.shape != (3,) or not np.isfinite(offset).all() or np.max(np.abs(offset)) > 4096:
                raise ValueError("Invalid source root offset for audit")
            for frame in expected["frames"]:
                frame["bones"]["Move_X"]["t"] = (np.asarray(frame["bones"]["Move_X"]["t"]) + offset).tolist()
            restored = [evaluate_frame(f["bones"], clip["bind"]) for f in expected["frames"]]
            error = max(float(np.max(np.abs(a[b] - e[b])))
                        for a, e in zip(matrices, restored) for b in profile["bones"]) if same_sampling else None
            comparison.update(pipeline="native-editor-source-root-offset",
                              source_root_offset_pixels=offset.tolist(), max_pipeline_affine_error=error,
                              matches_declared_pipeline=bool(same_sampling and error < 1e-6))
        if "root_correction" in clip:
            from root_correction import ALGORITHM, correct_clip
            meta = clip["root_correction"]
            if meta.get("algorithm") != ALGORITHM:
                raise ValueError("Unknown root correction algorithm")
            options = meta["settings"]
            with np.load(source, allow_pickle=False) as data:
                corrected = correct_clip(expected, data["posed_joints"], data["foot_contacts"] if "foot_contacts" in data else None,
                                         options["max_offset_pixels"], options["max_speed_pixels_per_second"], options["min_contact_seconds"])
            correction_matches = all(meta.get(k) == v for k, v in corrected["root_correction"].items())
            processed = [evaluate_frame(f["bones"], clip["bind"]) for f in corrected["frames"]]
            error = max(float(np.max(np.abs(a[b] - e[b]))) for a, e in zip(matrices, processed) for b in profile["bones"]) if same_sampling else None
            comparison.update(pipeline=ALGORITHM, correction_metadata_matches=correction_matches,
                              max_pipeline_affine_error=error,
                              matches_declared_pipeline=bool(same_sampling and correction_matches and error < 1e-6))
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    fixtures = commands.add_parser("fixtures")
    fixtures.add_argument("output", type=Path)
    audit = commands.add_parser("audit")
    audit.add_argument("motion", type=Path)
    audit.add_argument("--model", type=Path)
    audit.add_argument("--source", type=Path)
    audit.add_argument("--source-root-offset", type=float, nargs=3)
    audit.add_argument("--output", type=Path)
    args = parser.parse_args()
    if args.command == "fixtures":
        for path in calibration_clips(args.output):
            print(path)
    else:
        report = audit_motion(args.motion, args.model, args.source, source_root_offset=args.source_root_offset)
        if args.output:
            write_json(args.output, report)
        print(json.dumps(report, indent=2, ensure_ascii=True, allow_nan=False))
        if args.source and not report["source_comparison"]["matches_declared_pipeline"]:
            raise SystemExit(2)


if __name__ == "__main__":
    main()

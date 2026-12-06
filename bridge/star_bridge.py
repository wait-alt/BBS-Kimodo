"""Star 3.6 motion bridge. No torch dependency for conversion and validation."""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import zipfile

import numpy as np
from scipy.spatial.transform import Rotation

ROOT = Path(__file__).resolve().parents[1]
PROFILE = ROOT / "bridge/profiles/star_welded_thick.json"
SCHEMA = "bbs-kimodo-motion/1"
CONVERTER = "star-orientation-v3"
POSITION_CONVERTER = "star-facing-v2"
COORDINATES = {"source_forward": "+Z", "target_forward": "-Z",
               "position_axes": [-1, 1, -1], "translation_channel_axes": [-1, 1, 1]}
MAX_FRAMES = 108000
MAX_TICKS = 72000
MAPPING = {
    "torso_lower": ("Hips", "Spine2", "torso"),
    "torso": ("Spine2", "Neck1", "head"),
    "head": ("Head", "HeadEnd", None),
    "left_arm": ("LeftArm", "LeftForeArm", "left_elbow"),
    "left_elbow": ("LeftForeArm", "LeftHand", "left_arm_end"),
    "right_arm": ("RightArm", "RightForeArm", "right_elbow"),
    "right_elbow": ("RightForeArm", "RightHand", "right_arm_end"),
    "left_leg": ("LeftLeg", "LeftShin", "left_knee"),
    "left_knee": ("LeftShin", "LeftFoot", "left_leg_end"),
    "right_leg": ("RightLeg", "RightShin", "right_knee"),
    "right_knee": ("RightShin", "RightFoot", "right_leg_end"),
}


def write_json(path, data):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data, ensure_ascii=True, indent=2, allow_nan=False) + "\n", encoding="utf-8")


def load_profile(path=PROFILE):
    if not Path(path).is_file():
        raise FileNotFoundError(
            "Star rig profile is not available. Generate it from a locally licensed "
            "Star 3.6 model archive with: python bridge/star_bridge.py analyze <archive.zip>"
        )
    return json.loads(Path(path).read_text(encoding="utf-8"))


def zip_name(entry):
    if entry.flag_bits & 0x800:
        return entry.filename
    try:
        return entry.filename.encode("cp437").decode("gbk")
    except (UnicodeError, LookupError):
        return entry.filename


def analyze_archive(archive, output):
    """Only reads structured assets; never executes embedded scripts or instructions."""
    variants = []
    baseline = None
    with zipfile.ZipFile(archive) as z:
        for entry in z.infolist():
            if not entry.filename.endswith("model.bbs.json"):
                continue
            name = zip_name(entry)
            data = json.loads(z.read(entry))
            groups = data["model"]["groups"]
            needed = {"anchor", "Move_X", *MAPPING}
            needed.update(v[2] for v in MAPPING.values() if v[2])
            missing = sorted(needed - groups.keys())
            bones = {key: {"parent": groups[key].get("parent"),
                           "origin": groups[key]["origin"],
                           "rotate": groups[key].get("rotate", [0, 0, 0])}
                     for key in sorted(needed & groups.keys())}
            variants.append({"path": name, "group_count": len(groups), "missing": missing,
                             "bones": bones, "animations": list(data.get("animations", {}))})
            if "粗胳膊" in name and "焊接" in name:
                baseline = {"id": "star-3.6-welded-thick", "schema": "bbs-kimodo-rig/1",
                            "source_archive": Path(archive).name, "source_entry": name,
                            "source_sha256": hashlib.sha256(z.read(entry)).hexdigest(),
                            "bones": bones, "mapping": {k: list(v) for k, v in MAPPING.items()},
                            "notes": ["FK only; disable IK/physics/constraints for imported limbs.",
                                      "12-track target rig. Rotation retarget can retain axial twist; no independent wrist, shoulder or toe tracks."]}
    if baseline is None:
        raise ValueError("Welded thick-arm Star baseline not found in archive")
    write_json(output, {"archive": str(Path(archive).resolve()), "variants": variants})
    write_json(PROFILE, baseline)
    return variants


def soma_names(count):
    # Bundled declarative order from Kimodo SOMASkeleton77; conversion needs no torch.
    names = load_profile(Path(__file__).parent / "profiles/soma77_joint_names.json")["names"]
    if count != len(names):
        raise ValueError(f"Only SOMA77 is supported; got {count} joints")
    return names


def prepare_model(archive, output):
    """Make a separate FK test asset; geometry and texture bytes stay unchanged."""
    profile = load_profile()
    prefix = profile["source_entry"].rsplit("/", 1)[0] + "/"
    output = Path(output)
    output.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(archive) as z:
        entries = {zip_name(e): e for e in z.infolist()}
        model = z.read(entries[profile["source_entry"]])
        if hashlib.sha256(model).hexdigest() != profile["source_sha256"]:
            raise ValueError("Archive model differs from the calibrated Star baseline")
        for name in ("model.bbs.json", "ASsteve.png"):
            (output / name).write_bytes(z.read(entries[prefix + name]))
        config = json.loads(z.read(entries[prefix + "config.json"]))
        original_config = dict(config)
        config.update(procedural=False, look_at={"head": ""},
                      sneaking_pose={"pose": {}}, default_pose={"pose": {}})
        write_json(output / "config.json", config)
        presets = json.loads(z.read(entries[prefix + "ik_presets.json"]))
        controls = presets["IK"]
        for chain in controls.values():
            chain["enabled"] = False
        write_json(output / "ik_presets.json", {"Kimodo FK": controls})
        write_json(output / "constraints_presets.json", {"Kimodo FK": {"bones": {}}})
        write_json(output / "physics_presets.json", {"Kimodo FK": {"bones": {}}})
        write_json(output / "poses.json", {"Kimodo FK": {"pose": {}}})
        write_json(output / "kimodo_provenance.json", {
            "source_archive": profile["source_archive"], "source_entry": profile["source_entry"],
            "model_sha256": profile["source_sha256"], "original_config": original_config,
            "changes": ["Separate FK test copy", "Procedural/look-at/default/sneaking pose disabled",
                        "IK preset disabled; constraint/physics/pose presets replaced by empty FK presets",
                        "Original geometry, animations, skin and welds retained"],
            "distribution": "Local user-supplied asset; no public redistribution permission inferred"})


def unit(vector):
    length = np.linalg.norm(vector)
    if not np.isfinite(length) or length < 1e-7:
        raise ValueError("Degenerate joint direction: cannot retarget this frame")
    return vector / length


def convert_positions(positions, names, fps, profile, units_per_meter=12.0, global_rotations=None, hips_reference=None):
    positions = np.asarray(positions, dtype=np.float64)
    if positions.ndim != 3 or positions.shape[1:] != (len(names), 3):
        raise ValueError("posed_joints must be (T,J,3)")
    if len(set(names)) != len(names) or not 2 <= len(positions) <= MAX_FRAMES:
        raise ValueError(f"Expected unique joint names and 2..{MAX_FRAMES} frames")
    if not np.isfinite(positions).all() or not np.isfinite(fps) or not 1 <= fps <= 120:
        raise ValueError("Non-finite motion or unsupported FPS")
    if (len(positions) - 1) * 20.0 / fps > MAX_TICKS:
        raise ValueError(f"Motion must end within {MAX_TICKS} ticks")
    if not np.isfinite(units_per_meter) or not 0 < units_per_meter <= 100:
        raise ValueError("units_per_meter must be in (0,100]")
    idx = {name: i for i, name in enumerate(names)}
    required = {"Hips", "Spine1", "LeftLeg", "RightLeg"}
    required.update(n for pair in MAPPING.values() for n in pair[:2])
    if required - idx.keys():
        raise ValueError(f"Missing source joints: {sorted(required - idx.keys())}")
    # Kimodo: left +X, forward +Z. Star: left -X, face -Z (a 180-degree Y turn).
    # This maps joint positions; BBS translation channels additionally negate X below.
    points = positions * np.array([-1.0, 1.0, -1.0])
    bones = profile["bones"]
    if any(np.linalg.norm(b["rotate"]) > 1e-7 for b in bones.values()):
        raise ValueError("This profile requires zero bind rotations")
    origins = {k: np.asarray(v["origin"], dtype=float) for k, v in bones.items()}
    orientation = None
    if global_rotations is not None:
        from rotation_retarget import OrientationRetarget
        orientation = OrientationRetarget(global_rotations, positions, names, bones, MAPPING)
    hips0 = points[0, idx["Hips"]] if hips_reference is None else np.asarray(hips_reference, dtype=float)
    pivot_offset = origins["torso_lower"] - origins["Move_X"]
    last_q = {}
    frames = []
    for frame, p in enumerate(points):
        x = unit(p[idx["RightLeg"]] - p[idx["LeftLeg"]])
        y0 = unit(p[idx["Spine1"]] - p[idx["Hips"]])
        z = unit(np.cross(x, y0))
        y = unit(np.cross(z, x))
        pelvis = np.column_stack((x, y, z))
        global_rots = {"anchor": np.eye(3), "Move_X": pelvis}
        local = {"Move_X": pelvis}
        for bone, (start, end, child) in MAPPING.items():
            parent = bones[bone]["parent"]
            parent_rot = global_rots[parent]
            rest = origins[child] - origins[bone] if child else np.array([0., 1., 0.])
            desired = parent_rot.T @ unit(p[idx[end]] - p[idx[start]])
            if orientation is None:
                rotation, _ = Rotation.align_vectors([unit(desired)], [unit(rest)])
                local[bone] = rotation.as_matrix()
            else:
                local[bone] = parent_rot.T @ orientation.global_rotation(
                    frame, bone, rest, p[idx[end]] - p[idx[start]])
            global_rots[bone] = parent_rot @ local[bone]
        delta = (p[idx["Hips"]] - hips0) * units_per_meter
        delta += pivot_offset - pelvis @ pivot_offset
        values = {}
        for bone, matrix in local.items():
            quat = Rotation.from_matrix(matrix).as_quat()
            if bone in last_q and np.dot(quat, last_q[bone]) < 0:
                quat = -quat
            last_q[bone] = quat
            translation = delta * [-1, 1, 1] if bone == "Move_X" else np.zeros(3)
            if np.max(np.abs(translation)) > 4096:
                raise ValueError("Root translation exceeds BBS import limit")
            values[bone] = {"q": quat.tolist(), "t": translation.tolist()}
        record = {"tick": frame * 20.0 / fps, "bones": values}
        if orientation is not None:
            axes = np.diag([-1., 1., -1.])
            source_q = Rotation.from_matrix(axes @ orientation.rotations[frame] @ axes).as_quat()
            record["soma"] = {name: {"q": source_q[j].tolist(), "t": [0., 0., 0.]} for j, name in enumerate(names)}
        frames.append(record)
    metadata = {"mode": "positions", "rotations_used": False}
    if orientation is not None:
        metadata = {"mode": "rotations", "rotations_used": True,
                    "reference_sha256": orientation.reference_sha256,
                    "max_source_fk_error_m": orientation.max_fk_error_m,
                    "orientation_joints": {"torso_lower": "Spine1", "torso": "Chest"},
                    "optional_joint_tracks": "SOMA77 global rest-relative rotations in frame.soma",
                    "limitations": ["The embedded Star rig uses 12 tracks; custom profiles may map all SOMA joints"]}
    return {"schema": SCHEMA, "rig": profile["id"], "source": "kimodo-soma77-" + metadata["mode"] + "-retarget",
            "converter": CONVERTER if orientation else POSITION_CONVERTER,
            "retarget": metadata, "coordinates": COORDINATES.copy(),
            "fps": float(fps), "units_per_meter": float(units_per_meter),
            "duration_ticks": frames[-1]["tick"], "bind": bones, "frames": frames}


def convert_npz(path, output=None, fps=30., units_per_meter=12., retarget_mode="auto"):
    if retarget_mode not in ("auto", "positions", "rotations"):
        raise ValueError("retarget_mode must be auto, positions or rotations")
    with np.load(path, allow_pickle=False) as data:
        positions = data["posed_joints"]
        if positions.ndim == 4 and positions.shape[0] == 1:
            positions = positions[0]
        if positions.ndim != 3:
            raise ValueError("Export a single Kimodo sample before conversion")
        if "mocap_frame_rate" in data:
            fps = float(np.asarray(data["mocap_frame_rate"]).item())
        rotations = None
        if retarget_mode != "positions":
            if "global_rot_mats" in data:
                rotations = data["global_rot_mats"]
                if rotations.ndim == 5 and rotations.shape[0] == 1:
                    rotations = rotations[0]
            elif retarget_mode == "rotations":
                raise ValueError("Rotation retarget requires global_rot_mats in the NPZ")
        result = convert_positions(positions, soma_names(positions.shape[1]), fps, load_profile(), units_per_meter, rotations)
    result["retarget"]["requested_mode"] = retarget_mode
    if retarget_mode == "auto" and rotations is None:
        result["retarget"]["fallback_reason"] = "NPZ has no global_rot_mats; axial twist unavailable"
    result["source_npz_sha256"] = hashlib.sha256(Path(path).read_bytes()).hexdigest()
    if output is not None:
        write_json(output, result)
    return result


def diagnostic_clip(output):
    """A target-native elbow/knee fixture, explicitly not AI-generated."""
    profile = load_profile()
    frames = []
    for frame in range(41):
        angle = np.sin(frame / 40 * np.pi) * np.pi / 3
        values = {}
        for bone in ["Move_X", *MAPPING]:
            rotation = Rotation.from_euler("x", angle if bone in ("left_elbow", "right_knee") else 0)
            values[bone] = {"q": rotation.as_quat().tolist(), "t": [0., 0., 0.]}
        frames.append({"tick": float(frame), "bones": values})
    write_json(output, {"schema": SCHEMA, "rig": profile["id"], "source": "diagnostic-not-ai",
                        "fps": 20., "duration_ticks": 40., "bind": profile["bones"], "frames": frames})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    analyze = sub.add_parser("analyze")
    analyze.add_argument("archive")
    analyze.add_argument("--output", default=str(ROOT / "bridge/profiles/archive_report.json"))
    convert = sub.add_parser("convert")
    convert.add_argument("input")
    convert.add_argument("output")
    convert.add_argument("--fps", type=float, default=30.)
    convert.add_argument("--units-per-meter", type=float, default=12.)
    convert.add_argument("--retarget-mode", choices=("auto", "rotations", "positions"), default="auto")
    sample = sub.add_parser("diagnostic")
    sample.add_argument("output")
    prepare = sub.add_parser("prepare-model")
    prepare.add_argument("archive")
    prepare.add_argument("output")
    args = parser.parse_args()
    if args.command == "analyze":
        variants = analyze_archive(args.archive, args.output)
        print(f"Inspected {len(variants)} model entries; profile: {PROFILE}")
    elif args.command == "convert":
        clip = convert_npz(args.input, args.output, args.fps, args.units_per_meter, args.retarget_mode)
        print(f"Converted {len(clip['frames'])} frames to {args.output}; mode={clip['retarget']['mode']}")
        if "fallback_reason" in clip["retarget"]:
            print("Note: " + clip["retarget"]["fallback_reason"])
    elif args.command == "diagnostic":
        diagnostic_clip(args.output)
        print(f"Diagnostic (not AI) clip: {args.output}")
    else:
        prepare_model(args.archive, args.output)
        print(f"Separate FK model: {args.output}")


def sample_soma(frames, times, corrected=None):
    """Sample optional globals and carry the owning limb's source-time correction.

    An exact BBS pose correction can turn the whole arm after SOMA conversion.
    Transport the hand/finger globals by that same delta so their LOCAL motion
    stays attached to the corrected forearm instead of counter-rotating it.
    """
    if not frames or not frames[0].get("soma"):
        return [{} for _ in times]
    from scipy.spatial.transform import Slerp
    source_times = np.asarray([f["tick"] for f in frames])
    query = np.clip(times, source_times[0], source_times[-1])
    result = [{} for _ in times]
    deltas = {}
    if corrected is not None:
        bind = load_profile()["bones"]
        before, after = {}, {}
        pending = list(bind)
        while pending:
            for bone in list(pending):
                parent = bind[bone]["parent"]
                if parent is not None and parent not in before:
                    continue
                rest = Rotation.from_euler("xyz", bind[bone]["rotate"], degrees=True).as_matrix()
                if bone in frames[0]["bones"]:
                    q = Slerp(source_times, Rotation.from_quat([f["bones"][bone]["q"] for f in frames]))(query).as_matrix()
                    r = Rotation.from_quat([f["bones"][bone]["q"] for f in corrected]).as_matrix()
                else:
                    q = r = np.broadcast_to(np.eye(3), (len(times), 3, 3))
                a, b = rest @ q, rest @ r
                before[bone] = a if parent is None else before[parent] @ a
                after[bone] = b if parent is None else after[parent] @ b
                deltas[bone] = after[bone] @ before[bone].swapaxes(-1, -2)
                pending.remove(bone)
    def owner(name):
        for side in ("Left", "Right"):
            prefix = side.lower()
            if name.startswith(side + "Hand") or name == side + "ForeArm": return prefix + "_elbow"
            if name.startswith(side + "Foot") or name.startswith(side + "Toe") or name == side + "Shin": return prefix + "_knee"
            if name == side + "Arm": return prefix + "_arm"
            if name == side + "Leg": return prefix + "_leg"
            if name == side + "Shoulder": return "torso"
        if name == "Hips": return "Move_X"
        if name.startswith("Spine"): return "torso_lower"
        if name == "Chest": return "torso"
        return "head"
    for name in frames[0]["soma"]:
        if not all(name in f.get("soma", {}) for f in frames):
            continue
        rotation = Slerp(source_times, Rotation.from_quat([f["soma"][name]["q"] for f in frames]))(query)
        q = Rotation.from_matrix(deltas[owner(name)] @ rotation.as_matrix()).as_quat() if deltas else rotation.as_quat()
        for i in range(len(times)):
            result[i][name] = {"q": q[i].tolist(), "t": [0., 0., 0.]}
    return result


if __name__ == "__main__":
    main()

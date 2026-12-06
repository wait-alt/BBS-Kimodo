"""Sparse BBS poses/root nodes on the same endpoint-aligned grid as native writeback.

Constraints are model inputs, never a promise of exact bone/contact preservation.
The first sample is a coordinate anchor even when it is not a constraint.
"""
import copy
import hashlib
import math
import re

import numpy as np
from scipy.spatial.transform import Rotation, Slerp

from continuation import BONES, reconstruct_frames, history_fit
from rotation_retarget import AXES
from star_bridge import convert_positions, load_profile, soma_names, write_json
from timing import endpoint_fps, model_frames, require_tick_duration

SCHEMA = "bbs-kimodo-native-conditions/1"
TARGET_PROFILE_SCHEMA = "bbs-kimodo-target-profile/1"
SEMANTIC_JOINTS = {
    "Move_X": "Hips", "torso_lower": "Spine1", "torso": "Chest", "head": "Head",
    "left_arm": "LeftArm", "left_elbow": "LeftForeArm", "right_arm": "RightArm",
    "right_elbow": "RightForeArm", "left_leg": "LeftLeg", "left_knee": "LeftShin",
    "right_leg": "RightLeg", "right_knee": "RightShin",
}


def _target_profile(value):
    """Validate a target-rig retarget contract without making it a model input.

    Kimodo inference stays canonical SOMA/Star. BBS owns target-rig conversion,
    while the Bridge preserves this identity so candidates cannot be adopted by
    an actor calibrated with a different target profile.
    """
    if value is None:
        return None
    if (not isinstance(value, dict)
            or set(value) != {"schema", "profile_sha256", "backend", "mode"}
            or value.get("schema") != TARGET_PROFILE_SCHEMA
            or not re.fullmatch(r"[0-9a-f]{64}", str(value.get("profile_sha256")))
            or value.get("backend") not in {"star-cubic", "cubic", "bobj"}
            or value.get("mode") != "canonical-retarget"):
        raise ValueError("Invalid target rig profile contract")
    return dict(value)


def validate_conditions(data, duration):
    if data is None:
        return None
    if not isinstance(data, dict) or data.get("schema") != SCHEMA or data.get("rig") != "star-3.6-welded-thick":
        raise ValueError("Unsupported native conditions schema or rig")
    if set(data) - {"schema", "rig", "snapshot_sha256", "start_tick", "end_tick", "samples", "exact_samples", "identity", "local_protection", "target_profile"} or not {"schema", "rig", "snapshot_sha256", "start_tick", "end_tick", "samples"} <= set(data):
        raise ValueError("Invalid native conditions fields")
    if not re.fullmatch(r"[0-9a-f]{64}", str(data["snapshot_sha256"])):
        raise ValueError("Native conditions need a source snapshot SHA256")
    start, end = data["start_tick"], data["end_tick"]
    if any(type(t) not in (int, float) or not math.isfinite(t) for t in (start, end)) or not 0 <= start < end <= 1000000:
        raise ValueError("Invalid native conditions range")
    require_tick_duration(duration)
    if abs((end - start) / 20 - duration) > 1e-7:
        raise ValueError("Native conditions duration does not match the selected range")
    samples = data["samples"]
    frames = model_frames(duration)
    if not isinstance(samples, list) or not 1 <= len(samples) <= frames:
        raise ValueError("Native conditions require 1..frame-count samples")
    previous, out = -1, []
    def validate_bones(bones, required):
        if not isinstance(bones, dict) or not set(bones) <= BONES:
            raise ValueError("Invalid native mapped bones")
        missing = required - set(bones)
        if missing:
            raise ValueError("Native sample is missing mapped bones: " + ", ".join(sorted(missing)))
        values = {bone: {"q": [0., 0., 0., 1.], "t": [0., 0., 0.]} for bone in BONES}
        for bone, value in bones.items():
            if not isinstance(value, dict) or set(value) != {"q", "t"}:
                raise ValueError("Invalid native bone value")
            for key, size in (("q", 4), ("t", 3)):
                v = value[key]
                if not isinstance(v, list) or len(v) != size or any(type(x) not in (int, float) or not math.isfinite(x) for x in v):
                    raise ValueError("Invalid native bone vector")
            q, t = np.asarray(value["q"], float), np.asarray(value["t"], float)
            if abs(np.dot(q, q) - 1) > .01 or np.max(np.abs(t)) > 4096:
                raise ValueError("Invalid native rotation or translation")
            if bone != "Move_X" and np.max(np.abs(t)) > .0001:
                raise ValueError("Native conditions support root translation only")
            values[bone] = {"q": (q / np.linalg.norm(q)).tolist(), "t": t.tolist()}
        return values

    def validate_soma(joints):
        if not isinstance(joints, dict) or len(joints) > 77:
            raise ValueError("Invalid native SOMA joint values")
        values = {}
        for joint, value in joints.items():
            if joint not in soma_names(77) or not isinstance(value, dict) or set(value) != {"q", "t"}:
                raise ValueError("Invalid native SOMA joint value")
            q, t = np.asarray(value["q"], float), np.asarray(value["t"], float)
            if q.shape != (4,) or t.shape != (3,) or not np.isfinite(q).all() or not np.isfinite(t).all():
                raise ValueError("Invalid native SOMA joint vector")
            if abs(np.dot(q, q) - 1) > .01 or np.max(np.abs(t)) > .0001:
                raise ValueError("Invalid native SOMA joint rotation or translation")
            values[joint] = {"q": (q / np.linalg.norm(q)).tolist(), "t": t.tolist()}
        return values

    def split_soma_bones(bones, soma=None):
        if not isinstance(bones, dict):
            raise ValueError("Native mapped bones must be an object")
        canonical, joints = {}, validate_soma({} if soma is None else soma)
        for name, value in bones.items():
            if not name.startswith("soma:"):
                canonical[name] = value
                continue
            joint = name[5:]
            if joint not in soma_names(77):
                raise ValueError("Invalid native mapped bone: " + name)
            if joint in joints and joints[joint] != value:
                raise ValueError("Conflicting native SOMA joint values: " + joint)
            joints[joint] = value
        return canonical, validate_soma(joints)

    exact = data.get("exact_samples", [])
    if not isinstance(exact, list) or len(exact) > 200000:
        raise ValueError("Invalid exact source samples")
    exact_out = []
    previous_tick = -1
    for ordinal, sample in enumerate(samples + exact):
        is_exact = ordinal >= len(samples)
        if not isinstance(sample, dict) or not {"frame_index", "pose", "root", "bones"} <= set(sample) \
                or set(sample) - {"frame_index", "pose", "root", "bones", "soma", "source_tick",
                                  "pose_source_tick", "root_source_tick", "pose_bones", "root_bones",
                                  "pose_soma", "root_soma", "pose_semantics"}:
            raise ValueError("Invalid native condition sample")
        index = sample["frame_index"]
        if type(index) is not int or not 0 <= index < frames or (not is_exact and index <= previous):
            raise ValueError("Native condition frames must be sorted, unique and in range")
        if not is_exact: previous = index
        if type(sample["pose"]) is not bool or type(sample["root"]) is not bool:
            raise ValueError("Native condition flags must be boolean")
        if index != 0 and not (sample["pose"] or sample["root"]):
            raise ValueError("Only frame zero can be an unconstrained coordinate anchor")
        if "pose_semantics" in sample:
            semantics = sample["pose_semantics"]
            if (not sample["pose"] or not isinstance(semantics, list) or len(semantics) > len(BONES)
                    or any(not isinstance(item, str) for item in semantics)
                    or len(set(semantics)) != len(semantics) or not set(semantics) <= BONES):
                raise ValueError("Invalid mapped full-body semantics")
            pose_semantics = set(semantics)
        elif sample["pose"]:
            pose_semantics = set(BONES)
        else:
            pose_semantics = set()
        required_bones = pose_semantics if sample["pose"] else set()
        if sample["root"] or index == 0:
            required_bones.add("Move_X")
        raw_bones, soma = split_soma_bones(sample["bones"], sample.get("soma"))
        values = validate_bones(raw_bones, required_bones)
        normalized = dict(frame_index=index, pose=sample["pose"], root=sample["root"], bones=values)
        if sample["pose"]:
            normalized["pose_semantics"] = sorted(pose_semantics)
        if soma:
            normalized["soma"] = soma
        if "source_tick" in sample:
            source_tick = sample["source_tick"]
            if type(source_tick) not in (int, float) or not math.isfinite(source_tick) \
                    or source_tick < start or source_tick > end:
                raise ValueError("Invalid native condition source tick")
            normalized["source_tick"] = float(source_tick)
        for kind in ("pose", "root"):
            tick_field, bones_field = kind + "_source_tick", kind + "_bones"
            soma_field = kind + "_soma"
            if (bones_field in sample or soma_field in sample) and (not sample[kind] or tick_field not in sample):
                raise ValueError("Native per-track source values need an enabled condition and source tick")
            if tick_field in sample:
                source_tick = sample[tick_field]
                if not sample[kind] or type(source_tick) not in (int, float) or not math.isfinite(source_tick) \
                        or source_tick < start or source_tick > end:
                    raise ValueError("Invalid native per-track source tick")
                normalized[tick_field] = float(source_tick)
                required = pose_semantics if kind == "pose" else {"Move_X"}
                raw_track_bones = sample.get(bones_field, sample["bones"])
                track_soma = sample.get(soma_field, sample.get("soma", {}))
                raw_track_bones, track_soma = split_soma_bones(raw_track_bones, track_soma)
                normalized[bones_field] = validate_bones(raw_track_bones, required)
                if track_soma:
                    normalized[soma_field] = track_soma
        if is_exact:
            tick = normalized.get("source_tick", -1)
            if not previous_tick < tick or not (sample["pose"] or sample["root"]):
                raise ValueError("Exact samples must have sorted unique source ticks and enabled tracks")
            previous_tick = tick
            exact_out.append(normalized)
        else:
            out.append(normalized)
    if out[0]["frame_index"] != 0:
        raise ValueError("Native conditions need the source origin sample")
    identity = data.get("identity")
    if identity is not None:
        if (not isinstance(identity, dict) or set(identity) != {"film_id", "actor_id", "strip_ids", "root_sha256"}
                or any(not isinstance(identity[k], str) or not 1 <= len(identity[k]) <= 1024 for k in ("film_id", "actor_id"))
                or not isinstance(identity["strip_ids"], list) or not 1 <= len(identity["strip_ids"]) <= 64
                or any(not isinstance(v, str) or not 1 <= len(v) <= 128 for v in identity["strip_ids"])
                or not re.fullmatch(r"[0-9a-f]{64}", str(identity["root_sha256"]))):
            raise ValueError("Invalid native source identity")
    from limb_freeze import validate as validate_protection
    protection = validate_protection(data.get("local_protection"), end-start)
    target_profile = _target_profile(data.get("target_profile"))
    return {"schema": SCHEMA, "rig": data["rig"], "snapshot_sha256": data["snapshot_sha256"],
            "start_tick": float(start), "end_tick": float(end), "samples": out,
            **({"local_protection": protection} if protection is not None else {}),
            **({"target_profile": target_profile} if target_profile is not None else {}),
            **({"identity": copy.deepcopy(identity)} if identity is not None else {}),
            **({"exact_samples": exact_out} if "exact_samples" in data else {})}


def fitting_source(data, samples=None, bones_field="bones"):
    frames = []
    for s in data["samples"] if samples is None else samples:
        bones = copy.deepcopy(s.get(bones_field, s["bones"]))
        # A root-only node must not impose a disabled limb pose, nor fail the
        # inverse-fit limit merely because that unrelated limb pose is extreme.
        if not s["pose"]:
            for b in BONES - {"Move_X"}:
                bones[b]["q"] = [0., 0., 0., 1.]
        frames.append({"bones": bones})
    # The shared retarget diagnostic requires at least two frames. Duplicate a
    # lone coordinate anchor for fitting only; it never adds a model constraint.
    if len(frames) == 1:
        frames.append(copy.deepcopy(frames[0]))
    return {"frames": frames, "snapshot_sha256": data["snapshot_sha256"]}


def reconstruct(data):
    return reconstruct_frames(fitting_source(data))


def reconstruct_track(data, track):
    selected = [sample for sample in data["samples"] if sample[track]]
    if not selected:
        return None
    bones_field = track + "_bones"
    # Both tracks use the same frame-zero origin even when their first key is later.
    anchor = dict(data["samples"][0])
    anchor[bones_field] = anchor["bones"]
    motion, base, report = reconstruct_frames(fitting_source(data, [anchor] + selected + (selected if len(selected) == 1 else []), bones_field))
    report["origin_root"] = motion["root_positions"][0].tolist()
    return {key: value[1:] for key, value in motion.items()}, base, report


def model_arguments(data, duration, generator, device):
    import torch
    from kimodo.constraints import FullBodyConstraintSet, Root2DConstraintSet
    from kimodo.motion_rep.feature_utils import compute_heading_angle
    data = validate_conditions(data, duration)
    if generator.fps != 30:
        raise ValueError("Native conditions require a 30 FPS model")
    if generator.skeleton.nbjoints not in (30, 77):
        raise ValueError("Native conditions require SOMA30 or SOMA77")
    report = {"snapshot_sha256": data["snapshot_sha256"]}
    constraints = []

    pose_samples = [s for s in data["samples"] if s["pose"]]
    if pose_samples:
        pose_motion, pose_base, pose_report = reconstruct_track(data, "pose")
        local = torch.as_tensor(pose_motion["local_rot_mats"], dtype=torch.float32, device=device)
        if generator.skeleton.nbjoints == 30:
            local = generator.skeleton.from_SOMASkeleton77(local)
        roots = torch.as_tensor(pose_motion["root_positions"], dtype=torch.float32, device=device)
        global_rotations, positions, _ = generator.skeleton.fk(local, roots)
        constraint_rotations = global_rotations.clone()
        soma_names_by_index = {name: index for index, name in enumerate(generator.skeleton.bone_order_names)}
        if generator.skeleton.nbjoints == 30:
            rest_local = torch.eye(3, dtype=local.dtype, device=device).expand(1, 30, 3, 3)
            rest_roots = torch.zeros((1, 3), dtype=roots.dtype, device=device)
            rest_rotations, _, _ = generator.skeleton.fk(rest_local, rest_roots)
        else:
            rest_rotations, _, _ = generator.skeleton.fk(
                torch.eye(3, dtype=local.dtype, device=device).expand(1, 77, 3, 3),
                torch.zeros((1, 3), dtype=roots.dtype, device=device))
        rotation_pairs, rotation_values, conditioned_joints = [], [], set()
        for row, sample in enumerate(pose_samples):
            selected_joints = [SEMANTIC_JOINTS[semantic] for semantic in sample.get("pose_semantics", BONES)]
            for joint, value in sample.get("pose_soma", sample.get("soma", {})).items():
                joint_index = soma_names_by_index.get(joint)
                if joint_index is not None:
                    delta = torch.as_tensor(Rotation.from_quat(value["q"]).as_matrix(),
                                            dtype=constraint_rotations.dtype, device=device)
                    constraint_rotations[row, joint_index] = delta @ rest_rotations[0, joint_index]
                    selected_joints.append(joint)
            for joint in dict.fromkeys(selected_joints):
                joint_index = soma_names_by_index.get(joint)
                if joint_index is not None:
                    rotation_pairs.append((sample["frame_index"], joint_index))
                    rotation_values.append(constraint_rotations[row, joint_index])
                    conditioned_joints.add(joint)
        native = {"local_rot_mats": local, "root_positions": roots}
        expanded = generator.skeleton.output_to_SOMASkeleton77(native) if generator.skeleton.nbjoints == 30 else {
            "posed_joints": positions, "global_rot_mats": global_rotations}
        source = fitting_source(data, pose_samples, "pose_bones")
        diagnostic = dict(pose_motion, root_positions=np.asarray([pose_report["origin_root"]]))
        report["native_fit"] = history_fit(source, expanded["posed_joints"].cpu().numpy(),
                                            expanded["global_rot_mats"].cpu().numpy(), diagnostic, pose_base)
        if report["native_fit"]["max_rotation_error_degrees"] > 15:
            raise ValueError("Edited pose loses too much rotation in the native skeleton")
        indices = torch.tensor([s["frame_index"] for s in pose_samples], device=device, dtype=torch.long)
        # The history fitter duplicates a lone sample for its own diagnostics;
        # never let that synthetic row become a second model constraint.
        count = len(pose_samples)
        rotation_pairs = torch.tensor(rotation_pairs, dtype=torch.long, device=device).reshape(-1, 2)
        rotation_values = torch.stack(rotation_values) if rotation_values else torch.empty(
            (0, 3, 3), dtype=constraint_rotations.dtype, device=device)

        class RotationPreservingFullBody(FullBodyConstraintSet):
            def __init__(self, *args, rotation_pairs, rotation_values):
                super().__init__(*args)
                self.rotation_pairs = rotation_pairs
                self.rotation_values = rotation_values

            def update_constraints(self, data_dict, index_dict):
                super().update_constraints(data_dict, index_dict)
                if len(self.rotation_pairs):
                    index_dict["global_joints_rots"].append(self.rotation_pairs)
                    data_dict["global_joints_rots"].append(self.rotation_values)

            def crop_move(self, start, end):
                mask = (self.frame_indices >= start) & (self.frame_indices < end)
                rotation_mask = ((self.rotation_pairs[:, 0] >= start) & (self.rotation_pairs[:, 0] < end))
                return type(self)(self.skeleton, self.frame_indices[mask] - start,
                                  self.global_joints_positions[mask], self.global_joints_rots[mask],
                                  self.smooth_root_2d[mask],
                                  rotation_pairs=self.rotation_pairs[rotation_mask] - torch.tensor(
                                      [start, 0], device=self.rotation_pairs.device),
                                  rotation_values=self.rotation_values[rotation_mask])

        constraints.append(RotationPreservingFullBody(generator.skeleton, indices, positions[:count], constraint_rotations[:count],
                                                       rotation_pairs=rotation_pairs, rotation_values=rotation_values))
        report["pose_frames"] = indices.cpu().tolist()
        report["pose_source_ticks"] = [s.get("pose_source_tick", s.get("source_tick")) for s in pose_samples]
        report["full_body_rotations_conditioned"] = True
        report["mapped_rotation_joints_conditioned"] = sorted(conditioned_joints)
        if pose_samples[0]["frame_index"] == 0:
            args_heading = compute_heading_angle(positions[:1].unsqueeze(0), generator.skeleton)[:, 0]
        else:
            args_heading = None
    else:
        args_heading = None
        report["pose_frames"] = []

    root_samples = [s for s in data["samples"] if s["root"]]
    if root_samples:
        root_motion, _, _ = reconstruct_track(data, "root")
        roots = torch.as_tensor(root_motion["root_positions"], dtype=torch.float32, device=device)
        indices = torch.tensor([s["frame_index"] for s in root_samples], device=device, dtype=torch.long)
        constraints.append(Root2DConstraintSet(generator.skeleton, indices, roots[:len(root_samples), [0, 2]]))
        report["root_frames"] = indices.cpu().tolist()
        report["root_source_ticks"] = [s.get("root_source_tick", s.get("source_tick")) for s in root_samples]
    else:
        report["root_frames"] = []

    if data.get("local_protection") is not None:
        # Local-channel preservation is not a global orientation constraint.
        # Injecting both here gives duplicate, often inconsistent constraints at
        # full-body keys and locks a child's world orientation as its parent moves.
        # Restore LOCAL channels after inference/correction, blending only inside
        # editable windows. BBS keeps the exact original curve evaluator too.
        report["local_protection"] = {"local_track_semantics": True, "world_lock": False,
                                      "guidance": "local-output-merge"}
    report.update(time_mapping="bbs-tick-endpoint-aligned-30fps", exact_lock=True,
                  per_track_source_ticks=True)
    # In root-only mode facing remains prompt-driven. An unconstrained anchor
    # supplies coordinates, not an implicit pose/heading freeze.
    args = {"constraint_lst": constraints}
    if args_heading is not None:
        args["first_heading_angle"] = args_heading
    return args, report


def lock_native_output(single, data, duration, *, postprocess=True, root_margin=0.04):
    """Correct the entire assembled sequence, using the same optimizer as the web UI.

    Segment-local correction changes segment lengths. Running once after assembly
    preserves the endpoint grid while matching key poses and their neighbourhoods.
    """
    if not postprocess:
        # Exact BBS source times and authored poses are restored by convert_native
        # regardless of this optional upstream optimizer.
        return {"enabled": False, "exact": True, "method": "source-time-retarget-lock"}
    import torch
    from kimodo.skeleton import SOMASkeleton77
    from kimodo.postprocess import post_process_motion
    expected = model_frames(duration)
    skeleton = SOMASkeleton77()
    generator = type("CorrectionRig", (), {"fps": 30, "skeleton": skeleton})()
    arguments, _ = model_arguments({k: v for k, v in data.items() if k != "local_protection"}, duration, generator, "cpu") if data is not None else ({"constraint_lst": []}, {})
    local = np.asarray(single["local_rot_mats"])
    if local.shape != (expected, 77, 3, 3):
        raise ValueError("Native correction requires canonical SOMA77 local rotations")
    corrected = post_process_motion(
        torch.as_tensor(local, dtype=torch.float32)[None],
        torch.as_tensor(single["root_positions"], dtype=torch.float32)[None],
        torch.as_tensor(single["foot_contacts"], dtype=torch.float32)[None],
        skeleton, arguments["constraint_lst"], root_margin=root_margin)
    for key, value in corrected.items():
        array = value.detach().cpu().numpy()[0]
        if array.shape[0] != expected or not np.isfinite(array).all():
            raise ValueError("Sequence correction changed the native duration or produced invalid values")
        single[key] = array
    # Do not retain a pre-correction smooth-root trajectory in the exported NPZ.
    single.pop("smooth_root_pos", None)
    poses = [s["frame_index"] for s in data["samples"] if s["pose"]] if data else []
    return {"enabled": True, "frames": poses, "count": len(poses), "exact": True,
            "method": "whole-sequence-motion-correction", "root_frames":
            [s["frame_index"] for s in data["samples"] if s["root"]] if data else []}


def _sample_frames(frames, tick, times=None):
    if times is None:
        times = np.asarray([f["tick"] for f in frames], float)
    right = int(np.searchsorted(times, tick, side="right"))
    left, right = max(0, right-1), min(len(times)-1, right)
    if left == right:
        return copy.deepcopy(frames[left]["bones"])
    weight = np.clip((tick-times[left])/(times[right]-times[left]), 0., 1.)
    result = {}
    for bone in BONES:
        a, b = frames[left]["bones"][bone], frames[right]["bones"][bone]
        q = Slerp([0., 1.], Rotation.from_quat([a["q"], b["q"]]))([weight]).as_quat()[0]
        result[bone] = {"q": q.tolist(), "t": ((1-weight)*np.asarray(a["t"]) + weight*np.asarray(b["t"])).tolist()}
    return result


def correct_source_times(clip, data):
    """Move grid constraints to source times and distribute retarget residuals.

    Residuals use a quintic transition with zero first/second derivatives at
    each anchor. This keeps exact BBS keys without isolated pose overwrites.
    Every authored key survives even if several share one inference bucket.
    """
    frames = clip["frames"]
    span = data["end_tick"]-data["start_tick"]
    original_times = np.asarray([f["tick"] for f in frames])
    # A monotone time warp removes the duplicate near-key plateau. Root and pose
    # keys may share a grid bucket with different times; pose drives this warp.
    warp = {0.: 0., float(original_times[-1]): span}
    for sample in data["samples"]:
        index = sample["frame_index"]
        if sample["pose"] and 0 < index < len(frames)-1:
            target = sample.get("pose_source_tick", sample.get("source_tick", data["start_tick"]+original_times[index]))-data["start_tick"]
            if 0 < target < span: warp[float(original_times[index])] = target
    xs = sorted(warp)
    ys = [warp[x] for x in xs]
    if any(b <= a for a,b in zip(ys,ys[1:])):
        raise ValueError("Native key time warp is not monotone")
    for frame, tick in zip(frames, np.interp(original_times, xs, ys)):
        frame["tick"] = float(tick)
    targets = {bone: {} for bone in BONES}
    soma_targets = {}
    root_targets = {}
    pose_ticks = set()
    samples = data.get("exact_samples", data["samples"])
    for sample in samples:
        grid_tick = original_times[sample["frame_index"]]
        if sample["pose"]:
            tick = float(sample.get("pose_source_tick",sample.get("source_tick",data["start_tick"]+grid_tick))-data["start_tick"])
            bones = sample.get("pose_bones",sample["bones"])
            for bone in BONES: targets[bone][tick] = bones[bone]
            for joint, value in sample.get("pose_soma", sample.get("soma", {})).items():
                soma_targets.setdefault(joint, {})[tick] = value
            pose_ticks.add(tick)
        if sample["root"]:
            tick = float(sample.get("root_source_tick",sample.get("source_tick",data["start_tick"]+grid_tick))-data["start_tick"])
            root_targets[tick] = sample.get("root_bones",sample["bones"])["Move_X"]["t"]
    all_times = set(f["tick"] for f in frames) | pose_ticks | set(root_targets)
    # Avoid two timestamps that collapse to the same float in the Java reader.
    all_times = sorted(set(float(np.float32(t)) for t in all_times))
    times = np.asarray([f["tick"] for f in frames], float)
    query = np.asarray(all_times)
    output = [{"tick": t, "bones": {}} for t in all_times]
    # Sample each bone in one vectorized pass; long/dense clips must not rebuild
    # and scan the whole timestamp list once per output frame or condition.
    for bone in BONES:
        values = [f["bones"][bone] for f in frames]
        qs = Slerp(times, Rotation.from_quat([v["q"] for v in values]))(np.clip(query,times[0],times[-1])).as_quat()
        ts = np.asarray([v["t"] for v in values])
        translations = np.stack([np.interp(query,times,ts[:,axis]) for axis in range(3)],axis=1)
        for i, frame in enumerate(output): frame["bones"][bone] = {"q": qs[i].tolist(), "t": translations[i].tolist()}
    baseline = {f["tick"]: copy.deepcopy(f["bones"]) for f in output}
    def interpolate(anchors, ticks, rotations=False):
        times = np.asarray(sorted(anchors),float)
        ticks = np.clip(np.atleast_1d(ticks),times[0],times[-1])
        right = np.clip(np.searchsorted(times,ticks,side="right"),1,len(times)-1)
        left = right-1
        u = (ticks-times[left])/(times[right]-times[left])
        u = u*u*u*(10+u*(-15+6*u))
        values = np.asarray([anchors[t] for t in times])
        if rotations:
            return Slerp(times,Rotation.from_quat(values))(times[left]+u*(times[right]-times[left])).as_quat()
        return (1-u[:,None])*values[left]+u[:,None]*values[right]
    for bone in BONES:
        qa = {0.: [0.,0.,0.,1.], span: [0.,0.,0.,1.]}
        ta = {0.: np.zeros(3), span: np.zeros(3)}
        for tick, target in targets[bone].items():
            tick = float(np.float32(tick))
            generated = baseline[tick][bone]
            qa[tick] = (Rotation.from_quat(target["q"])*Rotation.from_quat(generated["q"]).inv()).as_quat()
            ta[tick] = np.asarray(target["t"])-generated["t"]
        if bone == "Move_X":
            for tick, target in root_targets.items():
                tick = float(np.float32(tick))
                residual = np.asarray(target)-baseline[tick][bone]["t"]
                # Root-only constraints control horizontal position, not hip height.
                value = interpolate(ta,tick)[0].copy(); value[[0,2]] = residual[[0,2]]
                ta[tick] = value
        qr = Rotation.from_quat(interpolate(qa,query,True))
        original = Rotation.from_quat([f["bones"][bone]["q"] for f in output])
        corrected_q = (qr*original).as_quat()
        corrected_t = np.asarray([f["bones"][bone]["t"] for f in output])+interpolate(ta,query)
        for i, frame in enumerate(output):
            value = frame["bones"][bone]
            value["q"] = corrected_q[i].tolist()
            value["t"] = corrected_t[i].tolist()
    from star_bridge import sample_soma
    sampled_soma = sample_soma(frames, all_times, output)
    for frame, soma in zip(output, sampled_soma):
        if soma:
            frame["soma"] = soma
    for joint, anchors in soma_targets.items():
        qa = {0.: [0., 0., 0., 1.], span: [0., 0., 0., 1.]}
        for tick, target in anchors.items():
            tick = float(np.float32(tick))
            baseline_joint = next((frame.get("soma", {}).get(joint) for frame in output
                                   if float(np.float32(frame["tick"])) == tick), None)
            generated = baseline_joint["q"] if baseline_joint else [0., 0., 0., 1.]
            qa[tick] = (Rotation.from_quat(target["q"]) * Rotation.from_quat(generated).inv()).as_quat()
        residuals = Rotation.from_quat(interpolate(qa, query, True))
        for i, frame in enumerate(output):
            joints = frame.setdefault("soma", {})
            generated = joints.get(joint, {"q": [0., 0., 0., 1.], "t": [0., 0., 0.]})
            joints[joint] = {"q": (residuals[i] * Rotation.from_quat(generated["q"])).as_quat().tolist(),
                             "t": [0., 0., 0.]}
    clip["frames"] = output
    clip["full_body_key_ticks"] = sorted(float(np.float32(t)) for t in pose_ticks)
    clip["source"] += "-native-sequence-v2"
    output_by_tick = {f["tick"]: f["bones"] for f in output}
    return {"exact_lock": True, "writeback_lock_policy": "continuous-exact-source-tick",
            "source_pose_ticks": sorted(pose_ticks), "source_root_ticks": sorted(root_targets),
            "deferred_pose_source_ticks": [], "deferred_root_source_ticks": [],
            "max_pose_error_degrees": max((float(np.degrees((Rotation.from_quat(output_by_tick[float(np.float32(t))][b]["q"]).inv()*Rotation.from_quat(v["q"])).magnitude()))
                 for b in BONES for t,v in targets[b].items()),default=0.),
            "max_root_xz_error_pixels": max((float(np.linalg.norm((np.asarray(output_by_tick[float(np.float32(t))]["Move_X"]["t"])-v)[[0,2]])) for t,v in root_targets.items()),default=0.)}


def convert_native(npz, data, duration, output):
    data = validate_conditions(data, duration)
    motion, base, report = reconstruct(data)
    with np.load(npz, allow_pickle=False) as source:
        positions, rotations = source["posed_joints"], source["global_rot_mats"]
        expected_frames = model_frames(duration)
        if positions.shape != (expected_frames, 77, 3) or rotations.shape != (expected_frames, 77, 3, 3):
            raise ValueError("Native output duration or skeleton mismatch")
        clip = convert_positions(positions, soma_names(77), endpoint_fps(duration, expected_frames), load_profile(), global_rotations=rotations,
                                 hips_reference=AXES @ motion["root_positions"][0])
    for f in clip["frames"]:
        f["bones"]["Move_X"]["t"] = (np.asarray(f["bones"]["Move_X"]["t"]) + base).tolist()
    report.update(correct_source_times(clip, data))
    from limb_freeze import restore_clip
    restore_clip(clip, data.get("local_protection"))
    for frame in clip["frames"]:
        if np.max(np.abs(frame["bones"]["Move_X"]["t"])) > 4096:
            raise ValueError("Native root translation exceeds 4096 pixels")
    clip["native_conditions"] = {"snapshot_sha256": data["snapshot_sha256"], "report": report}
    clip["source_npz_sha256"] = hashlib.sha256(npz.read_bytes()).hexdigest()
    write_json(output, clip)
    write_json(output.with_suffix(".conditions.json"), clip["native_conditions"])
    return clip

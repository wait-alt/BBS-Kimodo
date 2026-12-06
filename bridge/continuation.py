"""Edited Star FK history -> legal SOMA77 constraints, with measured fit/seam errors.

Missing wrists/fingers/toes use reference local rotations. Never reads an old
generation instead of the supplied edited curves. No Torch dependency in fitting.
"""
import hashlib
import copy
import json
import math
import re

import numpy as np
from scipy.optimize import least_squares
from scipy.spatial.transform import Rotation

from rotation_retarget import AXES, REFERENCE, ORIENTATION_JOINTS, basis, normalized
from star_bridge import MAPPING, load_profile, convert_positions

SCHEMA = "bbs-kimodo-continuation/1"
BONES = {"Move_X", *MAPPING}
DEFAULT_TRANSITION_SECONDS = 10 / 30


def transition_seconds(data):
    value = data.get("transition_seconds", DEFAULT_TRANSITION_SECONDS)
    if type(value) not in (int, float) or not math.isfinite(value) or not 0 <= value <= 2:
        raise ValueError("Continuation transition must be 0..2 seconds")
    return float(value)


def validate_continuation(data):
    if data is None:
        return None
    if not isinstance(data, dict) or data.get("schema") != SCHEMA or data.get("rig") != "star-3.6-welded-thick":
        raise ValueError("Unsupported continuation schema or rig")
    if not re.fullmatch(r"[0-9a-f]{64}", str(data.get("snapshot_sha256", ""))):
        raise ValueError("Continuation needs a frozen snapshot SHA256")
    join = data.get("join_tick")
    seconds = transition_seconds(data)
    if type(join) not in (int, float) or not math.isfinite(join) or not 0 <= join <= 1000000:
        raise ValueError("Invalid continuation join tick")
    frames = data.get("frames")
    if not isinstance(frames, list) or not 5 <= len(frames) <= 15:
        raise ValueError("Continuation requires 5..15 edited history frames")
    out = []
    for i, f in enumerate(frames):
        if not isinstance(f, dict) or set(f) != {"bones"} or not isinstance(f["bones"], dict) or set(f["bones"]) != BONES:
            raise ValueError("Continuation frame must contain exactly 12 bones")
        values = {}
        for bone, v in f["bones"].items():
            if not isinstance(v, dict) or set(v) != {"q", "t"}:
                raise ValueError("Invalid continuation bone value")
            for key, size in (("q", 4), ("t", 3)):
                a = v[key]
                if not isinstance(a, list) or len(a) != size or any(type(n) not in (int, float) or not math.isfinite(n) for n in a):
                    raise ValueError("Invalid continuation vector")
            q, t = np.asarray(v["q"], float), np.asarray(v["t"], float)
            if abs(np.dot(q, q) - 1) > .01 or np.max(np.abs(t)) > 4096:
                raise ValueError("Invalid continuation rotation or translation")
            if bone != "Move_X" and np.max(np.abs(t)) > .0001:
                raise ValueError("Continuation supports root translation only; bake bone translations to rotations first")
            values[bone] = {"q": (q / np.linalg.norm(q)).tolist(), "t": t.tolist()}
        out.append({"bones": values})
    if join < (len(out) - 1) * 20 / 30 - .001:
        raise ValueError("Continuation history would precede film tick zero")
    return {"schema": SCHEMA, "rig": data["rig"], "snapshot_sha256": data["snapshot_sha256"],
            "join_tick": float(join), "frames": out, "transition_seconds": seconds}


def fk(globals_, roots, reference):
    names = reference["names"]
    idx = {n: i for i, n in enumerate(names)}
    neutral = np.asarray(reference["neutral_joints"])
    positions = np.empty((*globals_.shape[:2], 3))
    positions[:, 0] = roots
    for j, p in enumerate(reference["parents"]):
        if p is not None:
            k = idx[p]
            positions[:, j] = positions[:, k] + np.einsum("tij,j->ti", globals_[:, k], neutral[j] - neutral[k])
    return positions


def reconstruct(data):
    return reconstruct_frames(validate_continuation(data))


def reconstruct_frames(data):
    """Fit already validated edited frames; shared by continuation and editor import."""
    reference = json.loads(REFERENCE.read_text())
    profile = load_profile()
    names, bones = reference["names"], profile["bones"]
    idx = {n: i for i, n in enumerate(names)}
    neutral = np.asarray(reference["neutral_joints"])
    offsets = {}
    for b, (a, e, child) in MAPPING.items():
        target = np.asarray(bones[child]["origin"]) - bones[b]["origin"] if child else np.array([0., 1., 0.])
        offsets[b] = basis(neutral[idx[e]] - neutral[idx[a]], np.array([0., 0., 1.])) @ basis(target, np.array([0., 0., -1.])).T
    pivot = np.asarray(bones["torso_lower"]["origin"]) - bones["Move_X"]["origin"]
    x = normalized(neutral[idx["RightLeg"]] - neutral[idx["LeftLeg"]])
    z = normalized(np.cross(x, neutral[idx["Spine1"]] - neutral[idx["Hips"]]))
    pelvis_basis = np.column_stack((x, np.cross(z, x), z))
    rotations, root_displacements, fit = [], [], []
    pose_cache = {}
    for f in data["frames"]:
        # Root translation does not enter the rotation fit. Holds and moving
        # copies of a pose need one solve, without rounding away real changes.
        pose_key = tuple(tuple(f["bones"][b]["q"]) for b in ("Move_X", *MAPPING))
        cached = pose_cache.get(pose_key)
        if cached is not None:
            g, root_rotation = cached
            rotations.append(g)
            world = np.asarray(f["bones"]["Move_X"]["t"]) * [-1, 1, 1] - pivot + root_rotation @ pivot
            root_displacements.append(AXES @ world / 12)
            continue
        target = {"anchor": np.eye(3)}
        for b in ["Move_X", *MAPPING]:
            target[b] = target[bones[b]["parent"]] @ Rotation.from_quat(f["bones"][b]["q"]).as_matrix()
        assigned = {"Hips": AXES @ target["Move_X"] @ pelvis_basis.T}
        for b, (a, _, _) in MAPPING.items():
            assigned[ORIENTATION_JOINTS.get(b, a)] = AXES @ target[b] @ offsets[b].T

        def build(x):
            current = dict(assigned)
            current.update(zip(("Spine1", "Spine2", "Chest"), Rotation.from_rotvec(x.reshape(3, 3)).as_matrix()))
            g = np.empty((1, 77, 3, 3))
            for j, n in enumerate(names):
                g[0, j] = current[n] if n in current else g[0, idx[reference["parents"][j]]]
            return g

        # Star compresses the spine. Fit its two segment directions AND roll
        # using legal source bone lengths; explicit residuals reveal lossy poses.
        def residual(x):
            g = build(x)
            p = fk(g, np.zeros((1, 3)), reference)[0]
            error = []
            for b in ("torso_lower", "torso"):
                a, e, child = MAPPING[b]
                rest = np.asarray(bones[child]["origin"]) - bones[b]["origin"]
                pred = AXES @ g[0, idx[ORIENTATION_JOINTS[b]]] @ offsets[b]
                before, after = normalized(pred @ rest), normalized(AXES @ (p[idx[e]] - p[idx[a]]))
                correction, _ = Rotation.align_vectors([after], [before])
                error.extend(Rotation.from_matrix(target[b].T @ correction.as_matrix() @ pred).as_rotvec())
            return np.asarray(error)

        x0 = Rotation.from_matrix(np.stack([assigned["Spine1"], assigned["Spine1"], assigned["Chest"]])).as_rotvec().ravel()
        fitted = least_squares(residual, x0, max_nfev=80, ftol=1e-8, xtol=1e-8, gtol=1e-8)
        g = build(fitted.x)[0]
        pose_cache[pose_key] = (g, target["Move_X"])
        rotations.append(g)
        world = np.asarray(f["bones"]["Move_X"]["t"]) * [-1, 1, 1] - pivot + target["Move_X"] @ pivot
        root_displacements.append(AXES @ world / 12)
    rotations = np.asarray(rotations)
    roots = np.asarray(root_displacements)
    roots -= roots[0]
    # Reference has the hips at zero. Lift it so neutral feet lie on ground.
    roots[:, 1] += -min(neutral[idx["LeftFoot"], 1], neutral[idx["RightFoot"], 1])
    positions = fk(rotations, roots, reference)
    converted = convert_positions(positions, names, 30, profile, global_rotations=rotations)
    for old, new in zip(data["frames"], converted["frames"]):
        errors = {}
        for b in BONES:
            delta = Rotation.from_quat(old["bones"][b]["q"]).inv() * Rotation.from_quat(new["bones"][b]["q"])
            errors[b] = float(np.degrees(delta.magnitude()))
        fit.append(errors)
    maximum = max(v for f in fit for v in f.values())
    if maximum > 15:
        raise ValueError(f"Edited pose cannot be fitted safely to SOMA77 (max {maximum:.2f} degrees > 15); reduce extreme torso bends")
    local = rotations.copy()
    for j, parent in enumerate(reference["parents"]):
        if parent is not None:
            local[:, j] = rotations[:, idx[parent]].transpose(0, 2, 1) @ rotations[:, j]
    base = np.asarray(data["frames"][0]["bones"]["Move_X"]["t"]) - np.asarray(converted["frames"][0]["bones"]["Move_X"]["t"])
    report = {"inverse": "star-edited-fk-v1", "source": "edited-film-curves",
              "unmapped_joints": "reference-local-rotations", "max_rotation_error_degrees": maximum,
              "rotation_errors_degrees": fit, "exact_inverse": False,
              "history_frames": len(roots), "snapshot_sha256": data["snapshot_sha256"]}
    return {"posed_joints": positions, "global_rot_mats": rotations, "local_rot_mats": local,
            "root_positions": roots}, base, report


def model_arguments(data, generator, device):
    import torch
    from kimodo.constraints import FullBodyConstraintSet, EndEffectorConstraintSet, create_pairs
    from kimodo.motion_rep.feature_utils import compute_heading_angle
    history, base, report = reconstruct(data)
    local = torch.as_tensor(history["local_rot_mats"], dtype=torch.float32, device=device)
    if generator.skeleton.nbjoints == 30:
        local = generator.skeleton.from_SOMASkeleton77(local)
    elif generator.skeleton.nbjoints != 77:
        raise ValueError("Continuation requires a SOMA30 or SOMA77 model")
    roots = torch.as_tensor(history["root_positions"], dtype=torch.float32, device=device)
    r, p, _ = generator.skeleton.fk(local, roots)
    report["model_joints"] = generator.skeleton.nbjoints
    native = {"local_rot_mats": local, "root_positions": roots}
    if generator.skeleton.nbjoints == 30:
        expanded = generator.skeleton.output_to_SOMASkeleton77(native)
        native_positions = expanded["posed_joints"].detach().cpu().numpy()
        native_rotations = expanded["global_rot_mats"].detach().cpu().numpy()
    else:
        native_positions, native_rotations = p.detach().cpu().numpy(), r.detach().cpu().numpy()
    report["native_history_fit"] = history_fit(data, native_positions, native_rotations, history, base)
    if report["native_history_fit"]["max_rotation_error_degrees"] > 15:
        raise ValueError("Edited pose loses too much rotation in the native model skeleton")
    root = torch.as_tensor(history["root_positions"][:, [0, 2]], dtype=torch.float32, device=device)
    # Upstream crop_move recreates end-effector indices on CPU. Restore the
    # device on every cropped object without patching the installed Kimodo.
    class DeviceEndEffectors(EndEffectorConstraintSet):
        def crop_move(self, start, end):
            return super().crop_move(start, end).to(device=self.global_joints_positions.device)
    # Upstream FullBody only conditions positions. Edited FK twists need the
    # rotation features too; otherwise the same joint locations admit a different
    # local pose. The native motion representation supports these exact indices.
    class EditedFullBody(FullBodyConstraintSet):
        def update_constraints(self, data_dict, index_dict):
            super().update_constraints(data_dict, index_dict)
            index_dict["global_joints_rots"].append(create_pairs(
                self.frame_indices, torch.arange(self.skeleton.nbjoints, device=self.frame_indices.device)))
            data_dict["global_joints_rots"].append(self.global_joints_rots.reshape(-1, 3, 3))

        def crop_move(self, start, end):
            mask = (self.frame_indices >= start) & (self.frame_indices < end)
            return type(self)(self.skeleton, self.frame_indices[mask] - start,
                              self.global_joints_positions[mask], self.global_joints_rots[mask],
                              self.smooth_root_2d[mask])
    indices = torch.arange(len(p), device=device)
    constraints = [EditedFullBody(generator.skeleton, indices, p, r, root),
                   DeviceEndEffectors(generator.skeleton, indices, p, r, root,
                       joint_names=["LeftHand", "RightHand", "LeftFoot", "RightFoot"]).to(device=device)]
    heading = compute_heading_angle(p.unsqueeze(0), generator.skeleton)[:, 0]
    report["history_rotations_conditioned"] = True
    return {"constraint_lst": constraints, "first_heading_angle": heading}, history, base, report


def history_fit(data, positions, rotations, history=None, base=None):
    from star_bridge import soma_names
    if history is None:
        history, base, _ = reconstruct(data)
    clip = convert_positions(positions, soma_names(77), 30, load_profile(),
                             global_rotations=rotations, hips_reference=AXES @ history["root_positions"][0])
    rotation_errors, root_errors = [], []
    for old, new in zip(data["frames"], clip["frames"]):
        root_errors.append(float(np.linalg.norm(np.asarray(new["bones"]["Move_X"]["t"]) + base - old["bones"]["Move_X"]["t"])))
        for b in BONES:
            rotation_errors.append(float(np.degrees((Rotation.from_quat(old["bones"][b]["q"]).inv() * Rotation.from_quat(new["bones"][b]["q"])).magnitude())))
    return {"max_rotation_error_degrees": max(rotation_errors), "max_root_error_pixels": max(root_errors)}


def seam_report(frames, data):
    first, tail = frames[0]["bones"], data["frames"][-1]["bones"]
    old_step = np.asarray(tail["Move_X"]["t"]) - data["frames"][-2]["bones"]["Move_X"]["t"]
    new_step = np.asarray(first["Move_X"]["t"]) - tail["Move_X"]["t"]
    return {"join_root_distance_pixels": float(np.linalg.norm(new_step)),
            "join_rotation_delta_degrees": {b: float(np.degrees((Rotation.from_quat(tail[b]["q"]).inv() * Rotation.from_quat(first[b]["q"])).magnitude())) for b in BONES},
            "join_root_velocity_delta_pixels_per_second": float(np.linalg.norm(new_step - old_step) * 30)}


def transition_new_frames(frames, data):
    """Decay a local pose offset over a configurable NEW window, preserving history.

    The first step follows bounded edited velocity. The final transition frame
    equals the raw AI frame, with a zero-slope smoothstep correction envelope.
    This is a pose transition, not a contact solver or new AI prediction.
    """
    seconds = transition_seconds(data)
    count = min(max(2, math.floor(seconds * 30 + .5)), len(frames)) if seconds > 0 else 0
    if len(frames) < 2:
        raise ValueError("Continuation requires at least two new frames")
    info = {"algorithm": "new-segment-offset-smoothstep-v1" if count else "disabled",
            "enabled": count > 0, "requested_seconds": seconds, "frames": count,
            "duration_seconds": count / 30, "history_modified": False,
            "root_velocity_limit_pixels_per_second": 60, "angular_velocity_limit_degrees_per_second": 300,
            "exact_contact_lock": False}
    if count == 0:
        return info
    tail, previous = data["frames"][-1]["bones"], data["frames"][-2]["bones"]
    first = copy.deepcopy(frames[0]["bones"])
    step = np.asarray(tail["Move_X"]["t"]) - previous["Move_X"]["t"]
    speed = np.linalg.norm(step)
    if speed > 2:
        step *= 2 / speed
    offset = np.asarray(tail["Move_X"]["t"]) + step - first["Move_X"]["t"]
    rotations = {}
    for b in BONES:
        last = Rotation.from_quat(tail[b]["q"])
        velocity = (Rotation.from_quat(previous[b]["q"]).inv() * last).as_rotvec()
        angle = np.linalg.norm(velocity)
        if angle > np.radians(10):
            velocity *= np.radians(10) / angle
        desired = last * Rotation.from_rotvec(velocity)
        rotations[b] = (desired * Rotation.from_quat(first[b]["q"]).inv()).as_rotvec()
    for i, frame in enumerate(frames[:count - 1]):
        u = i / (count - 1)
        weight = (1 - u) ** 2 * (1 + 2 * u)
        for b in BONES:
            frame["bones"][b]["q"] = (Rotation.from_rotvec(rotations[b] * weight) * Rotation.from_quat(frame["bones"][b]["q"])).as_quat().tolist()
        frame["bones"]["Move_X"]["t"] = (np.asarray(frame["bones"]["Move_X"]["t"]) + weight * offset).tolist()
        if np.max(np.abs(frame["bones"]["Move_X"]["t"])) > 4096:
            raise ValueError("Continuation root translation exceeds 4096 pixels")
    return info


def convert_continuation(npz, data, output):
    from star_bridge import write_json, soma_names
    data = validate_continuation(data)
    history, base, report = reconstruct(data)
    with np.load(npz, allow_pickle=False) as source:
        clip = convert_positions(source["posed_joints"], soma_names(77), 30, load_profile(),
                                 global_rotations=source["global_rot_mats"], hips_reference=AXES @ history["root_positions"][0])
    for frame in clip["frames"]:
        frame["bones"]["Move_X"]["t"] = (np.asarray(frame["bones"]["Move_X"]["t"]) + base).tolist()
        if np.max(np.abs(frame["bones"]["Move_X"]["t"])) > 4096:
            raise ValueError("Continuation root translation exceeds 4096 pixels")
    raw_clip = copy.deepcopy(clip)
    report["raw_seam"] = seam_report(clip["frames"], data)
    report["transition"] = transition_new_frames(clip["frames"], data)
    report.update(seam_report(clip["frames"], data), exact_seam=False)
    predicted = npz.with_name("predicted_history.npz")
    if predicted.is_file():
        with np.load(predicted, allow_pickle=False) as source:
            report["predicted_history_fit"] = history_fit(data, source["posed_joints"], source["global_rot_mats"], history, base)
    clip["continuation"] = {"snapshot_sha256": data["snapshot_sha256"], "join_tick": data["join_tick"],
                            "added_frames": len(clip["frames"]), "history_frames": len(data["frames"]),
                            "transition_seconds": data["transition_seconds"], "report": report}
    clip["source_npz_sha256"] = hashlib.sha256(npz.read_bytes()).hexdigest()
    raw_clip["continuation"] = {**clip["continuation"], "report": {**copy.deepcopy(report), **report["raw_seam"], "transition": None}}
    raw_clip["source_npz_sha256"] = clip["source_npz_sha256"]
    write_json(output.with_suffix(".raw.json"), raw_clip)
    write_json(output, clip)
    write_json(output.with_suffix(".continuation.json"), clip["continuation"])
    return clip

"""Local-channel protection for native regeneration; no global freeze constraints.

The learned representation exposes global rotation features, which cannot encode
a local limb freeze while its parent moves. Restore source LOCAL rotations after
optional correction and rebuild all global transforms with FK. BBS retains
the original curve evaluator separately for exact off-grid playback/writeback.
"""
import copy
import math
import json
from functools import lru_cache

import numpy as np
from scipy.spatial.transform import Rotation

from continuation import BONES, reconstruct_frames

SCHEMA = "bbs-kimodo-local-protection/1"
GROUPS = {
    "Move_X": ("Hips",),
    "torso_lower": ("Spine1", "Spine2"), "torso": ("Chest",), "head": ("Neck1", "Neck2", "Head", "HeadEnd", "Jaw", "LeftEye", "RightEye"),
    "left_arm": ("LeftShoulder", "LeftArm"), "left_elbow": ("LeftForeArm", "LeftHand"),
    "right_arm": ("RightShoulder", "RightArm"), "right_elbow": ("RightForeArm", "RightHand"),
    "left_leg": ("LeftLeg",), "left_knee": ("LeftShin", "LeftFoot", "LeftToeBase", "LeftToeEnd"),
    "right_leg": ("RightLeg",), "right_knee": ("RightShin", "RightFoot", "RightToeBase", "RightToeEnd"),
}


def validate(data, span):
    if data is None:
        return None
    if not isinstance(data, dict) or set(data) != {"schema", "reference", "windows", "seam_ticks"} or data["schema"] != SCHEMA:
        raise ValueError("Invalid local protection schema/fields")
    seam = data["seam_ticks"]
    if type(seam) not in (int, float) or not math.isfinite(seam) or not 0 <= seam <= 40:
        raise ValueError("Invalid editable seam length")
    windows = data["windows"]
    if not isinstance(windows, dict) or set(windows) != BONES:
        raise ValueError("Local protection needs all target channel masks")
    normalized = {}
    for bone, ranges in windows.items():
        if not isinstance(ranges, list) or len(ranges) > 512:
            raise ValueError("Too many editable windows")
        previous = -1.
        normalized[bone] = []
        for r in ranges:
            if not isinstance(r, list) or len(r) != 2 or any(type(t) not in (int, float) or not math.isfinite(t) for t in r):
                raise ValueError("Invalid local channel window")
            a, b = r
            if not 0 <= a < b <= span or a < previous:
                raise ValueError("Editable windows must be ordered and disjoint")
            previous = b
            normalized[bone].append([float(a), float(b)])
    if not any(normalized.values()):
        raise ValueError("Selected region is completely frozen; inference was not started")
    frames = data["reference"]
    if not isinstance(frames, list) or not 2 <= len(frames) <= 200000:
        raise ValueError("Invalid protection reference")
    previous = -1.
    out = []
    for f in frames:
        if not isinstance(f, dict) or set(f) != {"tick", "bones"} or type(f["tick"]) not in (int, float) or not math.isfinite(f["tick"]) or not previous < f["tick"] <= span:
            raise ValueError("Protection source ticks must be finite and ordered")
        previous = f["tick"]
        if not isinstance(f["bones"], dict) or set(f["bones"]) != BONES:
            raise ValueError("Protection reference must contain all target bones")
        values = {}
        for bone, v in f["bones"].items():
            if not isinstance(v, dict) or set(v) != {"q", "t"}:
                raise ValueError("Invalid protected local channel")
            for name, size in (("q", 4), ("t", 3)):
                if not isinstance(v[name], list) or len(v[name]) != size or any(type(x) not in (int, float) or not math.isfinite(x) for x in v[name]):
                    raise ValueError("Invalid protection vector")
            q, t = np.asarray(v["q"]), np.asarray(v["t"])
            if abs(np.dot(q, q)-1) > .01 or np.max(np.abs(t)) > 4096:
                raise ValueError("Invalid protected rotation/translation")
            # Unlike inverse model fitting, BBS preservation may contain non-root translations.
            values[bone] = {"q": (q/np.linalg.norm(q)).tolist(), "t": t.tolist()}
        out.append({"tick": float(f["tick"]), "bones": values})
    if out[0]["tick"] != 0 or abs(out[-1]["tick"]-span) > 1e-5:
        raise ValueError("Protection reference must retain both exact endpoints")
    return {"schema": SCHEMA, "reference": out, "windows": normalized, "seam_ticks": float(seam)}


def weights(data, bone, ticks):
    """Zero on protected endpoints; blend only inside each independently editable window."""
    result = np.zeros(len(ticks))
    for a, b in data["windows"][bone]:
        active = (ticks > a) & (ticks < b)
        seam = min(data["seam_ticks"], (b-a)/2)
        x = np.ones(len(ticks)) if seam == 0 else np.clip(np.minimum(ticks-a, b-ticks)/seam, 0, 1)
        x = x*x*x*(10-15*x+6*x*x)
        result[active] = x[active]
    return result


def sample_reference(data, ticks):
    values = sample_frames(data["reference"], ticks)
    return [{"bones": {bone: {key: value[i].tolist() for key, value in channels.items()}
                        for bone, channels in values.items()}} for i in range(len(ticks))]


def sample_frames(frames, ticks):
    from scipy.spatial.transform import Slerp
    times = np.asarray([f["tick"] for f in frames])
    ticks = np.clip(ticks, times[0], times[-1])
    result = {}
    for bone in BONES:
        quats = np.asarray([f["bones"][bone]["q"] for f in frames])
        translations = np.asarray([f["bones"][bone]["t"] for f in frames])
        result[bone] = {"q": Slerp(times, Rotation.from_quat(quats))(ticks).as_quat(),
                        "t": np.stack([np.interp(ticks, times, translations[:, k]) for k in range(3)], axis=-1)}
    return result


def source_motion(data, ticks):
    return _fit(json.dumps(data["reference"], sort_keys=True, separators=(",", ":")), tuple(map(float, ticks)))


@lru_cache(maxsize=2)
def _fit(reference, ticks):
    data = {"reference": json.loads(reference)}
    frames = sample_reference(data, ticks)
    # Non-root translations cannot be represented by SOMA; preserve them in the
    # target snapshot, and do not pretend that inference can enforce those offsets.
    for f in frames:
        for b in BONES-{"Move_X"}:
            f["bones"][b]["t"] = [0., 0., 0.]
    return reconstruct_frames({"frames": frames, "snapshot_sha256": "0"*64})[0]


def joint_weights(data, ticks, skeleton):
    result = np.ones((len(ticks), skeleton.nbjoints))
    for bone, names in GROUPS.items():
        editable = weights(data, bone, ticks)
        owned = set(names)
        # Hand/finger helpers belong to the forearm channel, never to its parents.
        if bone.endswith("elbow"):
            prefix = "LeftHand" if bone.startswith("left") else "RightHand"
            owned.update(n for n in skeleton.bone_order_names if n.startswith(prefix))
        for name in owned:
            j = skeleton.bone_index.get(name)
            if j is not None:
                result[:, j] = np.minimum(result[:, j], editable)
    return result


def restore_npz(single, data, duration):
    """Merge LOCAL rotations, then FK once; never splice inconsistent global arrays."""
    if data is None:
        return
    import torch
    from kimodo.skeleton import SOMASkeleton77
    skeleton = SOMASkeleton77()
    ticks = np.linspace(0, duration*20, len(single["root_positions"]))
    source = source_motion(data, ticks)
    blend = joint_weights(data, ticks, skeleton)
    a = Rotation.from_matrix(source["local_rot_mats"].reshape(-1, 3, 3))
    b = Rotation.from_matrix(single["local_rot_mats"].reshape(-1, 3, 3))
    single["local_rot_mats"] = (a * Rotation.from_rotvec((a.inv()*b).as_rotvec()*blend.reshape(-1, 1))).as_matrix().reshape(-1, 77, 3, 3).astype(np.float32)
    root_blend = weights(data, "Move_X", ticks)[:, None]
    single["root_positions"] = ((1-root_blend)*source["root_positions"] + root_blend*single["root_positions"]).astype(np.float32)
    rotations, positions, _ = skeleton.fk(torch.as_tensor(single["local_rot_mats"], dtype=torch.float32),
                                         torch.as_tensor(single["root_positions"], dtype=torch.float32))
    single["global_rot_mats"] = rotations.numpy()
    single["posed_joints"] = positions.numpy()
    from kimodo.constraints import compute_global_heading
    single["global_root_heading"] = compute_global_heading(positions, skeleton).numpy()
    single.pop("smooth_root_pos", None)
    # No contact labels exist in a BBS pose snapshot. Recompute per-foot labels
    # from merged FK; never copy a whole frame's labels from either old motion.
    from kimodo.motion_rep.feet import foot_detect_from_pos_and_vel
    velocity = torch.diff(positions, dim=0)*(len(ticks)-1)/duration
    velocity = torch.cat((velocity, velocity[-1:]), dim=0)
    single["foot_contacts"] = foot_detect_from_pos_and_vel(positions, velocity, skeleton, .15, .10).numpy()


def restore_clip(clip, data):
    if data is None:
        return clip
    original = clip["frames"]
    # The BBS reader stores float ticks. Prefer exact mask boundaries when
    # the model grid and an authored time round to the same BBS tick.
    by_tick = {np.float32(f["tick"]): f["tick"] for f in data["reference"]}
    by_tick.update((np.float32(f["tick"]), f["tick"]) for f in original)
    for ranges in data["windows"].values():
        for start, end in ranges:
            by_tick[np.float32(start)] = start
            by_tick[np.float32(end)] = end
    times = np.asarray(sorted(by_tick.values()), dtype=float)
    generated, source = sample_frames(original, times), sample_frames(data["reference"], times)
    merged = {}
    for bone in BONES:
        weight = weights(data, bone, times)[:, None]
        a, b = source[bone], generated[bone]
        qa, qb = Rotation.from_quat(a["q"]), Rotation.from_quat(b["q"])
        merged[bone] = {"q": (qa * Rotation.from_rotvec((qa.inv()*qb).as_rotvec()*weight)).as_quat(),
                        "t": (1-weight)*a["t"]+weight*b["t"]}
    from star_bridge import sample_soma
    output = [{"tick": float(t), "bones": {bone: {key: array[i].tolist() for key, array in channels.items()}
                                          for bone, channels in merged.items()}} for i, t in enumerate(times)]
    optional = sample_soma(original, times, output)
    for frame, soma in zip(output, optional):
        if soma:
            frame["soma"] = soma
    clip["frames"] = output
    clip["local_protection"] = {"schema": SCHEMA, "exact_target_curves": "retained-by-bbs", "windows": data["windows"],
                                "contact_policy": "recomputed-per-foot-from-merged-fk"}
    return clip

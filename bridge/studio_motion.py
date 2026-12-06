"""Browser animation transport. No torch, model loading or per-frame server work."""
from __future__ import annotations

import json
import struct
from functools import lru_cache
from pathlib import Path

import numpy as np
from scipy.spatial.transform import Rotation

from editor_project import MOTION_KEYS, validate_motion
from rotation_retarget import REFERENCE


@lru_cache(maxsize=1)
def skeleton():
    reference = json.loads(REFERENCE.read_text(encoding="utf-8"))
    names = reference["names"]
    return dict(names=names, parents=[names.index(p) if p is not None else -1 for p in reference["parents"]],
                neutral=reference["neutral_joints"], coordinates="soma-raw-y-up-metres")


def load_motion(path):
    with np.load(path, allow_pickle=False) as source:
        motion = {k: np.asarray(source[k]).copy() for k in MOTION_KEYS if k in source}
        fps = float(source["mocap_frame_rate"]) if "mocap_frame_rate" in source else 30.0
    validate_motion(motion)
    if not np.isfinite(fps) or not 1 <= fps <= 240:
        raise ValueError("动作帧率必须在 1～240 FPS 之间")
    return motion, fps


def motion_packet(motion, fps, **metadata):
    """Little endian header length + padded UTF-8 JSON + float32 [T,77,xyz+xyzw]."""
    positions = np.asarray(motion["posed_joints"])
    frames = len(positions)
    quaternions = Rotation.from_matrix(np.asarray(motion["global_rot_mats"]).reshape(-1, 3, 3)).as_quat()
    samples = np.concatenate([positions, quaternions.reshape(frames, 77, 4)], axis=-1).astype("<f4")
    header = dict(schema="kimodo-studio-motion/1", frames=frames, fps=fps, joints=77,
                  duration=(frames - 1) / fps, stride=7, skeleton=skeleton(), **metadata)
    if "foot_contacts" in motion:
        header["contacts"] = np.asarray(motion["foot_contacts"]).tolist()
    encoded = json.dumps(header, ensure_ascii=False, allow_nan=False).encode("utf-8")
    encoded += b" " * (-len(encoded) % 4)
    return struct.pack("<I", len(encoded)) + encoded + samples.tobytes()


def rest_packet():
    joints = np.asarray(skeleton()["neutral"], dtype=np.float32)
    joints[:, 1] -= joints[:, 1].min()
    return motion_packet({"posed_joints": joints[None], "global_rot_mats": np.tile(np.eye(3), (1, 77, 1, 1))},
                         30, name="Kimodo 参考骨架")


@lru_cache(maxsize=1)
def skin_data(kimodo_root):
    source = Path(kimodo_root) / "kimodo/assets/skeletons/somaskel77/skin_standard.npz"
    with np.load(source, allow_pickle=False) as asset:
        if list(asset["rig_joint_names"]) != skeleton()["names"]:
            raise ValueError("参考网格与骨架顺序不一致")
        return {k: asset[k].tolist() for k in ("bind_vertices", "faces", "bind_rig_transform", "lbs_indices", "lbs_weights")}

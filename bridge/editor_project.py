"""Versioned, atomic editor projects and exact preservation of frame ranges."""
from __future__ import annotations
import hashlib
import io
import json
import os
from pathlib import Path
import tempfile
import zipfile
import numpy as np

SCHEMA = "bbs-kimodo-project/1"
LIMIT = 256 * 1024 * 1024
MOTION_KEYS = {"posed_joints", "global_rot_mats", "local_rot_mats", "root_positions", "foot_contacts", "smooth_root_pos", "global_root_heading"}


def masked_motion_digest(motion, mask):
    """Return a stable digest for the selected frames of an unbatched motion.

    Freeze references are deliberately compared by frame, rather than by the complete
    action.  Edits outside a frozen range therefore do not invalidate the freeze, while
    changing a protected pose is reported before a new diffusion request is started.
    The dtype and shape are included so a lossy conversion cannot accidentally compare
    equal to the original snapshot.
    """
    validate_motion(motion)
    selected = np.asarray(mask, dtype=bool)
    frames = len(np.asarray(motion["posed_joints"]))
    if selected.shape != (frames,):
        raise ValueError("冻结指纹帧选择维度无效")
    digest = hashlib.sha256()
    digest.update(b"bbs-kimodo-freeze/1\0")
    digest.update(np.asarray(selected, dtype=np.uint8).tobytes())
    for key in sorted(motion):
        value = np.asarray(motion[key])
        picked = np.ascontiguousarray(value[selected])
        digest.update(key.encode("utf-8") + b"\0")
        digest.update(str(value.dtype).encode("ascii") + b"\0")
        digest.update(repr(tuple(picked.shape)).encode("ascii") + b"\0")
        digest.update(picked.tobytes())
    return digest.hexdigest()


def validate_motion(motion, *, batched=False):
    if not isinstance(motion, dict) or not {"posed_joints", "global_rot_mats", "local_rot_mats", "root_positions"} <= motion.keys() or motion.keys() - MOTION_KEYS:
        raise ValueError("工程动作字段不完整")
    positions = np.asarray(motion["posed_joints"])
    prefix = positions.shape[:-2]
    if len(prefix) != (2 if batched else 1) or not 2 <= prefix[-1] <= 1800 or (batched and not 1 <= prefix[0] <= 10):
        raise ValueError("工程动作需要 2～1800 帧、最多 10 个候选")
    shapes = {"posed_joints": (*prefix, 77, 3), "global_rot_mats": (*prefix, 77, 3, 3),
              "local_rot_mats": (*prefix, 77, 3, 3), "root_positions": (*prefix, 3),
              "smooth_root_pos": (*prefix,3), "global_root_heading": (*prefix,2)}
    for key, value in motion.items():
        a = np.asarray(value)
        if a.dtype.kind not in ("fiub" if key=="foot_contacts" else "fiu") or not np.isfinite(a).all():
            raise ValueError("工程动作包含无效数值")
        if key == "foot_contacts":
            if a.shape[:-1] != prefix or a.shape[-1] not in (4, 6):
                raise ValueError("工程接触标签维度不符")
        elif a.shape != shapes[key]:
            raise ValueError("工程动作维度不符：" + key)
    for key in ("global_rot_mats", "local_rot_mats"):
        a = np.asarray(motion[key])
        if not np.allclose(a @ np.swapaxes(a, -1, -2), np.eye(3), atol=.002, rtol=0) or not np.allclose(np.linalg.det(a), 1, atol=.002, rtol=0):
            raise ValueError("工程旋转矩阵无效")
    return motion


def range_mask(ranges, frames):
    mask = np.zeros(frames, dtype=bool)
    if not isinstance(ranges, list) or len(ranges) > 1800:
        raise ValueError("冻结区间格式错误")
    for pair in ranges:
        if not isinstance(pair, (list, tuple)) or len(pair) != 2 or any(type(v) is not int for v in pair) or not 0 <= pair[0] <= pair[1] < frames:
            raise ValueError("冻结区间必须使用有效整数帧，包含首末帧")
        mask[pair[0]:pair[1]+1] = True
    return mask


def preservation_mask(ranges, reference_frames, total_frames, region=None):
    old = range_mask(ranges, reference_frames)
    mask = np.zeros(total_frames, dtype=bool)
    if old[total_frames:].any():
        raise ValueError("新时间轴截断了冻结区间，请先解冻")
    mask[:min(reference_frames, total_frames)] = old[:total_frames]
    if region is not None:
        range_mask([region], total_frames)
        if total_frames != reference_frames:
            raise ValueError("局部重生成需保持现有总帧数；续接请使用冻结区间")
        mask[:region[0]] = True
        mask[region[1]+1:] = True
        if mask.all():
            raise ValueError("选定局部区间已全部冻结，请先解冻")
    return mask


def merge_preserved(output, reference, mask):
    """Copy exact values AFTER native diffusion/postprocess, including contact labels."""
    validate_motion(reference)
    result = {k: np.asarray(v).copy() for k, v in output.items()}
    validate_motion(result, batched=True)
    ids = np.flatnonzero(mask)
    if len(ids) and ids[-1] >= len(reference["posed_joints"]):
        raise ValueError("冻结区间超过参考动作")
    for key in list(result):
        if key in reference:
            result[key][:, ids] = reference[key][ids]
        elif key == "foot_contacts" and len(ids):
            # Do not invent contact labels for BBS-imported reference frames.
            result.pop("foot_contacts", None)
    return result


def seam_report(output, reference, mask, fps=30):
    """Measurements, not an uncalibrated quality score."""
    from scipy.spatial.transform import Rotation
    boundaries = np.flatnonzero(mask[1:] != mask[:-1]) + 1
    reports = []
    for candidate in range(len(output["posed_joints"])):
        rows = []
        for i in boundaries:
            pos = output["root_positions"][candidate]
            rots = output["global_rot_mats"][candidate]
            angle = Rotation.from_matrix(rots[i] @ np.swapaxes(rots[i-1], -1, -2)).magnitude()
            rows.append({"frame": int(i), "seconds": float(i/fps),
                "root_step_meters": float(np.linalg.norm(pos[i]-pos[i-1])),
                "max_joint_step_degrees": float(np.rad2deg(angle).max()),
                "root_acceleration_meters_per_second2": float(np.linalg.norm(pos[i]-2*pos[i-1]+pos[i-2])*fps**2) if i >= 2 else None})
        ids = np.flatnonzero(mask)
        reports.append({"candidate": candidate, "preserved_frames": len(ids), "exact_preservation":
            all(np.array_equal(output[k][candidate, ids], reference[k][ids]) for k in reference if k in output), "seams": rows})
    return {"schema": "bbs-kimodo-editor-seams/1", "space": "SOMA-model-meters", "fps": fps, "candidates": reports}


def save_project(path, state):
    path = Path(path).resolve()
    if path.suffix.lower() != ".kimodo":
        path = path.with_suffix(".kimodo")
    arrays = {}
    def encode(value):
        if isinstance(value, np.ndarray):
            name = "a" + str(len(arrays))
            if value.dtype.kind not in "fiub" or not np.isfinite(value).all():
                raise ValueError("工程含无效数组")
            arrays[name] = value
            return {"__array__": name}
        if isinstance(value, dict): return {str(k): encode(v) for k,v in value.items()}
        if isinstance(value, (list, tuple, set)): return [encode(v) for v in value]
        if isinstance(value, np.generic): return value.item()
        return value
    data = json.dumps({"schema": SCHEMA, "state": encode(state)}, ensure_ascii=False, allow_nan=False).encode("utf-8")
    buffer = io.BytesIO()
    np.savez(buffer, **arrays)
    packed = buffer.getvalue()
    if len(data)+len(packed) > LIMIT: raise ValueError("工程超过 256 MB")
    path.parent.mkdir(parents=True, exist_ok=True)
    handle, temporary = tempfile.mkstemp(prefix=path.name+".", dir=path.parent)
    try:
        with os.fdopen(handle, "wb") as f:
            with zipfile.ZipFile(f, "w", zipfile.ZIP_DEFLATED) as z:
                z.writestr("project.json", data)
                z.writestr("arrays.npz", packed)
                z.writestr("sha256.json", json.dumps({"project.json":hashlib.sha256(data).hexdigest(), "arrays.npz":hashlib.sha256(packed).hexdigest()}))
        os.replace(temporary, path)
    finally:
        if os.path.exists(temporary): os.unlink(temporary)
    return path


def load_project(path):
    with zipfile.ZipFile(path) as z:
        if sorted(z.namelist()) != ["arrays.npz", "project.json", "sha256.json"] or sum(v.file_size for v in z.infolist()) > LIMIT:
            raise ValueError("工程文件结构或大小无效")
        sums = json.loads(z.read("sha256.json"))
        files = {n:z.read(n) for n in ("project.json", "arrays.npz")}
        if any(hashlib.sha256(v).hexdigest()!=sums.get(n) for n,v in files.items()):
            raise ValueError("工程校验失败")
    doc = json.loads(files["project.json"])
    if doc.get("schema") != SCHEMA: raise ValueError("不支持的工程版本")
    with zipfile.ZipFile(io.BytesIO(files["arrays.npz"])) as z:
        if sum(v.file_size for v in z.infolist()) > LIMIT: raise ValueError("工程数组超过上限")
    with np.load(io.BytesIO(files["arrays.npz"]), allow_pickle=False) as arrays:
        def decode(v):
            if isinstance(v, dict):
                if set(v)=={"__array__"}: return arrays[v["__array__"]].copy()
                return {k:decode(x) for k,x in v.items()}
            if isinstance(v, list): return [decode(x) for x in v]
            return v
        state = decode(doc["state"])
    validate_motion(state["reference"])
    range_mask(state["frozen_ranges"], len(state["reference"]["posed_joints"]))
    if state.get("generated") is not None: validate_motion(state["generated"][0], batched=True)
    return state

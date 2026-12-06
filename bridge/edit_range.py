"""Fixed-duration, endpoint-inclusive BBS/project range contract (0.4)."""
import copy
import re
import numpy as np


def validate_source(source, frames, start):
    fields = {"film_id", "actor_id", "start_tick", "end_tick", "range_sha256"}
    if not isinstance(source, dict) or set(source) != fields:
        raise ValueError("区间来源字段不完整")
    for key in ("film_id", "actor_id"):
        if not isinstance(source[key], str) or not 1 <= len(source[key]) <= 512:
            raise ValueError("影片或演员标识无效")
    a, b = source["start_tick"], source["end_tick"]
    if any(type(v) is not int for v in (a, b)) or not 0 <= a < b <= 1000000 or not 10 <= b-a <= 200 or a != start:
        raise ValueError("0.4 区间必须使用整数 tick，长度 10～200 tick")
    if frames != int((b-a)*1.5+.5)+1 or not isinstance(source["range_sha256"], str) or not re.fullmatch(r"[0-9a-f]{64}", source["range_sha256"]):
        raise ValueError("来源时长、采样数或校验和不符")
    return copy.deepcopy(source)


def import_key_indices(binding, count):
    """Bound endpoints are protection keys; sparse interior keys remain editable."""
    indices = binding.get("keyframe_indices", []) if binding.get("import_mode") == "mapped-keyframes" else []
    return sorted(set(indices) | {0, count-1})


def overlay_state(state, imported, binding, begin):
    """Replace reference poses only; retain prompts and exterior constraints."""
    result = copy.deepcopy(state)
    count = len(imported["posed_joints"])
    end = begin+count-1
    reference = result["reference"]
    if type(begin) is not int or begin < 0 or end >= len(reference["posed_joints"]):
        raise ValueError("回传区间必须完整位于已有工程动作内；先生成足够长的工程")
    if any(a <= end and b >= begin for a,b in result["frozen_ranges"]):
        raise ValueError("回传区间与冻结区重叠，请先解冻")
    incoming = {k:np.asarray(v).copy() for k,v in imported.items()}
    offset = reference["root_positions"][begin]-incoming["root_positions"][0]
    incoming["root_positions"] += offset
    incoming["posed_joints"] += offset[None,None,:]
    # Keep exterior derived channels. Unknown contacts are -1, as in native Demo.
    for key in list(reference):
        if key not in incoming:
            if key == "foot_contacts":
                if reference[key].dtype.kind in "bu": reference[key] = reference[key].astype(np.float32)
                reference[key][begin:end+1] = -1
            elif key == "smooth_root_pos":
                reference[key][begin:end+1] = incoming["root_positions"]
            elif key == "global_root_heading":
                # Same hip-vector convention as native Kimodo, not root forward.
                import json
                from pathlib import Path
                names = json.loads((Path(__file__).parent / "profiles/soma77_fk_reference.json").read_text())["names"]
                hips = incoming["posed_joints"][:, names.index("RightLeg")] - incoming["posed_joints"][:, names.index("LeftLeg")]
                angle = np.arctan2(hips[:, 2], -hips[:, 0])
                reference[key][begin:end+1] = np.stack([np.cos(angle), np.sin(angle)], axis=-1)
        else:
            reference[key][begin:end+1] = incoming[key]
    entries = []
    for entry in result["entries"]:
        a,b=entry["start"],entry["end"]
        if b < begin or a > end:
            entries.append(entry)
            continue
        for left,right in ((a,min(b,begin-1)),(max(a,end+1),b)):
            if left <= right:
                part=copy.deepcopy(entry)
                part.update(start=left,end=right,poses=entry["poses"][left-a:right-a+1])
                entries.append(part)
    # Preserve BBS endpoints in the generator, leave the interior editable.
    for relative in import_key_indices(binding, count):
        index = begin + relative
        boundary = relative in (0, count-1)
        entries.append({"kind":"keyframes","name":"Full-Body","start":index,"end":index,
            "joint_names":None,"poses":[{"joints_pos":reference["posed_joints"][index].copy(),
            "joints_rot":reference["global_rot_mats"][index].copy()}],"locked":boundary,"opacity":1.})
        if binding.get("import_mode") == "mapped-keyframes":
            entries.append({"kind":"keyframes","name":"2D Root","start":index,"end":index,
                "joint_names":None,"poses":[reference["root_positions"][index].copy()],"locked":boundary,"opacity":1.})
    binding = copy.deepcopy(binding)
    binding["project_root_offset_meters"] = offset.tolist()
    binding["project_range"] = [begin,end]
    binding["project_id"] = result["project_id"]
    binding["edit_revision"] = result.get("edit_revision",0)+1
    result.update(entries=entries,generated=None,candidate=None,candidate_history=[],bbs_import=binding,
        edit_revision=binding["edit_revision"],region=[True,begin,end],preserve_rotations=True)
    result["source_bindings"] = [b for b in result.get("source_bindings",[])
        if b["project_range"][1]<begin or b["project_range"][0]>end]+[binding]
    return result


def crop_export(motion, binding):
    a,b = binding["project_range"]
    count = b-a+1
    validate_source(binding["source"],count,binding["start_tick"])
    if type(a) is not int or type(b) is not int or not 0<=a<b<len(motion["posed_joints"]):
        raise ValueError("工程区间或时长已改变，请重新回传绑定")
    result = {k:np.asarray(v)[a:b+1].copy() for k,v in motion.items()}
    offset = np.asarray(binding.get("project_root_offset_meters", [0,0,0]), dtype=float)
    if offset.shape != (3,) or not np.isfinite(offset).all(): raise ValueError("工程根位移无效")
    for key in ("root_positions", "posed_joints", "smooth_root_pos"):
        if key in result: result[key] -= offset
    return result


def validate_project_bindings(state):
    """Reject stale or malformed persisted bindings before restoring UI state."""
    bindings = state.get("source_bindings", [])
    if not isinstance(bindings, list):
        raise ValueError("工程来源绑定无效")
    if not bindings:
        if isinstance(state.get("bbs_import"), dict) and "source" in state["bbs_import"]:
            raise ValueError("工程缺少当前来源绑定")
        return
    project_id = state.get("project_id")
    revision = state.get("edit_revision")
    if not isinstance(project_id, str) or not re.fullmatch(r"[0-9a-f]{32}", project_id) or type(revision) is not int or revision < 1:
        raise ValueError("工程标识或编辑版本无效")
    ids, ranges = set(), []
    for binding in bindings:
        if not isinstance(binding, dict): raise ValueError("工程来源绑定无效")
        identity = binding.get("id")
        if not isinstance(identity, str) or not re.fullmatch(r"[0-9a-f]{32}", identity) or identity in ids:
            raise ValueError("工程来源 ID 无效或重复")
        ids.add(identity)
        pair = binding.get("project_range")
        if not isinstance(pair, list) or len(pair) != 2 or any(type(v) is not int for v in pair):
            raise ValueError("工程来源区间无效")
        a, b = pair
        if not 0 <= a < b < len(state["reference"]["posed_joints"]) or any(x <= b and y >= a for x,y in ranges):
            raise ValueError("工程来源区间越界或重叠")
        ranges.append(pair)
        validate_source(binding.get("source"), b-a+1, binding.get("start_tick"))
        if binding.get("project_id") != project_id or type(binding.get("edit_revision")) is not int or not 1 <= binding["edit_revision"] <= revision:
            raise ValueError("来源与工程编辑版本不符")
        endpoints = binding.get("endpoint_frames")
        if not isinstance(endpoints, list) or len(endpoints) != 2:
            raise ValueError("工程缺少来源首末姿势")
        from continuation import validate_continuation
        validate_continuation({"schema":"bbs-kimodo-continuation/1","rig":"star-3.6-welded-thick",
            "snapshot_sha256":binding["source"]["range_sha256"],"join_tick":1000,
            "frames":[endpoints[0]]*5+[endpoints[1]]*5})
    active = state.get("bbs_import")
    if active is not None and not any(active == b for b in bindings):
        raise ValueError("当前写回来源不属于工程")

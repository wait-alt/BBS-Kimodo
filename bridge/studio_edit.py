"""Canonical SOMA editing, independent of the twelve-channel Star adapter.

Time values are seconds on the exported endpoint grid. Freezes preserve local
rotations (children follow their parent), never add global end-effector locks.
"""
from __future__ import annotations

import numpy as np
from scipy.spatial.transform import Rotation, Slerp

from studio_motion import skeleton, load_motion
from timing import model_frames

SCHEMA = "kimodo-studio-edit/1"
GROUPS = ("all", "root", "torso", "head", "leftArm", "rightArm", "leftLeg", "rightLeg")


def finite(value, shape, label):
    array = np.asarray(value, dtype=float)
    if array.shape != shape or not np.isfinite(array).all():
        raise ValueError(f"{label} 数据无效")
    return array


def validate_edit(value, duration):
    if value is None:
        return None
    if not isinstance(value, dict) or value.get("schema") != SCHEMA:
        raise ValueError("不支持的姿势编辑版本")
    result = dict(schema=SCHEMA, poses=[], roots=[], effectors=[], frozen=[], selection=None,
                  onlySelected=bool(value.get("onlySelected", False)), denseRoot=bool(value.get("denseRoot",False)),blendFrames=value.get("blendFrames", 5))
    if type(result["blendFrames"]) is not int or not 0 <= result["blendFrames"] <= 30:
        raise ValueError("接缝过渡需要 0～30 帧")
    frames = model_frames(duration)
    def time(t):
        if type(t) not in (int, float) or not np.isfinite(t) or not 0 <= t <= duration + 1e-7:
            raise ValueError("约束或选区超出动作时长；请先调整关键帧和时长")
        return float(min(t, duration))
    for name in ("poses", "roots", "effectors"):
        entries = value.get(name, [])
        if not isinstance(entries, list) or len(entries) > 512:
            raise ValueError("每条约束轨最多 512 个关键帧")
        seen = set()
        for item in entries:
            row = dict(time=time(item["time"]))
            slot = int(np.floor(row["time"] / duration * (frames - 1) + .5))
            if name == "effectors":
                row["joint"] = item["joint"]
                if row["joint"] not in ("LeftHand", "RightHand", "LeftFoot", "RightFoot"):
                    raise ValueError("末端约束支持左右手脚")
            key = (slot, row.get("joint"))
            if key in seen:
                raise ValueError("同一采样帧存在重复约束；请移动或删除重叠标记")
            seen.add(key)
            row["position"] = finite(item["position"], (3,), "位置").tolist()
            if name == "poses":
                q = finite(item["rotations"], (77, 4), "全身局部旋转")
                norms = np.linalg.norm(q, axis=-1)
                if (norms < .5).any() or (norms > 1.5).any():
                    raise ValueError("旋转四元数无效")
                row["rotations"] = (q / norms[:, None]).tolist()
            result[name].append(row)
        result[name].sort(key=lambda r: r["time"])
    frozen = value.get("frozen", [])
    if not isinstance(frozen, list) or len(frozen) > 256:
        raise ValueError("冻结区间过多")
    for item in frozen:
        a, b = time(item["start"]), time(item["end"])
        if a > b or item.get("group") not in GROUPS:
            raise ValueError("冻结区间或肢体无效")
        result["frozen"].append(dict(start=a, end=b, group=item["group"]))
    if value.get("selection") is not None:
        a, b = [time(t) for t in value["selection"]]
        if a >= b:
            raise ValueError("选区结束必须晚于开始")
        result["selection"] = [a, b]
    if result["onlySelected"] and result["selection"] is None:
        raise ValueError("请先设置重生成选区")
    return result


def group_indices(group):
    names = skeleton()["names"]
    if group == "all":
        return list(range(77))
    if group == "root":
        return [0]
    if group == "torso":
        return [i for i, n in enumerate(names) if n.startswith("Spine") or n == "Chest"]
    if group == "head":
        return [i for i, n in enumerate(names) if any(s in n for s in ("Neck", "Head", "Eye", "Jaw"))]
    side = "Left" if group.startswith("left") else "Right"
    leg = [i for i, n in enumerate(names) if n.startswith(side) and any(s in n for s in ("UpLeg", "Leg", "Shin", "Foot", "Toe"))]
    return leg if group.endswith("Leg") else [i for i, n in enumerate(names) if n.startswith(side) and i not in leg and "Eye" not in n]


def protection(edit, times):
    mask = np.zeros((len(times), 77), dtype=bool)
    if edit["onlySelected"]:
        a, b = edit["selection"]
        mask[(times < a - 1e-7) | (times > b + 1e-7)] = True
    for span in edit["frozen"]:
        rows = np.flatnonzero((times >= span["start"] - 1e-7) & (times <= span["end"] + 1e-7))
        mask[np.ix_(rows, group_indices(span["group"]))] = True
    return mask


def fk(local, roots):
    parents = skeleton()["parents"]
    neutral = np.asarray(skeleton()["neutral"])
    global_rot = np.empty_like(local)
    positions = np.empty((len(local), 77, 3), dtype=local.dtype)
    for i, p in enumerate(parents):
        if p < 0:
            global_rot[:, i] = local[:, i]
            positions[:, i] = roots
        else:
            global_rot[:, i] = global_rot[:, p] @ local[:, i]
            positions[:, i] = positions[:, p] + np.einsum("tij,j->ti", global_rot[:, p], neutral[i] - neutral[p])
    return global_rot, positions


def resample(source, fps, times):
    source_times = np.arange(len(source["root_positions"])) / fps
    if times[-1] > source_times[-1] + 1e-4:
        raise ValueError("冻结或选区生成不能超出原动作时长；请保持原时长或先解除冻结")
    local = np.stack([Slerp(source_times, Rotation.from_matrix(source["local_rot_mats"][:, i]))(times).as_matrix() for i in range(77)], axis=1)
    roots = np.stack([np.interp(times, source_times, source["root_positions"][:, i]) for i in range(3)], axis=-1)
    rot, positions = fk(local, roots)
    result = dict(local_rot_mats=local, root_positions=roots, global_rot_mats=rot, posed_joints=positions)
    if "foot_contacts" in source:
        nearest = np.minimum(len(source_times)-1, np.maximum(0, np.floor(times*fps+.5).astype(int)))
        result["foot_contacts"] = source["foot_contacts"][nearest].copy()
    # On an unchanged grid preserve exact stored samples, including full-frame channels.
    if len(times) == len(source_times) and np.allclose(times, source_times, atol=1e-7):
        result = {k: np.asarray(v).copy() for k, v in source.items()}
    return result


def sample_source(path, times):
    return resample(*load_motion(path), times)


def import_constraints(motion, fps, indices=None, mode="mapped"):
    """Use the source motion, not a neutral pose, to establish editable constraints.

    The source and original indices remain in import metadata. Conditions are
    sampled on the same endpoint grid used by Studio inference.
    """
    if mode not in ("mapped", "full", "endpoints"):
        raise ValueError("请选择映射关键帧、完整区间或首尾姿势导入")
    source_frames = len(motion["root_positions"])
    duration = (source_frames - 1) / fps
    count = model_frames(duration)
    if mode == "full":
        slots = list(range(count))
    else:
        source_keys = indices if mode == "mapped" and indices is not None else []
        slots = sorted({0, count - 1} | {
            int(np.floor(i / (source_frames - 1) * (count - 1) + .5)) for i in source_keys
        })
    times = np.asarray(slots, dtype=float) * duration / (count - 1)
    sampled = resample(motion, fps, times)
    rotations = Rotation.from_matrix(sampled["local_rot_mats"].reshape(-1, 3, 3)).as_quat().reshape(len(slots), 77, 4)
    value = dict(schema=SCHEMA, poses=[dict(time=float(t), position=p.tolist(), rotations=q.tolist())
                 for t, p, q in zip(times, sampled["root_positions"], rotations)],
                 roots=[dict(time=float(t), position=p.tolist()) for t, p in zip(times, sampled["root_positions"])])
    return validate_edit(value, duration)


def expanded_root_keys(edit, duration, count):
    keys = edit["roots"]
    if not edit.get("denseRoot") or len(keys) < 2:
        return keys
    slots = [int(np.floor(k["time"] / duration * (count - 1) + .5)) for k in keys]
    return [dict(time=i * duration / (count - 1), position=[
        float(np.interp(i, slots, [k["position"][c] for k in keys])) for c in range(3)
    ]) for i in range(slots[0], slots[-1] + 1)]


def apply_pose_keys(motion, edit, duration):
    result = {k: np.asarray(v).copy() for k, v in motion.items()}
    count = len(result["root_positions"])
    touched = set()
    for pose in edit["poses"]:
        i = int(np.floor(pose["time"] / duration * (count - 1) + .5))
        result["root_positions"][i] = pose["position"]
        result["local_rot_mats"][i] = Rotation.from_quat(pose["rotations"]).as_matrix()
        touched.add(i)
    root_keys = expanded_root_keys(edit, duration, count)
    for root in root_keys:
        i = int(np.floor(root["time"] / duration * (count - 1) + .5))
        result["root_positions"][i, [0, 2]] = np.asarray(root["position"])[[0, 2]]
        touched.add(i)
    if touched:
        rows = sorted(touched)
        rot, pos = fk(result["local_rot_mats"][rows], result["root_positions"][rows])
        result["global_rot_mats"][rows] = rot
        result["posed_joints"][rows] = pos
        result.pop("smooth_root_pos", None)
        result.pop("global_root_heading", None)
    return result


def merge_preserved(generated, source, edit, duration):
    count = len(generated["root_positions"])
    times = np.linspace(0, duration, count)
    mask = protection(edit, times)
    if not mask.any():
        return generated
    weight = (~mask).astype(float)
    blend = edit["blendFrames"]
    if blend:
        # Distances to the closest frozen sample, entirely inside editable regions.
        for j in range(77):
            frozen = np.flatnonzero(mask[:, j])
            if not len(frozen):
                continue
            distance = np.min(np.abs(np.arange(count)[:, None] - frozen[None, :]), axis=1)
            t = np.minimum(1., distance / (blend + 1))
            weight[:, j] *= t * t * (3 - 2 * t)
    a = Rotation.from_matrix(source["local_rot_mats"].reshape(-1, 3, 3))
    b = Rotation.from_matrix(generated["local_rot_mats"].reshape(-1, 3, 3))
    local = (a * Rotation.from_rotvec((a.inv() * b).as_rotvec() * weight.reshape(-1, 1))).as_matrix().reshape(count, 77, 3, 3)
    local[mask] = source["local_rot_mats"][mask]
    roots = source["root_positions"] * (1 - weight[:, :1]) + generated["root_positions"] * weight[:, :1]
    rot, pos = fk(local, roots)
    generated.update(local_rot_mats=local, root_positions=roots, global_rot_mats=rot, posed_joints=pos)
    generated.pop("smooth_root_pos", None)
    generated.pop("global_root_heading", None)
    # Contacts are recomputed by the worker from the final merged pose.
    whole = mask.all(axis=1)
    for key in ("local_rot_mats", "root_positions", "global_rot_mats", "posed_joints", "foot_contacts"):
        if key in generated and key in source and generated[key].shape == source[key].shape:
            generated[key][whole] = source[key][whole]
    return generated


def model_arguments(edit, duration, generator, device, source=None):
    import torch
    from kimodo.constraints import Root2DConstraintSet, EndEffectorConstraintSet
    from kimodo.demo.generation import EditedFullBodyConstraintSet
    from kimodo.motion_rep.feature_utils import compute_heading_angle
    class PositionConstraint(EndEffectorConstraintSet):
        def __init__(self, *args, **kwargs):
            super().__init__(*args, **kwargs)
            self.pos_indices = torch.tensor([self.skeleton.bone_index[n] for n in self.joint_names], device=device)
            self.rot_indices = torch.empty(0, dtype=torch.long, device=device)

        def crop_move(self, start, end):
            keep = (self.frame_indices >= start) & (self.frame_indices < end)
            return type(self)(self.skeleton, self.frame_indices[keep] - start,
                self.global_joints_positions[keep], self.global_joints_rots[keep],
                self.smooth_root_2d[keep], joint_names=self.joint_names)
    count = model_frames(duration)
    mask = protection(edit, np.linspace(0, duration, count))
    def frame(t):
        return int(np.floor(t / duration * (count - 1) + .5))
    poses = {frame(p["time"]): p for p in edit["poses"] if not mask[frame(p["time"])].all()}
    root_keys = expanded_root_keys(edit, duration, count)
    for root in root_keys:
        i=frame(root["time"])
        if i in poses and not mask[i,0]:
            position=list(poses[i]["position"])
            position[0],position[2]=root["position"][0],root["position"][2]
            poses[i]={**poses[i],"position":position}
    if source is not None:
        # Explicit edit boundaries provide context. Unconstrained generation adds none.
        full = mask.all(axis=1)
        edges = set(np.flatnonzero(full[1:] != full[:-1]).tolist())
        for i in sorted(edges):
            i = i if full[i] else i + 1
            poses.setdefault(i, dict(position=source["root_positions"][i], rotations=Rotation.from_matrix(source["local_rot_mats"][i]).as_quat()))
    constraints = []
    heading = None
    if poses:
        indices = sorted(poses)
        local = torch.as_tensor(np.stack([Rotation.from_quat(poses[i]["rotations"]).as_matrix() for i in indices]), dtype=torch.float32, device=device)
        if source is not None:
            preserved=torch.as_tensor(np.stack([source["local_rot_mats"][i] for i in indices]),dtype=torch.float32,device=device)
            local=torch.where(torch.as_tensor(mask[indices],device=device)[...,None,None],preserved,local)
        if generator.skeleton.nbjoints == 30:
            local = generator.skeleton.from_SOMASkeleton77(local)
        roots = torch.as_tensor(np.asarray([poses[i]["position"] for i in indices]), dtype=torch.float32, device=device)
        if source is not None:
            roots=torch.where(torch.as_tensor(mask[indices,0],device=device)[:,None],torch.as_tensor(source["root_positions"][indices],dtype=torch.float32,device=device),roots)
        rot, pos, _ = generator.skeleton.fk(local, roots)
        constraints.append(EditedFullBodyConstraintSet(generator.skeleton, torch.tensor(indices, device=device), pos, rot))
        if indices[0] == 0:
            heading = compute_heading_angle(pos[:1].unsqueeze(0), generator.skeleton)[:, 0]
    roots = [p for p in root_keys if not mask[frame(p["time"]), 0] and frame(p["time"]) not in poses]
    if roots:
        constraints.append(Root2DConstraintSet(generator.skeleton, torch.tensor([frame(p["time"]) for p in roots], device=device), torch.tensor([[p["position"][0], p["position"][2]] for p in roots], device=device)))
    for item in edit["effectors"]:
        i = frame(item["time"])
        j = skeleton()["names"].index(item["joint"])
        if i in poses or mask[i, j]:
            continue
        names = generator.skeleton.bone_order_names
        positions = torch.zeros((1, len(names), 3), device=device)
        rotations = torch.eye(3, device=device).repeat(1, len(names), 1, 1)
        positions[0, names.index(item["joint"])] = torch.tensor(item["position"], device=device)
        constraints.append(PositionConstraint(generator.skeleton, torch.tensor([i], device=device), positions, rotations, None, joint_names=[item["joint"]]))
    result = {"constraint_lst": constraints}
    if heading is not None:
        result["first_heading_angle"] = heading
    return result


def prepare(edit, duration, source_path):
    edit = validate_edit(edit, duration)
    mask = protection(edit, np.linspace(0, duration, model_frames(duration)))
    source = None
    if mask.any():
        if not source_path:
            raise ValueError("冻结或选区生成需要已有动作")
        source = sample_source(source_path, np.linspace(0, duration, model_frames(duration)))
        original, fps = load_motion(source_path)
        if abs((len(original["root_positions"])-1)/fps-duration)>1e-4:
            raise ValueError("冻结与选区生成需保持原动作的总时长")
        if mask.all():
            raise ValueError("整个动作已冻结，没有可生成的肢体或区间；请先解冻部分内容")
    return edit, source


def finish(single, edit, duration, source, generator, postprocess, root_margin, source_path=None):
    import torch
    from kimodo.skeleton import SOMASkeleton77
    rig = SOMASkeleton77()
    if postprocess:
        from kimodo.postprocess import post_process_motion
        adapter = type("Canonical", (), {"skeleton": rig})()
        arguments = model_arguments(edit, duration, adapter, "cpu", source)
        output = post_process_motion(torch.as_tensor(single["local_rot_mats"], dtype=torch.float32)[None],
            torch.as_tensor(single["root_positions"], dtype=torch.float32)[None],
            torch.as_tensor(single["foot_contacts"], dtype=torch.float32)[None], rig, arguments["constraint_lst"], root_margin=root_margin)
        single.update({k: v.detach().cpu().numpy()[0] for k, v in output.items()})
    if source is not None and source_path:
        original, fps = load_motion(source_path)
        times = np.arange(len(original["root_positions"]))/fps
        single = resample(single, (len(single["root_positions"])-1)/duration, times)
        source = original
    # Preserve authored rotations even for joints absent from the 30-joint model.
    single.update(apply_pose_keys(single, edit, duration))
    single.pop("smooth_root_pos", None)
    single.pop("global_root_heading", None)
    if source is not None:
        merge_preserved(single, source, edit, duration)
        # A user key takes precedence over seam blending on editable channels only.
        authored = apply_pose_keys(single, edit, duration)
        mask = protection(edit, np.linspace(0, duration, len(single["root_positions"])))
        authored["local_rot_mats"][mask] = single["local_rot_mats"][mask]
        authored["root_positions"][mask[:, 0]] = single["root_positions"][mask[:, 0]]
        authored["global_rot_mats"], authored["posed_joints"] = fk(authored["local_rot_mats"], authored["root_positions"])
        whole=mask.all(axis=1)
        for k in ("local_rot_mats","root_positions","global_rot_mats","posed_joints"):
            authored[k][whole]=source[k][whole]
        single=authored
        pos = torch.as_tensor(single["posed_joints"], dtype=torch.float32)
        vel = torch.diff(pos, dim=0) * (len(pos)-1) / duration
        indices=rig.foot_joint_idx
        if source.get("foot_contacts", np.zeros((1,6))).shape[-1] == 4:
            indices=[indices[i] for i in (0,1,3,4)]
        velocity=torch.cat((vel,vel[-1:]))
        single["foot_contacts"] = ((torch.linalg.vector_norm(velocity[:,indices],dim=-1)<.15)&(pos[:,indices,1]<.10)).float().numpy()
        whole = protection(edit, np.linspace(0, duration, len(pos))).all(axis=1)
        if "foot_contacts" in source:
            single["foot_contacts"][whole] = source["foot_contacts"][whole]
    report=dict(poses=len(edit["poses"]), roots=len(edit["roots"]), effectors=len(edit["effectors"]),
                local_freeze=True, only_selected=edit["onlySelected"], postprocess=postprocess)
    return single, report

"""Conservative, optional foot-contact stabilization for native BBS generation.

The model supplies binary contact labels.  This module applies a bounded translation to the
root and posed joints while a labelled foot is planted; it never changes rotations, invents
labels, or touches protected/frozen frames.  Heel, toe-base and toe-end contacts are tracked
independently, so a toe-only contact does not get averaged with an unrelated ankle sample.
"""
from __future__ import annotations

import numpy as np


def lock_contacts(output, protected=None, *, strength=0.75, max_shift=0.08,
                  include_vertical=False, max_vertical_shift=0.04):
    if not isinstance(output, dict) or "posed_joints" not in output or "root_positions" not in output:
        raise ValueError("脚掌锁定需要 posed_joints 和 root_positions")
    positions = np.asarray(output["posed_joints"])
    roots = np.asarray(output["root_positions"])
    contacts = output.get("foot_contacts")
    if positions.ndim != 4 or positions.shape[-2:] != (77, 3) or roots.shape != positions.shape[:2] + (3,):
        raise ValueError("脚掌锁定动作维度无效")
    if contacts is None:
        return {key: np.asarray(value).copy() for key, value in output.items()}, {
            "enabled": True, "available": False, "reason": "生成结果没有 foot_contacts，未猜测接触", "frames": 0,
        }
    labels = np.asarray(contacts)
    if labels.ndim != 3 or labels.shape[:2] != positions.shape[:2] or labels.shape[2] not in (4, 6):
        raise ValueError("foot_contacts 必须是 (候选数, 帧数, 4/6)")
    if not np.isfinite(labels).all() or not np.isin(labels, [0, 1]).all():
        raise ValueError("foot_contacts 必须是 0/1 标签")
    if not np.isfinite(positions).all() or not np.isfinite(roots).all():
        raise ValueError("脚掌锁定输入包含非有限数值")
    if (not np.isfinite(strength) or not 0 <= strength <= 1 or not np.isfinite(max_shift)
            or max_shift <= 0 or not np.isfinite(max_vertical_shift)
            or max_vertical_shift <= 0):
        raise ValueError("脚掌锁定参数无效")
    total = positions.shape[1]
    if protected is None:
        protected_mask = np.zeros(total, dtype=bool)
    else:
        protected_mask = np.asarray(protected, dtype=bool)
        if protected_mask.shape != (total,):
            raise ValueError("脚掌锁定保护帧维度无效")
    # SOMA77 order is LeftFoot/LeftToeBase/LeftToeEnd/RightFoot/... .  The native
    # 4-channel output is [L heel, L toe, R heel, R toe]; the 6-channel output adds
    # a toe-end label for each side.
    if labels.shape[2] == 6:
        contact_channels = ((0, 1, 2), (3, 4, 5))
    else:
        contact_channels = ((0, 1), (2, 3))
    contact_joints = ((69, 70, 71), (74, 75, 76))
    axes = np.array([0, 1, 2] if include_vertical else [0, 2], dtype=int)
    result = {key: np.asarray(value).copy() for key, value in output.items()}
    corrected = 0
    max_requested = 0.0
    max_applied = 0.0
    support_points = 0
    segments = 0
    for candidate in range(positions.shape[0]):
        anchors = [[None] * len(contact_joints[side]) for side in range(2)]
        was_contact = [False, False]
        for frame in range(total):
            if protected_mask[frame]:
                # A frozen frame is an exact boundary.  Do not carry an anchor from
                # before it into the next editable segment.
                anchors = [[None] * len(contact_joints[side]) for side in range(2)]
                was_contact = [False, False]
                continue
            deltas = []
            for side in range(2):
                active = False
                for index, (channel, joint) in enumerate(zip(contact_channels[side], contact_joints[side])):
                    if bool(labels[candidate, frame, channel]):
                        active = True
                        point = result["posed_joints"][candidate, frame, joint, axes]
                        if anchors[side][index] is None:
                            anchors[side][index] = point.copy()
                        deltas.append(anchors[side][index] - point)
                        support_points += 1
                    else:
                        anchors[side][index] = None
                if active and not was_contact[side]:
                    segments += 1
                was_contact[side] = active
            if not deltas:
                continue
            delta = np.mean(np.asarray(deltas, dtype=float), axis=0) * float(strength)
            max_requested = max(max_requested, float(np.linalg.norm(delta)))
            if include_vertical:
                delta[1] = np.clip(delta[1], -float(max_vertical_shift), float(max_vertical_shift))
                horizontal = float(np.linalg.norm(delta[[0, 2]]))
                if horizontal > max_shift:
                    delta[[0, 2]] *= max_shift / horizontal
            else:
                length = float(np.linalg.norm(delta))
                if length > max_shift:
                    delta *= max_shift / length
            max_applied = max(max_applied, float(np.linalg.norm(delta)))
            result["root_positions"][candidate, frame, axes] += delta
            result["posed_joints"][candidate, frame, :, :][:, axes] += delta
            if "smooth_root_pos" in result:
                result["smooth_root_pos"][candidate, frame, axes] += delta
            corrected += 1
    return result, {"enabled": True, "available": True, "frames": int(corrected),
                    "max_requested_shift": float(max_requested),
                    "max_applied_shift": float(max_applied), "strength": float(strength),
                    "max_shift": float(max_shift), "max_vertical_shift": float(max_vertical_shift),
                    "include_vertical": bool(include_vertical),
                    "support_points": int(support_points), "contact_segments": int(segments),
                    "protected_frames": int(protected_mask.sum()),
                    "note": ("调整脚跟/脚趾锚点的水平根位移；未修改旋转、未执行 IK"
                             if not include_vertical else
                             "调整脚跟/脚趾锚点的有限三维根位移；未修改旋转、未执行 IK")}

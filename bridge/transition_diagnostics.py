"""Read-only continuation dynamics, in Star model space, with pipeline replay."""
from __future__ import annotations

import hashlib
import json
from pathlib import Path
import tempfile

import numpy as np
from scipy.spatial.transform import Rotation

from calibration import evaluate_frame, pivot_position
from contact_diagnostics import contact_labels, support_metrics
from continuation import BONES, DEFAULT_TRANSITION_SECONDS, convert_continuation, validate_continuation
from star_bridge import load_profile


def digest(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def peak(values, indices, join_tick):
    values, indices = np.asarray(values), np.asarray(indices)
    if not len(values):
        return None
    i = int(np.argmax(values))
    return {"value": float(values[i]), "new_frame_index": int(indices[i]),
            "film_tick": float(join_tick + (indices[i] + 1) * 20 / 30)}


def dynamics(frames, history, count, labels, join_tick):
    # Three history samples allow measuring acceleration at the frozen join.
    tail = history[-3:]
    stop = min(len(frames), max(2, count + 2))
    selected = tail + frames[:stop]
    indices = np.arange(-len(tail), stop)
    seconds = (indices + 1) / 30
    bind = load_profile()["bones"]
    matrices = [evaluate_frame(f["bones"], bind) for f in selected]
    root = np.asarray([pivot_position(m, bind, "Move_X") for m in matrices])
    velocity = np.diff(root, axis=0) * 30
    acceleration = np.diff(velocity, axis=0) * 30
    speed, accel = np.linalg.norm(velocity, axis=1), np.linalg.norm(acceleration, axis=1)
    edge_indices, center_indices = indices[1:], indices[1:-1]
    new_edges, join_centers = edge_indices >= 0, center_indices >= -1
    bones = {}
    angular_speeds, angular_accels = [], []
    for bone in sorted(BONES):
        rotations = Rotation.from_matrix(np.asarray([m[bone][:3, :3] for m in matrices]))
        # Spatial angular vectors share one model-space basis. Quaternion sign
        # changes do not change the shortest-arc SO(3) logarithm.
        omega = (rotations[1:] * rotations[:-1].inv()).as_rotvec() * (30 * 180 / np.pi)
        alpha = np.diff(omega, axis=0) * 30
        ws, ac = np.linalg.norm(omega, axis=1), np.linalg.norm(alpha, axis=1)
        bones[bone] = {"angular_velocity_vectors_degrees_per_second": omega.tolist(),
                       "angular_acceleration_vectors_degrees_per_second_squared": alpha.tolist(),
                       "angular_speed": ws.tolist(), "angular_acceleration": ac.tolist(),
                       "peak_new_angular_speed": peak(ws[new_edges], edge_indices[new_edges], join_tick),
                       "peak_join_and_new_angular_acceleration": peak(ac[join_centers], center_indices[join_centers], join_tick)}
        angular_speeds.append(ws)
        angular_accels.append(ac)
    max_speed, max_accel = np.max(angular_speeds, axis=0), np.max(angular_accels, axis=0)
    feet = {}
    for side, channel in (("left", 0), ("right", 3)):
        p = np.asarray([pivot_position(m, bind, side + "_leg_end") for m in matrices])
        fs = np.linalg.norm(np.diff(p[:, [0, 2]], axis=0), axis=1) * 30
        # History support is unknown: only new/new labelled edges contribute.
        mask = None if labels is None else labels[:stop, channel]
        local_seconds = np.arange(stop) / 30
        ticks = join_tick + (np.arange(stop) + 1) * 20 / 30
        window = min(count, stop)
        support = support_metrics(p[len(tail):len(tail)+window], local_seconds[:window], ticks[:window],
                                  None if mask is None else mask[:window], 0.) if window else None
        edges = np.zeros(stop - 1, dtype=bool) if mask is None else mask[:-1] & mask[1:]
        window_edges = edges[:max(0, window - 1)]
        new_fs = fs[len(tail):len(tail)+max(0, window-1)]
        feet[side] = {"positions": p.tolist(), "edge_horizontal_speed": fs.tolist(),
                      "peak_new_horizontal_speed": peak(fs[new_edges], edge_indices[new_edges], join_tick),
                      "new_ankle_contact_mask": None if mask is None else mask.tolist(),
                      "transition_ankle_support": support,
                      "transition_support_rms_speed": float(np.sqrt(np.mean(new_fs[window_edges] ** 2))) if window_edges.any() else None}
    return {"sample_new_frame_indices": indices.tolist(), "seconds_after_join": seconds.tolist(),
            "edge_end_new_frame_indices": edge_indices.tolist(),
            "acceleration_center_new_frame_indices": center_indices.tolist(),
            "root": {"positions": root.tolist(), "velocity_vectors_pixels_per_second": velocity.tolist(),
                     "acceleration_vectors_pixels_per_second_squared": acceleration.tolist(),
                     "speed": speed.tolist(), "acceleration": accel.tolist(),
                     "peak_new_speed": peak(speed[new_edges], edge_indices[new_edges], join_tick),
                     "peak_join_and_new_acceleration": peak(accel[join_centers], center_indices[join_centers], join_tick)},
            "bones": bones, "max_bone_angular_speed": max_speed.tolist(),
            "max_bone_angular_acceleration": max_accel.tolist(), "feet": feet,
            "analyzed_new_frames": stop}


def matching_motion(actual, expected):
    for key in ("schema", "rig", "bind", "fps", "source_npz_sha256"):
        if actual.get(key) != expected.get(key):
            raise ValueError("Continuation diagnostic pipeline mismatch: " + key)
    a, b = actual.get("continuation", {}), expected["continuation"]
    for key in ("snapshot_sha256", "join_tick", "added_frames", "history_frames"):
        if a.get(key) != b[key]:
            raise ValueError("Continuation diagnostic metadata mismatch: " + key)
    # 0.2.14 always used the fixed ten-frame window and omitted these fields.
    # Only that historical default can supply absent metadata; explicit values
    # and every sampled pose still have to match the replay exactly.
    legacy = "transition_seconds" not in a
    if a.get("transition_seconds", DEFAULT_TRANSITION_SECONDS) != b["transition_seconds"]:
        raise ValueError("Continuation diagnostic metadata mismatch: transition_seconds")
    transition = a.get("report", {}).get("transition")
    if legacy and isinstance(transition, dict):
        transition = {"enabled": True, "requested_seconds": DEFAULT_TRANSITION_SECONDS, **transition}
    if transition != b["report"]["transition"]:
        raise ValueError("Continuation diagnostic transition metadata mismatch")
    if len(actual["frames"]) != len(expected["frames"]):
        raise ValueError("Continuation diagnostic frame count mismatch")
    for x, y in zip(actual["frames"], expected["frames"]):
        if x["tick"] != y["tick"] or set(x["bones"]) != BONES:
            raise ValueError("Continuation diagnostic sampling mismatch")
        for bone in BONES:
            for key in ("q", "t"):
                av, bv = np.asarray(x["bones"][bone][key]), np.asarray(y["bones"][bone][key])
                if av.shape != bv.shape or not np.isfinite(av).all() or not np.allclose(av, bv, atol=1e-7, rtol=0):
                    raise ValueError("Continuation diagnostic frames differ from declared pipeline")


def analyze_transition(source, motion, history_path):
    source, motion, history_path = map(Path, (source, motion, history_path))
    history = validate_continuation(json.loads(history_path.read_text(encoding="utf-8")))
    if history is None:
        raise ValueError("Continuation diagnostics requires edited history")
    actual = json.loads(motion.read_text(encoding="utf-8"))
    raw_path = motion.with_suffix(".raw.json")
    raw = json.loads(raw_path.read_text(encoding="utf-8"))
    # Replay in temporary files. No input, history, NPZ or result is rewritten.
    with tempfile.TemporaryDirectory(prefix="kimodo-transition-audit-") as folder:
        replay_path = Path(folder) / "replay.json"
        expected = convert_continuation(source, history, replay_path)
        matching_motion(actual, expected)
        matching_motion(raw, json.loads(replay_path.with_suffix(".raw.json").read_text()))
    with np.load(source, allow_pickle=False) as data:
        labels, label_info = contact_labels(data["foot_contacts"] if "foot_contacts" in data else None, len(actual["frames"]))
    count = expected["continuation"]["report"]["transition"]["frames"]
    args = (history["frames"], count, labels, history["join_tick"])
    return {"schema": "bbs-kimodo-transition-diagnostics/1", "motion_modified": False,
            "history_modified": False, "in_game_visual_verified": False, "pipeline_verified": True,
            "join_tick": history["join_tick"], "transition_frames": count,
            "requested_seconds": history["transition_seconds"], "label_info": label_info,
            "before": dynamics(raw["frames"], *args), "after": dynamics(actual["frames"], *args),
            "provenance": {"source_npz_sha256": digest(source), "motion_sha256": digest(motion),
                           "raw_motion_sha256": digest(raw_path), "history_sha256": digest(history_path),
                           "snapshot_sha256": history["snapshot_sha256"]},
            "conventions": {"space": "Star model pixels; fixed actor placement; no IK or overlays",
                            "fps": 30, "scope": "last 3 edited history samples + transition and 2 exit samples; disabled: first 2 new samples",
                            "velocity": "adjacent sample differences; plotted at midpoint; peak tick identifies edge end",
                            "angular": "global bone rotations, shortest-arc spatial rotation vectors, degrees/second",
                            "acceleration": "difference of adjacent velocity vectors at shared center sample",
                            "support": "predicted ankle labels; both new edge endpoints must be true; history contact unknown",
                            "disabled_support": "zero window has no transition support statistics",
                            "interpretation": "peaks are observations, not pass/fail; ankle proxy is not sole geometry or proof of sliding"}}

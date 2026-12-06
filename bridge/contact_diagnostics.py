"""Read-only SOMA contact and Star FK endpoint diagnostics; no motion correction."""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path

import numpy as np

from calibration import audit_motion, evaluate_frame, pivot_position
from star_bridge import MAPPING, SCHEMA, load_profile, soma_names, write_json

CONTACT_NAMES = ["LeftFoot", "LeftToeBase", "LeftToeEnd", "RightFoot", "RightToeBase", "RightToeEnd"]


def contact_labels(values, frames):
    if values is None:
        return None, {"available": False, "reason": "NPZ has no foot_contacts; support is unknown, not inferred"}
    a = np.asarray(values)
    if a.ndim == 3 and a.shape[0] == 1:
        a = a[0]
    if a.ndim != 2 or a.shape[0] != frames or a.shape[1] not in (4, 6):
        raise ValueError("foot_contacts must be (T,4) or (T,6), matching the motion")
    if a.dtype.kind not in "biuf" or not np.isfinite(a).all() or not np.isin(a, [0, 1]).all():
        raise ValueError("foot_contacts must contain binary labels (0/1), not probabilities or invalid values")
    original_channels = a.shape[1]
    if original_channels == 4:
        a = a[:, [0, 1, 1, 2, 3, 3]]
    return a.astype(bool), {"available": True, "input_channels": original_channels,
                           "channel_order": CONTACT_NAMES, "four_channel_expansion": original_channels == 4,
                           "note": "SOMA30 expansion copies ToeBase to ToeEnd; these are predictions, not observed ground truth"}


def trajectory(points, seconds, ground):
    dt = np.diff(seconds)
    horizontal = np.linalg.norm(np.diff(points[:, [0, 2]], axis=0), axis=1)
    speed = horizontal / dt
    vertical = np.abs(np.diff(points[:, 1])) / dt
    return {"positions": points.tolist(), "height_above_reference": (points[:, 1] - ground).tolist(),
            "edge_horizontal_speed": speed.tolist(), "edge_vertical_speed": vertical.tolist(),
            "min_height": float(np.min(points[:, 1] - ground)),
            "max_height": float(np.max(points[:, 1] - ground)),
            "max_horizontal_speed": float(np.max(speed))}


def support_metrics(points, seconds, ticks, mask, ground):
    """Edges count only if both endpoint samples share this support label."""
    if mask is None:
        return None
    indices = np.flatnonzero(mask)
    groups = np.split(indices, np.flatnonzero(np.diff(indices) > 1) + 1) if len(indices) else []
    segments = []
    for ids in groups:
        p = points[ids]
        horizontal = p[:, [0, 2]]
        path = float(np.linalg.norm(np.diff(horizontal, axis=0), axis=1).sum())
        duration = float(seconds[ids[-1]] - seconds[ids[0]])
        segments.append({"start_frame": int(ids[0]), "end_frame": int(ids[-1]),
                         "start_tick": float(ticks[ids[0]]), "end_tick": float(ticks[ids[-1]]),
                         "samples": len(ids), "duration_seconds": duration,
                         "horizontal_path": path, "net_horizontal_displacement": float(np.linalg.norm(horizontal[-1] - horizontal[0])),
                         "max_horizontal_excursion": float(np.max(np.linalg.norm(horizontal - horizontal[0], axis=1))),
                         "mean_horizontal_speed": path / duration if duration > 0 else None,
                         "min_height": float(np.min(p[:, 1] - ground)), "max_height": float(np.max(p[:, 1] - ground)),
                         "short_interval": duration < .1})
    edges = mask[:-1] & mask[1:]
    distances = np.linalg.norm(np.diff(points[:, [0, 2]], axis=0), axis=1)
    dt = np.diff(seconds)
    duration = float(dt[edges].sum())
    path = float(distances[edges].sum())
    return {"labelled_samples": int(mask.sum()), "measured_edges": int(edges.sum()),
            "duration_seconds": duration, "horizontal_path": path,
            "mean_horizontal_speed": path / duration if duration else None,
            "max_horizontal_speed": float(np.max(distances[edges] / dt[edges])) if edges.any() else None,
            "max_interval_excursion": max((s["max_horizontal_excursion"] for s in segments), default=None),
            "segments": segments}


def analyze(clip, positions, contacts=None, source_fps=None, target_ground=0., source_ground=0.):
    profile = load_profile()
    if clip.get("schema") != SCHEMA or clip.get("rig") != profile["id"] or clip.get("bind") != profile["bones"]:
        raise ValueError("Contact diagnostics requires the calibrated Star rig")
    frames = clip["frames"]
    if not 2 <= len(frames) <= 108000:
        raise ValueError("Expected 2..108000 motion frames")
    ticks = np.asarray([f["tick"] for f in frames], dtype=float)
    if not np.isfinite(ticks).all() or ticks[0] != 0 or np.any(np.diff(ticks) <= 0) or ticks[-1] > 72000:
        raise ValueError("Invalid diagnostic sampling")
    fps = float(clip["fps"] if source_fps is None else source_fps)
    if not np.isfinite(fps) or not 1 <= fps <= 120 or not np.allclose(ticks, np.arange(len(frames)) * 20 / fps, atol=1e-7, rtol=0):
        raise ValueError("Source and target sampling differ; diagnose the original converted JSON before baking")
    points = np.asarray(positions, dtype=float)
    if points.ndim == 4 and points.shape[0] == 1:
        points = points[0]
    if points.shape != (len(frames), 77, 3) or not np.isfinite(points).all():
        raise ValueError("posed_joints must be finite (T,77,3), matching the clip")
    if not np.isfinite([target_ground, source_ground]).all():
        raise ValueError("Reference plane heights must be finite")
    labels, label_info = contact_labels(contacts, len(frames))
    for f in frames:
        if set(f["bones"]) != {"Move_X", *MAPPING}:
            raise ValueError("Expected all 12 motion tracks")
    matrices = [evaluate_frame(f["bones"], profile["bones"]) for f in frames]
    seconds = ticks / 20
    names = soma_names(77)
    source = {}
    for i, name in enumerate(CONTACT_NAMES):
        p = points[:, names.index(name)]
        mask = None if labels is None else labels[:, i]
        source[name] = {"trajectory": trajectory(p, seconds, source_ground),
                        "contact": None if mask is None else mask.tolist(),
                        "support": support_metrics(p, seconds, ticks, mask, source_ground)}
    target = {}
    for side, offset in (("left", 0), ("right", 3)):
        bone = side + "_leg_end"
        p = np.asarray([pivot_position(m, profile["bones"], bone) for m in matrices])
        masks = {"any_point": None, "ankle_point": None, "ankle_and_toe": None, "toe_only": None}
        if labels is not None:
            ankle = labels[:, offset]
            toe = labels[:, offset + 1:offset + 3].any(axis=1)
            masks = {"any_point": ankle | toe, "ankle_point": ankle,
                     "ankle_and_toe": ankle & toe, "toe_only": ~ankle & toe}
        target[side] = {"bone": bone, "trajectory": trajectory(p, seconds, target_ground),
                        "contact_masks": {k: None if v is None else v.tolist() for k, v in masks.items()},
                        "support": {k: support_metrics(p, seconds, ticks, v, target_ground) for k, v in masks.items()}}
    warnings = ["Model-space endpoint proxy, not shoe sole geometry or Minecraft collision; IK, overlays, actor placement and ground slope are excluded.",
                "Toe-only contact can legitimately move the ankle; endpoint displacement is a diagnostic observation, not automatically foot sliding.",
                "Reference planes are assumptions; negative height is not proof of floor penetration."]
    if labels is None:
        warnings.append(label_info["reason"])
    elif not labels.any():
        warnings.append("No predicted contact samples; support velocity is unavailable, not zero.")
    return {"schema": "bbs-kimodo-contact-report/1", "motion_modified": False,
            "converter": clip.get("converter", "unrecorded"), "frames": len(frames),
            "ticks": ticks.tolist(), "seconds": seconds.tolist(), "label_info": label_info,
            "reference_planes": {"source_y_meters": float(source_ground), "target_y_pixels": float(target_ground)},
            "units": {"source_distance": "meters", "source_speed": "meters/second",
                      "target_distance": "model_pixels", "target_speed": "model_pixels/second"},
            "source": source, "target": target, "warnings": warnings,
            "edge_rule": "Only adjacent samples with the same contact mask true at both ends contribute; no smoothing or gap filling",
            "root_correction": clip.get("root_correction"), "in_game_visual_verified": False}


def diagnose(source, motion, output=None, target_ground=0., source_ground=0., history=None):
    source, motion = Path(source), Path(motion)
    if output is not None:
        destinations = [Path(output).resolve(), Path(output).with_suffix('.html').resolve()]
        inputs = {source.resolve(), motion.resolve(), motion.with_suffix('.raw.json').resolve(),
                  Path(history or motion.with_name('continuation.json')).resolve()}
        if Path(output).suffix.lower() != '.json' or any(p in inputs for p in destinations):
            raise ValueError("Use a separate .json report path; do not overwrite the source or motion")
    clip = json.loads(motion.read_text(encoding="utf-8-sig"))
    digest = hashlib.sha256(source.read_bytes()).hexdigest()
    if clip.get("source_npz_sha256") != digest:
        raise ValueError("Motion source_npz_sha256 does not match this NPZ")
    audit = audit_motion(motion, source=source)
    if "root_correction" in clip and not audit["source_comparison"]["matches_declared_pipeline"]:
        raise ValueError("Root correction metadata or frames do not match the declared pipeline")
    with np.load(source, allow_pickle=False) as data:
        fps = float(np.asarray(data["mocap_frame_rate"]).item()) if "mocap_frame_rate" in data else clip["fps"]
        report = analyze(clip, data["posed_joints"], data["foot_contacts"] if "foot_contacts" in data else None,
                         fps, target_ground, source_ground)
    report["provenance"] = {"source_npz_sha256": digest, "motion_sha256": hashlib.sha256(motion.read_bytes()).hexdigest(),
                            "motion_filename": motion.name, "matches_current_converter": audit["source_comparison"]["matches_current_converter"],
                            "matches_declared_pipeline": audit["source_comparison"]["matches_declared_pipeline"]}
    if "continuation" in clip:
        from transition_diagnostics import analyze_transition
        report["transition_diagnostics"] = analyze_transition(source, motion, history or motion.with_name("continuation.json"))
        report["provenance"]["matches_declared_pipeline"] = True
    if output is not None:
        from contact_report import write_report
        write_report(output, report)
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("motion", type=Path)
    parser.add_argument("--output", required=True, type=Path, help="JSON report path; a self-contained HTML is written alongside")
    parser.add_argument("--target-ground-pixels", type=float, default=0.)
    parser.add_argument("--source-ground-meters", type=float, default=0.)
    parser.add_argument("--history", type=Path, help="Edited continuation history; defaults to sibling continuation.json")
    args = parser.parse_args()
    diagnose(args.source, args.motion, args.output, args.target_ground_pixels, args.source_ground_meters, args.history)
    print(f"CONTACT_DIAGNOSTICS_OK {args.output} / {args.output.with_suffix('.html')}; motion unchanged")

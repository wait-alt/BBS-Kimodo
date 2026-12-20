"""Opt-in bounded horizontal root correction. Does not solve feet or alter rotations."""
from __future__ import annotations

import argparse
import copy
import hashlib
import json
from pathlib import Path

import numpy as np
from scipy import sparse
from scipy.sparse.linalg import spsolve

from calibration import evaluate_frame, pivot_position
from star_bridge import SCHEMA, convert_npz, load_profile, write_json

ALGORITHM = "star-root-contact-v1"


def settings(max_offset=2., max_speed=8., min_contact=.1):
    values = (max_offset, max_speed, min_contact)
    if any(isinstance(v, (bool, np.bool_)) for v in values) or not np.isfinite(values).all():
        raise ValueError("Root correction settings must be finite numbers")
    if not .1 <= max_offset <= 8 or not .1 <= max_speed <= 40 or not .05 <= min_contact <= 1:
        raise ValueError("Root correction limits: offset 0.1..8 pixels, speed 0.1..40 pixels/s, contact 0.05..1 s")
    return dict(max_offset_pixels=float(max_offset), max_speed_pixels_per_second=float(max_speed),
                min_contact_seconds=float(min_contact))


def valid_edges(mask, seconds, minimum):
    kept = np.zeros(len(mask), bool)
    ids = np.flatnonzero(mask)
    groups = np.split(ids, np.flatnonzero(np.diff(ids) > 1) + 1) if len(ids) else []
    for group in groups:
        if seconds[group[-1]] - seconds[group[0]] + 1e-9 >= minimum:
            kept[group] = True
    return kept[:-1] & kept[1:]


def metrics(points, correction, dt, mask):
    v = np.diff(points + correction, axis=0)
    if not mask.any():
        return {"edges": 0, "duration_seconds": 0., "rms_speed": None, "mean_speed": None, "path_pixels": 0.}
    duration = float(dt[mask].sum())
    distance = np.linalg.norm(v[mask], axis=1)
    return {"edges": int(mask.sum()), "duration_seconds": duration,
            "rms_speed": float(np.sqrt(np.sum(distance**2 / dt[mask]) / duration)),
            "mean_speed": float(distance.sum() / duration), "path_pixels": float(distance.sum())}


def foot_contact_labels(values, frames):
    if values is None:
        return None
    labels = np.asarray(values)
    if labels.ndim == 3 and labels.shape[0] == 1:
        labels = labels[0]
    if labels.ndim != 2 or labels.shape[0] != frames or labels.shape[1] not in (4, 6):
        raise ValueError("foot_contacts must be (T,4) or (T,6), matching the motion")
    if labels.dtype.kind not in "biuf" or not np.isfinite(labels).all() or not np.isin(labels, [0, 1]).all():
        raise ValueError("foot_contacts must contain binary labels (0/1), not probabilities or invalid values")
    if labels.shape[1] == 4:
        labels = labels[:, [0, 1, 1, 2, 3, 3]]
    return labels.astype(bool)


def correct_clip(clip, positions, contacts, max_offset=2., max_speed=8., min_contact=.1):
    options = settings(max_offset, max_speed, min_contact)
    if "root_correction" in clip:
        raise ValueError("Motion already has a root correction; use the preserved original")
    profile = load_profile()
    if clip.get("schema") != SCHEMA or clip.get("rig") != profile["id"] or clip.get("bind") != profile["bones"]:
        raise ValueError("Root correction requires the calibrated Star rig")
    frames = clip["frames"]
    count = len(frames)
    if not 2 <= count <= 108000:
        raise ValueError("Expected 2..108000 motion frames")
    ticks = np.asarray([frame["tick"] for frame in frames], dtype=float)
    if not np.isfinite(ticks).all() or ticks[0] != 0 or np.any(np.diff(ticks) <= 0) or ticks[-1] > 72000:
        raise ValueError("Invalid motion sampling")
    seconds = ticks / 20
    points = np.asarray(positions, dtype=float)
    if points.shape != (count, 77, 3) or not np.isfinite(points).all():
        raise ValueError("posed_joints must be finite (T,77,3), matching the motion")
    bind = profile["bones"]
    matrices = [evaluate_frame(frame["bones"], bind) for frame in frames]
    paths = [np.asarray([pivot_position(matrix, bind, side + "_leg_end") for matrix in matrices])[:, [0, 2]]
             for side in ("left", "right")]
    labels = foot_contact_labels(contacts, count)
    dt = np.diff(seconds)
    raw_masks = [np.zeros(count, bool) if labels is None else labels[:, index] for index in (0, 3)]
    raw_edges = [m[:-1] & m[1:] for m in raw_masks]
    eligible = [valid_edges(m, seconds, min_contact) for m in raw_masks]
    correction = np.zeros((count, 2))
    reason = "no_eligible_ankle_contact" if labels is not None else "missing_contact_labels"
    scale = 0.
    if count > 2 and any(m.any() for m in eligible):
        # Unknowns are interior root offsets; first/last offset is exactly zero.
        # Weighted displacement residuals integrate squared support velocity.
        d = sparse.diags([-np.ones(count-1), np.ones(count-1)], [0, 1], shape=(count-1, count), format="csr")
        velocity = sparse.diags(1 / np.sqrt(dt)) @ d
        acceleration = sparse.diags(1 / np.sqrt((dt[:-1] + dt[1:])/2)) @ (
            sparse.diags(1/dt[1:]) @ d[1:] - sparse.diags(1/dt[:-1]) @ d[:-1])
        duration_weights = np.r_[dt[0]/2, (dt[:-1]+dt[1:])/2, dt[-1]/2]
        rows = [velocity[m, 1:-1] for m in eligible]
        targets = [-np.diff(p, axis=0)[m] / np.sqrt(dt[m, None]) for p, m in zip(paths, eligible)]
        # Fixed versioned regularization: offset fidelity, correction velocity,
        # correction acceleration. Unsupported gaps return smoothly toward zero.
        rows.extend([.15 * sparse.diags(np.sqrt(duration_weights), format="csr")[1:-1, 1:-1],
                     .12 * velocity[:, 1:-1], .025 * acceleration[:, 1:-1]])
        targets.extend([np.zeros((row.shape[0], 2)) for row in rows[2:]])
        a = sparse.vstack(rows, format="csr"); b = np.vstack(targets)
        proposal = np.zeros_like(correction)
        proposal[1:-1] = spsolve((a.T @ a).tocsc(), a.T @ b)
        if not np.isfinite(proposal).all():
            raise ValueError("Root correction solver returned non-finite values")
        delta = np.diff(proposal, axis=0)
        peak = float(np.max(np.linalg.norm(proposal, axis=1)))
        peak_speed = float(np.max(np.linalg.norm(delta, axis=1)/dt))
        scale = min(1., max_offset / peak if peak else 1., max_speed / peak_speed if peak_speed else 1.)
        # One root translation cannot lock two disagreeing feet. Enforce that
        # neither side's measured ankle-contact squared speed gets worse,
        # including short contacts excluded from the optimization itself.
        for p, mask in zip(paths, raw_edges):
            energy = float(np.sum(delta[mask]**2 / dt[mask, None]))
            cross = float(np.sum(np.diff(p, axis=0)[mask] * delta[mask] / dt[mask, None]))
            if energy > 1e-18:
                scale = min(scale, max(0., -2 * cross / energy) * .999999)
        correction = proposal * scale
        reason = "applied" if np.max(np.abs(correction)) > 1e-7 else "no_joint_improvement"
    if reason != "applied":
        correction[:] = 0
    result = copy.deepcopy(clip)
    for frame, (x, z) in zip(result["frames"], correction):
        t = frame["bones"]["Move_X"]["t"]
        # BBS root translation channels negate model-space X, not Z.
        t[0] -= float(x)
        t[2] += float(z)
        if not np.isfinite(t).all() or np.max(np.abs(t)) > 4096:
            raise ValueError("Corrected root translation exceeds BBS limits")
    before, after = {}, {}
    for side, p, mask in zip(("left", "right"), paths, raw_edges):
        before[side] = metrics(p, np.zeros_like(correction), dt, mask)
        after[side] = metrics(p, correction, dt, mask)
    metadata = {"algorithm": ALGORITHM, "status": reason, "settings": options,
                "support": "Foot (ankle) labels only; toe-only is not a lock constraint",
                "eligible_edges": {side: int(m.sum()) for side, m in zip(("left", "right"), eligible)},
                "double_support_edges": int((eligible[0] & eligible[1]).sum()),
                "global_scale": float(scale), "max_offset_pixels": float(np.max(np.linalg.norm(correction, axis=1))),
                "max_offset_speed_pixels_per_second": float(np.max(np.linalg.norm(np.diff(correction, axis=0), axis=1)/dt)),
                "offsets_model_xz": correction.tolist(), "before": before, "after": after,
                "boundary_offsets_zero": True, "rotations_and_height_preserved": True,
                "limitations": "Horizontal root adjustment only; no sole/terrain/IK solve, no exact foot lock or velocity-continuity guarantee"}
    result["root_correction"] = metadata
    return result


def correct_file(source, motion, output, max_offset=2., max_speed=8., min_contact=.1):
    source, motion, output = map(Path, (source, motion, output))
    if output.suffix.lower() != '.json' or output.resolve() in (source.resolve(), motion.resolve()):
        raise ValueError("Use a separate .json output; preserve the original motion and NPZ")
    clip = json.loads(motion.read_text(encoding='utf-8-sig'))
    if clip.get('source_npz_sha256') != hashlib.sha256(source.read_bytes()).hexdigest():
        raise ValueError("Original motion and source NPZ hashes differ")
    if 'root_correction' in clip:
        raise ValueError("Motion already has a root correction; use the preserved original")
    # Only modify an unaltered bridge conversion, never a hand-edited film export.
    expected = convert_npz(source, fps=clip['fps'], units_per_meter=clip['units_per_meter'],
                           retarget_mode=clip.get('retarget', {}).get('mode', 'positions'))
    if clip['frames'] != expected['frames'] or clip['bind'] != expected['bind']:
        raise ValueError("Use an unmodified bridge conversion for root correction")
    with np.load(source, allow_pickle=False) as data:
        corrected = correct_clip(clip, data['posed_joints'], data['foot_contacts'] if 'foot_contacts' in data else None,
                                 max_offset, max_speed, min_contact)
    corrected['root_correction']['original_motion_sha256'] = hashlib.sha256(motion.read_bytes()).hexdigest()
    write_json(output, corrected)
    return corrected


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source', type=Path)
    parser.add_argument('motion', type=Path)
    parser.add_argument('output', type=Path)
    parser.add_argument('--max-offset', type=float, default=2.)
    parser.add_argument('--max-speed', type=float, default=8.)
    parser.add_argument('--min-contact', type=float, default=.1)
    args = parser.parse_args()
    clip = correct_file(args.source, args.motion, args.output, args.max_offset, args.max_speed, args.min_contact)
    print(json.dumps({k: v for k, v in clip['root_correction'].items() if k != 'offsets_model_xz'}, indent=2))

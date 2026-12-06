"""Validated, canonical SOMA XZ waypoints; no model or GPU needed to validate."""
from __future__ import annotations

import math
import numpy as np
from timing import model_frames, frame_index

SCHEMA = "bbs-kimodo-path/1"


def number(value, name, low, high):
    if type(value) not in (int, float) or not math.isfinite(value) or not low <= value <= high:
        raise ValueError(f"Path {name} must be finite in [{low},{high}]")
    return float(value)


def validate_path(data, duration, fps=30.):
    if data is None:
        return None
    if not isinstance(data, dict) or data.get("schema") != SCHEMA:
        raise ValueError("Path schema must be bbs-kimodo-path/1")
    if set(data) - {"schema", "waypoints", "initial_heading_degrees", "dense"}:
        raise ValueError("Unknown path fields")
    dense = data.get("dense", False)
    if type(dense) is not bool:
        raise ValueError("Path dense must be boolean")
    points = data.get("waypoints")
    if not isinstance(points, list) or not 2 <= len(points) <= 32:
        raise ValueError("Path requires 2..32 waypoints including the fixed origin")
    frames = model_frames(duration, fps)
    result, previous_frame = [], -1
    for point in points:
        if not isinstance(point, dict) or set(point) != {"time", "x", "z"}:
            raise ValueError("Path waypoint requires time, x and z")
        t = number(point["time"], "time", 0, duration)
        x = number(point["x"], "x", -64, 64)
        z = number(point["z"], "z", -64, 64)
        frame = frame_index(t, duration, fps)
        if frame <= previous_frame:
            raise ValueError("Path times must increase and occupy different generated frames")
        previous_frame = frame
        result.append({"time": t, "x": x, "z": z})
    if result[0] != {"time": 0., "x": 0., "z": 0.}:
        raise ValueError("Path must start at time 0 and XZ origin")
    heading = data.get("initial_heading_degrees")
    if heading is not None:
        heading = number(heading, "initial heading", -180, 180)
    return {"schema": SCHEMA, "waypoints": result, "initial_heading_degrees": heading, "dense": dense}


def arrays(data, duration, fps=30.):
    data = validate_path(data, duration, fps)
    if data is None:
        return None
    points = data["waypoints"]
    frames = model_frames(duration, fps)
    indices = np.array([frame_index(p["time"], duration, fps) for p in points], dtype=np.int64)
    positions = np.array([[p["x"], p["z"]] for p in points], dtype=np.float32)
    if data["dense"]:
        # Ending early does not imply staying at the final waypoint afterwards.
        full = np.arange(indices[-1] + 1, dtype=np.int64)
        positions = np.column_stack([np.interp(full, indices, positions[:, axis]) for axis in (0, 1)]).astype(np.float32)
        indices = full
    return indices, positions


def model_arguments(data, duration, generator, device):
    """Natural facing: no per-waypoint heading constraint, optional initial heading only."""
    if data is None:
        return {}
    import torch
    from kimodo.constraints import Root2DConstraintSet
    data = validate_path(data, duration, generator.fps)
    indices, positions = arrays(data, duration, generator.fps)
    constraint = Root2DConstraintSet(generator.skeleton,
        torch.as_tensor(indices, device=device), torch.as_tensor(positions, device=device))
    args = {"constraint_lst": [constraint]}
    if data["initial_heading_degrees"] is not None:
        args["first_heading_angle"] = math.radians(data["initial_heading_degrees"])
    return args


def measure(data, duration, fps, output):
    """Report actual model constraint error; never advertise exact path locking."""
    indices, desired = arrays(data, duration, fps)
    roots = np.asarray(output["smooth_root_pos"])
    if roots.shape != (model_frames(duration, fps), 3) or not np.isfinite(roots).all():
        raise ValueError("Invalid generated smooth root path")
    actual = roots[indices][:, [0, 2]]
    if actual.shape != desired.shape or not np.isfinite(actual).all():
        raise ValueError("Invalid generated smooth root path")
    errors = np.linalg.norm(actual - desired, axis=1)
    return {"space": "soma-smoothed-root-meters", "frames": indices.tolist(),
            "target_xz": desired.tolist(), "actual_xz": actual.tolist(),
            "mean_error_m": float(errors.mean()), "max_error_m": float(errors.max()),
            "exact_lock": False}

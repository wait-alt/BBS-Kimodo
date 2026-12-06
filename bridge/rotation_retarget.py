"""Orientation retarget in the raw SOMA77 FK frame; NumPy/SciPy only."""
import hashlib
import json
from pathlib import Path

import numpy as np
from scipy.spatial.transform import Rotation

REFERENCE = Path(__file__).parent / "profiles/soma77_fk_reference.json"
AXES = np.diag([-1., 1., -1.])
# The Star torso compresses several SOMA joints. Chest orientation carries the
# shoulder girdle yaw, while the segment direction still follows Spine2->Neck1.
ORIENTATION_JOINTS = {"torso_lower": "Spine1", "torso": "Chest"}


def normalized(v):
    length = np.linalg.norm(v)
    if not np.isfinite(length) or length < 1e-7:
        raise ValueError("Degenerate retarget reference direction")
    return v / length


def basis(direction, front):
    axis = normalized(direction)
    normal = normalized(front - axis * np.dot(axis, front))
    return np.column_stack((axis, normal, np.cross(axis, normal)))


class OrientationRetarget:
    def __init__(self, rotations, positions, names, bones, mapping):
        raw = REFERENCE.read_bytes()
        reference = json.loads(raw)
        if names != reference["names"]:
            raise ValueError("Rotation retarget requires the raw SOMA77 joint order")
        self.reference_sha256 = hashlib.sha256(raw).hexdigest()
        r = np.asarray(rotations, dtype=np.float64)
        if r.shape != (*positions.shape[:2], 3, 3) or not np.isfinite(r).all():
            raise ValueError("global_rot_mats must be finite (T,77,3,3), matching posed_joints")
        identity_error = np.max(np.abs(r @ r.swapaxes(-1, -2) - np.eye(3)))
        determinant_error = np.max(np.abs(np.linalg.det(r) - 1))
        if max(identity_error, determinant_error) > 1e-3:
            raise ValueError("global_rot_mats contains non-rotation matrices (scale, reflection or shear)")
        # Normalize only floating-point drift after rejecting malformed matrices.
        self.rotations = Rotation.from_matrix(r.reshape(-1, 3, 3)).as_matrix().reshape(r.shape)
        idx = {n: i for i, n in enumerate(names)}
        neutral = np.asarray(reference["neutral_joints"], dtype=float)
        # An explicit rest-layout contract prevents confusing raw rotations with
        # standard-T-pose/BVH orientations. Never calibrate against frame zero.
        errors = []
        for j, parent in enumerate(reference["parents"]):
            if parent is None:
                continue
            p = idx[parent]
            expected = np.einsum("tij,j->ti", self.rotations[:, p], neutral[j] - neutral[p])
            actual = positions[:, j] - positions[:, p]
            errors.append(np.linalg.norm(expected - actual, axis=1))
        self.max_fk_error_m = float(np.max(errors))
        if self.max_fk_error_m > .002:
            raise ValueError("SOMA77 rotations/positions disagree with the raw FK reference (>2 mm); use --retarget-mode positions only for explicit legacy conversion")
        self.sources, self.offsets = {}, {}
        for bone, (start, end, child) in mapping.items():
            target = (np.asarray(bones[child]["origin"]) - bones[bone]["origin"]
                      if child else np.array([0., 1., 0.]))
            source = neutral[idx[end]] - neutral[idx[start]]
            self.sources[bone] = idx[ORIENTATION_JOINTS.get(bone, start)]
            self.offsets[bone] = basis(source, np.array([0., 0., 1.])) @ basis(target, np.array([0., 0., -1.])).T

    def global_rotation(self, frame, bone, target_direction, desired_direction):
        predicted = AXES @ self.rotations[frame, self.sources[bone]] @ self.offsets[bone]
        # Preserve the source orientation's roll while matching the measured
        # segment direction (needed for compressed spine chains).
        before = normalized(predicted @ target_direction)
        after = normalized(desired_direction)
        if np.dot(before, after) < -1 + 1e-7:
            raise ValueError("Ambiguous 180-degree compressed spine correction")
        correction, _ = Rotation.align_vectors([after], [before])
        return correction.as_matrix() @ predicted

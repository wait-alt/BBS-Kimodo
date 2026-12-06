import json
import tempfile
import unittest
from pathlib import Path

import numpy as np
from scipy.spatial.transform import Rotation

from calibration import evaluate_frame, pivot_position
from rotation_retarget import AXES, REFERENCE
from star_bridge import MAPPING, convert_npz, convert_positions, load_profile, sample_soma, unit


def fixture(rotations=None):
    reference = json.loads(REFERENCE.read_text())
    names = reference["names"]
    idx = {n: i for i, n in enumerate(names)}
    rest = np.asarray(reference["neutral_joints"])
    rotations = np.tile(np.eye(3), (3, 77, 1, 1)) if rotations is None else rotations
    positions = np.zeros((*rotations.shape[:2], 3))
    for j, parent in enumerate(reference["parents"]):
        if parent is None:
            positions[:, j] = rest[j]
        else:
            p = idx[parent]
            positions[:, j] = positions[:, p] + np.einsum("tij,j->ti", rotations[:, p], rest[j] - rest[p])
    return positions, rotations, names, idx


class OrientationTests(unittest.TestCase):
    def test_optional_wrist_tracks_survive_interpolation_and_follow_pose_correction(self):
        import copy
        p,r,names,_=fixture();clip=self.clip(p,r,names)
        self.assertEqual(len(clip["frames"][0]["soma"]),77)
        times=[0.,.25,clip["frames"][-1]["tick"]]
        sampled=sample_soma(clip["frames"],times)
        self.assertEqual(len(sampled),3)
        from native_conditions import _sample_frames
        corrected=[dict(tick=t,bones=_sample_frames(clip["frames"],t)) for t in times]
        before=copy.deepcopy(corrected)
        turn=Rotation.from_euler("x",.6)
        for frame in corrected:
            value=frame["bones"]["left_elbow"];value["q"]=(turn*Rotation.from_quat(value["q"])).as_quat().tolist()
        carried=sample_soma(clip["frames"],times,corrected)
        a=evaluate_frame(before[1]["bones"],self.bind)["left_elbow"][:3,:3]
        b=evaluate_frame(corrected[1]["bones"],self.bind)["left_elbow"][:3,:3]
        actual=Rotation.from_quat(carried[1]["LeftHand"]["q"]).as_matrix()
        expected=b@a.T@Rotation.from_quat(sampled[1]["LeftHand"]["q"]).as_matrix()
        np.testing.assert_allclose(actual,expected,atol=1e-7)

    def setUp(self):
        self.profile = load_profile()
        self.bind = self.profile["bones"]

    def clip(self, p, r, names):
        return convert_positions(p, names, 30, self.profile, global_rotations=r)

    def test_reference_tpose_matches_directions_and_forward(self):
        p, r, names, idx = fixture()
        clip = self.clip(p, r, names)
        m = evaluate_frame(clip["frames"][0]["bones"], self.bind)
        for bone, (start, end, child) in MAPPING.items():
            target = np.asarray(self.bind[child]["origin"]) - self.bind[bone]["origin"] if child else np.array([0., 1., 0.])
            np.testing.assert_allclose(unit(m[bone][:3, :3] @ target), unit(AXES @ (p[0, idx[end]] - p[0, idx[start]])), atol=1e-7)
            # The source reference +Z normal faces the model's front, even with
            # the slight anatomical rest bends present in the shipped asset.
            self.assertGreater(np.dot(m[bone][:3, :3] @ [0, 0, -1], [0, 0, -1]), .98)

    def test_pure_twist_changes_orientation_without_endpoint_movement(self):
        p, r, names, idx = fixture()
        baseline = self.clip(p, r, names)
        before = evaluate_frame(baseline["frames"][1]["bones"], self.bind)
        for bone in ("head", "left_arm", "left_elbow", "right_elbow", "left_leg", "right_knee"):
            start, end, _ = MAPPING[bone]
            twist = Rotation.from_rotvec(unit(p[0, idx[end]] - p[0, idx[start]]) * np.pi / 2).as_matrix()
            rr = r.copy()
            rr[1:, idx[start]] = twist
            pp, _, _, _ = fixture(rr)
            np.testing.assert_allclose(pp[:, idx[end]], p[:, idx[end]], atol=1e-12)
            clip = self.clip(pp, rr, names)
            after = evaluate_frame(clip["frames"][1]["bones"], self.bind)
            relative = after[bone][:3, :3] @ before[bone][:3, :3].T
            np.testing.assert_allclose(relative, AXES @ twist @ AXES, atol=1e-7)
            self.assertAlmostEqual(Rotation.from_matrix(relative).magnitude(), np.pi / 2)

    def test_global_turn_equivariance_and_root_displacement(self):
        p, r, names, idx = fixture()
        baseline = self.clip(p, r, names)
        for degrees in (65, -90, 180):
            yaw = Rotation.from_euler("y", degrees, degrees=True).as_matrix()
            pp = p @ yaw.T
            pp[1:] += [1, .2, 2]
            rr = yaw @ r
            clip = self.clip(pp, rr, names)
            turn = AXES @ yaw @ AXES
            first = evaluate_frame(clip["frames"][0]["bones"], self.bind)
            for i, f in enumerate(clip["frames"]):
                m = evaluate_frame(f["bones"], self.bind)
                b = evaluate_frame(baseline["frames"][i]["bones"], self.bind)
                for bone in ("Move_X", *MAPPING):
                    np.testing.assert_allclose(m[bone][:3, :3], turn @ b[bone][:3, :3], atol=1e-7)
                delta = pivot_position(m, self.bind, "torso_lower") - pivot_position(first, self.bind, "torso_lower")
                np.testing.assert_allclose(delta, [0, 0, 0] if i == 0 else [-12, 2.4, -24], atol=1e-7)

    def test_chest_yaw_reaches_torso_and_compensates_child_orientation(self):
        p, r, names, idx = fixture()
        rr = r.copy()
        rr[1:, idx["Chest"]] = Rotation.from_euler("y", 40, degrees=True).as_matrix()
        pp, _, _, _ = fixture(rr)
        baseline = self.clip(p, r, names)
        clip = self.clip(pp, rr, names)
        before = evaluate_frame(baseline["frames"][1]["bones"], self.bind)
        after = evaluate_frame(clip["frames"][1]["bones"], self.bind)
        self.assertGreater(Rotation.from_matrix(after["torso"][:3, :3] @ before["torso"][:3, :3].T).magnitude(), .6)
        np.testing.assert_allclose(after["left_arm"][:3, :3], before["left_arm"][:3, :3], atol=1e-7)

    def test_malformed_or_wrong_convention_rotations_fail(self):
        p, r, names, idx = fixture()
        for bad in (r[:1], r[..., :2], r * np.nan, r * 1.1, r * [-1, 1, 1]):
            with self.assertRaises(ValueError):
                self.clip(p, bad, names)
        wrong = r.copy()
        wrong[:, idx["LeftArm"]] = Rotation.from_euler("z", 90, degrees=True).as_matrix()
        with self.assertRaisesRegex(ValueError, "reference"):
            self.clip(p, wrong, names)

    def test_npz_modes_batch_and_fail_closed(self):
        p, r, names, idx = fixture()
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "sample.npz"
            np.savez(path, posed_joints=p[None], global_rot_mats=r[None])
            self.assertEqual(convert_npz(path)["converter"], "star-orientation-v3")
            self.assertEqual(convert_npz(path, retarget_mode="positions")["converter"], "star-facing-v2")
            np.savez(path, posed_joints=p, global_rot_mats=r * 2)
            with self.assertRaises(ValueError):
                convert_npz(path)
            self.assertEqual(convert_npz(path, retarget_mode="positions")["retarget"]["mode"], "positions")
            np.savez(path, posed_joints=p)
            self.assertIn("fallback_reason", convert_npz(path)["retarget"])
            with self.assertRaises(ValueError):
                convert_npz(path, retarget_mode="rotations")

    def test_quaternion_sign_continuity(self):
        p, r, names, idx = fixture(np.tile(np.eye(3), (181, 77, 1, 1)))
        axis = unit(p[0, idx["LeftHand"]] - p[0, idx["LeftForeArm"]])
        r[:, idx["LeftForeArm"]] = Rotation.from_rotvec(np.linspace(0, 2*np.pi, len(p))[:, None] * axis).as_matrix()
        p, _, _, _ = fixture(r)
        clip = self.clip(p, r, names)
        for bone in ("Move_X", *MAPPING):
            q = np.array([f["bones"][bone]["q"] for f in clip["frames"]])
            self.assertGreater(np.min(np.sum(q[1:] * q[:-1], axis=1)), .99)

    def test_diagnostic_pairs_are_auditable_and_explicitly_not_ai(self):
        from calibration import audit_motion
        from retarget_diagnostics import fixtures
        with tempfile.TemporaryDirectory() as folder:
            fixtures(folder)
            paths = list(Path(folder).glob('*_rotations.json'))
            self.assertEqual(len(paths), 3)
            for path in paths:
                clip = json.loads(path.read_text())
                self.assertTrue(clip["source"].startswith("synthetic-not-ai-"))
                self.assertEqual(audit_motion(path)["frames"], 81)
                report = json.loads(path.with_name(path.name.replace('_rotations.json', '.comparison.json')).read_text())
                self.assertLess(report["max_direction_vector_error"], 1e-7)
                self.assertLess(report["max_pelvis_displacement_error_pixels"], 1e-7)

    def test_rotation_audit_detects_changed_twist(self):
        from calibration import audit_motion
        p, r, names, idx = fixture()
        with tempfile.TemporaryDirectory() as folder:
            source, target = Path(folder) / 'source.npz', Path(folder) / 'clip.json'
            np.savez(source, posed_joints=p, global_rot_mats=r)
            clip = convert_npz(source, target)
            self.assertTrue(audit_motion(target, source=source)["source_comparison"]["matches_current_converter"])
            clip["frames"][1]["bones"]["head"]["q"] = Rotation.from_euler('y', 40, degrees=True).as_quat().tolist()
            target.write_text(json.dumps(clip))
            self.assertFalse(audit_motion(target, source=source)["source_comparison"]["matches_current_converter"])


if __name__ == "__main__":
    unittest.main()

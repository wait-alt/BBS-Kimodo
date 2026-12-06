import json
from pathlib import Path
import tempfile
import unittest

import numpy as np
from scipy.spatial.transform import Rotation

from calibration import audit_motion, calibration_clips, evaluate_frame, pivot_position
from star_bridge import convert_npz, load_profile
import test_bridge


class CalibrationTests(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.root = Path(self.folder.name)
        self.bind = load_profile()["bones"]

    def tearDown(self):
        self.folder.cleanup()

    def test_affine_translation_and_absolute_pivots(self):
        # An independent landmark with parent rotation and child channel shift.
        values = {"Move_X": {"q": Rotation.from_euler("y", 90, degrees=True).as_quat(), "t": [3, 2, 5]},
                  "left_arm": {"q": [0, 0, 0, 1], "t": [2, 0, 0]}}
        matrices = evaluate_frame(values, self.bind)
        actual = pivot_position(matrices, self.bind, "left_arm")
        pivot = np.array([0, 16, 0])
        rotated_relative = np.array([0, 6, 8])  # [-8,6,0] after +90 degree Y
        np.testing.assert_allclose(actual, pivot + [-3, 2, 5] + rotated_relative, atol=1e-7)

    def test_fixtures_separate_static_translation_yaw_and_reach(self):
        paths = calibration_clips(self.root)
        self.assertEqual(len(paths), 4)
        reports = {p.stem.rsplit("_", 1)[1]: audit_motion(p) for p in paths}
        self.assertIsNone(reports["neutral"]["face_vs_net_displacement_cosine"])
        self.assertAlmostEqual(reports["forward"]["face_vs_net_displacement_cosine"], 1.)
        np.testing.assert_allclose(reports["forward"]["pelvis_displacement_pixels"], [0, 0, -16])
        for kind in ("turn", "reach"):
            self.assertIsNone(reports[kind]["face_vs_net_displacement_cosine"])
        turn = json.loads(paths[2].read_text())
        matrices = evaluate_frame(turn["frames"][-1]["bones"], self.bind)
        np.testing.assert_allclose(matrices["head"][:3, :3] @ [0, 0, -1], [0, 0, 1], atol=1e-7)
        reach = json.loads(paths[3].read_text())
        matrices = evaluate_frame(reach["frames"][30]["bones"], self.bind)
        hand = pivot_position(matrices, self.bind, "left_arm_end")
        elbow = pivot_position(matrices, self.bind, "left_elbow")
        np.testing.assert_allclose((hand - elbow) / np.linalg.norm(hand - elbow), [0, 0, -1], atol=1e-7)

    def test_source_comparison_detects_old_forward_translation(self):
        fixture = test_bridge.BridgeTests()
        fixture.setUp()
        fixture.points[1:, :, 2] += 1
        source, target = self.root / "sample.npz", self.root / "sample.json"
        np.savez(source, posed_joints=fixture.points, mocap_frame_rate=30.)
        clip = convert_npz(source, target)
        self.assertTrue(audit_motion(target, source=source)["source_comparison"]["matches_current_converter"])
        self.assertEqual(clip["converter"], "star-facing-v2")
        self.assertEqual(clip["retarget"]["mode"], "positions")
        self.assertEqual(len(clip["source_npz_sha256"]), 64)
        for frame in clip["frames"]:
            frame["bones"]["Move_X"]["t"][2] *= -1
        target.write_text(json.dumps(clip))
        report = audit_motion(target, source=source)
        self.assertFalse(report["source_comparison"]["matches_current_converter"])
        self.assertLess(report["face_vs_net_displacement_cosine"], -.99)

    def test_source_root_restoration_audit_detects_wrong_offset_and_rotation(self):
        fixture = test_bridge.BridgeTests()
        fixture.setUp()
        source, target = self.root / "sample.npz", self.root / "restored.json"
        np.savez(source, posed_joints=fixture.points, mocap_frame_rate=30.)
        clip = convert_npz(source)
        offset = [8, 2, -3]
        for frame in clip["frames"]:
            frame["bones"]["Move_X"]["t"] = (np.asarray(frame["bones"]["Move_X"]["t"]) + offset).tolist()
        target.write_text(json.dumps(clip))
        check = lambda value: audit_motion(target, source=source, source_root_offset=value)["source_comparison"]
        self.assertFalse(check(offset)["matches_current_converter"])
        self.assertTrue(check(offset)["matches_declared_pipeline"])
        self.assertFalse(check([8, 2, -2])["matches_declared_pipeline"])
        clip["frames"][1]["bones"]["head"]["q"] = Rotation.from_euler("y", 15, degrees=True).as_quat().tolist()
        target.write_text(json.dumps(clip))
        self.assertFalse(check(offset)["matches_declared_pipeline"])
        with self.assertRaises(ValueError): check([float("nan"), 0, 0])

    def test_rendered_joint_directions_and_pelvis_follow_source_after_turns(self):
        from star_bridge import MAPPING, convert_positions, unit
        fixture = test_bridge.BridgeTests()
        fixture.setUp()
        for angle in (0, 65, -90, 180):
            with self.subTest(yaw=angle):
                points = fixture.points.copy()
                points[1:, fixture.index["LeftHand"]] = [.3, 1.2, .3]
                center = points[0, fixture.index["Hips"]].copy()
                yaw = Rotation.from_euler("y", angle, degrees=True).as_matrix()
                points = (points - center) @ yaw.T + center
                points[1:] += yaw @ [0., 0., 1.]
                clip = convert_positions(points, fixture.names, 30, load_profile())
                initial = evaluate_frame(clip["frames"][0]["bones"], self.bind)
                for source_frame, frame in zip(points, clip["frames"]):
                    matrices = evaluate_frame(frame["bones"], self.bind)
                    actual_delta = pivot_position(matrices, self.bind, "torso_lower") - pivot_position(initial, self.bind, "torso_lower")
                    expected_delta = (source_frame[fixture.index["Hips"]] - points[0, fixture.index["Hips"]]) * [-12, 12, -12]
                    np.testing.assert_allclose(actual_delta, expected_delta, atol=1e-7)
                    for bone, (start, end, child) in MAPPING.items():
                        if child is None:
                            continue
                        actual = pivot_position(matrices, self.bind, child) - pivot_position(matrices, self.bind, bone)
                        expected = (source_frame[fixture.index[end]] - source_frame[fixture.index[start]]) * [-1, 1, -1]
                        np.testing.assert_allclose(unit(actual), unit(expected), atol=1e-7)

    def test_backward_displacement_is_not_automatically_a_failure(self):
        path = calibration_clips(self.root)[1]
        clip = json.loads(path.read_text())
        for frame in clip["frames"]:
            frame["bones"]["Move_X"]["t"][2] *= -1
        path.write_text(json.dumps(clip))
        report = audit_motion(path)
        self.assertEqual(report["face_vs_net_displacement_cosine"], -1.)
        self.assertNotIn("source_comparison", report)

    def test_invalid_data_and_bind_fail_before_reporting(self):
        path = calibration_clips(self.root)[0]
        original = json.loads(path.read_text())
        for mutation in (lambda c: c["frames"][0]["bones"]["head"].update(q=[0, 0, 0, 0]),
                         lambda c: c["frames"][1].update(tick=0),
                         lambda c: c["frames"][0]["bones"].pop("head")):
            clip = json.loads(json.dumps(original))
            mutation(clip)
            path.write_text(json.dumps(clip))
            with self.assertRaises(ValueError):
                audit_motion(path)


if __name__ == "__main__":
    unittest.main()

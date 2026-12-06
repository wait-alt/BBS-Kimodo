import json
import tempfile
import unittest
from pathlib import Path

import numpy as np
from scipy.spatial.transform import Rotation
from star_bridge import MAPPING, convert_npz, convert_positions, load_profile, soma_names
from server import validate_request


class BridgeTests(unittest.TestCase):
    def setUp(self):
        self.profile = load_profile()
        self.names = soma_names(77)
        self.index = {name: i for i, name in enumerate(self.names)}
        self.points = np.zeros((3, 77, 3))
        sample = {
            "Hips": [0, 1, 0], "Spine1": [0, 1.1, 0], "Spine2": [0, 1.2, 0],
            "Neck1": [0, 1.5, 0], "Head": [0, 1.6, 0], "HeadEnd": [0, 1.8, 0],
            "LeftArm": [.3, 1.5, 0], "LeftForeArm": [.3, 1.2, 0], "LeftHand": [.3, .9, 0],
            "RightArm": [-.3, 1.5, 0], "RightForeArm": [-.3, 1.2, 0], "RightHand": [-.3, .9, 0],
            "LeftLeg": [.1, 1, 0], "LeftShin": [.1, .5, 0], "LeftFoot": [.1, 0, 0],
            "RightLeg": [-.1, 1, 0], "RightShin": [-.1, .5, 0], "RightFoot": [-.1, 0, 0]}
        for name, point in sample.items():
            self.points[:, self.index[name]] = point

    def convert(self, points=None):
        return convert_positions(self.points if points is None else points, self.names, 30., self.profile)

    def test_neutral_timing_and_finite(self):
        clip = self.convert()
        self.assertAlmostEqual(clip["frames"][1]["tick"], 2 / 3)
        for frame in clip["frames"]:
            for bone, value in frame["bones"].items():
                self.assertAlmostEqual(np.linalg.norm(value["q"]), 1.)
                self.assertTrue(np.isfinite(value["t"]).all())
                if bone in ("Move_X", "torso_lower", "torso", "head"):
                    np.testing.assert_allclose(Rotation.from_quat(value["q"]).as_matrix(), np.eye(3), atol=1e-7)

    def test_known_elbow_bend_and_unchanged_other_arm(self):
        self.points[1:, self.index["LeftHand"]] = [.3, 1.2, .3]
        clip = self.convert()
        for frame_index, frame in enumerate(clip["frames"]):
            globals_ = {"anchor": np.eye(3)}
            for bone in ["Move_X", *MAPPING]:
                parent = self.profile["bones"][bone]["parent"]
                globals_[bone] = globals_[parent] @ Rotation.from_quat(frame["bones"][bone]["q"]).as_matrix()
            for bone, (start, end, child) in MAPPING.items():
                if child is None:
                    continue
                rest = np.array(self.profile["bones"][child]["origin"]) - self.profile["bones"][bone]["origin"]
                expected = (self.points[frame_index, self.index[end]] - self.points[frame_index, self.index[start]]) * [-1, 1, -1]
                actual = globals_[bone] @ rest
                np.testing.assert_allclose(actual / np.linalg.norm(actual), expected / np.linalg.norm(expected), atol=1e-7)

    def test_pelvis_pivot_correction_and_root_displacement(self):
        yaw = Rotation.from_euler("y", 80, degrees=True).as_matrix()
        center = self.points[0, self.index["Hips"]].copy()
        self.points[1:] = (self.points[1:] - center) @ yaw.T + center + [1, .2, 2]
        clip = self.convert()
        value = clip["frames"][1]["bones"]["Move_X"]
        r = Rotation.from_quat(value["q"]).as_matrix()
        offset = np.array([0., -4., 0.])
        actual = np.array(value["t"]) * [-1, 1, 1] + r @ offset - offset
        np.testing.assert_allclose(actual, [-12, 2.4, -24], atol=1e-7)

    def test_forward_motion_and_reach_match_face_after_turn(self):
        for angle in (0, 65, -90, 180):
            with self.subTest(yaw=angle):
                yaw = Rotation.from_euler("y", angle, degrees=True).as_matrix()
                points = self.points.copy()
                center = points[0, self.index["Hips"]].copy()
                points[1:, self.index["LeftHand"]] = [.3, 1.2, .3]
                points = (points - center) @ yaw.T + center
                forward = yaw @ np.array([0., 0., 1.])
                points[1:] += forward
                clip = self.convert(points)
                frame = clip["frames"][1]["bones"]
                pelvis = Rotation.from_quat(frame["Move_X"]["q"]).as_matrix()
                face = pelvis @ [0., 0., -1.]
                expected = forward * [-1, 1, -1]
                np.testing.assert_allclose(face, expected, atol=1e-7)
                offset = np.array([0., -4., 0.])
                displacement = np.array(frame["Move_X"]["t"]) * [-1, 1, 1] + pelvis @ offset - offset
                np.testing.assert_allclose(displacement, face * 12, atol=1e-7)
                arm = pelvis
                for bone in ("torso_lower", "torso", "left_arm", "left_elbow"):
                    arm = arm @ Rotation.from_quat(frame[bone]["q"]).as_matrix()
                rest = np.array(self.profile["bones"]["left_arm_end"]["origin"]) - self.profile["bones"]["left_elbow"]["origin"]
                reach = arm @ rest
                np.testing.assert_allclose(reach / np.linalg.norm(reach), face, atol=1e-7)

    def test_reject_bad_input(self):
        for bad in (self.points[:1], self.points * np.nan, self.points[:, :30]):
            with self.assertRaises(ValueError):
                self.convert(bad)
        collapsed = self.points.copy()
        collapsed[:, self.index["LeftHand"]] = collapsed[:, self.index["LeftForeArm"]]
        with self.assertRaises(ValueError):
            self.convert(collapsed)
        for fps in (0., float("nan"), 1000.):
            with self.assertRaises(ValueError):
                convert_positions(self.points, self.names, fps, self.profile)
        with self.assertRaises(ValueError):
            # At 1 FPS, 3,602 samples span 3,601 seconds and exceed the
            # 3,600-second limit. 3,601 samples are exactly 3,600 seconds
            # and are valid under the BBS-tick contract.
            convert_positions(np.repeat(self.points[:1], 3602, axis=0), self.names, 1., self.profile)
        displaced = self.points.copy()
        displaced[1:] += [1000, 0, 0]
        with self.assertRaises(ValueError):
            self.convert(displaced)

    def test_npz_roundtrip_and_batch_rejection(self):
        with tempfile.TemporaryDirectory() as folder:
            source = Path(folder) / "motion.npz"
            target = Path(folder) / "motion.json"
            np.savez(source, posed_joints=self.points[None], mocap_frame_rate=30.)
            clip = convert_npz(source, target)
            self.assertEqual(json.loads(target.read_text()), clip)
            np.savez(source, posed_joints=np.stack([self.points, self.points]))
            with self.assertRaises(ValueError):
                convert_npz(source, target)

    def test_service_request_limits(self):
        self.assertEqual(validate_request({"prompt": "walk"})["duration"], 4)
        for duration in (1 / 20, 1, 30, 60, 3600):
            self.assertEqual(validate_request({"prompt": "walk", "duration": duration})["duration"], duration)
        for bad in ({}, [], {"prompt": "walk", "duration": float("nan")},
                    {"prompt": "walk", "duration": 1 / 30}, {"prompt": "walk", "duration": 3601},
                    {"prompt": "walk", "seed": True}, {"prompt": "walk", "steps": 999}):
            with self.assertRaises(ValueError):
                validate_request(bad)


if __name__ == "__main__":
    unittest.main(verbosity=2)

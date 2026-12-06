"""Edited FK fixtures are synthetic edits of the shipped real walk, not game captures."""
import copy
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import numpy as np
from scipy.spatial.transform import Rotation

from continuation import validate_continuation, reconstruct, history_fit, model_arguments, convert_continuation, transition_new_frames
from server import validate_request


def edited_history():
    motion = json.loads((Path(__file__).parent / "examples/star_walk_rotation.json").read_text())
    data = {"schema": "bbs-kimodo-continuation/1", "rig": "star-3.6-welded-thick",
            "join_tick": motion["frames"][-1]["tick"], "snapshot_sha256": "a" * 64,
            "frames": [{"bones": copy.deepcopy(f["bones"])} for f in motion["frames"][-10:]]}
    for i, f in enumerate(data["frames"]):
        f["bones"]["left_arm"]["q"] = (Rotation.from_quat(f["bones"]["left_arm"]["q"]) * Rotation.from_euler("x", 25 + i, degrees=True)).as_quat().tolist()
        f["bones"]["Move_X"]["q"] = (Rotation.from_euler("y", 24, degrees=True) * Rotation.from_quat(f["bones"]["Move_X"]["q"])).as_quat().tolist()
        f["bones"]["Move_X"]["t"] = (np.asarray(f["bones"]["Move_X"]["t"]) + [8, 2, -3]).tolist()
    data["snapshot_sha256"] = hashlib.sha256(json.dumps(data["frames"], sort_keys=True).encode()).hexdigest()
    return data


class ContinuationTests(unittest.TestCase):
    def test_transition_duration_validation_and_default_compatibility(self):
        data = edited_history()
        self.assertEqual(validate_continuation(data)["transition_seconds"], 10 / 30)
        for value in (True, None, "0.5", -.001, 2.001, float("nan"), float("inf")):
            with self.subTest(value=value), self.assertRaises(ValueError):
                validate_request(dict(prompt="walk", continuation=dict(data, transition_seconds=value)))
        for value in (0, .01, .1, .8, 2):
            self.assertEqual(validate_request(dict(prompt="walk", continuation=dict(data, transition_seconds=value)))["continuation"]["transition_seconds"], value)

    def test_transition_zero_exact_preservation_and_variable_windows(self):
        data = edited_history(); before = copy.deepcopy(data)
        raw = [{"bones": copy.deepcopy(f["bones"])} for f in data["frames"] * 6]
        for seconds, count in ((0, 0), (.001, 2), (.1, 3), (.8, 24), (2, 60)):
            frames = copy.deepcopy(raw)
            info = transition_new_frames(frames, dict(data, transition_seconds=seconds))
            self.assertEqual(info["frames"], count)
            self.assertEqual(info["requested_seconds"], seconds)
            self.assertEqual(info["duration_seconds"], count / 30)
            self.assertEqual(info["enabled"], count > 0)
            self.assertEqual(frames[max(0, count - 1):], raw[max(0, count - 1):])
            if count:
                self.assertNotEqual(frames[0], raw[0])
                for frame in frames:
                    for value in frame["bones"].values():
                        self.assertAlmostEqual(np.linalg.norm(value["q"]), 1, places=6)
            self.assertEqual(data, before)
        short = copy.deepcopy(raw[:5])
        self.assertEqual(transition_new_frames(short, dict(data, transition_seconds=2))["frames"], 5)
        self.assertEqual(short[-1], raw[4])
        # Rounding follows the 30 FPS grid, including half frames.
        self.assertEqual(transition_new_frames(copy.deepcopy(raw), dict(data, transition_seconds=3.5/30))["frames"], 4)

    def test_convert_disabled_transition_matches_raw_and_custom_metadata(self):
        data = edited_history(); history, _, _ = reconstruct(data)
        with tempfile.TemporaryDirectory() as folder:
            folder = Path(folder); npz = folder / "motion.npz"
            np.savez(npz, posed_joints=history["posed_joints"], global_rot_mats=history["global_rot_mats"])
            for seconds in (0, .1, 2):
                output = folder / f"result-{seconds}.json"
                clip = convert_continuation(npz, dict(data, transition_seconds=seconds), output)
                raw = json.loads(output.with_suffix('.raw.json').read_text())
                self.assertEqual(clip['continuation']['transition_seconds'], seconds)
                transition = clip['continuation']['report']['transition']
                count = transition['frames']
                self.assertEqual(clip['frames'][max(0, count-1):], raw['frames'][max(0, count-1):])
                self.assertEqual(count, {0:0, .1:3, 2:10}[seconds])

    def test_inverse_preserves_manual_rotation_translation_and_legal_bones(self):
        data = edited_history()
        history, base, report = reconstruct(data)
        fit = history_fit(data, history["posed_joints"], history["global_rot_mats"], history, base)
        self.assertLess(fit["max_rotation_error_degrees"], 1e-4)
        self.assertLess(fit["max_root_error_pixels"], 1e-4)
        self.assertEqual(report["source"], "edited-film-curves")
        r = history["global_rot_mats"]
        np.testing.assert_allclose(r @ r.transpose(0, 1, 3, 2), np.broadcast_to(np.eye(3), r.shape), atol=1e-6)
        reference = json.loads((Path(__file__).parent / "profiles/soma77_fk_reference.json").read_text())
        idx = {n: i for i, n in enumerate(reference["names"])}
        neutral = np.asarray(reference["neutral_joints"])
        for j, parent in enumerate(reference["parents"]):
            if parent is not None:
                lengths = np.linalg.norm(history["posed_joints"][:, j] - history["posed_joints"][:, idx[parent]], axis=1)
                np.testing.assert_allclose(lengths, np.linalg.norm(neutral[j] - neutral[idx[parent]]), atol=1e-6)

    def test_reject_invalid_history_and_incompatible_requests(self):
        data = edited_history()
        for mutate in (lambda d: d.update(snapshot_sha256="bad"), lambda d: d.update(join_tick=1),
                       lambda d: d["frames"][0]["bones"]["left_arm"]["t"].__setitem__(0, 1),
                       lambda d: d["frames"][0]["bones"]["head"]["q"].__setitem__(0, float("nan")),
                       lambda d: d["frames"][0]["bones"].pop("head")):
            invalid = copy.deepcopy(data); mutate(invalid)
            with self.assertRaises(ValueError): validate_continuation(invalid)
        self.assertIsNone(validate_continuation(None))
        payload = {"prompt": "walk", "duration": 2, "continuation": data}
        self.assertEqual(validate_request(payload)["continuation"]["snapshot_sha256"], data["snapshot_sha256"])
        with self.assertRaises(ValueError): validate_request(dict(payload, root_correction=True))
        with self.assertRaises(ValueError):
            validate_request(dict(payload, segments=[{"prompt": "walk", "end": 2}]))

    def test_native30_constraints_crop_device_and_roundtrip(self):
        import torch
        from kimodo.skeleton import SOMASkeleton30
        generator = type("Generator", (), {"skeleton": SOMASkeleton30()})()
        device = "cuda:0" if torch.cuda.is_available() else "cpu"
        generator.skeleton.to(device=device)
        arguments, _, _, report = model_arguments(edited_history(), generator, device)
        self.assertEqual(report["model_joints"], 30)
        self.assertLess(report["native_history_fit"]["max_rotation_error_degrees"], .001)
        for constraint in arguments["constraint_lst"]:
            cropped = constraint.crop_move(0, 8)
            self.assertEqual(cropped.frame_indices.device, cropped.global_joints_positions.device)
        from collections import defaultdict
        values, indices = defaultdict(list), defaultdict(list)
        arguments["constraint_lst"][0].crop_move(0, 8).update_constraints(values, indices)
        self.assertEqual(tuple(indices["global_joints_rots"][0].shape), (8 * 30, 2))
        np.testing.assert_allclose(values["global_joints_rots"][0].cpu().numpy(),
                                   arguments["constraint_lst"][0].global_joints_rots[:8].reshape(-1, 3, 3).cpu().numpy())

    def test_convert_root_baseline_seam_and_metadata(self):
        data = edited_history(); history, _, _ = reconstruct(data)
        with tempfile.TemporaryDirectory() as folder:
            folder = Path(folder); npz = folder / "motion.npz"
            np.savez(npz, posed_joints=history["posed_joints"], global_rot_mats=history["global_rot_mats"])
            np.savez(folder / "predicted_history.npz", posed_joints=history["posed_joints"], global_rot_mats=history["global_rot_mats"])
            clip = convert_continuation(npz, data, folder / "result.json")
            raw = json.loads((folder / "result.raw.json").read_text())
            np.testing.assert_allclose(raw["frames"][0]["bones"]["Move_X"]["t"], data["frames"][0]["bones"]["Move_X"]["t"], atol=1e-5)
            expected = 2 * np.asarray(data["frames"][-1]["bones"]["Move_X"]["t"]) - data["frames"][-2]["bones"]["Move_X"]["t"]
            np.testing.assert_allclose(clip["frames"][0]["bones"]["Move_X"]["t"], expected, atol=1e-5)
            self.assertEqual(clip["continuation"]["added_frames"], 10)
            report = clip["continuation"]["report"]
            self.assertFalse(report["exact_seam"])
            self.assertLess(report["predicted_history_fit"]["max_rotation_error_degrees"], .001)
            self.assertTrue(np.isfinite(report["join_root_velocity_delta_pixels_per_second"]))

    def test_transition_preserves_history_and_raw_tail_and_bounds_first_step(self):
        data = edited_history(); before = copy.deepcopy(data)
        frames = [{"bones": copy.deepcopy(f["bones"])} for f in data["frames"] * 2]
        old = copy.deepcopy(frames)
        info = transition_new_frames(frames, data)
        self.assertEqual(data, before)
        self.assertEqual(frames[9:], old[9:])
        self.assertFalse(info["history_modified"])
        for bone in frames[0]["bones"]:
            delta = Rotation.from_quat(data["frames"][-1]["bones"][bone]["q"]).inv() * Rotation.from_quat(frames[0]["bones"][bone]["q"])
            self.assertLessEqual(np.degrees(delta.magnitude()), 10.00001)
            for frame in frames:
                self.assertAlmostEqual(np.linalg.norm(frame["bones"][bone]["q"]), 1, places=6)

    def test_generation_slices_only_temporal_arrays(self):
        import torch
        from generate_motion import generate
        from kimodo.skeleton import SOMASkeleton30
        data = edited_history(); source, _, _ = reconstruct(data)
        class Fixture:
            fps = 30
            skeleton = SOMASkeleton30()
            def __call__(self, prompts, lengths, **kwargs):
                self.lengths = lengths
                return {k: np.tile(v[:1], (1, lengths[0], *([1] * (v.ndim-1)))) for k, v in source.items()} | {"mocap_frame_rate": 30.}
        fixture = Fixture()
        with tempfile.TemporaryDirectory() as folder, patch("kimodo.load_model", return_value=fixture), patch.object(torch.cuda, "is_available", return_value=False):
            path = Path(folder) / "motion.npz"
            metrics = generate("walk", 2, 42, 50, "fixture", path, continuation=data)
            self.assertEqual(fixture.lengths, [70]); self.assertEqual(metrics["frames"], 60)
            with np.load(path) as result: self.assertEqual(result["posed_joints"].shape, (60,77,3))
            with np.load(path.with_name("predicted_history.npz")) as result: self.assertEqual(result["posed_joints"].shape, (10,77,3))


if __name__ == "__main__": unittest.main()

"""Synthetic edits of shipped motion: no fixture here is a new AI prediction."""
import copy
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from collections import defaultdict

import numpy as np

from native_conditions import validate_conditions, reconstruct, reconstruct_track, model_arguments, convert_native, lock_native_output, correct_source_times
from continuation import BONES
from server import validate_request


def conditions():
    from test_continuation import edited_history
    old = edited_history()
    return {"schema": "bbs-kimodo-native-conditions/1", "rig": old["rig"], "snapshot_sha256": old["snapshot_sha256"],
            "start_tick": 100., "end_tick": 140., "samples": [
                dict(frame_index=i, pose=i != 30, root=True, bones=copy.deepcopy(old["frames"][slot]["bones"]))
                for i, slot in ((0, 0), (30, 4), (59, 9))]}


class NativeConditionsTests(unittest.TestCase):
    def test_freeze_never_injects_global_constraints_beside_authored_keys(self):
        import sys
        sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "kimodo-main"))
        from kimodo.skeleton import SOMASkeleton77
        from test_limb_freeze import protection
        data=conditions();data["local_protection"]=protection()
        generator=type("Generator",(),{"fps":30,"skeleton":SOMASkeleton77()})()
        args,report=model_arguments(data,2,generator,"cpu")
        self.assertEqual(len(args["constraint_lst"]),2)
        self.assertTrue(all(getattr(c,"name","")!="bbs-local-guidance" for c in args["constraint_lst"]))
        self.assertEqual(report["local_protection"]["guidance"],"local-output-merge")
        self.assertFalse(report["local_protection"]["world_lock"])

    def test_late_track_uses_common_origin(self):
        data = conditions()
        for sample in data["samples"]: sample["pose"] = False
        for i,sample in enumerate(data["samples"]):
            sample["bones"]["Move_X"]["t"] = [100.+16*i,4.,-50.+8*i]
        data["samples"][0]["root"] = False
        all_motion, base, _ = reconstruct(data)
        root_motion, root_base, _ = reconstruct_track(data,"root")
        np.testing.assert_allclose(root_base,base)
        np.testing.assert_allclose(root_motion["root_positions"],all_motion["root_positions"][1:],atol=1e-6)
        self.assertGreater(np.linalg.norm(root_motion["root_positions"][0]-all_motion["root_positions"][0]),.1)

    def test_fractional_colliding_keys_correct_neighbours_and_respect_disabled_tracks(self):
        from scipy.spatial.transform import Rotation
        data = conditions()
        neutral = {bone: {"q":[0.,0.,0.,1.],"t":[0.,0.,0.]} for bone in data["samples"][0]["bones"]}
        clip = {"source":"fixture", "frames":[{"tick":float(t),"bones":copy.deepcopy(neutral)} for t in np.linspace(0,40,60)]}
        keys=[]
        for tick, angle in ((120.1,20.),(120.2,21.)):
            bones=copy.deepcopy(neutral)
            bones["right_arm"]["q"]=Rotation.from_euler("x",angle,degrees=True).as_quat().tolist()
            bones["Move_X"]["t"]=[5.+angle/20,0.,-2.]
            keys.append(dict(frame_index=30,source_tick=tick,pose=True,root=True,bones=bones))
        data["exact_samples"]=keys
        data["samples"]=[dict(data["samples"][0],pose=False,root=False,bones=copy.deepcopy(neutral)),keys[0]]
        data=validate_conditions(data,2)
        before=copy.deepcopy(data)
        report=correct_source_times(clip,data)
        self.assertEqual(data,before)
        self.assertEqual(len(clip["full_body_key_ticks"]),2)
        self.assertLess(report["max_pose_error_degrees"],1e-6)
        self.assertLess(report["max_root_xz_error_pixels"],1e-6)
        rotations=Rotation.from_quat([f["bones"]["right_arm"]["q"] for f in clip["frames"]])
        changes=np.degrees((rotations[:-1].inv()*rotations[1:]).magnitude())
        self.assertLess(changes.max(),3.)
        self.assertGreater(sum(np.linalg.norm(f["bones"]["Move_X"]["t"])>.1 for f in clip["frames"]),20)
        data["samples"]=[dict(data["samples"][0],pose=False,root=False)]
        data["exact_samples"]=[]
        other={"source":"fixture", "frames":[{"tick":float(t),"bones":copy.deepcopy(neutral)} for t in np.linspace(0,40,60)]}
        correct_source_times(other,data)
        self.assertEqual(other["full_body_key_ticks"],[])
        for f in other["frames"]: self.assertEqual(f["bones"],neutral)

    def test_validation_and_mode_compatibility(self):
        data = conditions(); before = copy.deepcopy(data)
        normalized = validate_conditions(data, 2)
        self.assertEqual(data, before)
        self.assertEqual(normalized["samples"][-1]["frame_index"], 59)
        request = dict(prompt="walk", duration=2, native_conditions=data,
                       segments=[dict(prompt="walk", end=1), dict(prompt="turn", end=2)])
        self.assertEqual(validate_request(request)["native_conditions"], normalized)
        for field, value in (("root_correction", True), ("continuation", {}), ("path", {})):
            with self.subTest(field=field), self.assertRaises(ValueError):
                validate_request(dict(request, **{field: value}))
        invalid = []
        for path, value in (("frame_index", True), ("frame_index", 60), ("frame_index", -1),
                            ("frame_index", 0), ("pose", 1), ("root", None), ("bones", {})):
            bad = copy.deepcopy(data); bad["samples"][1][path] = value; invalid.append(bad)
        for field, value in (("end_tick", 141), ("start_tick", float("nan")), ("snapshot_sha256", "x")):
            invalid.append(dict(data, **{field: value}))
        bad = copy.deepcopy(data); bad["samples"][0]["frame_index"] = 1; invalid.append(bad)
        bad = copy.deepcopy(data); bad["samples"][1]["bones"]["head"]["q"] = [0, 0, 0, 0]; invalid.append(bad)
        bad = copy.deepcopy(data); bad["samples"][1]["bones"]["head"]["t"] = [0, 1, 0]; invalid.append(bad)
        for bad in invalid:
            with self.subTest(bad=bad), self.assertRaises(ValueError): validate_conditions(bad, 2)

    def test_partial_mapping_is_expanded_and_only_mapped_semantics_are_required(self):
        data = conditions()
        selected = {"Move_X", "left_arm"}
        for sample in data["samples"]:
            sample["bones"] = {bone: value for bone, value in sample["bones"].items() if bone in selected}
            if sample["pose"]:
                sample["pose_semantics"] = sorted(selected)
                sample["pose_source_tick"] = 100. + sample["frame_index"] * 40. / 59.
                sample["pose_bones"] = copy.deepcopy(sample["bones"])
            if sample["root"]:
                sample["root_source_tick"] = 100. + sample["frame_index"] * 40. / 59.
                sample["root_bones"] = {"Move_X": copy.deepcopy(sample["bones"]["Move_X"])}

        normalized = validate_conditions(data, 2)
        for sample in normalized["samples"]:
            self.assertEqual(set(sample["bones"]), BONES)
            self.assertEqual(set(sample.get("pose_bones", sample["bones"])), BONES)
            self.assertEqual(set(sample.get("root_bones", sample["bones"])), BONES)
            self.assertEqual(sample["bones"]["head"]["q"], [0., 0., 0., 1.])

        for sample in data["samples"]:
            if sample["pose"]:
                sample["pose_semantics"] = ["left_arm"]
                sample["bones"].pop("left_arm")
                sample["pose_bones"].pop("left_arm")
        with self.assertRaisesRegex(ValueError, "missing mapped bones: left_arm"):
            validate_conditions(data, 2)

    def test_legacy_soma_semantic_keys_are_normalized_for_pose_and_exact_tracks(self):
        from scipy.spatial.transform import Rotation
        data = conditions()
        target = Rotation.from_euler("y", 29, degrees=True).as_quat().tolist()
        value = {"q": target, "t": [0., 0., 0.]}
        sample = data["samples"][0]
        sample["pose"] = True
        sample["pose_semantics"] = ["Move_X", "left_arm"]
        sample["bones"]["soma:LeftHand"] = copy.deepcopy(value)
        sample["pose_source_tick"] = data["start_tick"]
        sample["pose_bones"] = copy.deepcopy(sample["bones"])
        exact = dict(frame_index=10, source_tick=106.5, pose_source_tick=106.5,
                     pose=True, root=False, pose_semantics=["Move_X", "left_arm"],
                     bones=copy.deepcopy(data["samples"][0]["bones"]))
        exact["bones"]["soma:RightFoot"] = copy.deepcopy(value)
        exact["pose_bones"] = copy.deepcopy(exact["bones"])
        data["exact_samples"] = [exact]

        normalized = validate_conditions(data, 2)
        self.assertNotIn("soma:LeftHand", normalized["samples"][0]["bones"])
        self.assertEqual(normalized["samples"][0]["pose_soma"]["LeftHand"]["q"], target)
        self.assertNotIn("soma:RightFoot", normalized["exact_samples"][0]["pose_bones"])
        self.assertEqual(normalized["exact_samples"][0]["pose_soma"]["RightFoot"]["q"], target)
        invalid = conditions()
        invalid["samples"][1]["bones"]["soma:NotAJoint"] = copy.deepcopy(value)
        with self.assertRaisesRegex(ValueError, "Invalid native mapped bone"):
            validate_conditions(invalid, 2)

    def test_target_profile_contract_is_preserved_and_rejects_ambiguous_profiles(self):
        data=conditions();contract=dict(schema="bbs-kimodo-target-profile/1",profile_sha256="a"*64,backend="bobj",mode="canonical-retarget")
        data["target_profile"]=contract
        self.assertEqual(validate_conditions(data,2)["target_profile"],contract)
        for field,value in (("schema","wrong"),("profile_sha256","bad"),("backend","geo"),("mode","direct-drive")):
            bad=copy.deepcopy(data);bad["target_profile"][field]=value
            with self.subTest(field=field), self.assertRaises(ValueError): validate_conditions(bad,2)

    def test_real_native_constraints_cropping_rotations_and_toggle_independence(self):
        import torch
        from kimodo.skeleton import SOMASkeleton30
        device = "cuda:0" if torch.cuda.is_available() else "cpu"
        generator = type("Generator", (), {"fps": 30, "skeleton": SOMASkeleton30().to(device=device)})()
        data = conditions()
        args, report = model_arguments(data, 2, generator, device)
        self.assertLess(report["native_fit"]["max_rotation_error_degrees"], .001)
        self.assertEqual(report["pose_frames"], [0, 59]); self.assertEqual(report["root_frames"], [0, 30, 59])
        pose, root = args["constraint_lst"]
        cropped = pose.crop_move(30, 60)
        self.assertEqual(cropped.frame_indices.cpu().tolist(), [29])
        self.assertEqual(cropped.frame_indices.device, cropped.global_joints_positions.device)
        values, indices = defaultdict(list), defaultdict(list)
        cropped.update_constraints(values, indices)
        self.assertEqual(len(indices["global_joints_rots"]), 1)
        self.assertEqual(indices["global_joints_rots"][0].shape[0], 12)
        self.assertTrue(report["full_body_rotations_conditioned"])
        self.assertEqual(root.crop_move(30, 60).frame_indices.cpu().tolist(), [0, 29])
        for s in data["samples"]: s["pose"] = False
        args, report = model_arguments(data, 2, generator, device)
        self.assertEqual(report["pose_frames"], [])
        self.assertEqual(len(args["constraint_lst"]), 1)
        self.assertNotIn("first_heading_angle", args)
        data["samples"] = [dict(data["samples"][0], root=False)]
        args, _ = model_arguments(data, 2, generator, device)
        self.assertEqual(args["constraint_lst"], [])

    def test_single_pose_key_is_a_valid_exact_full_body_lock(self):
        import torch
        from kimodo.skeleton import SOMASkeleton30
        data = conditions()
        data["samples"] = [dict(data["samples"][0], pose=True, root=False)]
        device = "cuda:0" if torch.cuda.is_available() else "cpu"
        generator = type("Generator", (), {"fps": 30, "skeleton": SOMASkeleton30().to(device=device)})()
        args, report = model_arguments(data, 2, generator, device)
        self.assertEqual(report["pose_frames"], [0])
        self.assertEqual(len(args["constraint_lst"]), 1)
        pose = args["constraint_lst"][0]
        self.assertEqual(len(pose.frame_indices), 1)
        source, _, _ = reconstruct(data)
        generated = {key: np.repeat(value[:1], 60, axis=0) for key, value in source.items()}
        generated["foot_contacts"] = np.zeros((60,6),dtype=np.float32)
        lock_report = lock_native_output(generated, data, 2)
        self.assertTrue(lock_report["exact"])
        self.assertEqual(lock_report["frames"], [0])
        np.testing.assert_allclose(generated["posed_joints"][0], source["posed_joints"][0], atol=1e-6)
        np.testing.assert_allclose(generated["global_rot_mats"][0], source["global_rot_mats"][0], atol=1e-6)
        data["samples"] = [dict(data["samples"][0], pose=False, root=True)]
        args, report = model_arguments(data, 2, generator, device)
        self.assertEqual(report["root_frames"], [0])
        self.assertEqual(len(args["constraint_lst"][0].frame_indices), 1)

    def test_mapped_hand_and_foot_rotations_reach_full_body_conditions(self):
        import torch
        from scipy.spatial.transform import Rotation
        from kimodo.skeleton import SOMASkeleton30
        data = conditions()
        for sample in data["samples"]:
            if sample["pose"]:
                sample["pose_semantics"] = ["Move_X", "left_arm"]
        data["samples"][0]["pose_source_tick"] = 100.
        data["samples"][0]["pose_soma"] = {
            "LeftHand": {"q": Rotation.from_euler("y", 32, degrees=True).as_quat().tolist(), "t": [0., 0., 0.]},
            "RightFoot": {"q": Rotation.from_euler("x", -18, degrees=True).as_quat().tolist(), "t": [0., 0., 0.]},
        }
        data = validate_conditions(data, 2)
        generator = type("Generator", (), {"fps": 30, "skeleton": SOMASkeleton30()})()
        args, report = model_arguments(data, 2, generator, "cpu")
        pose = args["constraint_lst"][0]
        names = generator.skeleton.bone_order_names
        rest_local = torch.eye(3).expand(1, 30, 3, 3)
        rest_rotations, _, _ = generator.skeleton.fk(rest_local, torch.zeros((1, 3)))
        for joint, euler, axis in (("LeftHand", 32, "y"), ("RightFoot", -18, "x")):
            target = torch.as_tensor(Rotation.from_euler(axis, euler, degrees=True).as_matrix(),
                                     dtype=pose.global_joints_rots.dtype) @ rest_rotations[0, names.index(joint)]
            torch.testing.assert_close(pose.global_joints_rots[0, names.index(joint)], target)
        self.assertEqual(report["mapped_rotation_joints_conditioned"], ["Hips", "LeftArm", "LeftHand", "RightFoot"])
        values, indices = defaultdict(list), defaultdict(list)
        pose.update_constraints(values, indices)
        self.assertEqual(indices["global_joints_rots"][0].shape[0], 6)

        from kimodo.skeleton import SOMASkeleton77
        generator77 = type("Generator", (), {"fps": 30, "skeleton": SOMASkeleton77()})()
        args77, report77 = model_arguments(data, 2, generator77, "cpu")
        self.assertLess(report77["native_fit"]["max_rotation_error_degrees"], 15)
        pose77 = args77["constraint_lst"][0]
        rest_local77 = torch.eye(3).expand(1, 77, 3, 3)
        rest_rotations77, _, _ = generator77.skeleton.fk(rest_local77, torch.zeros((1, 3)))
        for joint, euler, axis in (("LeftHand", 32, "y"), ("RightFoot", -18, "x")):
            target = torch.as_tensor(Rotation.from_euler(axis, euler, degrees=True).as_matrix(),
                                     dtype=pose77.global_joints_rots.dtype) @ rest_rotations77[
                                         0, generator77.skeleton.bone_order_names.index(joint)]
            torch.testing.assert_close(pose77.global_joints_rots[0, generator77.skeleton.bone_order_names.index(joint)], target)
        source, _, _ = reconstruct(data)
        generated = {key: np.repeat(value[:1], 60, axis=0) for key, value in source.items()}
        generated["foot_contacts"] = np.zeros((60, 6), dtype=np.float32)
        lock_report = lock_native_output(generated, data, 2)
        self.assertTrue(lock_report["enabled"])
        self.assertEqual(generated["posed_joints"].shape, (60, 77, 3))

    def test_exact_mapped_soma_rotation_is_written_back_at_source_tick(self):
        from scipy.spatial.transform import Rotation
        data = conditions()
        target = Rotation.from_euler("z", 41, degrees=True).as_quat().tolist()
        data["exact_samples"] = [dict(frame_index=10, source_tick=106.5, pose_source_tick=106.5, pose=True, root=False,
            bones=copy.deepcopy(data["samples"][0]["bones"]), soma={}, pose_soma={
                "LeftHand": {"q": target, "t": [0., 0., 0.]}})]
        data = validate_conditions(data, 2)
        clip = {"source": "fixture", "frames": [{"tick": float(t), "bones": copy.deepcopy(data["samples"][0]["bones"])}
                                                     for t in np.linspace(0, 40, 60)]}
        correct_source_times(clip, data)
        exact = next(frame for frame in clip["frames"] if abs(frame["tick"] - 6.5) < 1e-5)
        np.testing.assert_allclose(exact["soma"]["LeftHand"]["q"], target, atol=1e-6)

    def test_export_restores_nonzero_root_without_forcing_source_motion(self):
        data = conditions()
        for s in data["samples"]: s["pose"] = True
        motion, _, _ = reconstruct(data)
        # Constant segments put the three samples at exactly their native indices.
        indices = np.array([0] * 30 + [1] * 29 + [2])
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "motion.npz"
            np.savez(path, posed_joints=motion["posed_joints"][indices], global_rot_mats=motion["global_rot_mats"][indices])
            clip = convert_native(path, data, 2, Path(folder) / "star.json")
            for s in data["samples"]:
                np.testing.assert_allclose(clip["frames"][s["frame_index"]]["bones"]["Move_X"]["t"], s["bones"]["Move_X"]["t"], atol=1e-5)
            self.assertLess(clip["native_conditions"]["report"]["max_pose_error_degrees"], .001)
            self.assertTrue(clip["native_conditions"]["report"]["exact_lock"])
            shifted = motion["posed_joints"][indices].copy(); shifted[:, :, 0] += .25
            np.savez(path, posed_joints=shifted, global_rot_mats=motion["global_rot_mats"][indices])
            changed = convert_native(path, data, 2, Path(folder) / "changed.json")
            self.assertEqual(changed["native_conditions"]["report"]["max_root_xz_error_pixels"], 0)

    def test_conditions_reach_generator_with_multiple_prompts(self):
        import torch
        from kimodo.skeleton import SOMASkeleton30
        from generate_motion import generate
        data = conditions(); source, _, _ = reconstruct(data)
        class Fixture:
            fps = 30
            skeleton = SOMASkeleton30()
            def __call__(self, prompts, lengths, **kwargs):
                self.kwargs, self.prompts, self.lengths = kwargs, prompts, lengths
                return {**{k: np.repeat(v[:1], 60, axis=0)[None] for k, v in source.items()}, "foot_contacts": np.zeros((1,60,6),dtype=np.float32)}
        fixture = Fixture()
        with tempfile.TemporaryDirectory() as folder, patch("kimodo.load_model", return_value=fixture), patch.object(torch.cuda, "is_available", return_value=False):
            metrics = generate("walk", 2, 42, 10, "fixture", Path(folder) / "motion.npz",
                native_conditions=data, segments=[dict(prompt="walk", end=1), dict(prompt="turn", end=2)])
            self.assertEqual(fixture.prompts, ["walk", "turn"])
            self.assertEqual(fixture.lengths, [31, 29])
            self.assertEqual(len(fixture.kwargs["constraint_lst"]), 2)
            self.assertEqual(metrics["native_conditions"]["pose_frames"], [0, 59])


if __name__ == "__main__": unittest.main()

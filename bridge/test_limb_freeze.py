"""Local-track semantics: synthetic motion, no AI quality claim."""
import copy
import unittest
from unittest.mock import patch

import numpy as np
from scipy.spatial.transform import Rotation

from continuation import BONES
from limb_freeze import SCHEMA, validate, weights, restore_clip, restore_npz, joint_weights


def protection():
    from test_native_conditions import conditions
    frames = [dict(tick=0., bones=copy.deepcopy(conditions()["samples"][0]["bones"])),
              dict(tick=40., bones=copy.deepcopy(conditions()["samples"][-1]["bones"]))]
    return dict(schema=SCHEMA, reference=frames, windows={b: [[5.25, 34.75]] for b in BONES}, seam_ticks=2.)


class LimbFreezeTests(unittest.TestCase):
    def test_validation_and_fractional_disjoint_masks(self):
        p = protection(); p["windows"]["left_arm"] = [[5.25, 12.1], [20.2, 34.75]]
        normalized=validate(p,40);self.assertEqual(normalized["windows"],p["windows"])
        for a,b in zip(normalized["reference"],p["reference"]):
            for bone in BONES: np.testing.assert_allclose(a["bones"][bone]["q"],b["bones"][bone]["q"],atol=1e-12)
        ticks = np.array([0, 5.25, 7.25, 12.1, 16, 20.2, 22.2, 34.75, 40])
        np.testing.assert_allclose(weights(p, "left_arm", ticks), [0, 0, 1, 0, 0, 0, 1, 0, 0])
        for change in (dict(seam_ticks=True), dict(windows={b: [] for b in BONES}),
                       dict(windows=dict(p["windows"], left_arm=[[2, 10], [9, 11]])),
                       dict(reference=[dict(p["reference"][0], tick=-.5), p["reference"][-1]])):
            with self.assertRaises(ValueError): validate(dict(p, **change), 40)

    def test_target_restore_retains_nonroot_translation_and_fractional_endpoints(self):
        p=protection();p["windows"]["left_arm"]=[]
        for frame in p["reference"]: frame["bones"]["left_arm"]["t"]=[1.,2.,3.]
        generated=copy.deepcopy(p["reference"])
        for frame in generated:
            for bone in BONES: frame["bones"][bone] = dict(q=Rotation.from_euler("x", .8).as_quat().tolist(), t=[8.,9.,10.])
        clip=restore_clip(dict(frames=generated),p)
        for frame in clip["frames"]: self.assertEqual(frame["bones"]["left_arm"]["t"], [1.,2.,3.])
        self.assertIn(5.25,[f["tick"] for f in clip["frames"]])
        for end in (clip["frames"][0],clip["frames"][-1]):
            for b in BONES: np.testing.assert_allclose(end["bones"][b]["q"],p["reference"][0 if end["tick"]==0 else -1]["bones"][b]["q"],atol=1e-7)

    def test_java_float_grid_has_unique_ticks_and_closed_seams(self):
        data = protection()
        data["windows"]["left_arm"] = [[0., 12.1], [20., 40.]]
        ticks = sorted(set(np.linspace(0., 40., 60)) | {12.1, 20.})
        template = data["reference"][0]
        data["reference"] = [dict(template, tick=float(t)) for t in ticks]
        frames = [dict(template, tick=float(np.float32(t))) for t in ticks]
        restored = restore_clip(dict(frames=frames), data)
        actual = [f["tick"] for f in restored["frames"]]
        boundaries = {t for ranges in data["windows"].values() for pair in ranges for t in pair}
        expected = sorted(set(ticks) | boundaries)
        np.testing.assert_array_equal(np.asarray(actual, dtype=np.float32), np.asarray(expected, dtype=np.float32))
        self.assertTrue(boundaries.issubset(actual))

    def test_local_merge_fk_and_complete_chain_ownership(self):
        import torch
        from kimodo.skeleton import SOMASkeleton77, SOMASkeleton30
        from limb_freeze import source_motion
        p=protection();p["windows"]["left_arm"]=[];p["windows"]["left_elbow"]=[]
        ticks=np.linspace(0,40,60);s=SOMASkeleton77();source=source_motion(p,ticks)
        candidate={k:v.copy() for k,v in source.items()}
        left=s.bone_index["LeftArm"];chest=s.bone_index["Chest"]
        candidate["local_rot_mats"][:,left]=Rotation.from_euler("x",.7).as_matrix()
        candidate["local_rot_mats"][:,chest]=Rotation.from_euler("z",.2).as_matrix()
        restore_npz(candidate,p,2)
        np.testing.assert_allclose(candidate["local_rot_mats"][:,left],source["local_rot_mats"][:,left],atol=1e-6)
        self.assertGreater(np.linalg.norm(candidate["local_rot_mats"][30,chest]-source["local_rot_mats"][30,chest]),.1)
        r,pos,_=s.fk(torch.tensor(candidate["local_rot_mats"]),torch.tensor(candidate["root_positions"]))
        np.testing.assert_allclose(candidate["global_rot_mats"],r.numpy(),atol=1e-6)
        np.testing.assert_allclose(candidate["posed_joints"],pos.numpy(),atol=1e-6)
        self.assertEqual(candidate["foot_contacts"].shape,(60,4))
        for skeleton in (s,SOMASkeleton30()):
            mask=joint_weights(p,np.array([20.]),skeleton)
            for name in skeleton.bone_order_names:
                if name.startswith("LeftHand") or name in ("LeftArm","LeftShoulder","LeftForeArm"):
                    self.assertEqual(mask[0,skeleton.bone_index[name]],0,name)
            self.assertEqual(mask[0,skeleton.bone_index["Hips"]],1)

if __name__=="__main__": unittest.main()

"""Synthetic isolated numerical cases; real-model validation lives in runtime/studio-validation."""
import copy
from pathlib import Path
import tempfile
import unittest

import numpy as np
from scipy.spatial.transform import Rotation

from studio_edit import validate_edit, group_indices, protection, fk, merge_preserved, prepare, finish, model_arguments, apply_pose_keys
from studio_motion import skeleton


def fixture(frames=31):
    rng=np.random.default_rng(47)
    local=Rotation.from_rotvec(rng.normal(0,.08,(frames*77,3))).as_matrix().reshape(frames,77,3,3)
    roots=np.stack([np.linspace(0,1,frames),np.ones(frames),np.zeros(frames)],axis=1)
    global_rot,positions=fk(local,roots)
    return dict(local_rot_mats=local,root_positions=roots,global_rot_mats=global_rot,posed_joints=positions,foot_contacts=np.ones((frames,6)))


class EditingTests(unittest.TestCase):
    def test_bbs_import_builds_editable_source_poses_on_unique_model_frames(self):
        from studio_edit import import_constraints, resample
        source = fixture()
        original = copy.deepcopy(source)
        mapped = import_constraints(source, 30., [0, 10, 11, 30], "mapped")
        self.assertEqual(len(mapped["poses"]), 4)
        self.assertEqual(len(mapped["roots"]), 4)
        times = np.asarray([key["time"] for key in mapped["poses"]])
        expected = resample(source, 30., times)
        actual = Rotation.from_quat(np.asarray([key["rotations"] for key in mapped["poses"]]).reshape(-1,4)).as_matrix().reshape(-1,77,3,3)
        np.testing.assert_allclose(actual, expected["local_rot_mats"], atol=1e-7)
        np.testing.assert_allclose([key["position"] for key in mapped["poses"]], expected["root_positions"])
        self.assertEqual(len(import_constraints(source, 30., mode="full")["poses"]), 30)
        self.assertEqual(len(import_constraints(source, 30., [0,10,30], "endpoints")["poses"]), 2)
        self.assertEqual(len(import_constraints(source, 30.)["poses"]), 2)
        # Near the end, two original indices may snap to one generation frame.
        merged = import_constraints(source, 30., list(range(31)), "mapped")
        self.assertEqual(len(merged["poses"]), 30)
        for name in source: np.testing.assert_array_equal(source[name], original[name])

    def test_dense_path_and_pose_share_the_same_root_without_locking_height(self):
        from kimodo.skeleton import SOMASkeleton77
        rig=type("Rig",(),dict(skeleton=SOMASkeleton77()))()
        pose=dict(time=15/29,position=[9,1.4,9],rotations=np.tile([0.,0.,0.,1.],(77,1)).tolist())
        edit=validate_edit(dict(schema="kimodo-studio-edit/1",denseRoot=True,poses=[pose],
            roots=[dict(time=0,position=[0,7,0]),dict(time=1,position=[1,8,.5])]),1)
        constraints=model_arguments(edit,1,rig,"cpu")["constraint_lst"]
        self.assertEqual(len(constraints),2)
        np.testing.assert_allclose(constraints[0].global_joints_positions[0,0].numpy(),[15/29,1.4,7.5/29],atol=1e-6)
        self.assertNotIn(15,constraints[1].frame_indices.tolist())
        output=apply_pose_keys(fixture(30),edit,1)
        np.testing.assert_allclose(output["root_positions"][:,0],np.linspace(0,1,30))
        self.assertAlmostEqual(output["root_positions"][15,1],1.4)
        self.assertAlmostEqual(output["root_positions"][12,1],1)

    def test_pose_conditions_use_original_local_tracks_for_frozen_limbs(self):
        from kimodo.skeleton import SOMASkeleton77
        rig=type("Rig",(),dict(skeleton=SOMASkeleton77()))()
        source=fixture(30)
        pose=dict(time=15/29,position=[0,1,0],rotations=np.tile([0.,0.,0.,1.],(77,1)).tolist())
        edit=validate_edit(dict(schema="kimodo-studio-edit/1",poses=[pose],frozen=[dict(start=0,end=1,group="leftArm")]),1)
        condition=model_arguments(edit,1,rig,"cpu",source)["constraint_lst"][0]
        local=rig.skeleton.global_rots_to_local_rots(condition.global_joints_rots).numpy()
        arm=group_indices("leftArm")
        np.testing.assert_allclose(local[0,arm],source["local_rot_mats"][15,arm],atol=1e-6)
        right=skeleton()["names"].index("RightHand")
        np.testing.assert_allclose(local[0,right],np.eye(3),atol=1e-6)

    def test_unconstrained_has_no_implicit_endpoints_or_heading(self):
        from kimodo.skeleton import SOMASkeleton30
        rig=type("Rig",(),dict(skeleton=SOMASkeleton30()))()
        args=model_arguments(validate_edit(dict(schema="kimodo-studio-edit/1"),1),1,rig,"cpu")
        self.assertEqual(args,{"constraint_lst":[]})

    def test_forearm_follows_rotating_torso_while_local_track_is_exact(self):
        source=fixture()
        generated=copy.deepcopy(source)
        generated["local_rot_mats"][:,0]=Rotation.from_euler("y",.7).as_matrix()
        generated["local_rot_mats"][:,12]=Rotation.from_euler("z",.9).as_matrix()
        edit=validate_edit(dict(schema="kimodo-studio-edit/1",frozen=[dict(start=0,end=1,group="leftArm")],blendFrames=0),1)
        result=merge_preserved(generated,source,edit,1)
        arm=group_indices("leftArm")
        np.testing.assert_array_equal(result["local_rot_mats"][:,arm],source["local_rot_mats"][:,arm])
        self.assertGreater(np.max(np.abs(result["global_rot_mats"][:,arm]-source["global_rot_mats"][:,arm])),.1)
        self.assertNotIn(skeleton()["names"].index("LeftShin"),arm)
        self.assertIn(skeleton()["names"].index("Chest"),group_indices("torso"))

    def test_selection_and_freezes_leave_other_channels_editable(self):
        edit=validate_edit(dict(schema="kimodo-studio-edit/1",selection=[.2,.8],onlySelected=True,frozen=[dict(start=.3,end=.5,group="leftLeg")]),1)
        mask=protection(edit,np.linspace(0,1,31))
        self.assertTrue(mask[0].all())
        self.assertFalse(mask[20].any())
        self.assertTrue(mask[12,skeleton()["names"].index("LeftShin")])
        self.assertFalse(mask[12,skeleton()["names"].index("RightShin")])

    def test_freeze_original_grid_and_six_contacts_survive_generation_grid_conversion(self):
        source=fixture(31)
        generated=fixture(30)
        generated["root_positions"][:,2]=.4
        generated["foot_contacts"]=np.zeros((30,4))
        value=dict(schema="kimodo-studio-edit/1",selection=[.2,.8],onlySelected=True,frozen=[dict(start=0,end=1,group="leftArm")],blendFrames=3)
        with tempfile.TemporaryDirectory() as directory:
            path=Path(directory)/"isolated-reference.npz"
            np.savez(path,**source,mocap_frame_rate=30.)
            edit,ref=prepare(value,1,str(path))
            result,report=finish(generated,edit,1,ref,None,False,.04,str(path))
        mask=protection(edit,np.linspace(0,1,31))
        for key in source:
            np.testing.assert_array_equal(result[key][mask.all(axis=1)],source[key][mask.all(axis=1)],err_msg=key)
        np.testing.assert_array_equal(result["local_rot_mats"][mask],source["local_rot_mats"][mask])
        self.assertGreater(np.max(np.abs(result["root_positions"][~mask[:,0]]-source["root_positions"][~mask[:,0]])),.05)
        self.assertEqual(result["foot_contacts"].shape,(31,6))

    def test_fully_frozen_is_explained_before_inference(self):
        with tempfile.TemporaryDirectory() as directory:
            path=Path(directory)/"isolated.npz"
            np.savez(path,**fixture(),mocap_frame_rate=30.)
            with self.assertRaisesRegex(ValueError,"没有可生成"):
                prepare(dict(schema="kimodo-studio-edit/1",frozen=[dict(start=0,end=1,group="all")]),1,str(path))

    def test_position_constraint_survives_segment_crop_without_rotation_lock(self):
        from kimodo.skeleton import SOMASkeleton30
        rig=type("Rig",(),dict(skeleton=SOMASkeleton30()))()
        edit=validate_edit(dict(schema="kimodo-studio-edit/1",effectors=[dict(time=.5,joint="LeftHand",position=[.3,1.2,.2])]),1)
        constraint=model_arguments(edit,1,rig,"cpu")["constraint_lst"][0].crop_move(10,30)
        self.assertEqual(constraint.frame_indices.tolist(),[5])
        self.assertEqual(constraint.rot_indices.numel(),0)
        self.assertEqual(constraint.pos_indices.numel(),1)

    def test_overlapping_keys_on_model_grid_are_reported(self):
        value=dict(schema="kimodo-studio-edit/1",roots=[dict(time=.5,position=[0,1,0]),dict(time=.51,position=[1,1,1])])
        with self.assertRaisesRegex(ValueError,"重复"):
            validate_edit(value,1)


if __name__=="__main__": unittest.main()

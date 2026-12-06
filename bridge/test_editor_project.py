import copy
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch, MagicMock
import zipfile
import numpy as np
from editor_project import (save_project,load_project,validate_motion,preservation_mask,
    merge_preserved,seam_report,masked_motion_digest)


def motion(frames=40):
    from editor_imports import reconstruct_import
    from test_editor_imports import fixture
    data=fixture()
    data['frames']=[copy.deepcopy(data['frames'][0]) for _ in range(frames)]
    data['frames'][-1]['bones']['Move_X']['t'][0]=4
    return reconstruct_import(data)[0]


class ProjectChecks(unittest.TestCase):
    def test_roundtrip_no_regeneration_and_no_shared_arrays(self):
        ref=motion()
        state={'reference':ref,'frozen_ranges':[[0,9],[25,39]],'generated':[{k:v[None] for k,v in ref.items()},{'seed':42}],
            'prompts':[{'text':'Walk','start':0,'end':39}], 'entries':[{'poses':ref['global_rot_mats']}], 'bbs_import':{'start_tick':60,'source_root_offset_pixels':[8,2,-3]}}
        with tempfile.TemporaryDirectory() as folder:
            path=save_project(Path(folder)/'session',state)
            loaded=load_project(path)
            self.assertEqual(path.suffix,'.kimodo')
            self.assertTrue(np.array_equal(loaded['reference']['posed_joints'],ref['posed_joints']))
            self.assertEqual(loaded['bbs_import'],state['bbs_import'])
            self.assertTrue(np.array_equal(loaded['generated'][0]['global_rot_mats'][0],ref['global_rot_mats']))
            loaded['reference']['posed_joints'][0,0,0]+=99
            self.assertTrue(np.array_equal(load_project(path)['reference']['posed_joints'],ref['posed_joints']))

    def test_atomic_invalid_save_preserves_old_project(self):
        with tempfile.TemporaryDirectory() as folder:
            path=save_project(Path(folder)/'session',{'reference':motion(),'frozen_ranges':[],'generated':None})
            before=path.read_bytes()
            with self.assertRaises(ValueError):save_project(path,{'invalid':np.array([np.nan])})
            self.assertEqual(before,path.read_bytes())

    def test_tamper_and_extra_members_rejected(self):
        with tempfile.TemporaryDirectory() as folder:
            path=save_project(Path(folder)/'session',{'reference':motion(),'frozen_ranges':[],'generated':None})
            with zipfile.ZipFile(path,'a') as z:z.writestr('extra.txt','x')
            with self.assertRaises(ValueError):load_project(path)
            path=save_project(path,{'reference':motion(),'frozen_ranges':[],'generated':None})
            with zipfile.ZipFile(path) as z: files={n:z.read(n) for n in z.namelist()}
            files['project.json']+=b' '
            with zipfile.ZipFile(path,'w') as z:
                for n,v in files.items():z.writestr(n,v)
            with self.assertRaises(ValueError):load_project(path)

    def test_exact_after_postprocess_all_candidates_and_last_frame(self):
        ref=motion()
        ref['foot_contacts']=np.zeros((40,6),bool)
        mask=preservation_mask([[0,8],[39,39]],40,40,[10,25])
        output={k:np.stack([v.copy(),v.copy()]) for k,v in ref.items()}
        output['posed_joints']+=.2
        output['root_positions']+=.2
        output['foot_contacts'][:]=True
        before=copy.deepcopy(output)
        merged=merge_preserved(output,ref,mask)
        for k in ref:
            for i in range(2):
                self.assertTrue(np.array_equal(merged[k][i,mask],ref[k][mask]))
                self.assertTrue(np.array_equal(merged[k][i,~mask],before[k][i,~mask]))
        report=seam_report(merged,ref,mask)
        self.assertEqual([v['frame'] for v in report['candidates'][0]['seams']],[10,26])
        self.assertTrue(all(v['exact_preservation'] for v in report['candidates']))
        self.assertTrue(np.array_equal(output['posed_joints'],before['posed_joints']))

    def test_extension_and_frozen_truncation(self):
        mask=preservation_mask([[0,39]],40,60)
        self.assertTrue(mask[:40].all());self.assertFalse(mask[40:].any())
        for ranges,region in (([[39,39]],None),([], [2,30])):
            with self.assertRaises(ValueError):preservation_mask(ranges,40,35,region)
        for ranges in ([[[True,3]]],[[1,41]],[[3,1]]):
            with self.assertRaises(ValueError):preservation_mask(ranges,40,40)
        with self.assertRaises(ValueError):preservation_mask([[0,39]],40,40,[10,25])

    def test_imported_unknown_contacts_not_invented(self):
        ref=motion();output={k:v[None].copy() for k,v in ref.items()}
        output['foot_contacts']=np.ones((1,40,6),np.float32)
        self.assertNotIn('foot_contacts',merge_preserved(output,ref,np.ones(40,bool)))

    def test_rotations_and_dimensions_rejected(self):
        ref=motion();validate_motion(ref)
        for key,value in [('local_rot_mats',np.zeros((40,77,3,3))),('root_positions',np.zeros((39,3))),('posed_joints',np.full((40,77,3),np.nan))]:
            with self.assertRaises(ValueError):validate_motion({**ref,key:value})

    def test_freeze_digest_ignores_unprotected_edits_and_detects_protected_edits(self):
        ref = motion()
        mask = np.zeros(len(ref["posed_joints"]), dtype=bool)
        mask[[0, 1, 10, 39]] = True
        original = masked_motion_digest(ref, mask)
        outside = copy.deepcopy(ref)
        outside["posed_joints"][20, 0, 0] += 4
        self.assertEqual(masked_motion_digest(outside, mask), original)
        protected = copy.deepcopy(ref)
        protected["posed_joints"][10, 0, 0] += 4
        self.assertNotEqual(masked_motion_digest(protected, mask), original)

    def test_dense_overlay_pool_retains_all_poses_and_cleans(self):
        import torch
        from kimodo.skeleton import SOMASkeleton77
        from kimodo.viz.constraint_ui import FullbodyKeyframeSet
        ref=motion(301)
        server=MagicMock()
        with patch('kimodo.viz.constraint_ui.SkeletonMesh') as mesh:
            track=FullbodyKeyframeSet('Full-Body',server,SOMASkeleton77())
            track.add_interval('interval',0,300,torch.as_tensor(ref['posed_joints']),torch.as_tensor(ref['global_rot_mats']))
            self.assertEqual(mesh.call_count,0)
            self.assertEqual(len(track.keyframes),301)
            track.set_overlay_visibility(300)
            self.assertEqual(mesh.call_count,1)
            for i in range(20):track.set_overlay_visibility(i)
            self.assertEqual(mesh.call_count,1)
            track.set_overlay_visibility(None)
            self.assertEqual(mesh.call_count,32)
            info=track.get_constraint_info(device='cpu')
            self.assertEqual(info['frame_idx'][-1],300)
            self.assertTrue(np.array_equal(info['joints_pos'].numpy(),ref['posed_joints']))
            track.clear()
            self.assertFalse(track.keyframes); self.assertFalse(track._range_overlays)


if __name__=='__main__':unittest.main()

import copy
import unittest
import numpy as np
from range_transition import range_plan,condition_mask,blend_transition
from editor_project import preservation_mask,merge_preserved,validate_motion


class TransitionChecks(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        import torch
        from kimodo.skeleton import SOMASkeleton77
        from kimodo.constraints import compute_global_heading
        cls.skeleton=SOMASkeleton77()
        local=torch.eye(3).repeat(100,77,1,1)
        roots=torch.zeros(100,3)
        rotations,positions,_=cls.skeleton.fk(local,roots)
        cls.ref={'local_rot_mats':local.numpy(),'global_rot_mats':rotations.numpy(),
            'posed_joints':positions.numpy(),'root_positions':roots.numpy(),
            'smooth_root_pos':roots.numpy(),'global_root_heading':compute_global_heading(positions[None],cls.skeleton)[0].numpy(),
            'foot_contacts':np.ones((100,6),np.float32)}

    def test_context_is_bounded_but_all_exterior_stays_exact(self):
        mask=preservation_mask([[3,4],[49,50]],100,100,[30,70]);mask[[30,70]]=True
        plan=range_plan([30,70],100,7,9)
        conditioned=condition_mask(mask,[[3,4],[49,50]],plan)
        self.assertEqual(np.flatnonzero(conditioned).tolist(),[3,4]+list(range(23,31))+[49,50]+list(range(70,78)))
        output={k:v[None].copy() for k,v in self.ref.items()}
        output['root_positions'][0,:,0]+=2
        output['posed_joints'][0,:,:,0]+=2
        output['smooth_root_pos'][0,:,0]+=2
        before=copy.deepcopy(output)
        result=merge_preserved(blend_transition(output,self.ref,plan,self.skeleton,mask),self.ref,mask)
        validate_motion(result,batched=True)
        for key in self.ref:
            np.testing.assert_array_equal(result[key][0,mask],self.ref[key][mask])
            np.testing.assert_array_equal(output[key],before[key])
        self.assertLess(result['root_positions'][0,31,0],.1)
        self.assertLess(result['root_positions'][0,69,0],.1)
        self.assertEqual(result['root_positions'][0,45,0],2)
        # FK consistency after blending, without a positional joint lerp.
        import torch
        global_rots,positions,_=self.skeleton.fk(torch.as_tensor(result['local_rot_mats'][0]),torch.as_tensor(result['root_positions'][0]))
        np.testing.assert_allclose(result['posed_joints'][0],positions.numpy(),atol=1e-6)

    def test_disabled_transition_and_invalid_settings(self):
        output={k:v[None].copy() for k,v in self.ref.items()}
        self.assertIs(blend_transition(output,self.ref,range_plan([30,70],100,0,0),self.skeleton,np.zeros(100,bool)),output)
        self.assertEqual(range_plan([30,39],100,120,60)['transition_frames'],4)
        for args in (([30,70],100,-1,0),([30,70],100,30,61),([30,100],100,30,0)):
            with self.assertRaises(ValueError):range_plan(*args)


if __name__=='__main__':unittest.main()

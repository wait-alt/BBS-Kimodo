import copy
from types import SimpleNamespace
import unittest

from editor_workflow import EditorWorkflowMixin
from test_editor_project import motion


class FreezeWorkflowChecks(unittest.TestCase):
    def setUp(self):
        self.workflow = EditorWorkflowMixin()
        self.workflow.import_sources = {}
        self.session = SimpleNamespace(
            client=SimpleNamespace(client_id="client"),
            bbs_project_id="a" * 32,
            bbs_edit_revision=3,
            bbs_frozen_ranges=[[0, 3]],
        )
        self.reference = motion()

    def test_snapshot_ignores_outside_frame_changes(self):
        self.session.bbs_freeze_source = self.workflow._make_freeze_source(self.session, self.reference)
        changed = copy.deepcopy(self.reference)
        changed["posed_joints"][10, 0, 0] += 1
        self.workflow._verify_freeze_source(self.session, changed, {})

    def test_snapshot_rejects_protected_pose_and_source_changes(self):
        self.session.bbs_freeze_source = self.workflow._make_freeze_source(self.session, self.reference)
        changed = copy.deepcopy(self.reference)
        changed["posed_joints"][2, 0, 0] += 1
        with self.assertRaisesRegex(ValueError, "冻结来源动作"):
            self.workflow._verify_freeze_source(self.session, changed, {})

        source = {"id": "b" * 32, "project_id": self.session.bbs_project_id,
                  "edit_revision": 4, "project_range": [0, 39],
                  "source": {"film_id": "film", "actor_id": "actor",
                             "start_tick": 0, "end_tick": 39}}
        self.workflow.import_sources["client"] = source
        self.session.bbs_freeze_source = self.workflow._make_freeze_source(self.session, self.reference)
        with self.assertRaisesRegex(ValueError, "冻结来源区间"):
            self.workflow._verify_freeze_source(self.session, self.reference, {})

    def test_restored_reference_keeps_unchanged_local_rotations_exact(self):
        import numpy as np
        import torch
        from scipy.spatial.transform import Rotation
        from kimodo.skeleton import SOMASkeleton77
        previous = copy.deepcopy(self.reference)
        # A valid local rotation differing by the small FK inverse drift seen
        # in real generated projects must survive a read/save unchanged.
        previous['local_rot_mats'][0, 0] = Rotation.from_rotvec([1e-6, 0, 0]).as_matrix()
        obj = SimpleNamespace(joints_pos=torch.as_tensor(previous['posed_joints']),
            joints_rot=torch.as_tensor(previous['global_rot_mats']), foot_contacts=None,
            bbs_reference_channels=previous)
        self.session.skeleton = SOMASkeleton77()
        self.session.edit_mode = False
        self.session.motions = {'one': obj}
        self.workflow.client_sessions = {'client': self.session}
        self.workflow.generated = {}
        actual, candidate = self.workflow.selected_reference('client')
        self.assertIsNone(candidate)
        for key in previous:
            np.testing.assert_array_equal(actual[key], previous[key])


if __name__ == "__main__":
    unittest.main()

"""Exercise the actual nested native-editor method without loading AI weights."""
import ast
from pathlib import Path
from types import SimpleNamespace
import unittest

import numpy as np
import torch
from kimodo.skeleton import SOMASkeleton77


def native_method(name):
    tree = ast.parse(Path(__file__).with_name('native_editor.py').read_text(encoding='utf-8'))
    method = next(n for n in ast.walk(tree) if isinstance(n, ast.FunctionDef) and n.name == name)
    namespace = {'np': np, 'torch': torch}
    exec(compile(ast.Module(body=[method], type_ignores=[]), 'native_editor.py', 'exec'), namespace)
    return namespace[name]


class NativeKeyframeLockChecks(unittest.TestCase):
    def check_lock(self, device):
        skeleton = SOMASkeleton77().to(device)
        local = torch.eye(3, device=device).repeat(3, 77, 1, 1)
        roots = torch.zeros(3, 3, device=device)
        rots, pos, _ = skeleton.fk(local, roots)
        edited = pos.clone()
        edited[1] += torch.tensor([1, 0, 0], device=device)
        track = SimpleNamespace(get_constraint_info=lambda **_: {
            'frame_idx': [0, 1, 2], 'joints_pos': edited.cpu(), 'joints_rot': rots.cpu()})
        session = SimpleNamespace(skeleton=skeleton, constraints={'Full-Body': track})
        raw = {'posed_joints': pos.cpu().numpy()[None].copy(),
               'global_rot_mats': rots.cpu().numpy()[None].copy(),
               'local_rot_mats': local.cpu().numpy()[None].copy(),
               'root_positions': roots.cpu().numpy()[None].copy(),
               'smooth_root_pos': roots.cpu().numpy()[None].copy(),
               'global_root_heading': np.zeros((1, 3, 2), np.float32)}
        report = native_method('_lock_full_body_keyframes')(None, raw, session, 3, np.array([True, False, True]))
        self.assertEqual(report['frames'], [1])
        np.testing.assert_array_equal(raw['posed_joints'][0, 1], edited[1].cpu().numpy())
        np.testing.assert_array_equal(raw['root_positions'][0, 1], [1, 0, 0])
        np.testing.assert_array_equal(raw['posed_joints'][0, [0, 2]], pos.cpu().numpy()[[0, 2]])
        self.assertTrue(all(np.isfinite(a).all() for a in raw.values()))

    def test_cpu_lock_and_protected_frames(self):
        self.check_lock('cpu')

    @unittest.skipUnless(torch.cuda.is_available(), 'CUDA unavailable')
    def test_cuda_skeleton_with_cpu_export_arrays(self):
        self.check_lock('cuda:0')


if __name__ == '__main__':
    unittest.main()

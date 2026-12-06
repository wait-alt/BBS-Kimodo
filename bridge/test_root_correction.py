import copy
import json
import tempfile
import unittest
from pathlib import Path

import numpy as np

from calibration import audit_motion, evaluate_frame, pivot_position
from contact_diagnostics import diagnose
from root_correction import correct_clip, correct_file, valid_edges
from star_bridge import convert_npz, convert_positions
import test_bridge


class RootCorrectionTests(unittest.TestCase):
    def setUp(self):
        f = test_bridge.BridgeTests(); f.setUp()
        self.f = f
        self.p = np.repeat(f.points[:1], 61, axis=0)
        self.p[:, :, 0] += np.linspace(0, 2, 61)[:, None]
        self.clip = convert_positions(self.p, f.names, 30, f.profile)
        self.labels = np.zeros((61, 6), bool)
        self.labels[10:41, 0] = True

    def run_correction(self, **kwargs):
        return correct_clip(self.clip, self.p, self.labels, **kwargs)

    def test_reduces_known_slide_preserving_pose_height_boundaries_and_input(self):
        before = copy.deepcopy(self.clip)
        after = self.run_correction()
        m = after['root_correction']
        self.assertEqual(m['status'], 'applied')
        self.assertLess(m['after']['left']['rms_speed'], m['before']['left']['rms_speed'])
        self.assertEqual(self.clip, before)
        self.assertEqual(after['frames'][0], before['frames'][0])
        self.assertEqual(after['frames'][-1], before['frames'][-1])
        for a, b in zip(after['frames'], before['frames']):
            for name in a['bones']:
                self.assertEqual(a['bones'][name]['q'], b['bones'][name]['q'])
                if name != 'Move_X': self.assertEqual(a['bones'][name], b['bones'][name])
            self.assertEqual(a['bones']['Move_X']['t'][1], b['bones']['Move_X']['t'][1])

    def test_actual_fk_shift_has_correct_bbs_axis_sign(self):
        after = self.run_correction()
        for i in (0, 15, 30, 45, 60):
            a = evaluate_frame(after['frames'][i]['bones'], self.clip['bind'])
            b = evaluate_frame(self.clip['frames'][i]['bones'], self.clip['bind'])
            offset = np.array(after['root_correction']['offsets_model_xz'][i])
            for bone in ('torso_lower', 'head', 'left_leg_end', 'right_leg_end'):
                change = pivot_position(a, self.clip['bind'], bone) - pivot_position(b, self.clip['bind'], bone)
                np.testing.assert_allclose(change, [offset[0], 0, offset[1]], atol=1e-9)

    def test_offset_and_speed_limits(self):
        result = self.run_correction(max_offset=.15, max_speed=.4)['root_correction']
        self.assertLessEqual(result['max_offset_pixels'], .15+1e-10)
        self.assertLessEqual(result['max_offset_speed_pixels_per_second'], .4+1e-10)

    def test_missing_toe_only_short_and_flight_are_noop(self):
        variants = [None, np.zeros((61, 6), bool)]
        toe = np.zeros((61, 6), bool); toe[10:40, 1:3] = True; variants.append(toe)
        short = np.zeros((61, 6), bool); short[20:22, 0] = True; variants.append(short)
        for labels in variants:
            result = correct_clip(self.clip, self.p, labels)
            self.assertEqual(result['frames'], self.clip['frames'])
            self.assertNotEqual(result['root_correction']['status'], 'applied')

    def test_double_support_static_side_is_not_sacrificed(self):
        # Source and target joint lengths differ; create one moving leg and
        # one static leg through a knee pose, with both ankle labels active.
        stationary = np.repeat(self.f.points[:1], 61, axis=0)
        clip = convert_positions(stationary, self.f.names, 30, self.f.profile)
        from scipy.spatial.transform import Rotation
        for i, frame in enumerate(clip['frames']):
            frame['bones']['left_knee']['q'] = Rotation.from_euler('x', i*.005).as_quat().tolist()
        labels = np.ones((61, 6), bool)
        result = correct_clip(clip, stationary, labels)
        self.assertEqual(result['frames'], clip['frames'])
        self.assertEqual(result['root_correction']['status'], 'no_joint_improvement')

    def test_double_support_shared_slide_improves_both(self):
        self.labels[:, 3] = self.labels[:, 0]
        m = self.run_correction()['root_correction']
        self.assertGreater(m['double_support_edges'], 0)
        for side in ('left', 'right'):
            self.assertLess(m['after'][side]['rms_speed'], m['before'][side]['rms_speed'])

    def test_full_constant_slide_with_fixed_endpoints_has_no_false_improvement(self):
        result = correct_clip(self.clip, self.p, np.ones((61, 6), bool))
        self.assertEqual(result['root_correction']['status'], 'no_joint_improvement')
        self.assertEqual(result['frames'], self.clip['frames'])

    def test_sample_rate_and_minimum_contact_use_seconds(self):
        for fps in (20, 30, 60):
            count = 2*fps+1
            p = np.repeat(self.f.points[:1], count, axis=0)
            p[:, :, 2] += np.linspace(0, 2, count)[:, None]
            labels = np.zeros((count, 6), bool); labels[fps//2:fps+1, 0] = True
            clip = convert_positions(p, self.f.names, fps, self.f.profile)
            m = correct_clip(clip, p, labels)['root_correction']
            self.assertLess(m['after']['left']['rms_speed'], m['before']['left']['rms_speed'])
        mask = np.array([0, 1, 1, 0, 1, 1], bool)
        np.testing.assert_array_equal(valid_edges(mask, np.array([0,.1,.3,.4,.5,.55]), .1), [0,1,0,0,0])

    def test_settings_invalid_and_repeat_rejected(self):
        for args in ({'max_offset':0}, {'max_offset':9}, {'max_speed':float('nan')}, {'min_contact':0}, {'max_offset':True}):
            with self.assertRaises(ValueError): self.run_correction(**args)
        after = self.run_correction()
        with self.assertRaises(ValueError): correct_clip(after, self.p, self.labels)

    def test_files_preserved_pipeline_audit_and_tamper_detection(self):
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder); source=root/'motion.npz'; original=root/'original.json'; target=root/'corrected.json'
            np.savez(source, posed_joints=self.p, foot_contacts=self.labels)
            convert_npz(source, original)
            data = original.read_bytes()
            clip = correct_file(source, original, target)
            self.assertEqual(original.read_bytes(), data)
            check = audit_motion(target, source=source)['source_comparison']
            self.assertFalse(check['matches_current_converter'])
            self.assertTrue(check['matches_declared_pipeline'])
            report = diagnose(source, target, root/'corrected.contacts.json')
            self.assertEqual(report['root_correction']['status'], 'applied')
            for field in ('frames', 'metadata'):
                bad = copy.deepcopy(clip)
                if field=='frames': bad['frames'][20]['bones']['Move_X']['t'][0] += 1
                else: bad['root_correction']['offsets_model_xz'][20][0] += 1
                target.write_text(json.dumps(bad))
                self.assertFalse(audit_motion(target, source=source)['source_comparison']['matches_declared_pipeline'])
                with self.assertRaisesRegex(ValueError, 'declared pipeline'):
                    diagnose(source, target, root/'rejected.contacts.json')
                self.assertFalse((root/'rejected.contacts.json').exists())
            with self.assertRaises(ValueError): correct_file(source, original, original)
            with self.assertRaises(ValueError): correct_file(source, target, root/'again.json')


if __name__ == '__main__': unittest.main()

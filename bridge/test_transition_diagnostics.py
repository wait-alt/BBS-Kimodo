"""Analytic motion cases and declared-pipeline tamper checks, not AI inference."""
import copy
import hashlib
import json
from pathlib import Path
import tempfile
import unittest

import numpy as np
from scipy.spatial.transform import Rotation

from continuation import BONES, reconstruct, convert_continuation
from contact_diagnostics import diagnose
from transition_diagnostics import dynamics, analyze_transition, matching_motion
from test_continuation import edited_history


def frame(x=0, rotation=0):
    bones = {b: {"q": [0, 0, 0, 1], "t": [0, 0, 0]} for b in BONES}
    bones['Move_X']['t'] = [x, 0, 0]
    bones['Move_X']['q'] = Rotation.from_euler('y', rotation, degrees=True).as_quat().tolist()
    return {"bones": bones}


class TransitionDiagnosticTests(unittest.TestCase):
    def test_legacy_default_metadata_is_allowed_but_explicit_mismatch_is_rejected(self):
        expected = {"frames": [], "continuation": {
            "snapshot_sha256": "a" * 64, "join_tick": 40, "added_frames": 0,
            "history_frames": 10, "transition_seconds": 10 / 30,
            "report": {"transition": {"algorithm": "new-segment-offset-smoothstep-v1",
                "enabled": True, "requested_seconds": 10 / 30, "frames": 10}}}}
        legacy = copy.deepcopy(expected)
        del legacy['continuation']['transition_seconds']
        for key in ('enabled', 'requested_seconds'):
            del legacy['continuation']['report']['transition'][key]
        matching_motion(legacy, expected)
        raw_expected, raw_legacy = copy.deepcopy(expected), copy.deepcopy(legacy)
        raw_expected['continuation']['report']['transition'] = None
        raw_legacy['continuation']['report']['transition'] = None
        matching_motion(raw_legacy, raw_expected)
        for mutate in (
            lambda d: d['continuation'].update(transition_seconds=.8),
            lambda d: d['continuation']['report']['transition'].update(enabled=False),
            lambda d: d['continuation']['report']['transition'].update(requested_seconds=.8),
            lambda d: d['continuation']['report']['transition'].update(frames=9),
        ):
            bad = copy.deepcopy(legacy); mutate(bad)
            with self.assertRaises(ValueError): matching_motion(bad, expected)
        custom = copy.deepcopy(expected); custom['continuation']['transition_seconds'] = .8
        with self.assertRaises(ValueError): matching_motion(legacy, custom)
        modern_missing = copy.deepcopy(legacy)
        modern_missing['continuation']['transition_seconds'] = 10 / 30
        with self.assertRaises(ValueError): matching_motion(modern_missing, expected)

    def test_constant_velocity_and_angular_velocity_sign_invariance(self):
        frames = [frame(i, i*2) for i in range(9)]
        baseline = dynamics(frames[3:], frames[:3], 4, None, 40)
        np.testing.assert_allclose(baseline['root']['speed'], 30)
        np.testing.assert_allclose(baseline['root']['velocity_vectors_pixels_per_second'], np.tile([-30,0,0], (8,1)))
        np.testing.assert_allclose(baseline['root']['acceleration'], 0, atol=1e-9)
        np.testing.assert_allclose(baseline['bones']['Move_X']['angular_speed'], 60, atol=1e-9)
        np.testing.assert_allclose(baseline['bones']['Move_X']['angular_acceleration'], 0, atol=1e-8)
        for f in frames[::2]:
            for b in BONES: f['bones'][b]['q'] = (-np.asarray(f['bones'][b]['q'])).tolist()
        other = dynamics(frames[3:], frames[:3], 4, None, 40)
        np.testing.assert_allclose(other['max_bone_angular_speed'], baseline['max_bone_angular_speed'])

    def test_quadratic_translation_measures_vector_acceleration_and_ticks(self):
        frames = [frame((i/30)**2*3) for i in range(9)]
        d = dynamics(frames[3:], frames[:3], 4, None, 40)
        np.testing.assert_allclose(d['root']['acceleration'], 6, atol=1e-9)
        self.assertEqual(d['sample_new_frame_indices'], list(range(-3, 6)))
        self.assertEqual(d['seconds_after_join'][2], 0)
        self.assertEqual(d['root']['peak_new_speed']['new_frame_index'], 5)
        self.assertEqual(d['root']['peak_new_speed']['film_tick'], 44)
        # Constant speed magnitude does not imply zero acceleration at reversal.
        d = dynamics([frame(1),frame(0)], [frame(-2),frame(-1),frame(0)], 0, None, 40)
        self.assertAlmostEqual(d['root']['acceleration'][-1], 1800)

    def test_support_counts_only_new_ankle_edges_no_history_or_toe_only(self):
        frames = [frame(i) for i in range(9)]
        labels = np.zeros((6,6), bool); labels[:,1:3] = True; labels[:4,3] = True
        d = dynamics(frames[3:], frames[:3], 4, labels, 40)
        left, right = d['feet']['left'], d['feet']['right']
        self.assertEqual(left['transition_ankle_support']['measured_edges'], 0)
        self.assertIsNone(left['transition_support_rms_speed'])
        self.assertEqual(right['transition_ankle_support']['measured_edges'], 3)
        self.assertAlmostEqual(right['transition_ankle_support']['horizontal_path'], 3)
        self.assertAlmostEqual(right['transition_support_rms_speed'], 30)
        self.assertIsNone(dynamics(frames[3:],frames[:3],4,None,40)['feet']['left']['transition_ankle_support'])
        self.assertIsNone(dynamics(frames[3:],frames[:3],0,labels,40)['feet']['right']['transition_ankle_support'])

    def test_single_contact_sample_is_unknown_speed_and_short_window_clamps(self):
        frames = [frame(i) for i in range(5)]
        labels = np.zeros((2,6),bool); labels[0,0] = True
        d = dynamics(frames[3:],frames[:3],60,labels,40)
        self.assertEqual(d['analyzed_new_frames'],2)
        support = d['feet']['left']['transition_ankle_support']
        self.assertEqual(support['labelled_samples'],1)
        self.assertIsNone(support['mean_horizontal_speed'])

    def fixture(self, folder):
        folder = Path(folder); data = edited_history(); data['transition_seconds'] = .1
        native, _, _ = reconstruct(data)
        npz, motion, history = folder/'motion.npz',folder/'star_motion.json',folder/'continuation.json'
        np.savez(npz, posed_joints=native['posed_joints'], global_rot_mats=native['global_rot_mats'],
                 foot_contacts=np.ones((10,4),bool))
        history.write_text(json.dumps(data),encoding='utf-8')
        convert_continuation(npz,data,motion)
        return npz,motion,history

    def test_verified_report_preserves_inputs_and_publishes_html_and_summary(self):
        with tempfile.TemporaryDirectory() as folder:
            paths = self.fixture(folder)
            inputs = [*paths,paths[1].with_suffix('.raw.json')]
            before = [hashlib.sha256(p.read_bytes()).hexdigest() for p in inputs]
            out = Path(folder)/'report.json'
            report = diagnose(paths[0],paths[1],out)
            d = report['transition_diagnostics']
            self.assertTrue(d['pipeline_verified'])
            self.assertEqual(d['transition_frames'],3)
            self.assertTrue(report['provenance']['matches_declared_pipeline'])
            self.assertEqual(d['after']['analyzed_new_frames'],5)
            self.assertEqual(d['after']['feet']['left']['transition_ankle_support']['measured_edges'],2)
            document = out.with_suffix('.html').read_text(encoding='utf-8')
            self.assertIn('续接过渡诊断',document)
            self.assertNotIn('__TRANSITION_SECTION__',document)
            self.assertNotIn('NaN',document)
            self.assertEqual(before,[hashlib.sha256(p.read_bytes()).hexdigest() for p in inputs])
            for protected in inputs:
                if protected.suffix=='.json':
                    with self.assertRaises(ValueError): diagnose(paths[0],paths[1],protected)

    def test_reject_tampered_result_raw_history_and_metadata(self):
        with tempfile.TemporaryDirectory() as folder:
            paths = self.fixture(folder)
            raw = paths[1].with_suffix('.raw.json')
            originals = {p:p.read_bytes() for p in (*paths,raw)}
            cases = [(paths[1],lambda d:d['frames'][0]['bones']['Move_X']['t'].__setitem__(1,123)),
                     (raw,lambda d:d['frames'][-1]['bones']['head']['q'].__setitem__(0,.5)),
                     (paths[2],lambda d:d.update(transition_seconds=.8)),
                     (paths[1],lambda d:d['continuation']['report']['transition'].update(frames=10)),
                     (paths[2],lambda d:d.update(snapshot_sha256='b'*64))]
            for path,mutate in cases:
                data=json.loads(path.read_bytes());mutate(data);path.write_text(json.dumps(data),encoding='utf-8')
                with self.subTest(path=path),self.assertRaises(ValueError):analyze_transition(*paths)
                path.write_bytes(originals[path])

    def test_zero_transition_raw_equals_final_and_missing_labels_are_unknown(self):
        with tempfile.TemporaryDirectory() as folder:
            npz,motion,history=self.fixture(folder)
            with np.load(npz,allow_pickle=False) as data:
                values={k:data[k] for k in data.files if k!='foot_contacts'}
            np.savez(npz,**values)
            data=json.loads(history.read_text());data['transition_seconds']=0
            history.write_text(json.dumps(data),encoding='utf-8');convert_continuation(npz,data,motion)
            d=analyze_transition(npz,motion,history)
            self.assertEqual(d['before'],d['after'])
            self.assertFalse(d['label_info']['available'])
            self.assertEqual(d['transition_frames'],0)
            self.assertIsNone(d['after']['feet']['left']['transition_ankle_support'])


if __name__=='__main__':unittest.main()

import copy
import hashlib
import json
import tempfile
import unittest
from pathlib import Path

import numpy as np

from contact_diagnostics import analyze, contact_labels, diagnose, support_metrics
from contact_report import write_report
from star_bridge import convert_npz
import test_bridge


class ContactTests(unittest.TestCase):
    def setUp(self):
        fixture = test_bridge.BridgeTests()
        fixture.setUp()
        self.points = fixture.points
        self.clip = fixture.convert()

    def test_four_channel_order_and_single_batch(self):
        labels, info = contact_labels(np.array([[[1, 0, 0, 1]]]*3).transpose(1, 0, 2), 3)
        self.assertEqual(labels.tolist(), [[True, False, False, False, True, True]] * 3)
        self.assertEqual(info["input_channels"], 4)

    def test_reject_bad_labels(self):
        for bad in (np.zeros((2, 6)), np.zeros((3, 5)), np.zeros((2, 3, 6)),
                    np.ones((3, 6))*.6, np.ones((3, 6))*np.nan, np.full((3, 6), '1')):
            with self.assertRaises(ValueError):
                contact_labels(bad, 3)

    def test_known_horizontal_slide_and_nonuniform_timing(self):
        p = np.array([[0, 0, 0], [1, 0, 0], [3, 0, 0.]])
        t = np.array([0., .5, 1.5])
        result = support_metrics(p, t, t*20, np.ones(3, bool), 0.)
        self.assertEqual(result["horizontal_path"], 3)
        self.assertEqual(result["mean_horizontal_speed"], 2)
        self.assertEqual(result["duration_seconds"], 1.5)
        self.assertEqual(result["max_interval_excursion"], 3)

    def test_contact_transitions_exclude_swing_and_do_not_join_gaps(self):
        p = np.array([[0, 0, 0], [1, 0, 0], [100, 0, 0], [4, 0, 0], [4, 0, 0.]])
        t = np.arange(5, dtype=float)
        result = support_metrics(p, t, t*20, np.array([1, 1, 0, 1, 1], bool), 0.)
        self.assertEqual(result["horizontal_path"], 1)
        self.assertEqual(result["mean_horizontal_speed"], .5)
        self.assertEqual(result["measured_edges"], 2)
        self.assertEqual(len(result["segments"]), 2)
        self.assertEqual(result["segments"][-1]["end_frame"], 4)

    def test_roundtrip_path_differs_from_net_displacement(self):
        p = np.array([[0, 0, 0], [2, 0, 0], [0, 0, 0.]])
        s = support_metrics(p, np.arange(3.), np.arange(3.)*20, np.ones(3, bool), 0.)["segments"][0]
        self.assertEqual(s["horizontal_path"], 4)
        self.assertEqual(s["net_horizontal_displacement"], 0)
        self.assertEqual(s["max_horizontal_excursion"], 2)

    def test_no_contact_and_single_sample_do_not_claim_zero_speed(self):
        p = np.zeros((3, 3)); t = np.arange(3.)
        for mask in (np.zeros(3, bool), np.array([0, 1, 0], bool)):
            r = support_metrics(p, t, t*20, mask, 0.)
            self.assertIsNone(r["mean_horizontal_speed"])
            self.assertEqual(r["measured_edges"], 0)
        self.assertIsNone(support_metrics(p, t, t*20, None, 0.))

    def test_static_target_and_known_root_slide(self):
        labels = np.ones((3, 6), bool)
        r = analyze(self.clip, self.points, labels)
        for side in ('left', 'right'):
            self.assertAlmostEqual(r['target'][side]['support']['ankle_point']['mean_horizontal_speed'], 0)
        for i, frame in enumerate(self.clip['frames']):
            frame['bones']['Move_X']['t'][0] = -i
        r = analyze(self.clip, self.points, labels)
        self.assertAlmostEqual(r['target']['left']['support']['ankle_point']['mean_horizontal_speed'], 30.)
        self.assertAlmostEqual(r['target']['right']['support']['ankle_point']['horizontal_path'], 2.)

    def test_toe_only_is_separate_from_ankle_support(self):
        labels = np.zeros((3, 6), bool); labels[:, 1:3] = True
        r = analyze(self.clip, self.points, labels)
        left = r['target']['left']['support']
        self.assertEqual(left['any_point']['labelled_samples'], 3)
        self.assertEqual(left['toe_only']['labelled_samples'], 3)
        self.assertIsNone(left['ankle_point']['mean_horizontal_speed'])
        self.assertEqual(r['target']['right']['support']['any_point']['labelled_samples'], 0)

    def test_missing_labels_stay_unknown_and_planes_do_not_shift_motion(self):
        before = copy.deepcopy(self.clip)
        a = analyze(self.clip, self.points)
        b = analyze(self.clip, self.points, target_ground=10, source_ground=2)
        self.assertFalse(a['label_info']['available'])
        self.assertIsNone(a['target']['left']['support']['any_point'])
        ta, tb = a['target']['left']['trajectory'], b['target']['left']['trajectory']
        self.assertEqual(ta['positions'], tb['positions'])
        self.assertAlmostEqual(ta['min_height'] - tb['min_height'], 10.)
        self.assertEqual(self.clip, before)

    def test_invalid_clip_sampling_positions_or_ground_rejected(self):
        for change in (lambda c: c['frames'][1].update(tick=0),
                       lambda c: c['frames'][1].update(tick=.5),
                       lambda c: c['frames'][0]['bones'].pop('head')):
            clip = copy.deepcopy(self.clip); change(clip)
            with self.assertRaises(ValueError):
                analyze(clip, self.points)
        for points in (self.points[:2], self.points*np.nan):
            with self.assertRaises(ValueError):
                analyze(self.clip, points)
        with self.assertRaises(ValueError):
            analyze(self.clip, self.points, target_ground=float('nan'))

    def test_file_provenance_input_preservation_and_report_escape(self):
        with tempfile.TemporaryDirectory() as folder:
            folder = Path(folder)
            source, motion, output = [folder/n for n in ('source.npz','motion.json','motion.contacts.json')]
            np.savez(source, posed_joints=self.points, foot_contacts=np.ones((3, 4)))
            convert_npz(source, motion)
            before = [p.read_bytes() for p in (source, motion)]
            report = diagnose(source, motion, output)
            self.assertEqual([p.read_bytes() for p in (source, motion)], before)
            self.assertTrue(report['provenance']['matches_current_converter'])
            self.assertTrue(output.with_suffix('.html').is_file())
            for target in (motion, source, folder/'invalid.txt'):
                with self.assertRaises(ValueError): diagnose(source, motion, target)
            report['provenance']['motion_filename'] = '</script><script>alert(1)</script>'
            write_report(output, report)
            document = output.with_suffix('.html').read_text(encoding='utf8')
            self.assertNotIn('<script>alert(1)</script>', document)
            self.assertNotIn('__DATA__', document)
            np.savez(source, posed_joints=self.points+1)
            with self.assertRaisesRegex(ValueError, 'sha256'): diagnose(source, motion, output)


if __name__ == '__main__':
    unittest.main()

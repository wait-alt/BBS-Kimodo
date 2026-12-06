"""Root path anchors must survive smoothing, editing and undo recomputation."""
import unittest
import numpy as np


class EditorPathChecks(unittest.TestCase):
    def path(self):
        from kimodo.viz.constraint_ui import RootKeyframe2DSet
        track = RootKeyframe2DSet.__new__(RootKeyframe2DSet)
        track.keyframes = {0:np.array([0.,0.,0.]), 3:np.array([1.,0.,2.]),
                           7:np.array([2.,0.,1.])}
        track.smooth_path = True
        return track

    def test_smooth_path_preserves_anchors_and_lateral_axis(self):
        track = self.path()
        np.testing.assert_array_equal(track.interpolate_path(np.array([0,3,7])),
                                      np.stack(list(track.keyframes.values())))
        result = track.interpolate_path(np.linspace(0,7,71))
        self.assertTrue(np.isfinite(result).all())
        self.assertTrue((result[:,1] == 0).all())
        self.assertGreater(result[:,2].max(), 1.9)
        self.assertGreaterEqual(result[:,0].min(), 0)
        self.assertLessEqual(result[:,0].max(), 2)

    def test_undo_recomputes_identical_path_and_keeps_other_anchors(self):
        track = self.path()
        times = np.arange(8)
        before = track.interpolate_path(times)
        saved = track.keyframes[3].copy()
        track.keyframes[3] += [1.,0.,.5]
        changed = track.interpolate_path(times)
        self.assertFalse(np.array_equal(before, changed))
        np.testing.assert_array_equal(changed[[0,7]],before[[0,7]])
        track.keyframes[3] = saved
        np.testing.assert_array_equal(track.interpolate_path(times),before)

    def test_overlay_and_added_keys_may_arrive_out_of_order(self):
        track = self.path()
        times = np.arange(8)
        expected = track.interpolate_path(times)
        track.keyframes = {i:track.keyframes[i] for i in (0,7,3)}
        np.testing.assert_array_equal(track.interpolate_path(times),expected)
        track.smooth_path = False
        linear = track.interpolate_path(times)
        np.testing.assert_array_equal(linear[[0,3,7]],np.stack([track.keyframes[i] for i in (0,3,7)]))


if __name__ == '__main__':
    unittest.main()

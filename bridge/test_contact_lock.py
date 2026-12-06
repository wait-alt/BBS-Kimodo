import unittest
import numpy as np

from contact_lock import lock_contacts


class ContactLockTests(unittest.TestCase):
    def _motion(self, frames=8):
        positions = np.zeros((1, frames, 77, 3), dtype=np.float32)
        roots = np.zeros((1, frames, 3), dtype=np.float32)
        # The test joints match the calibrated SOMA77 ankle indices used by the lock.
        positions[0, :, 69, 0] = np.arange(frames, dtype=np.float32) * .1
        positions[0, :, 74, 0] = np.arange(frames, dtype=np.float32) * .1
        return {"posed_joints": positions, "root_positions": roots,
                "foot_contacts": np.ones((1, frames, 6), dtype=np.float32),
                "smooth_root_pos": roots.copy()}

    def test_bounded_lock_preserves_protected_frames_and_shapes(self):
        motion = self._motion()
        before = {k: v.copy() for k, v in motion.items()}
        result, info = lock_contacts(motion, np.array([True, False, False, False, False, False, False, True]),
                                     strength=1., max_shift=.05)
        self.assertTrue(info["available"])
        self.assertEqual(result["posed_joints"].shape, before["posed_joints"].shape)
        np.testing.assert_array_equal(result["root_positions"][:, 0], before["root_positions"][:, 0])
        np.testing.assert_array_equal(result["root_positions"][:, -1], before["root_positions"][:, -1])
        self.assertLessEqual(float(np.max(np.linalg.norm(result["root_positions"][0, :, [0, 2]], axis=-1))), .35)
        np.testing.assert_array_equal(motion["posed_joints"], before["posed_joints"])

    def test_no_labels_are_left_unknown(self):
        motion = self._motion()
        motion.pop("foot_contacts")
        result, info = lock_contacts(motion)
        self.assertFalse(info["available"])
        np.testing.assert_array_equal(result["root_positions"], motion["root_positions"])

    def test_invalid_labels_rejected(self):
        motion = self._motion()
        motion["foot_contacts"][0, 0, 0] = .5
        with self.assertRaises(ValueError):
            lock_contacts(motion)

    def test_toe_only_contact_is_stabilized_and_protected_gap_resets_anchor(self):
        motion = self._motion(frames=6)
        motion["posed_joints"][0, :, 70, 2] = np.arange(6, dtype=np.float32) * .2
        motion["posed_joints"][0, :, 71, 2] = np.arange(6, dtype=np.float32) * .2
        motion["foot_contacts"][:] = 0
        motion["foot_contacts"][0, :, 1] = 1  # left toe only
        result, info = lock_contacts(motion, np.array([False, False, True, False, False, False]), strength=1.)
        self.assertGreater(info["support_points"], 0)
        self.assertEqual(info["contact_segments"], 2)
        np.testing.assert_array_equal(result["root_positions"][:, 2], motion["root_positions"][:, 2])
        # The protected frame is untouched and does not make the later segment jump
        # back toward the first segment's anchor.
        np.testing.assert_array_equal(result["posed_joints"][:, 2], motion["posed_joints"][:, 2])
        self.assertLess(float(result["root_positions"][0, 4, 2]), 0.)

    def test_optional_vertical_lock_is_bounded(self):
        motion = self._motion(frames=4)
        motion["posed_joints"][0, :, 69, 1] = np.arange(4, dtype=np.float32) * .2
        result, info = lock_contacts(motion, strength=1., include_vertical=True, max_vertical_shift=.03)
        self.assertTrue(info["include_vertical"])
        self.assertLessEqual(float(np.max(np.abs(result["root_positions"][0, :, 1]))), .03 + 1e-6)


if __name__ == "__main__":
    unittest.main()

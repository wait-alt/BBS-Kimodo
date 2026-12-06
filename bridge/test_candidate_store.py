import tempfile
import unittest
from pathlib import Path

import numpy as np

from candidate_store import CandidateStore


def candidate(frames=20, samples=2, identity=None, seed=1):
    rng = np.random.default_rng(seed)
    positions = rng.normal(size=(samples, frames, 77, 3)).astype(np.float32)
    rotations = np.broadcast_to(np.eye(3, dtype=np.float32), (samples, frames, 77, 3, 3)).copy()
    local = rotations.copy()
    roots = positions[:, :, 0].copy()
    return {"id": identity or ("%032x" % seed), "created": seed,
            "raw": {"posed_joints": positions, "global_rot_mats": rotations,
                    "local_rot_mats": local, "root_positions": roots},
            "metadata": {"seed": seed, "prompts": ["Walk"]}}


class CandidateStoreChecks(unittest.TestCase):
    def test_roundtrip_and_bounded_prepend(self):
        with tempfile.TemporaryDirectory() as folder:
            store = CandidateStore(Path(folder), max_entries=2)
            first = candidate(seed=1)
            second = candidate(seed=2)
            third = candidate(seed=3)
            store.prepend(first)
            store.prepend(second)
            store.prepend(third)
            restored = CandidateStore(Path(folder), max_entries=2).list()
            self.assertEqual([entry["id"] for entry in restored], [third["id"], second["id"]])
            self.assertTrue(np.array_equal(restored[0]["raw"]["posed_joints"], third["raw"]["posed_joints"]))

    def test_corrupt_entry_is_ignored_and_clear_is_atomic(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder)
            store = CandidateStore(path)
            entry = candidate()
            store.prepend(entry)
            (path / entry["id"] / "motion.npz").write_bytes(b"bad")
            self.assertEqual(CandidateStore(path).list(), [])
            store.clear()
            self.assertEqual(CandidateStore(path).list(), [])

    def test_metadata_is_defensively_copied(self):
        with tempfile.TemporaryDirectory() as folder:
            store = CandidateStore(folder)
            entry = candidate()
            saved = store.prepend(entry)
            saved[0]["metadata"]["prompts"][0] = "changed"
            self.assertEqual(store.list()[0]["metadata"]["prompts"], ["Walk"])


if __name__ == "__main__":
    unittest.main()

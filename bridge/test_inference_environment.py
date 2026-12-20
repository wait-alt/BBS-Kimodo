import unittest

from inference_environment import supports_compute_capability


class ComputeCapabilityTests(unittest.TestCase):
    def test_ampere_device_has_matching_kernel(self):
        self.assertTrue(supports_compute_capability((8, 6), ["sm_86", "sm_90"]))

    def test_ada_device_uses_compatible_same_major_kernel(self):
        self.assertTrue(supports_compute_capability((8, 9), ["sm_86", "sm_90"]))

    def test_blackwell_device_has_matching_kernel(self):
        self.assertTrue(supports_compute_capability((12, 0), ["sm_90", "sm_120"]))

    def test_unavailable_architecture_is_reported_as_unsupported(self):
        self.assertFalse(supports_compute_capability((13, 0), ["sm_86", "sm_90", "sm_120"]))


if __name__ == "__main__":
    unittest.main()

import copy
import importlib.util
import math
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import numpy as np
from path_constraints import validate_path, arrays, model_arguments, measure, SCHEMA
from server import validate_request


def route():
    return {"schema": SCHEMA, "waypoints": [dict(time=0, x=0, z=0),
            dict(time=2, x=0, z=1.4), dict(time=4, x=1.4, z=1.4)]}


class PathTests(unittest.TestCase):
    def test_disabled_and_request_copy(self):
        self.assertIsNone(validate_path(None, 4))
        self.assertEqual(model_arguments(None, 4, None, None), {})
        original = route()
        normalized = validate_request(dict(prompt="walk", path=original))["path"]
        original["waypoints"][1]["x"] = 10
        self.assertEqual(normalized["waypoints"][1]["x"], 0)
        self.assertIsNone(normalized["initial_heading_degrees"])
        with self.assertRaises(ValueError):
            validate_request(dict(prompt="walk", path=route(), root_correction=True))

    def test_bad_schema_bounds_origin_times_and_types(self):
        bad = [[], {}, {**route(), "schema": "wrong"}, {**route(), "unknown": 1},
               {**route(), "dense": 1}, {**route(), "initial_heading_degrees": True},
               {**route(), "initial_heading_degrees": 181}, {**route(), "waypoints": []}]
        for field, value in [("time", 4.01), ("time", True), ("time", "2"),
                             ("x", 64.01), ("z", float("inf")), ("x", float("nan"))]:
            r = route(); r["waypoints"][1][field] = value; bad.append(r)
        for point in [dict(time=.01, x=0, z=0), dict(time=0, x=.01, z=0)]:
            r = route(); r["waypoints"][0] = point; bad.append(r)
        r = route(); r["waypoints"][1]["time"] = .001; bad.append(r)
        r = route(); r["waypoints"][1]["time"] = 4; bad.append(r)
        r = route(); r["waypoints"][1]["y"] = 0; bad.append(r)
        r = route(); r["waypoints"] *= 11; bad.append(r)
        for r in bad:
            with self.subTest(r=r), self.assertRaises(ValueError): validate_path(r, 4)

    def test_frame_rounding_endpoint_and_dense_interpolation(self):
        r = route(); indices, positions = arrays(r, 4)
        np.testing.assert_array_equal(indices, [0, 60, 119])
        self.assertEqual(positions.shape, (3, 2))
        r["waypoints"][1]["time"] = .5 / 30
        np.testing.assert_array_equal(arrays(r, 4)[0], [0, 1, 119])
        r = route(); r["dense"] = True
        indices, positions = arrays(r, 4)
        np.testing.assert_array_equal(indices, np.arange(120))
        np.testing.assert_allclose(positions[30], [0, .7], atol=1e-6)
        np.testing.assert_allclose(positions[-1], [1.4, 1.4], atol=1e-6)
        r["waypoints"][-1]["time"] = 3
        indices, positions = arrays(r, 4)
        np.testing.assert_array_equal(indices, np.arange(91))
        np.testing.assert_allclose(positions[-1], [1.4, 1.4])

    def test_measurement_uses_xz_and_reports_actual_error(self):
        r = route(); indices, targets = arrays(r, 4)
        roots = np.zeros((120, 3)); roots[:, 1] = 20
        roots[indices[:, None], [0, 2]] = targets + [0.3, 0.4]
        report = measure(r, 4, 30, dict(smooth_root_pos=roots))
        self.assertAlmostEqual(report["max_error_m"], .5)
        self.assertFalse(report["exact_lock"])
        for roots in [np.zeros((1, 120, 3)), np.zeros((119, 3)), np.full((120, 3), np.nan)]:
            with self.assertRaises(ValueError): measure(r, 4, 30, dict(smooth_root_pos=roots))

    @unittest.skipUnless(importlib.util.find_spec("kimodo"), "Requires inference environment")
    def test_real_constraint_class_and_optional_heading(self):
        from kimodo.constraints import Root2DConstraintSet
        from kimodo.skeleton import SOMASkeleton77
        generator = SimpleNamespace(fps=30, skeleton=SOMASkeleton77())
        # Real class is constructed; no AI inference in this unit check.
        args = model_arguments(route(), 4, generator, "cpu")
        self.assertIsInstance(args["constraint_lst"][0], Root2DConstraintSet)
        np.testing.assert_array_equal(args["constraint_lst"][0].frame_indices.numpy(), [0, 60, 119])
        np.testing.assert_allclose(args["constraint_lst"][0].smooth_root_2d.numpy()[-1], [1.4, 1.4])
        self.assertIsNone(args["constraint_lst"][0].global_root_heading)
        self.assertNotIn("first_heading_angle", args)
        r = route(); r["initial_heading_degrees"] = 90
        self.assertAlmostEqual(model_arguments(r, 4, generator, "cpu")["first_heading_angle"], math.pi / 2)


if __name__ == "__main__": unittest.main()

"""Publication and HTTP contract checks; conversion is a fixture, not AI inference."""
import json
from pathlib import Path
import tempfile
import threading
import unittest
from unittest.mock import patch
from urllib.request import urlopen, Request
from urllib.error import HTTPError

import numpy as np
from editor_exports import ExportStore, control_server, public_export


class EditorExportChecks(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.store = ExportStore(self.temp.name)
        self.motion = {"posed_joints": np.zeros((3, 77, 3)),
            "global_rot_mats": np.broadcast_to(np.eye(3), (3, 77, 3, 3)).copy()}

    def publish(self):
        def convert(source, target, **kwargs):
            Path(target).write_text(json.dumps({"frames":[
                {"bones":{"Move_X":{"t":[1,2,3]}}},
                {"bones":{"Move_X":{"t":[2,3,4]}}},
                {"bones":{"Move_X":{"t":[3,4,5]}}}]}), encoding="utf-8")
        with patch("editor_exports.convert_npz", convert):
            return self.store.publish(self.motion, fps=30, metadata={"prompts":["Walk."]})

    def test_import_root_offset_and_start_tick_are_published(self):
        def convert(source, target, **kwargs):
            Path(target).write_text(json.dumps({"frames":[
                {"bones":{"Move_X":{"t":[1,2,3]}}},
                {"bones":{"Move_X":{"t":[2,3,4]}}}]}), encoding="utf-8")
        metadata = {"bbs_import": {"start_tick": 42, "source_root_offset_pixels": [10, -2, .5]}}
        with patch("editor_exports.convert_npz", convert):
            result = self.store.publish({"posed_joints": np.zeros((2,77,3)),
                "global_rot_mats": np.broadcast_to(np.eye(3), (2,77,3,3)).copy()}, fps=30, metadata=metadata)
        self.assertEqual(result["start_tick"], 42.)
        self.assertEqual(result["source_root_offset_pixels"], [10., -2., .5])
        exported = json.loads(Path(result["motion_path"]).read_text(encoding="utf-8"))
        self.assertEqual(exported["frames"][0]["bones"]["Move_X"]["t"], [11., 0., 3.5])

    def test_immutable_exports_and_defensive_snapshot(self):
        a = self.publish()
        digest = Path(a["motion_path"]).read_bytes()
        b = self.publish()
        self.assertNotEqual(a["id"], b["id"])
        self.assertEqual(Path(a["motion_path"]).read_bytes(), digest)
        latest = self.store.latest()
        latest["generation"]["prompts"][0] = "Changed"
        self.assertEqual(self.store.latest()["generation"]["prompts"], ["Walk."])

    def test_conversion_failure_does_not_publish(self):
        previous = self.publish()
        with patch("editor_exports.convert_npz", side_effect=ValueError("Bad rotations")):
            with self.assertRaisesRegex(ValueError, "Bad rotations"):
                self.store.publish(self.motion, fps=30, metadata={})
        self.assertEqual(self.store.latest(), previous)

    def test_candidate_axis_nonfinite_fps_and_object_rejected(self):
        for fps in (0, -1, float("nan"), float("inf")):
            with self.assertRaises(ValueError): self.store.publish(self.motion, fps=fps, metadata={})
        for value in (self.motion["posed_joints"][None], np.full((3,77,3), np.nan)):
            with self.assertRaises(ValueError): self.store.publish({**self.motion,"posed_joints":value},fps=30,metadata={})
        with self.assertRaises(ValueError): self.store.publish({**self.motion,"bad":np.array([object()])},fps=30,metadata={})
        self.assertIsNone(self.store.latest())

    def test_loopback_discovery_read_only_and_empty(self):
        server = control_server(self.store, 0, 18080)
        thread = threading.Thread(target=server.serve_forever,daemon=True)
        thread.start()
        try:
            url = f"http://127.0.0.1:{server.server_address[1]}"
            with urlopen(url+"/health") as response:
                health = json.load(response)
            self.assertEqual(health["service"], "bbs-kimodo-native-editor")
            self.assertEqual(health["release"], "0.5.8")
            self.assertIn("native_postprocess",health["capabilities"])
            with self.assertRaises(HTTPError) as error: urlopen(url+"/latest")
            self.assertEqual(error.exception.code,404)
            with self.assertRaises(HTTPError) as error: urlopen(Request(url+"/latest",data=b"{}",method="POST"))
            self.assertEqual(error.exception.code,405)
            result=self.publish()
            with urlopen(url+"/latest") as response: self.assertEqual(json.load(response),public_export(result))
        finally:
            server.shutdown(); server.server_close(); thread.join(2)


if __name__ == "__main__": unittest.main()

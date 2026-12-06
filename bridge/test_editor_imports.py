import copy
import json
from pathlib import Path
import tempfile
import threading
import unittest
from urllib.request import Request, urlopen
from urllib.error import HTTPError
from editor_imports import ImportStore, validate_import, reconstruct_import, MAX_BODY
from editor_exports import ExportStore, control_server


def fixture():
    bones = {b: {"q": [0,0,0,1], "t": [0,0,0]} for b in __import__("continuation").BONES}
    return {"schema":"bbs-kimodo-editor-import/1", "rig":"star-3.6-welded-thick",
        "snapshot_sha256":"a"*64, "start_tick":0, "fps":30,
        "frames":[{"bones":copy.deepcopy(bones)} for _ in range(16)]}


class EditorImportChecks(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.store = ImportStore(Path(self.temp.name)/"imports")

    def test_last_short_chunk_and_boundaries(self):
        data = fixture()
        self.assertEqual(len(validate_import(data)["frames"]),16)
        for count in (15, 16, 300, 301):
            data["frames"] = [copy.deepcopy(data["frames"][0]) for _ in range(count)]
            self.assertEqual(len(validate_import(data)["frames"]),count)
        for key,value in (("start_tick",-1),("start_tick",float("nan")),("fps",True),("fps",29),
                          ("snapshot_sha256","../../x"),("frames",data["frames"]+[data["frames"][0]])):
            with self.assertRaises(ValueError): validate_import({**data,key:value})

    def test_bad_bones_quaternion_translation(self):
        for kind in ("q", "t", "nan", "extra"):
            data=fixture()
            value=data["frames"][-1]["bones"]["left_arm"]
            if kind=="q": value["q"]=[0,0,0,0]
            if kind=="t": value["t"]=[1,0,0]
            if kind=="nan": value["q"][0]=float("nan")
            if kind=="extra": value["oops"]=1
            with self.assertRaises(ValueError): validate_import(data)

    def test_sparse_indices_optional_and_strict(self):
        data = fixture()
        self.assertNotIn("keyframe_indices", validate_import(data))
        for indices in ([], [0], [0, 6, 15]):
            data["keyframe_indices"] = indices
            checked = validate_import(data)
            self.assertEqual(checked["keyframe_indices"], indices)
            checked["keyframe_indices"].append(999)
            self.assertEqual(data["keyframe_indices"], indices)
            motion, _, _ = reconstruct_import(data)
            self.assertEqual(motion["posed_joints"].shape, (16,77,3))
        for indices in (None, {}, [True], [1.0], [-1], [16], [1,1], [2,0]):
            with self.assertRaises(ValueError): validate_import({**data, "keyframe_indices": indices})
        with self.assertRaises(ValueError): validate_import({**data, "unmapped": []})

    def test_immutable_publication_failure_keeps_previous(self):
        data=fixture(); first=self.store.publish(data)
        data["frames"][0]["bones"]["Move_X"]["t"][0]=99
        latest=self.store.latest(); latest[1]["frames"].clear()
        self.assertEqual(self.store.latest()[1]["frames"][0]["bones"]["Move_X"]["t"][0],0)
        data["fps"]=1
        with self.assertRaises(ValueError): self.store.publish(data)
        self.assertEqual(self.store.latest()[0],first)
        payload=(self.store.directory/first["id"]/"request.json").read_bytes()
        self.assertEqual(__import__("hashlib").sha256(payload).hexdigest(),first["request_sha256"])

    def test_reconstruct_full_range(self):
        motion,base,report=reconstruct_import(fixture())
        self.assertEqual(motion["posed_joints"].shape,(16,77,3))
        self.assertLess(report["max_rotation_error_degrees"],15)
        self.assertFalse(report["exact_inverse"])

    def test_repeated_pose_fit_preserves_translation_and_changed_rotation(self):
        import numpy as np
        from unittest.mock import patch
        from scipy.optimize import least_squares
        from scipy.spatial.transform import Rotation
        data = fixture()
        for i, frame in enumerate(data["frames"]):
            frame["bones"]["Move_X"]["t"] = [i * .2, 0, 0]
        data["frames"][-1]["bones"]["left_arm"]["q"] = Rotation.from_euler("x", 5, degrees=True).as_quat().tolist()
        with patch("continuation.least_squares", wraps=least_squares) as solve:
            motion, _, _ = reconstruct_import(data)
        self.assertEqual(solve.call_count, 2)
        np.testing.assert_allclose(motion["root_positions"][:, 0], np.arange(16) * .2 / 12, atol=1e-10)
        np.testing.assert_array_equal(motion["global_rot_mats"][0], motion["global_rot_mats"][14])
        self.assertFalse(np.array_equal(motion["global_rot_mats"][14], motion["global_rot_mats"][15]))

    def test_constraint_save_keeps_ui_finger_rotations(self):
        # 30-joint endpoints have different parents: saving a model projection
        # must not overwrite the 77-joint pose displayed in the editor.
        from types import SimpleNamespace
        import torch
        from kimodo.skeleton import SOMASkeleton30, SOMASkeleton77
        from kimodo.constraints import FullBodyConstraintSet
        from kimodo.demo.generation import compute_model_constraints_lst
        ui = SOMASkeleton77()
        model = SOMASkeleton30()
        local = ui.relaxed_hands_rest_pose.clone().unsqueeze(0)
        local[:, 18] = torch.eye(3)
        rotations, positions, _ = ui.fk(local, torch.zeros(1, 3))
        full = SimpleNamespace(preserve_rotations=True, get_constraint_info=lambda **_: {
            "frame_idx": [0], "joints_pos": positions, "joints_rot": rotations})
        root = SimpleNamespace(dense_path=False, get_constraint_info=lambda **_: {"frame_idx": []})
        session = SimpleNamespace(skeleton=ui, motions={0: None}, constraints={"Full-Body": full, "2D Root": root})
        bundle = SimpleNamespace(model=SimpleNamespace(skeleton=model))
        saved = compute_model_constraints_lst(session, bundle, 1, "cpu", for_save=True)[0].get_save_info()
        loaded = FullBodyConstraintSet.from_dict(ui, {k: v.tolist() if isinstance(v, torch.Tensor) else v for k, v in saved.items()})
        self.assertTrue(saved["preserve_rotations"])
        self.assertTrue(torch.allclose(loaded.global_joints_rots, rotations, atol=1e-5))
        self.assertTrue(torch.allclose(loaded.global_joints_positions, positions, atol=1e-5))
        self.assertEqual(compute_model_constraints_lst(session, bundle, 1, "cpu")[0].skeleton.nbjoints, 30)

    def test_http_import_rejects_browser_and_oversized_body(self):
        server=control_server(ExportStore(Path(self.temp.name)/"exports"),0,18082,self.store)
        thread=threading.Thread(target=server.serve_forever,daemon=True); thread.start()
        url=f"http://127.0.0.1:{server.server_address[1]}"
        try:
            payload=json.dumps(fixture()).encode()
            with urlopen(Request(url+"/imports",data=payload,method="POST")) as r:
                self.assertEqual(r.status,201); self.assertEqual(json.load(r)["frames"],16)
            for request, code in ((Request(url+"/imports",data=b"{}",headers={"Origin":"http://example.com"}),403),
                                  (Request(url+"/imports",data=b"{}",headers={"Content-Length":str(MAX_BODY+1)}),413),
                                  (Request(url+"/imports",data=b"{}"),400)):
                with self.assertRaises(HTTPError) as e: urlopen(request)
                self.assertEqual(e.exception.code,code)
            self.assertEqual(self.store.latest()[0]["frames"],16)
        finally:
            server.shutdown(); server.server_close(); thread.join(2)


if __name__ == "__main__": unittest.main()

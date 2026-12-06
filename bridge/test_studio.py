"""Studio project persistence and numerical browser transport regression tests."""
import json
from pathlib import Path
import struct
import tempfile
import threading
from http.server import ThreadingHTTPServer
from urllib.request import Request, urlopen
import unittest
from uuid import uuid4

import numpy as np
from scipy.spatial.transform import Rotation

from studio_motion import motion_packet, skeleton
from studio_server import PROJECT_SCHEMA, StudioStore, Studio, atomic_json, make_handler
from model_assets import DEFAULT_DIRECTORY
from star_bridge import ROOT


def project():
    return dict(schema=PROJECT_SCHEMA, id=uuid4().hex, name="Isolated test project", revision=0,
                actors=[dict(id=uuid4().hex, name="Test actor", visible=True, preview=True, clipId=None,
                             position=[0, 0, 0], rotation=[0, 0, 0], scale=[1, 1, 1], prompt="", duration=4)])


class StudioTests(unittest.TestCase):
    def test_bbs_source_roundtrip_keeps_actor_range_and_exact_endpoints(self):
        from test_edit_range import request
        from studio_edit import resample
        with tempfile.TemporaryDirectory() as directory:
            studio=Studio(directory, DEFAULT_DIRECTORY, ROOT / "kimodo-main")
            listener=ThreadingHTTPServer(("127.0.0.1",0),make_handler(studio,ROOT/"studio/dist"))
            thread=threading.Thread(target=listener.serve_forever,daemon=True);thread.start()
            try:
                payload=request(ticks=20,actor="isolated-test-actor")
                payload["keyframe_indices"] = [0, 10, 20, 30]
                imported=studio.imports.publish(payload)
                record=studio.import_bbs(imported["id"])
                self.assertEqual(len(record["initialEdit"]["poses"]), 4)
                self.assertEqual(record["bbsImport"]["keyframe_indices"], [0,10,20,30])
                with urlopen(f"http://127.0.0.1:{listener.server_port}/api/motions") as response:
                    listing=json.load(response)
                self.assertNotIn("initialEdit", listing[0])
                self.assertTrue(listing[0]["hasInitialEdit"])
                with urlopen(f"http://127.0.0.1:{listener.server_port}/api/motions/{record['id']}/initial-edit") as response:
                    self.assertEqual(json.load(response),record["initialEdit"])
                # Existing alpha.1 library items had no stored edit or key indices.
                old=record.copy();old.pop("initialEdit")
                old["bbsImport"]={k:v for k,v in record["bbsImport"].items() if k not in ("keyframe_indices","constraint_mode")}
                atomic_json(studio.store.path("motions",record["id"]),old)
                self.assertEqual(studio.initial_edit(record["id"]),record["initialEdit"])
                # Generation uses 30 samples; BBS requires 31 endpoint-inclusive samples.
                from studio_motion import load_motion
                motion,fps=load_motion(studio.store.path("motions",record["id"],".npz"))
                sampled=resample(motion,fps,np.linspace(0,1,30))
                path=Path(directory)/"generated-test-only.npz"
                np.savez(path,**sampled,mocap_frame_rate=29.)
                generated=studio.store.add_motion(path,"Isolated synthetic roundtrip",bbsImport=record["bbsImport"])
                project_id=uuid4().hex
                body=dict(clipId=generated["id"],binding=dict(projectId=project_id,revision=4))
                req=Request(f"http://127.0.0.1:{listener.server_port}/api/bbs/export",data=json.dumps(body).encode(),headers={"Content-Type":"application/json"})
                with urlopen(req,timeout=30) as response:
                    result=json.load(response)
                clip=json.loads(Path(result["motion_path"]).read_text())
                self.assertEqual(len(clip["frames"]),31)
                self.assertEqual(clip["edit_range"]["source"],payload["source"])
                self.assertEqual(clip["edit_range"]["project_id"],project_id)
                self.assertEqual(clip["frames"][0]["bones"],payload["frames"][0]["bones"])
                self.assertEqual(clip["frames"][-1]["bones"],payload["frames"][-1]["bones"])
            finally:
                listener.shutdown();listener.server_close();thread.join();studio.jobs.close()

    def test_completed_candidate_is_recovered_after_restart_without_browser_poll(self):
        with tempfile.TemporaryDirectory() as directory:
            store = StudioStore(directory)
            key = uuid4().hex
            folder = Path(directory) / "jobs" / key
            folder.mkdir(parents=True)
            positions = np.tile(np.asarray(skeleton()["neutral"]), (2, 1, 1))
            rotations = np.tile(np.eye(3), (2, 77, 1, 1))
            source = folder / "motion.npz"
            np.savez(source, posed_joints=positions, global_rot_mats=rotations, local_rot_mats=rotations,
                     root_positions=np.zeros((2, 3)), mocap_frame_rate=20.)
            atomic_json(store.path("bindings", key), dict(name="Isolated recovery fixture",
                binding=dict(projectId=uuid4().hex, actorId=uuid4().hex, revision=0)))
            atomic_json(folder / "request.json", dict(prompt="Synthetic fixture; no inference", duration=.05))
            atomic_json(folder / "candidate_manifest.json", dict(candidates=[dict(index=0, status="complete", npz_path=str(source))]))
            studio = Studio(directory, DEFAULT_DIRECTORY, ROOT / "kimodo-main")
            try:
                result = studio.job(key)
                self.assertEqual(result["status"], "complete")
                self.assertEqual(len(result["candidates"]), 1)
                self.assertEqual(len(studio.store.list("motions")), 1)
                self.assertEqual(studio.job(key), result)
            finally:
                studio.jobs.close()

    def test_atomic_save_conflict_and_reopen(self):
        with tempfile.TemporaryDirectory() as directory:
            store = StudioStore(directory)
            value = project()
            first = store.save_project(value, 0)
            self.assertEqual(first["storageVersion"], 1)
            value["name"] = "Updated name"
            with self.assertRaisesRegex(RuntimeError, "其他窗口"):
                store.save_project(value, 0)
            saved = store.save_project(value, 1)
            reopened = StudioStore(directory).read("projects", value["id"])
            self.assertEqual(reopened, saved)
            self.assertEqual(reopened["storageVersion"], 2)
            self.assertFalse(list(Path(directory).rglob("*.tmp")))

    def test_motion_resource_persists_independently_of_project_reference(self):
        with tempfile.TemporaryDirectory() as directory:
            store = StudioStore(directory)
            joints = np.tile(np.asarray(skeleton()["neutral"]), (2, 1, 1))
            matrices = np.tile(np.eye(3), (2, 77, 1, 1))
            source = Path(directory) / "test-only.npz"
            np.savez(source, posed_joints=joints, global_rot_mats=matrices, local_rot_mats=matrices,
                     root_positions=np.zeros((2, 3)), mocap_frame_rate=20.)
            record = store.add_motion(source, "Synthetic isolated fixture")
            value = project()
            value["actors"][0]["clipId"] = record["id"]
            store.save_project(value, 0)
            value["actors"][0]["clipId"] = None
            store.save_project(value, 1)
            self.assertEqual(StudioStore(directory).read("motions", record["id"]), record)
            self.assertTrue(store.path("motions", record["id"], ".npz").is_file())

    def test_binary_animation_preserves_joint_order_positions_and_orientation(self):
        rng = np.random.default_rng(42)
        rotations = Rotation.from_rotvec(rng.normal(size=(3*77, 3))).as_matrix().reshape(3, 77, 3, 3)
        positions = rng.normal(size=(3, 77, 3))
        packet = motion_packet(dict(posed_joints=positions, global_rot_mats=rotations), 30)
        size = struct.unpack("<I", packet[:4])[0]
        header = json.loads(packet[4:4+size])
        data = np.frombuffer(packet, dtype="<f4", offset=4+size).reshape(3, 77, 7)
        self.assertEqual(size % 4, 0)
        self.assertEqual(header["skeleton"]["names"], skeleton()["names"])
        self.assertEqual(header["duration"], 2/30)
        np.testing.assert_allclose(data[:, :, :3], positions, atol=2e-7)
        reconstructed = Rotation.from_quat(data[:, :, 3:].reshape(-1, 4)).as_matrix().reshape(rotations.shape)
        np.testing.assert_allclose(reconstructed, rotations, atol=1e-7)


if __name__ == "__main__":
    unittest.main()

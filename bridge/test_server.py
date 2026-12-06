import http.client
import json
from pathlib import Path
import tempfile
import subprocess
import sys
import threading
import time
import unittest
from unittest.mock import patch

import numpy as np

from server import Handler, Jobs, ThreadingHTTPServer
import test_bridge


class ServiceTests(unittest.TestCase):
    def test_candidate_worker_crash_preserves_exit_code(self):
        from generation_options import DEFAULTS
        with patch("server.subprocess.Popen") as launch:
            launch.return_value.wait.return_value = 3221225477
            status, job = self.request("POST", "/jobs", dict(prompt="crash fixture", generation_options=DEFAULTS))
            self.assertEqual(status, 202)
            result = self.wait_job(job["id"])
        self.assertEqual(result["status"], "failed")
        self.assertIn("0xC0000005", result["error"])
        self.assertIn("inference.log", result["error"])

    def test_native_conditions_dense_upload_forwarding_and_small_poll_response(self):
        from test_native_conditions import conditions
        from native_conditions import reconstruct
        self.jobs.postprocess = False
        self.assertIn("native_conditions", self.request("GET", "/health")[1]["capabilities"])
        native = conditions()
        # More than 64 KB, as happens when BBS has an already baked source clip.
        native["samples"] = [dict(native["samples"][i % 3], frame_index=i) for i in range(60)]
        payload = dict(prompt="fixture, not AI", duration=2, request_id="d" * 32, native_conditions=native)
        self.assertGreater(len(json.dumps(payload)), 65536)
        forwarded = []
        def generate_output(command, **kwargs):
            self.assertIn("--native-conditions", command)
            source = json.loads(Path(command[command.index("--native-conditions") + 1]).read_text())
            forwarded.append(source)
            motion, _, _ = reconstruct(source)
            path = Path(command[command.index("--output") + 1])
            np.savez(path, posed_joints=motion["posed_joints"], global_rot_mats=motion["global_rot_mats"])
            process = unittest.mock.Mock(); process.wait.return_value = 0
            return process
        with patch("server.subprocess.Popen", side_effect=generate_output):
            code, job = self.request("POST", "/jobs", payload)
            self.assertEqual(code, 202, job)
            self.assertNotIn("request", job)
            deadline = time.monotonic() + 45
            while time.monotonic() < deadline:
                result = self.request("GET", "/jobs/" + job["id"])[1]
                if result["status"] in ("complete", "failed"): break
                time.sleep(.05)
        self.assertEqual(result["status"], "complete", result)
        self.assertLess(len(json.dumps(result)), 65536)
        self.assertEqual(len(forwarded), 1)
        self.assertEqual(len(forwarded[0]["samples"]), 60)
        self.assertEqual(self.request("POST", "/jobs", payload)[0], 202)
        changed = dict(payload, native_conditions=dict(native, snapshot_sha256="e" * 64))
        self.assertEqual(self.request("POST", "/jobs", changed)[0], 409)
        clip = json.loads(Path(result["motion_path"]).read_text())
        self.assertEqual(clip["native_conditions"]["snapshot_sha256"], native["snapshot_sha256"])

    def test_continuation_report_reaches_existing_http_button(self):
        self.jobs.postprocess = False
        def generate_output(command, **kwargs):
            folder = Path(command[command.index('--output') + 1]).parent
            # Use the edited request already frozen by Jobs; produce matching
            # synthetic motion only, not a real AI prediction.
            from continuation import reconstruct
            data = json.loads((folder/'continuation.json').read_text())
            native,_,_ = reconstruct(data)
            np.savez(folder/'motion.npz', posed_joints=native['posed_joints'],
                     global_rot_mats=native['global_rot_mats'], foot_contacts=np.ones((10,6),bool))
            process = unittest.mock.Mock();process.wait.return_value=0
            return process
        from test_continuation import edited_history
        with patch('server.subprocess.Popen',side_effect=generate_output):
            _,job=self.request('POST','/jobs',dict(prompt='diagnostic fixture, not AI',duration=2,
                                                 continuation=dict(edited_history(),transition_seconds=.1)))
            deadline=time.monotonic()+45
            while time.monotonic()<deadline:
                result=self.request('GET','/jobs/'+job['id'])[1]
                if result['status'] in ('complete','failed'):break
                time.sleep(.05)
        self.assertEqual(result['status'],'complete',result)
        self.assertEqual(result['diagnostics_status'],'complete',result)
        self.assertEqual(result['contact_summary']['transition']['frames'],3)
        self.assertIn('transition_diagnostics',self.request('GET','/health')[1]['capabilities'])
        connection=http.client.HTTPConnection(*self.server.server_address,timeout=5)
        connection.request('GET',result['contact_report_url']);response=connection.getresponse()
        self.assertEqual(response.status,200)
        self.assertIn('续接过渡诊断',response.read().decode('utf-8'));connection.close()

    def test_continuation_transition_http_validation_forwarding_and_deduplication(self):
        from test_continuation import edited_history
        self.jobs.postprocess = False
        self.assertIn('continuation_transition', self.request('GET', '/health')[1]['capabilities'])
        def generate(key, request):
            self.jobs.update(key, status='failed', error='Fixture complete; no inference')
        history = edited_history()
        with patch.object(self.jobs, 'generate', side_effect=generate) as worker:
            for i, seconds in enumerate((None, .8, 0)):
                c = dict(history)
                if seconds is not None: c['transition_seconds'] = seconds
                payload = dict(prompt='walk', duration=2, request_id=f'{i+1:032x}', continuation=c)
                code, job = self.request('POST', '/jobs', payload)
                self.assertEqual(code, 202)
                self.wait_job(job['id'])
                self.assertEqual(worker.call_args.args[1]['continuation']['transition_seconds'], 10/30 if seconds is None else seconds)
                normalized = dict(payload, continuation=dict(c, transition_seconds=10/30 if seconds is None else seconds))
                self.assertEqual(self.request('POST', '/jobs', normalized)[0], 202)
                changed = dict(payload, continuation=dict(c, transition_seconds=.2))
                self.assertEqual(self.request('POST', '/jobs', changed)[0], 409)
            self.assertEqual(worker.call_count, 3)
            for value in (True, '0.5', None, -.1, 2.1):
                self.assertEqual(self.request('POST', '/jobs', dict(prompt='walk', continuation=dict(history, transition_seconds=value)))[0], 400)
            self.assertEqual(worker.call_count, 3)

    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.jobs = Jobs(Path(self.folder.name), "Kimodo-SOMA-RP-v1", "cpu", Path(self.folder.name))
        handler = type("TestHandler", (Handler,), {"jobs": self.jobs, "log_message": lambda *_: None})
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()
        self.jobs.close()
        self.folder.cleanup()

    def request(self, method, path, data=None, headers=None):
        connection = http.client.HTTPConnection(*self.server.server_address, timeout=5)
        body = json.dumps(data) if data is not None else None
        connection.request(method, path, body=body, headers=headers or {})
        response = connection.getresponse()
        result = response.status, json.loads(response.read())
        connection.close()
        return result

    def wait_job(self, key):
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            code, job = self.request("GET", "/jobs/" + key)
            self.assertEqual(code, 200)
            if job["status"] in ("failed", "complete", "cancelled"):
                return job
            time.sleep(.01)
        self.fail("Job did not finish")

    def test_health_and_rejected_requests(self):
        code, health = self.request("GET", "/health")
        self.assertEqual(code, 200)
        self.assertFalse(health["inference_verified"])
        self.assertEqual(health["converter"], "star-orientation-v3")
        self.assertEqual(health["retarget_mode"], "auto")
        self.assertEqual(health["coordinates"]["position_axes"], [-1, 1, -1])
        self.assertTrue(health["bridge_path"].endswith("server.py"))
        self.assertIn("cancel", health["capabilities"])
        self.assertIn("request_id", health["capabilities"])
        self.assertIn("progress", health["capabilities"])
        self.assertIn("native_full_body_rotations_v1", health["capabilities"])
        self.assertEqual(self.request("GET", "/jobs/missing")[0], 404)
        for data in ({}, [], {"prompt": "walk", "duration": 3601}, {"prompt": "walk", "duration": 1 / 30}):
            self.assertEqual(self.request("POST", "/jobs", data)[0], 400)
        self.assertEqual(self.request("POST", "/jobs", {"prompt": "walk"},
                                      {"Origin": "https://example.com"})[0], 400)
        self.assertEqual(self.request("POST", "/jobs/missing/cancel")[0], 404)
        self.assertEqual(self.request("GET", "/jobs/../log")[0], 404)

    def test_health_reports_dependency_failure_without_claiming_inference(self):
        self.jobs.environment = {"python": "fixture-python", "dependencies_ready": False,
                                 "environment_error": "transformers import failed", "cuda_available": False,
                                 "text_encoder_device": "cpu"}
        health = self.request("GET", "/health")[1]
        self.assertFalse(health["dependencies_ready"])
        self.assertFalse(health["inference_verified"])
        self.assertIn("transformers", health["environment_error"])
        with patch("server.subprocess.Popen") as launch:
            self.assertEqual(self.request("POST", "/jobs", {"prompt": "walk"})[0], 503)
            launch.assert_not_called()

    def test_missing_weights_reject_job_without_launch(self):
        self.jobs.models_directory = Path(self.folder.name) / "no-models"
        self.jobs.assets = {"weights_ready": False, "weights_error": "Missing weights",
                            "models_directory": str(self.jobs.models_directory), "hashes_checked": False}
        self.assertFalse(self.request("GET", "/health")[1]["weights_ready"])
        with patch("server.subprocess.Popen") as launch:
            code, result = self.request("POST", "/jobs", {"prompt": "walk"})
            self.assertEqual(code, 503)
            self.assertIn("model_assets.py", result["error"])
            self.assertEqual(self.jobs.jobs, {})
            launch.assert_not_called()

    def test_request_id_is_idempotent(self):
        entered, release = threading.Event(), threading.Event()
        key = "a" * 32

        def generate(key, request):
            entered.set()
            release.wait(5)
            self.jobs.update(key, status="failed", error="Fixture stopped")

        with patch.object(self.jobs, "generate", side_effect=generate) as worker:
            try:
                payload = {"prompt": "fixture", "request_id": key}
                self.assertEqual(self.request("POST", "/jobs", payload)[0], 202)
                self.assertTrue(entered.wait(2))
                self.assertEqual(self.request("POST", "/jobs", payload)[1]["id"], key)
                self.assertEqual(self.request("POST", "/jobs", {**payload, "prompt": "changed"})[0], 409)
                self.assertEqual(self.request("POST", "/jobs", {**payload, "request_id": "../escape"})[0], 400)
                self.assertEqual(worker.call_count, 1)
            finally:
                release.set()
            self.assertEqual(self.wait_job(key)["status"], "failed")
            self.assertEqual(self.request("POST", "/jobs", payload)[1]["status"], "failed")
            self.assertEqual(worker.call_count, 1)

    def test_timed_prompt_validation_forwarding_and_idempotency(self):
        from test_prompt_timeline import timeline
        self.assertIn("timed_prompts", self.request("GET", "/health")[1]["capabilities"])
        with patch("server.subprocess.Popen") as launch:
            self.assertEqual(self.request("POST", "/jobs", dict(prompt="walk", segments=[]))[0], 400)
            code, result = self.request("POST", "/jobs", dict(prompt="walk", segments=timeline()))
            self.assertEqual(code, 503); self.assertIn('--no-postprocess', result['error'])
            launch.assert_not_called()
        self.jobs.postprocess = False
        def launch(command, **kwargs):
            self.assertEqual(json.loads(Path(command[command.index('--segments') + 1]).read_text()), timeline())
            self.assertIn('--no-postprocess', command)
            fixture = test_bridge.BridgeTests(); fixture.setUp()
            np.savez(Path(command[command.index('--output') + 1]), posed_joints=fixture.points)
            return type('FixtureProcess', (), {'wait': lambda *a, **k: 0})()
        payload = dict(prompt='walk', request_id='c' * 32, segments=timeline())
        with patch('server.subprocess.Popen', side_effect=launch) as worker:
            code, job = self.request('POST', '/jobs', payload); self.assertEqual(code, 202)
            self.assertEqual(self.wait_job(job['id'])['status'], 'complete')
            self.assertEqual(self.request('POST', '/jobs', payload)[0], 202)
            changed = timeline(); changed[1]['prompt'] = 'wave'
            self.assertEqual(self.request('POST', '/jobs', {**payload, 'segments': changed})[0], 409)
            self.assertEqual(worker.call_count, 1)

    def test_cancel_queued_job_before_launch(self):
        entered, release = threading.Event(), threading.Event()

        def block_executor():
            entered.set()
            release.wait(5)

        self.jobs.pool.submit(block_executor)
        self.assertTrue(entered.wait(2))
        with patch("server.subprocess.Popen") as launch:
            try:
                code, job = self.request("POST", "/jobs", {"prompt": "queued"})
                self.assertEqual(code, 202)
                self.assertEqual(self.request("POST", f"/jobs/{job['id']}/cancel")[1]["status"], "cancelling")
                self.assertEqual(self.request("POST", "/jobs", {"prompt": "second"})[0], 409)
                self.assertEqual(self.request("POST", f"/jobs/{job['id']}/cancel", headers={"Origin": "https://example.com"})[0], 400)
            finally:
                release.set()
            result = self.wait_job(job["id"])
            self.assertEqual(result["status"], "cancelled")
            launch.assert_not_called()
            self.assertNotIn("motion_path", result)

    def test_cancel_running_job_stops_real_process_and_frees_slot(self):
        started = threading.Event()
        processes = []
        real_launch = subprocess.Popen

        def launch(*args, **kwargs):
            if args and args[0][0] == "taskkill.exe":
                return real_launch(*args, **kwargs)
            process = real_launch([sys.executable, "-c", "import time; print('RUNNING', flush=True); time.sleep(60)"], **kwargs)
            processes.append(process)
            started.set()
            return process

        with patch("server.subprocess.Popen", side_effect=launch):
            try:
                _, job = self.request("POST", "/jobs", {"prompt": "real process fixture, not AI"})
                self.assertTrue(started.wait(5), self.jobs.jobs)
                self.assertEqual(self.request("POST", f"/jobs/{job['id']}/cancel")[0], 200)
                result = self.wait_job(job["id"])
                self.assertEqual(result["status"], "cancelled")
                self.assertNotIn("motion_path", result)
                self.assertIsNotNone(processes[0].poll())
                self.assertEqual(self.request("POST", f"/jobs/{job['id']}/cancel")[1]["status"], "cancelled")
                started.clear()
                _, second = self.request("POST", "/jobs", {"prompt": "next fixture"})
                self.assertTrue(started.wait(5), self.jobs.jobs)
                self.request("POST", f"/jobs/{second['id']}/cancel")
                self.assertEqual(self.wait_job(second["id"])["status"], "cancelled")
            finally:
                for process in processes:
                    if process.poll() is None:
                        process.kill()
                    process.wait()

    def test_cancel_during_retargeting_does_not_publish_motion(self):
        entered, release = threading.Event(), threading.Event()

        def convert(*args, **kwargs):
            entered.set()
            release.wait(5)
            return {"frames": [1, 2]}

        with patch("server.subprocess.Popen") as launch, patch("server.convert_npz", side_effect=convert):
            launch.return_value.wait.return_value = 0
            try:
                _, job = self.request("POST", "/jobs", {"prompt": "retarget fixture"})
                self.assertTrue(entered.wait(2))
                self.request("POST", f"/jobs/{job['id']}/cancel")
            finally:
                release.set()
            result = self.wait_job(job["id"])
            self.assertEqual(result["status"], "cancelled")
            self.assertNotIn("motion_path", result)

    def test_log_tail_is_bounded_and_terminal_cancel_preserves_result(self):
        with patch("server.subprocess.Popen") as launch:
            launch.return_value.wait.return_value = 1
            _, job = self.request("POST", "/jobs", {"prompt": "log fixture"})
            self.wait_job(job["id"])
        path = Path(self.folder.name) / job["id"] / "inference.log"
        path.write_text("x" * 20000 + "LAST LINE", encoding="utf-8")
        code, result = self.request("GET", f"/jobs/{job['id']}/log")
        self.assertEqual(code, 200)
        self.assertTrue(result["truncated"])
        self.assertEqual(len(result["log"]), 16384)
        self.assertTrue(result["log"].endswith("LAST LINE"))
        self.assertEqual(self.request("POST", f"/jobs/{job['id']}/cancel")[1]["status"], "failed")

    def test_failed_backend_is_pollable(self):
        with patch("server.subprocess.Popen") as launch:
            launch.return_value.wait.return_value = 1
            code, job = self.request("POST", "/jobs", {"prompt": "walk"})
            self.assertEqual(code, 202)
            result = self.wait_job(job["id"])
            self.assertEqual(result["status"], "failed")
            self.assertIn("inference.log", result["error"])
            self.assertFalse("motion_path" in result)

    def test_fixture_backend_converts_and_completes(self):
        self.jobs.postprocess = False
        fixture = test_bridge.BridgeTests()
        fixture.setUp()

        def launch(command, **kwargs):
            self.assertEqual(command[1], "-B")
            self.assertEqual(Path(command[2]).name, "generate_motion.py")
            self.assertIn("--models-dir", command)
            self.assertIn("--no-postprocess", command)
            self.assertEqual(kwargs["env"]["PYTHONUNBUFFERED"], "1")
            self.assertEqual(kwargs["env"]["CUDA_VISIBLE_DEVICES"], "")
            self.assertEqual(kwargs["cwd"], Path(self.folder.name).resolve())
            path = Path(command[command.index("--output") + 1])
            np.savez(path, posed_joints=fixture.points, mocap_frame_rate=30.)
            return type("FixtureProcess", (), {"wait": lambda *a, **k: 0})()

        with patch("server.subprocess.Popen", side_effect=launch):
            code, job = self.request("POST", "/jobs", {"prompt": "fixture, not AI"})
            self.assertEqual(code, 202)
            result = self.wait_job(job["id"])
            self.assertEqual(result["status"], "complete")
            self.assertEqual(result["progress"], 1.0)
            motion = json.loads(Path(result["motion_path"]).read_text())
            self.assertEqual(len(motion["frames"]), 3)
            self.assertEqual(motion["schema"], "bbs-kimodo-motion/1")
            self.assertEqual(result["root_correction_status"], "disabled")
            self.assertNotIn("original_motion_path", result)
            self.assertNotIn("root_correction", motion)

    def test_diffusion_progress_event_is_exposed_and_completes_at_one(self):
        self.jobs.postprocess = False
        first_wait = threading.Event()
        release = threading.Event()
        command = None

        class ProgressProcess:
            calls = 0

            def wait(self, timeout=None):
                if self.calls == 0:
                    self.calls += 1
                    log = Path(command[command.index("--output") + 1]).parent / "inference.log"
                    from generation_progress import GenerationProgress
                    events=[]
                    reporter=GenerationProgress(candidate=2,candidates=3,emit=events.append)
                    reporter.segment=1
                    reporter.phase("sampling",31,100)
                    log.write_text(json.dumps(events[-1])+"\n", encoding="utf-8")
                    first_wait.set()
                    raise subprocess.TimeoutExpired(command, timeout)
                release.wait(5)
                return 0

        def launch(command_value, **kwargs):
            nonlocal command
            command = command_value
            return ProgressProcess()

        with patch("server.subprocess.Popen", side_effect=launch), patch(
                "server.convert_npz", return_value={"frames": [{}]}):
            _, job = self.request("POST", "/jobs", {"prompt": "progress fixture"})
            self.assertTrue(first_wait.wait(2))
            deadline = time.monotonic() + 5
            observed = None
            while time.monotonic() < deadline:
                observed = self.request("GET", "/jobs/" + job["id"])[1]
                if (observed.get("progress") or 0) >= .31:
                    break
                time.sleep(.01)
            self.assertIsNotNone(observed)
            self.assertGreaterEqual(observed["progress"], .31)
            self.assertEqual(observed["phase"],"sampling")
            self.assertEqual(observed["progress_detail"]["candidate"],2)
            release.set()
            result = self.wait_job(job["id"])
            self.assertEqual(result["status"], "complete")
            self.assertEqual(result["progress"], 1.0)

    def test_path_http_validation_forwarding_metrics_and_idempotency(self):
        from test_path_constraints import route
        self.assertIn("path_constraints", self.request("GET", "/health")[1]["capabilities"])
        with patch("server.subprocess.Popen") as launch:
            for payload in (dict(prompt="walk", path=[]), dict(prompt="walk", path=route(), root_correction=True)):
                self.assertEqual(self.request("POST", "/jobs", payload)[0], 400)
            launch.assert_not_called()
        fixture = test_bridge.BridgeTests(); fixture.setUp()
        def launch(command, **kwargs):
            path = json.loads(Path(command[command.index("--path") + 1]).read_text())
            self.assertEqual(path["waypoints"], route()["waypoints"])
            roots = np.zeros((120, 3)); roots[60, 2] = 1.4; roots[-1, [0, 2]] = [1.5, 1.4]
            np.savez(Path(command[command.index("--output") + 1]),
                     posed_joints=np.repeat(fixture.points[:1], 120, axis=0), mocap_frame_rate=30., smooth_root_pos=roots)
            return type("FixtureProcess", (), {"wait": lambda *a, **k: 0})()
        with patch("server.subprocess.Popen", side_effect=launch):
            payload = dict(prompt="fixture, not AI", path=route(), request_id="d" * 32)
            code, job = self.request("POST", "/jobs", payload); self.assertEqual(code, 202)
            result = self.wait_job(job["id"])
            self.assertEqual(result["status"], "complete", result)
            self.assertEqual(result["path_status"], "guided")
            self.assertAlmostEqual(result["path_max_error_m"], .1, places=6)
            self.assertFalse(json.loads(Path(result["path_report_path"]).read_text())["exact_lock"])
            self.assertEqual(self.request("POST", "/jobs", payload)[1]["id"], job["id"])
            changed = route(); changed["dense"] = True
            self.assertEqual(self.request("POST", "/jobs", {**payload, "path": changed})[0], 409)

    def test_root_correction_options_validation_and_deduplication(self):
        from server import validate_request
        self.assertFalse(validate_request({'prompt': 'walk'})['root_correction'])
        self.assertIn('root_correction', self.request('GET', '/health')[1]['capabilities'])
        for options in ({'root_correction': 1}, {'max_root_offset': True}, {'max_root_offset': .09},
                        {'max_root_offset': 9}, {'max_root_offset': float('nan')}, {'max_root_offset': '2'}):
            self.assertEqual(self.request('POST', '/jobs', {'prompt': 'walk', **options})[0], 400)
        key = 'b' * 32
        def generate(key, request):
            self.jobs.update(key, status='failed', error='fixture')
        with patch.object(self.jobs, 'generate', side_effect=generate):
            payload = {'prompt': 'walk', 'request_id': key}
            self.assertEqual(self.request('POST', '/jobs', payload)[0], 202)
            self.wait_job(key)
            self.assertEqual(self.request('POST', '/jobs', {**payload, 'root_correction': True})[0], 409)
            self.assertEqual(self.request('POST', '/jobs', {**payload, 'max_root_offset': 3})[0], 409)

    def correction_fixture(self, contacts=True):
        fixture = test_bridge.BridgeTests(); fixture.setUp()
        p = np.repeat(fixture.points[:1], 12, axis=0)
        p[:, :, 0] += np.arange(12)[:, None] * .01
        def launch(command, **kwargs):
            data = dict(posed_joints=p, mocap_frame_rate=30.)
            if contacts:
                data['foot_contacts'] = np.zeros((len(p), 6), bool)
                data['foot_contacts'][2:10] = True
            np.savez(Path(command[command.index('--output') + 1]), **data)
            return type('FixtureProcess', (), {'wait': lambda *a, **k: 0})()
        return launch

    def test_root_correction_preserves_original_and_publishes_two_reports(self):
        with patch('server.subprocess.Popen', side_effect=self.correction_fixture()):
            _, job = self.request('POST', '/jobs', {'prompt': 'root fixture, not AI', 'root_correction': True, 'max_root_offset': .5})
            result = self.wait_job(job['id'])
        self.assertEqual(result['status'], 'complete')
        self.assertEqual(result['root_correction_status'], 'applied')
        original = Path(result['original_motion_path']); final = Path(result['motion_path'])
        a, b = json.loads(original.read_text()), json.loads(final.read_text())
        self.assertNotIn('root_correction', a)
        self.assertEqual(b['root_correction']['settings']['max_offset_pixels'], .5)
        self.assertEqual(a['frames'][0], b['frames'][0])
        self.assertEqual(a['frames'][-1], b['frames'][-1])
        self.assertTrue(final.with_suffix('.contacts.html').is_file())
        self.assertTrue(original.with_suffix('.contacts.html').is_file())
        self.assertEqual(result['diagnostics_status'], 'complete')

    def test_root_correction_missing_contacts_is_explicit_noop(self):
        with patch('server.subprocess.Popen', side_effect=self.correction_fixture(False)):
            _, job = self.request('POST', '/jobs', {'prompt': 'no labels', 'root_correction': True})
            result = self.wait_job(job['id'])
        self.assertEqual(result['root_correction_status'], 'missing_contact_labels')
        self.assertEqual(json.loads(Path(result['motion_path']).read_text())['frames'],
                         json.loads(Path(result['original_motion_path']).read_text())['frames'])

    def test_root_correction_failure_restores_original(self):
        def fail(source, original, output, *args):
            Path(output).write_text('partial write')
            raise ValueError('solver fixture failure')
        with patch('server.subprocess.Popen', side_effect=self.correction_fixture()), patch('server.correct_file', side_effect=fail):
            _, job = self.request('POST', '/jobs', {'prompt': 'failure fixture', 'root_correction': True})
            result = self.wait_job(job['id'])
        self.assertEqual(result['status'], 'complete')
        self.assertEqual(result['root_correction_status'], 'unavailable')
        self.assertIn('solver fixture', result['root_correction_error'])
        self.assertEqual(Path(result['motion_path']).read_bytes(), Path(result['original_motion_path']).read_bytes())

    def test_cancel_during_root_correction_does_not_publish_either_motion(self):
        entered, release = threading.Event(), threading.Event()
        def correct(*args, **kwargs):
            entered.set(); release.wait(5)
            raise ValueError('fixture cancelled')
        with patch('server.subprocess.Popen', side_effect=self.correction_fixture()), patch('server.correct_file', side_effect=correct):
            try:
                _, job = self.request('POST', '/jobs', {'prompt': 'cancel correction', 'root_correction': True})
                self.assertTrue(entered.wait(2))
                self.request('POST', f'/jobs/{job["id"]}/cancel')
            finally:
                release.set()
            result = self.wait_job(job['id'])
        self.assertEqual(result['status'], 'cancelled')
        self.assertNotIn('motion_path', result)
        self.assertNotIn('original_motion_path', result)
        self.assertNotIn('contact_report_url', result)

    def test_active_job_rejection(self):
        entered, release = threading.Event(), threading.Event()

        def generate(key, request):
            entered.set()
            release.wait(5)
            self.jobs.update(key, status="failed", error="Fixture stopped")

        with patch.object(self.jobs, "generate", side_effect=generate):
            try:
                code, job = self.request("POST", "/jobs", {"prompt": "fixture"})
                self.assertEqual(code, 202)
                self.assertTrue(entered.wait(2))
                self.assertEqual(self.request("POST", "/jobs", {"prompt": "second"})[0], 409)
            finally:
                release.set()
            self.assertEqual(self.wait_job(job["id"])["status"], "failed")

    def test_rotation_mode_reaches_conversion_and_reports_metadata(self):
        from test_rotation_retarget import fixture
        p, r, _, _ = fixture()
        self.jobs.retarget_mode = "rotations"

        def launch(command, **kwargs):
            np.savez(Path(command[command.index("--output") + 1]), posed_joints=p, global_rot_mats=r)
            return type("FixtureProcess", (), {"wait": lambda *a, **k: 0})()

        with patch("server.subprocess.Popen", side_effect=launch):
            _, job = self.request("POST", "/jobs", {"prompt": "rotation fixture, not AI"})
            result = self.wait_job(job["id"])
            self.assertEqual(result["status"], "complete")
            self.assertTrue(result["retarget"]["rotations_used"])
            self.assertEqual(json.loads(Path(result["motion_path"]).read_text())["converter"], "star-orientation-v3")
        self.assertEqual(self.request("GET", "/health")[1]["retarget_mode"], "rotations")

    def test_contact_report_http_and_input_preservation(self):
        from test_rotation_retarget import fixture
        p, r, _, _ = fixture()
        def launch(command, **kwargs):
            np.savez(Path(command[command.index("--output") + 1]), posed_joints=p,
                     global_rot_mats=r, foot_contacts=np.ones((len(p), 6), bool))
            return type("FixtureProcess", (), {"wait": lambda *a, **k: 0})()
        with patch("server.subprocess.Popen", side_effect=launch):
            _, job = self.request("POST", "/jobs", {"prompt": "contact fixture, not AI"})
            result = self.wait_job(job["id"])
        self.assertEqual(result["diagnostics_status"], "complete")
        self.assertTrue(result["contact_summary"]["labels_available"])
        self.assertFalse(result["contact_summary"]["motion_modified"])
        connection = http.client.HTTPConnection(*self.server.server_address, timeout=5)
        connection.request("GET", result["contact_report_url"])
        response = connection.getresponse()
        self.assertEqual(response.status, 200)
        self.assertIn('text/html', response.getheader('Content-Type'))
        self.assertIn('脚底接触诊断', response.read().decode('utf8'))
        connection.close()
        self.assertIn('Contact diagnostics', self.request('GET', f'/jobs/{job["id"]}/log')[1]['log'])
        for invalid in ('missing', '../..', '%2e%2e'):
            self.assertEqual(self.request('GET', f'/jobs/{invalid}/contact-report')[0], 404)

    def test_diagnostic_failure_preserves_successful_motion(self):
        fixture = test_bridge.BridgeTests(); fixture.setUp()
        def launch(command, **kwargs):
            np.savez(Path(command[command.index("--output") + 1]), posed_joints=fixture.points,
                     foot_contacts=np.full((3, 6), .25))
            return type("FixtureProcess", (), {"wait": lambda *a, **k: 0})()
        with patch("server.subprocess.Popen", side_effect=launch):
            _, job = self.request('POST', '/jobs', {'prompt': 'bad label fixture'})
            result = self.wait_job(job['id'])
        self.assertEqual(result['status'], 'complete')
        self.assertEqual(result['diagnostics_status'], 'unavailable')
        self.assertIn('binary', result['diagnostics_error'])
        self.assertTrue(Path(result['motion_path']).is_file())
        self.assertEqual(self.request('GET', f'/jobs/{job["id"]}/contact-report')[0], 404)

    def test_cancel_during_diagnostics_does_not_publish_report(self):
        entered, release = threading.Event(), threading.Event()
        fixture = test_bridge.BridgeTests(); fixture.setUp()
        def launch(command, **kwargs):
            np.savez(Path(command[command.index("--output") + 1]), posed_joints=fixture.points)
            return type("FixtureProcess", (), {"wait": lambda *a, **k: 0})()
        def diagnostic(*args, **kwargs):
            entered.set(); release.wait(5)
            raise ValueError('test interrupted')
        with patch('server.subprocess.Popen', side_effect=launch), patch('server.diagnose', side_effect=diagnostic):
            try:
                _, job = self.request('POST', '/jobs', {'prompt': 'cancel diagnostic fixture'})
                self.assertTrue(entered.wait(2))
                self.request('POST', f'/jobs/{job["id"]}/cancel')
            finally:
                release.set()
            result = self.wait_job(job['id'])
        self.assertEqual(result['status'], 'cancelled')
        self.assertNotIn('contact_report_url', result)
        self.assertNotIn('motion_path', result)


if __name__ == "__main__":
    unittest.main()

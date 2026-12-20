import json
from pathlib import Path
import tempfile
import threading
import unittest
from unittest.mock import patch

from inference_worker import Worker
from server import Jobs, stop_process


class WorkerTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.folder = Path(folder.name)
        self.worker = Worker(stop_process)
        self.addCleanup(self.worker.release)
        self.worker.configure("resident", 5, True)
        # A disposable worker exercises the same pipes and result protocol without loading weights.
        script = self.folder / "worker.py"
        script.write_text("""
import json, os, sys, time
from pathlib import Path

for line in sys.stdin.buffer:
    message = json.loads(line)
    mode = message['args']
    if mode == 'crash':
        sys.exit(42)
    if mode == 'wait':
        time.sleep(20)
    folder = Path(message['folder'])
    result = dict(pid=os.getpid(), loaded=True, memory_pressure=mode == 'low')
    if mode == 'error':
        result['error'] = 'bad input'
    temporary = folder / 'worker-result.tmp'
    temporary.write_text(json.dumps(result))
    temporary.replace(folder / 'worker-result.json')
""", encoding="utf-8")
        target = patch("inference_worker.__file__", str(script))
        target.start()
        self.addCleanup(target.stop)

    def invoke(self, mode, cancelled=None, progress=lambda: None):
        folder = Path(tempfile.mkdtemp(dir=self.folder))
        return self.worker.run(mode, self.folder, None, folder, cancelled or threading.Event(), progress)

    def test_reuse_and_mode_switch(self):
        self.assertEqual(self.invoke("ok"), 0)
        process = self.worker.process
        self.worker.configure("resident", 5, True)
        self.invoke("ok")
        self.assertIs(self.worker.process, process)
        self.worker.configure("economy", 5, True)
        self.assertIsNotNone(process.poll())
        self.assertFalse(self.worker.status()["running"])

    def test_cancel_then_recover(self):
        cancel = threading.Event()

        def request_cancel():
            with self.assertRaises(RuntimeError):
                self.worker.release()
            cancel.set()

        self.assertEqual(self.invoke("wait", cancel, request_cancel), 1)
        self.assertFalse(self.worker.status()["running"])
        self.assertEqual(self.invoke("ok"), 0)

    def test_crash_and_model_error_restart(self):
        for action, message in (("crash", "42"), ("error", "bad input")):
            with self.assertRaisesRegex(RuntimeError, message):
                self.invoke(action)
            self.assertFalse(self.worker.status()["running"])
            self.assertEqual(self.invoke("ok"), 0)

    def test_candidate_failure_keeps_memory_pressure_signal(self):
        from generate_motion import generate_candidates
        from generation_options import DEFAULTS
        resources = {"persistent": True}
        with patch("generate_motion.generate", side_effect=RuntimeError("CUDA out of memory")):
            with self.assertRaisesRegex(ValueError, "All candidates failed"):
                generate_candidates("walk", 2, 1, 10, "model", self.folder / "motion.npz",
                                    options=DEFAULTS, resources=resources)
        self.assertTrue(resources["memory_pressure"])

    def test_low_memory_and_manual_reset(self):
        self.assertEqual(self.invoke("low"), 0)
        self.assertTrue(self.worker.status()["degraded"])
        self.assertFalse(self.worker.status()["running"])
        self.assertFalse(self.worker.release()["degraded"])

    def test_smart_timer_and_validation(self):
        for options in (("bad", 2, True), ("smart", True, True), ("smart", 121, True), ("resident", 2, 1)):
            with self.assertRaises(ValueError):
                self.worker.configure(*options)
        self.worker.configure("smart", 1, True)
        self.invoke("ok")
        timer = self.worker.timer
        self.assertEqual(timer.interval, 60)
        self.invoke("ok")
        self.assertTrue(timer.finished.is_set())
        self.worker.release()
        self.assertIsNone(self.worker.timer)

    def test_shutdown_cancels_preload_and_queued_job(self):
        jobs = Jobs(self.folder, "model", "cpu")
        started = threading.Event()

        def preload(args, cwd, env, folder, cancelled, progress):
            started.set()
            return int(cancelled.wait(5))

        with patch.object(jobs.worker, "run", side_effect=preload):
            try:
                jobs.configure_cache(dict(mode="smart", minutes=1, prompts=True, preload=True))
                self.assertTrue(started.wait(2))
                with self.assertRaises(RuntimeError):
                    jobs.configure_cache(dict(release=True))
                task = jobs.submit(dict(prompt="walk"))
                self.assertEqual(task["status"], "queued")
            finally:
                jobs.close()
        self.assertTrue(jobs.stop_preload.is_set())
        self.assertFalse(jobs.cache_status()["preloading"])
        self.assertEqual(jobs.get(task["id"])["status"], "cancelled")

    def test_busy_configuration_is_atomic(self):
        jobs = Jobs(self.folder, "model", "cpu")
        try:
            jobs.jobs["active"] = {"status": "running"}
            with self.assertRaises(RuntimeError):
                jobs.configure_cache(dict(mode="resident", minutes=5, prompts=True, preload=True))
            self.assertEqual(jobs.cache_status()["mode"], "economy")
        finally:
            jobs.jobs.clear()
            jobs.close()

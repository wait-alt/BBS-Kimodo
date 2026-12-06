import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from generation_progress import GenerationProgress, event_fields, read_events


class ProgressTests(unittest.TestCase):
    def test_only_finished_steps_count_and_gpu_is_synchronized(self):
        events, completed, synced = [], [], []
        progress = GenerationProgress(2, 3, 2, emit=events.append, synchronize=lambda: synced.append(len(completed)))
        iterator = progress.steps(range(3))
        self.assertEqual(next(iterator), 0)
        self.assertEqual(events[-1]["progress_detail"]["completed"], 0)
        completed.append(0)
        self.assertEqual(next(iterator), 1)
        self.assertEqual(events[-1]["progress_detail"]["completed"], 1)
        self.assertEqual(synced, [1])
        iterator.close()  # A failed/interrupted step must not be counted.
        self.assertEqual(events[-1]["progress_detail"]["completed"], 1)
        for item in progress.steps(range(2)):
            completed.append(item)
        steps = [e for e in events if e["phase"] == "sampling"]
        self.assertEqual(steps[-1]["progress"], 1)
        self.assertEqual(steps[-1]["progress_detail"]["segment"], 2)
        self.assertEqual(events[-1]["phase"], "postprocessing")
        self.assertIsNone(events[-1]["progress"])

    def test_unknown_length_and_unknown_duration_remain_indeterminate(self):
        events=[]
        progress=GenerationProgress(emit=events.append)
        list(progress.steps(iter([1,2])))
        self.assertTrue(all(e["progress"] is None for e in events))
        self.assertTrue(all(event_fields(e) is not None for e in events))
        progress.phase("loading_model")
        self.assertIsNone(event_fields(events[-1])["progress"])

    def test_incremental_log_does_not_skip_a_partial_or_following_valid_line(self):
        events=[]
        progress=GenerationProgress(emit=events.append)
        progress.phase("sampling",3,10)
        valid=json.dumps(events[-1])
        with tempfile.TemporaryDirectory() as directory:
            path=Path(directory)/"log"
            path.write_text("ordinary log\n"+valid[:30],encoding="utf-8")
            with path.open(encoding="utf-8") as stream:
                self.assertIsNone(read_events(stream))
                with path.open("a",encoding="utf-8") as out:out.write(valid[30:]+"\n{partial}\n")
                self.assertEqual(read_events(stream)["progress"],.3)
                self.assertIsNone(read_events(stream))
                progress.phase("exporting")
                with path.open("a",encoding="utf-8") as out:out.write(json.dumps(events[-1])+"\n")
                self.assertIsNone(read_events(stream)["progress"])

    def test_candidates_keep_their_own_identity_after_failure(self):
        from generate_motion import generate_candidates
        from generation_options import DEFAULTS
        events=[]
        def generate(*args,progress,**kwargs):
            progress.emit=events.append
            list(progress.steps(range(2)))
            if progress.candidate==1:raise ValueError("synthetic candidate failure")
            Path(args[5]).parent.mkdir(parents=True,exist_ok=True)
            return {"synthetic_test":True}
        with tempfile.TemporaryDirectory() as directory,patch("generate_motion.generate",side_effect=generate):
            manifest=generate_candidates("synthetic fixture",1,42,10,"test",Path(directory)/"motion.npz",
                                         options=dict(DEFAULTS,num_samples=2,postprocess=False))
        self.assertEqual([v["status"] for v in manifest["candidates"]],["failed","complete"])
        steps=[e for e in events if e["phase"]=="sampling"]
        self.assertEqual([(e["progress_detail"]["candidate"],e["progress_detail"]["completed"]) for e in steps],
                         [(1,0),(1,1),(1,2),(2,0),(2,1),(2,2)])

    def test_cancelled_jobs_ignore_late_progress_and_terminal_states_do_not_claim_completion(self):
        from server import Jobs
        events=[]
        GenerationProgress(emit=events.append).phase("sampling",9,10)
        with tempfile.TemporaryDirectory() as directory:
            jobs=Jobs(directory,"test","cpu")
            try:
                jobs.jobs["test"]={"status":"cancelling","phase":"stopping","progress":None}
                jobs.poll_progress("test",io.StringIO(json.dumps(events[-1])+"\n"))
                self.assertEqual(jobs.get("test")["phase"],"stopping")
                for state in ("failed","cancelled"):
                    jobs.update("test",status=state,phase=state,progress=1.0)
                    self.assertIsNone(jobs.get("test")["progress"])
                jobs.update("test",status="complete",phase="complete")
                self.assertEqual(jobs.get("test")["progress"],1)
            finally:jobs.close()


if __name__=="__main__":unittest.main()

"""Request/candidate lifecycle checks. Synthetic model outputs do not test AI quality."""
import copy
import importlib.util
import json
from pathlib import Path
import tempfile
import threading
import unittest
from unittest.mock import patch

import numpy as np

from generation_options import DEFAULTS, validate_options
from server import Jobs, validate_request


class OptionsTests(unittest.TestCase):
    def test_strict_options_and_legacy(self):
        self.assertIsNone(validate_options(None))
        self.assertIsNone(validate_request(dict(prompt="walk"))["generation_options"])
        self.assertEqual(validate_options(dict(schema=DEFAULTS["schema"])), DEFAULTS)
        for key, values in dict(num_samples=[True, 0, 11, 1.5, "2"], cfg=[1, "false", None],
                                transition_frames=[0, 11, False], postprocess=[1, "true"],
                                text_weight=[-1, 6, "2", True, float("nan")],
                                constraint_weight=[-1, float("inf")], root_margin=[-1, float("inf"), None]).items():
            for value in values:
                with self.subTest(key=key, value=value), self.assertRaises(ValueError):
                    validate_options(dict(DEFAULTS, **{key: value}))
        with self.assertRaises(ValueError):
            validate_options(dict(DEFAULTS, unknown=3))

    def test_native_identity_validation_and_postprocess_off_still_restores_exact_ticks(self):
        from test_native_conditions import conditions
        from native_conditions import validate_conditions, lock_native_output, convert_native, reconstruct
        native = conditions()
        identity = dict(film_id="film", actor_id="actor", strip_ids=["strip-a", "strip-b"], root_sha256="b"*64)
        native["identity"] = identity
        native["target_profile"] = dict(schema="bbs-kimodo-target-profile/1",profile_sha256="c"*64,backend="cubic",mode="canonical-retarget")
        self.assertEqual(validate_conditions(native, 2)["identity"], identity)
        self.assertEqual(validate_conditions(native, 2)["target_profile"]["profile_sha256"], "c"*64)
        for bad in (dict(identity, root_sha256="bad"), dict(identity, strip_ids=[]), dict(identity, actor_id=2), dict(identity, extra="x")):
            with self.assertRaises(ValueError):
                validate_conditions(dict(native, identity=bad), 2)
        native["exact_samples"] = [dict(copy.deepcopy(native["samples"][1]), source_tick=120.2)]
        motion, _, _ = reconstruct(native)
        before = {k: v.copy() for k,v in motion.items() if isinstance(v, np.ndarray)}
        report = lock_native_output(motion, native, 2, postprocess=False)
        self.assertFalse(report["enabled"])
        for key, value in before.items(): np.testing.assert_array_equal(motion[key], value)
        with tempfile.TemporaryDirectory() as directory:
            # reconstruct() contains only authored samples, not a generated 60-frame clip.
            generated = {key: np.repeat(value[:1], 60, axis=0) for key, value in motion.items()}
            folder = Path(directory); np.savez(folder/"motion.npz", **generated)
            clip = convert_native(folder/"motion.npz", native, 2, folder/"motion.json")
            self.assertTrue(any(abs(frame["tick"]-20.2)<1e-5 for frame in clip["frames"]))

    def test_partial_failure_and_cancel_keep_completed_manifest_and_source_identity(self):
        from test_native_conditions import conditions
        for cancel in (False, True):
            with self.subTest(cancel=cancel), tempfile.TemporaryDirectory() as directory:
                folder=Path(directory)/("a"*32);folder.mkdir()
                options=dict(DEFAULTS, num_samples=3, postprocess=False)
                native=conditions();native["identity"]=dict(film_id="film",actor_id="actor",strip_ids=["a"],root_sha256="b"*64)
                request=validate_request(dict(prompt="walk",duration=2,seed=2147483647,generation_options=options,native_conditions=native))
                manifest=dict(schema="bbs-kimodo-candidates/1",generation_options=options,seed_strategy="sequential-mod-2147483648",inference_batch_size=1,
                              candidates=[dict(id="candidate-01",index=0,seed=2147483647,status="complete",npz_path=str(folder/"motion.npz")),
                                          dict(id="candidate-02",index=1,seed=0,status="complete",npz_path=str(folder/"candidate-02/motion.npz"))])
                (folder/"candidates.json").write_text(json.dumps(manifest))
                jobs=Jobs(Path(directory),"Kimodo-SOMA-RP-v1","cpu")
                jobs.jobs["a"*32]=dict(id="a"*32,status="running")
                cancelled=threading.Event()
                if cancel: cancelled.set()
                def convert(key, req, target, **kwargs):
                    if target.name=="candidate-02": raise ValueError("candidate conversion failure")
                    return dict(motion_path=str(target/"star_motion.json"),frames=60)
                try:
                    with patch.object(jobs,"finalize_candidate",side_effect=convert):
                        jobs.finalize_batch("a"*32,request,folder,cancelled)
                    result=jobs.get("a"*32)
                    self.assertEqual(result["status"],"cancelled" if cancel else "complete")
                    self.assertEqual(result["progress"],None if cancel else 1.0)
                    value=json.loads(Path(result["manifest_path"]).read_text())
                    self.assertEqual([c["status"] for c in value["candidates"]],["complete","failed","cancelled" if cancel else "failed"])
                    self.assertIn("conversion failure",value["candidates"][1]["error"])
                    self.assertEqual([c["seed"] for c in value["candidates"]],[2147483647,0,1])
                    self.assertEqual(value["source"]["snapshot_sha256"],native["snapshot_sha256"])
                    self.assertEqual(value["source"]["film_id"],"film")
                    self.assertEqual(value["source"]["root_sha256"],"b"*64)
                finally: jobs.close()


@unittest.skipUnless(importlib.util.find_spec("torch") and importlib.util.find_spec("kimodo"), "Inference dependencies required")
class GeneratorOptionsTests(unittest.TestCase):
    def test_one_two_ten_reuse_one_encoder_and_model_with_sequential_seeds(self):
        import torch
        from generate_motion import generate_candidates
        for count in (1,2,10):
            calls=[]
            class Model:
                fps=30
                def __call__(self,texts,frames,**kwargs):
                    calls.append(kwargs)
                    return dict(posed_joints=np.zeros((1,sum(frames),77,3)))
            assets=dict(text_encoder_backend="local-nf4",models_directory=".",text_encoder=dict(directory="llm2vec-nf4"))
            with self.subTest(count=count), tempfile.TemporaryDirectory() as directory, \
                    patch("kimodo.load_model",return_value=Model()) as load, patch("nf4_encoder.preencode",return_value=object()) as encode, \
                    patch("kimodo.tools.seed_everything") as seed, patch.object(torch.cuda,"is_available",return_value=False):
                result=generate_candidates("walk",1,2147483647,10,"kimodo-soma-rp-v1",Path(directory)/"motion.npz",
                                           options=dict(DEFAULTS,num_samples=count,cfg=False,postprocess=False,transition_frames=8),assets=assets)
                self.assertEqual(load.call_count,1);self.assertEqual(encode.call_count,1)
                self.assertEqual([c.args[0] for c in seed.call_args_list],[(2147483647+i)%2147483648 for i in range(count)])
                self.assertEqual(len(result["candidates"]),count)
                for kwargs in calls:
                    self.assertEqual(kwargs["cfg_type"],"nocfg");self.assertEqual(kwargs["num_transition_frames"],8)
                    self.assertEqual(kwargs["cfg_weight"],[2.,2.]);self.assertEqual(kwargs["num_samples"],1)
                    self.assertFalse(kwargs["post_processing"])
                self.assertEqual(json.loads((Path(directory)/"candidates.json").read_text()),result)

    def test_whole_sequence_postprocess_once_and_per_candidate_failures_survive(self):
        import torch
        from generate_motion import generate_candidates
        calls=[]
        class Model:
            fps=30
            def __call__(self,texts,frames,**kwargs):
                calls.append(kwargs)
                if len(calls)==2: raise RuntimeError("sample failed")
                return dict(posed_joints=np.zeros((1,sum(frames),77,3)))
        with tempfile.TemporaryDirectory() as directory, patch("kimodo.load_model",return_value=Model()), \
                patch.object(torch.cuda,"is_available",return_value=False), patch("generate_motion.lock_native_output") as postprocess:
            result=generate_candidates("walk",2,42,10,"kimodo-soma-rp-v1",Path(directory)/"motion.npz",
                                       options=dict(DEFAULTS,num_samples=3,root_margin=.13),segments=[dict(end=1,prompt="walk"),dict(end=2,prompt="stop")])
            self.assertEqual(postprocess.call_count,2)
            self.assertEqual(postprocess.call_args.kwargs["root_margin"],.13)
            self.assertEqual(postprocess.call_args.args[0]["posed_joints"].shape,(60,77,3))
            self.assertEqual([c["status"] for c in result["candidates"]],["complete","failed","complete"])
            self.assertTrue(all(c["cfg_type"]=="separated" and not c["post_processing"] for c in calls))


if __name__=="__main__": unittest.main()

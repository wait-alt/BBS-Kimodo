import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import numpy as np

from generate_motion import generate


@unittest.skipUnless(importlib.util.find_spec("torch") and importlib.util.find_spec("kimodo"),
                     "Generation contract checks require the full inference environment")
class GenerationTests(unittest.TestCase):
    def test_bidirectional_encoder_sees_future_tokens_and_ignores_padding(self):
        import torch
        from transformers import LlamaConfig
        from kimodo.model.llm2vec.models.bidirectional_llama import LlamaBiModel
        from nf4_encoder import bidirectional_inputs
        torch.manual_seed(0)
        config = LlamaConfig(vocab_size=32, hidden_size=32, intermediate_size=64,
                             num_hidden_layers=1, num_attention_heads=4, num_key_value_heads=4)
        config._attn_implementation = "sdpa"
        model = LlamaBiModel(config).eval()
        model.register_forward_pre_hook(bidirectional_inputs, with_kwargs=True)
        with torch.inference_mode():
            first = model(input_ids=torch.tensor([[1, 2, 3]]), attention_mask=torch.ones(1, 3)).last_hidden_state
            future_changed = model(input_ids=torch.tensor([[1, 2, 4]]), attention_mask=torch.ones(1, 3)).last_hidden_state
            padded = model(input_ids=torch.tensor([[7, 1, 2, 3]]), attention_mask=torch.tensor([[0, 1, 1, 1]]),
                           position_ids=torch.tensor([[0, 0, 1, 2]])).last_hidden_state
        self.assertGreater((first[:, 0] - future_changed[:, 0]).abs().max().item(), 1e-5)
        self.assertTrue(torch.allclose(first, padded[:, 1:], atol=1e-5))

    def test_cached_encoder_contract_and_unknown_prompt_rejection(self):
        import torch
        from nf4_encoder import PromptEncoder
        encoder = PromptEncoder(["Walk."], torch.ones((1, 4096)))
        values, lengths = encoder(["Walk.", ""])
        self.assertEqual(values.shape, (2, 1, 4096))
        self.assertEqual(lengths, [1, 1])
        self.assertTrue(torch.equal(values[1], torch.zeros((1, 4096))))
        with self.assertRaises(ValueError):
            encoder(["Run."])
        with self.assertRaises(ValueError):
            PromptEncoder(["Walk."], torch.zeros((1, 2048)))
        with self.assertRaises(ValueError):
            PromptEncoder(["Walk."], torch.full((1, 4096), float("nan")))

    def test_nf4_preencoding_finishes_before_motion_loading(self):
        import torch
        events = []
        cached = object()

        class FixtureModel:
            fps = 30

            def __call__(self, texts, frames, **kwargs):
                return {"posed_joints": np.zeros((1, frames[0], 77, 3)), "mocap_frame_rate": 30.}

        def preencode(*args):
            events.append("encoded-and-released")
            return cached

        def load(**kwargs):
            events.append("motion-load")
            self.assertIs(kwargs["text_encoder"], cached)
            return FixtureModel()

        assets = {"text_encoder_backend": "local-nf4", "models_directory": ".", "text_encoder": {"directory": "llm2vec-nf4"}}
        with tempfile.TemporaryDirectory() as folder, patch("nf4_encoder.preencode", side_effect=preencode), \
                patch("kimodo.load_model", side_effect=load), patch.object(torch.cuda, "is_available", return_value=False):
            metrics = generate("walk", 4, 42, 50, "kimodo-soma-rp-v1", Path(folder) / "motion.npz", assets=assets)
        self.assertEqual(events, ["encoded-and-released", "motion-load"])
        self.assertEqual(metrics["text_encoder_device"], "cuda-preencode")

    def test_prompt_is_one_clip_with_total_duration(self):
        # This verifies the real model call contract using a fixture, not AI quality.
        import torch
        prompt = "Walk 1.5 meters. Then wave."
        captured = {}

        class FixtureModel:
            fps = 30

            def __call__(self, texts, frames, **kwargs):
                captured.update(texts=texts, frames=frames, kwargs=kwargs)
                return {"posed_joints": np.zeros((1, frames[0], 77, 3)), "mocap_frame_rate": 30.}

        with tempfile.TemporaryDirectory() as folder, patch("kimodo.load_model", return_value=FixtureModel()), \
                patch.object(torch.cuda, "is_available", return_value=False):
            output = Path(folder) / "motion.npz"
            metrics = generate(prompt, 4, 42, 50, "kimodo-soma-rp-v1", output)
            self.assertEqual(captured["texts"], [prompt])
            self.assertEqual(captured["frames"], [120])
            self.assertFalse(captured["kwargs"]["post_processing"])
            self.assertEqual(metrics["duration"], 4)
            self.assertEqual(metrics["peak_cuda_allocated_mib"], 0)
            with np.load(output, allow_pickle=False) as data:
                self.assertEqual(data["posed_joints"].shape, (120, 77, 3))

    def test_one_bbs_tick_uses_endpoint_aligned_export_timebase(self):
        import torch

        class FixtureModel:
            fps = 30

            def __call__(self, texts, frames, **kwargs):
                return {"posed_joints": np.zeros((1, frames[0], 77, 3)), "mocap_frame_rate": 30.}

        with tempfile.TemporaryDirectory() as folder, patch("kimodo.load_model", return_value=FixtureModel()), \
                patch.object(torch.cuda, "is_available", return_value=False):
            output = Path(folder) / "one_tick.npz"
            metrics = generate("walk", 1 / 20, 42, 10, "kimodo-soma-rp-v1", output)
            self.assertEqual(metrics["frames"], 2)
            self.assertAlmostEqual(metrics["duration"], 1 / 20)
            self.assertAlmostEqual(metrics["fps"], 20.)
            with np.load(output, allow_pickle=False) as data:
                self.assertAlmostEqual(float(data["mocap_frame_rate"]), 20.)

    def test_timed_prompts_batch_cache_and_native_schedule_with_route(self):
        import torch
        from nf4_encoder import PromptEncoder
        from kimodo.skeleton import SOMASkeleton77
        from kimodo.constraints import Root2DConstraintSet
        from test_prompt_timeline import timeline
        from test_path_constraints import route
        from path_constraints import arrays
        captured = {}
        cache = PromptEncoder(["Walk forward.", "Stand still."], torch.stack([torch.ones(4096), torch.full((4096,), 2.)]))
        values, lengths = cache(["Stand still.", "Walk forward.", ""])
        self.assertEqual(values[:, 0, 0].tolist(), [2., 1., 0.])
        self.assertEqual(lengths, [1, 1, 1])
        r = route(); r['dense'] = True; r['waypoints'][-1]['time'] = 3
        class FixtureModel:
            fps = 30
            skeleton = SOMASkeleton77()
            def __call__(self, texts, frames, **kwargs):
                captured.update(texts=texts, frames=frames, kwargs=kwargs)
                root = np.zeros((1, sum(frames), 3)); indices, targets = arrays(r, 4)
                root[0, indices[:, None], [0, 2]] = targets
                return {"posed_joints": np.zeros((1, sum(frames), 77, 3)), "smooth_root_pos": root, "mocap_frame_rate": 30.}
        assets = {"text_encoder_backend": "local-nf4", "models_directory": ".", "text_encoder": {"directory": "llm2vec-nf4"}}
        with tempfile.TemporaryDirectory() as folder, patch("nf4_encoder.preencode", return_value=cache) as encode, \
                patch("kimodo.load_model", return_value=FixtureModel()) as load, patch.object(torch.cuda, "is_available", return_value=False):
            metrics = generate("walk", 4, 42, 50, "kimodo-soma-rp-v1", Path(folder) / "motion.npz", assets=assets, segments=timeline(), path=r)
            self.assertEqual(encode.call_args.args[0], ["Walk forward.", "Stand still."])
            self.assertIs(load.call_args.kwargs['text_encoder'], cache)
        self.assertEqual(captured['frames'], [61, 59])
        self.assertEqual(captured['texts'], ["Walk forward.", "Stand still."])
        self.assertTrue(captured['kwargs']['multi_prompt'])
        self.assertEqual(captured['kwargs']['num_transition_frames'], 5)
        self.assertEqual(captured['kwargs']['num_samples'], 1)
        self.assertIsInstance(captured['kwargs']['constraint_lst'][0], Root2DConstraintSet)
        self.assertEqual(metrics['segment_frames'], [61, 59])
        self.assertEqual(metrics['path_result']['max_error_m'], 0)
        with patch("kimodo.load_model") as load, self.assertRaises(ValueError):
            generate("walk", 4, 42, 50, "kimodo-soma-rp-v1", Path('unused.npz'), segments=timeline(), postprocess=True)
        load.assert_not_called()

    def test_wrong_length_or_nonfinite_output_is_not_published(self):
        import torch

        class FixtureModel:
            fps = 30

            def __init__(self, points):
                self.points = points

            def __call__(self, *args, **kwargs):
                return {"posed_joints": self.points}

        for points in (np.zeros((1, 240, 77, 3)), np.full((1, 120, 77, 3), np.nan)):
            with tempfile.TemporaryDirectory() as folder, patch("kimodo.load_model", return_value=FixtureModel(points)), \
                    patch.object(torch.cuda, "is_available", return_value=False):
                output = Path(folder) / "motion.npz"
                with self.assertRaises(ValueError):
                    generate("walk", 4, 42, 50, "kimodo-soma-rp-v1", output)
                self.assertFalse(output.exists())

    def test_path_reaches_real_generator_call_and_metrics(self):
        import torch
        from kimodo.skeleton import SOMASkeleton77
        from kimodo.constraints import Root2DConstraintSet
        from test_path_constraints import route
        from path_constraints import arrays
        captured = {}
        class FixtureModel:
            fps = 30
            skeleton = SOMASkeleton77()
            def __call__(self, texts, frames, **kwargs):
                captured.update(kwargs)
                root = np.zeros((1, frames[0], 3))
                indices, targets = arrays(route(), 4)
                root[0, indices[:, None], [0, 2]] = targets
                return {"posed_joints": np.zeros((1, frames[0], 77, 3)), "smooth_root_pos": root, "mocap_frame_rate": 30.}
        with tempfile.TemporaryDirectory() as folder, patch("kimodo.load_model", return_value=FixtureModel()), \
                patch.object(torch.cuda, "is_available", return_value=False):
            metrics = generate("walk", 4, 42, 50, "kimodo-soma-rp-v1", Path(folder) / "motion.npz", path=route())
        self.assertIsInstance(captured["constraint_lst"][0], Root2DConstraintSet)
        self.assertNotIn("first_heading_angle", captured)
        self.assertEqual(metrics["path_result"]["max_error_m"], 0)


if __name__ == "__main__":
    unittest.main()

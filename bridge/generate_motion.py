"""Generate one fixed-duration clip with the real Kimodo model; no mock fallback."""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import time

from model_assets import configure_cache, inspect_assets
from path_constraints import validate_path, model_arguments, measure
from prompt_timeline import validate_segments, model_schedule
from continuation import validate_continuation, model_arguments as continuation_arguments
from native_conditions import validate_conditions, model_arguments as native_arguments, lock_native_output
from timing import endpoint_fps, model_frames, require_tick_duration
from generation_options import validate_options


def cached_nf4_encoder(prompts, directory, resources, generator):
    # Keep only CPU vectors between requests. The motion network and NF4 weights
    # must not compete for VRAM on smaller cards.
    import gc
    import torch
    from kimodo.sanitize import sanitize_texts
    from nf4_encoder import preencode, PromptEncoder
    texts = list(dict.fromkeys(sanitize_texts(prompts)))
    cache = resources.setdefault("embeddings", {})
    missing = [text for text in texts if text not in cache and text.strip()]
    if missing:
        weights = list(generator.parameters()) if generator is not None else []
        devices = [p.device for p in weights]
        try:
            for parameter in weights:
                parameter.data = parameter.data.cpu()
            gc.collect()
            torch.cuda.empty_cache()
            encoded = preencode(missing, directory)
            cache.update(encoded.values)
        finally:
            for parameter, device in zip(weights, devices):
                parameter.data = parameter.data.to(device)
    for text in texts:
        if text in cache:
            cache[text] = cache.pop(text)
    vectors = [cache[t] if t.strip() else torch.zeros(4096) for t in texts]
    while len(cache) > 128:
        del cache[next(iter(cache))]
    return PromptEncoder(texts, torch.stack(vectors))


def generate(prompt, duration, seed, steps, model, output, postprocess=False, assets=None, path=None, segments=None, continuation=None, native_conditions=None, options=None, resources=None, progress=None, studio_edit=None):
    from generation_progress import GenerationProgress
    progress = progress or GenerationProgress()
    progress.phase("loading_model")
    options = validate_options(options)
    legacy = options is None
    if options is not None:
        postprocess = options["postprocess"]
    path = validate_path(path, duration)
    segments = validate_segments(segments, duration)
    native_conditions = validate_conditions(native_conditions, duration)
    if native_conditions is not None and (path is not None or continuation is not None or (legacy and postprocess)):
        raise ValueError("Native conditions require no legacy path/continuation and --no-postprocess")
    continuation = validate_continuation(continuation)
    if continuation is not None and (path is not None or segments is not None or postprocess):
        raise ValueError("Continuation currently requires one prompt, no path and --no-postprocess")
    if legacy and segments is not None and postprocess:
        raise ValueError("Timed prompts require --no-postprocess; native segment postprocessing changes frame count")
    import numpy as np
    import torch
    from kimodo import load_model
    from kimodo.exports.motion_io import save_kimodo_npz
    from kimodo.tools import seed_everything

    started = time.monotonic()
    device = "cuda:0" if torch.cuda.is_available() else "cpu"
    progress.synchronize = torch.cuda.synchronize if device.startswith("cuda") else (lambda: None)
    if device.startswith("cuda"):
        torch.cuda.reset_peak_memory_stats()
    backend = (assets or {}).get("text_encoder_backend", "official")
    encoder = None
    generator = (resources or {}).get("generator")
    if backend == "local-nf4" and resources is not None and resources.get("persistent"):
        progress.phase("encoding_text")
        encoder = cached_nf4_encoder([prompt] if segments is None else [s["prompt"] for s in segments],
                                     Path(assets["models_directory"]) / assets["text_encoder"]["directory"],
                                     resources, generator)
        if generator is not None:
            generator.text_encoder = encoder
    elif generator is None and backend == "local-nf4":
        progress.phase("encoding_text")
        from nf4_encoder import preencode
        encoder = preencode(prompt if segments is None else [s["prompt"] for s in segments],
                            Path(assets["models_directory"]) / assets["text_encoder"]["directory"])
    if generator is None:
        progress.phase("loading_model")
        print("Loading real motion model", flush=True)
        generator = load_model(modelname=model, device=device, **({"text_encoder": encoder} if encoder is not None else {}))
        if resources is not None:
            resources["generator"] = generator
    seed_everything(seed)
    if studio_edit is None:
        require_tick_duration(duration)
    frames = model_frames(duration, generator.fps)
    prompts, lengths = model_schedule(prompt, duration, segments, generator.fps)
    progress.segments = max(1, len(lengths))
    progress.phase("preparing_conditions")
    history_count = 0
    continuation_report = None
    arguments = model_arguments(path, duration, generator, device)
    native_report = None
    studio_source = None
    studio_state = None
    if studio_edit is not None:
        if native_conditions is not None or continuation is not None or path is not None or legacy:
            raise ValueError("Studio canonical editing requires explicit generation options and no legacy conditions")
        from studio_edit import prepare, model_arguments as studio_arguments
        studio_state, studio_source = prepare(studio_edit["edit"], duration, studio_edit.get("source_path"))
        arguments = studio_arguments(studio_state, duration, generator, device, studio_source)
    if native_conditions is not None:
        arguments, native_report = native_arguments(native_conditions, duration, generator, device)
    if continuation is not None:
        if generator.fps != 30:
            raise ValueError("Continuation requires 30 FPS")
        arguments, history, _, continuation_report = continuation_arguments(continuation, generator, device)
        history_count = len(history["root_positions"])
        lengths = [frames + history_count]
    print(f"Generating one clip: {frames} frames at {generator.fps} fps", flush=True)
    progress.phase("encoding_text")
    with torch.inference_mode():
        result = generator(prompts, lengths, num_denoising_steps=steps, num_samples=1,
                           multi_prompt=True, num_transition_frames=5 if legacy else options["transition_frames"],
                           post_processing=postprocess if legacy else False, return_numpy=True,
                           **({} if legacy else {"cfg_type": "separated" if options["cfg"] else "nocfg",
                                                 "cfg_weight": [options["text_weight"], options["constraint_weight"]]}),
                           progress_bar=progress.steps,
                           **arguments)
    progress.phase("postprocessing")
    single = {key: value[0] if hasattr(value, "shape") and len(value.shape) > 0 and value.shape[0] == 1 else value
              for key, value in result.items()}
    if history_count:
        # Store predicted history separately: it is diagnostics, never replaces
        # the user's original keys. Only the additional frames are published.
        temporal = lambda v: np.asarray(v).ndim > 0 and np.asarray(v).shape[0] == frames + history_count
        predicted_history = {k: np.asarray(v)[:history_count] if temporal(v) else v for k, v in single.items()}
        Path(output).parent.mkdir(parents=True, exist_ok=True)
        save_kimodo_npz(str(Path(output).with_name("predicted_history.npz")), predicted_history)
        single = {k: np.asarray(v)[history_count:] if temporal(v) else v for k, v in single.items()}
    joints = np.asarray(single["posed_joints"])
    if joints.shape != (frames, 77, 3) or not np.isfinite(joints).all():
        raise ValueError(f"Invalid real SOMA77 output: {joints.shape}, expected {(frames, 77, 3)}")
    if studio_state is not None:
        from studio_edit import finish
        single, native_lock_report = finish(single, studio_state, duration, studio_source, generator, postprocess, options["root_margin"], studio_edit.get("source_path"))
        frames = len(single["root_positions"])
    elif native_conditions is not None:
        native_lock_report = lock_native_output(single, native_conditions, duration,
                                                postprocess=True if legacy else postprocess,
                                                root_margin=.04 if legacy else options["root_margin"])
    else:
        native_lock_report = None
        if not legacy and postprocess:
            # Run once on the assembled endpoint grid, never on prompt segments.
            if path is not None:
                raise ValueError("Request-level postprocessing with legacy path control is not supported")
            lock_native_output(single, None, duration, root_margin=options["root_margin"])
    if native_conditions is not None and native_conditions.get("local_protection") is not None:
        from limb_freeze import restore_npz
        restore_npz(single, native_conditions["local_protection"], duration)
    # Continuation keeps its historical 30 FPS grid. Ordinary and native
    # requests use an endpoint-aligned export rate so whole BBS-tick durations
    # remain exact even when 20 ticks do not equal an integer number of 30 FPS
    # intervals (a one-tick clip therefore has two samples at 20 Hz).
    output_fps = float(generator.fps) if continuation is not None else endpoint_fps(duration, frames, generator.fps)
    single["mocap_frame_rate"] = np.asarray(output_fps, dtype=np.float32)
    path_report = measure(path, duration, generator.fps, single) if path is not None else None
    output = Path(output)
    progress.phase("exporting")
    output.parent.mkdir(parents=True, exist_ok=True)
    save_kimodo_npz(str(output), single)
    metrics = {"backend": "kimodo", "model": model, "prompt": prompt, "seed": seed, "steps": steps,
               "postprocess_enabled": postprocess or (legacy and native_conditions is not None), "device": device, "text_encoder_backend": backend,
               "text_encoder_device": "cuda-preencode" if backend == "local-nf4" else os.environ.get("TEXT_ENCODER_DEVICE", "auto"),
               "fps": output_fps, "model_fps": float(generator.fps),
               "frames": frames, "duration": float(duration),
               "elapsed_seconds": round(time.monotonic() - started, 3),
               "peak_cuda_allocated_mib": torch.cuda.max_memory_allocated() / 1048576 if device.startswith("cuda") else 0,
               "peak_cuda_reserved_mib": torch.cuda.max_memory_reserved() / 1048576 if device.startswith("cuda") else 0}
    if native_report is not None:
        native_report["output_lock"] = native_lock_report
        metrics["native_conditions"] = native_report
    if studio_state is not None:
        metrics["studio_edit"] = native_lock_report
    if path is not None:
        metrics.update(path=path, path_result=path_report)
    if segments is not None:
        metrics.update(segments=segments, segment_frames=lengths, transition_frames=5 if legacy else options["transition_frames"])
    if options is not None:
        metrics["generation_options"] = options
        metrics["inference_batch_size"] = 1
    if continuation is not None:
        metrics.update(continuation=continuation_report, conditioning_frames=history_count,
                       inference_frames=frames + history_count, preserved_old_frames=True)
    print(json.dumps(metrics), flush=True)
    return metrics


def generate_candidates(prompt, duration, seed, steps, model, output, *, options, resources=None, **kwargs):
    """Sequential samples share one model/encoder. Publish each finished result atomically."""
    options = validate_options(options)
    output = Path(output)
    manifest_path = output.with_name("candidates.json")
    manifest = {"schema": "bbs-kimodo-candidates/1", "generation_options": options,
                "seed_strategy": "sequential-mod-2147483648", "inference_batch_size": 1, "candidates": []}
    if resources is None:
        resources = {}
    for index in range(options["num_samples"]):
        from generation_progress import GenerationProgress
        progress = GenerationProgress(index + 1, options["num_samples"])
        candidate_seed = (seed + index) % 2147483648
        target = output if index == 0 else output.parent / f"candidate-{index+1:02d}" / output.name
        entry = dict(id=f"candidate-{index+1:02d}", index=index, seed=candidate_seed)
        try:
            metrics = generate(prompt, duration, candidate_seed, steps, model, target,
                               options=options, resources=resources, progress=progress, **kwargs)
            target.with_suffix(".inference.json").write_text(json.dumps(metrics, indent=2), encoding="utf-8")
            entry.update(status="complete", npz_path=str(target), metrics_path=str(target.with_suffix(".inference.json")))
        except Exception as error:
            if resources.get("persistent") and "out of memory" in str(error).lower():
                resources["memory_pressure"] = True
            progress.phase("candidate_failed")
            entry.update(status="failed", error=f"{type(error).__name__}: {error}")
            print(json.dumps({"event": "candidate_failed", **entry}), flush=True)
        manifest["candidates"].append(entry)
        temporary = manifest_path.with_suffix(".tmp")
        temporary.write_text(json.dumps(manifest, indent=2), encoding="utf-8")
        temporary.replace(manifest_path)
    if not any(c["status"] == "complete" for c in manifest["candidates"]):
        raise ValueError("All candidates failed; see candidates.json")
    return manifest


def prepare_resources(resources, model, assets):
    identity = (model, assets["models_directory"], assets["repositories"], assets.get("text_encoder"))
    if resources.get("identity") != identity:
        cache_prompts = resources.get("cache_prompts", True)
        resources.clear()
        resources.update(identity=identity, persistent=True, cache_prompts=cache_prompts)
    if not resources["cache_prompts"]:
        resources.pop("embeddings", None)


def preload(model, directory, resources):
    from gpu_lock import gpu_lease
    configure_cache(directory)
    os.environ["TEXT_ENCODER_MODE"] = "local"
    os.environ.setdefault("TEXT_ENCODER_DEVICE", "cpu")
    assets = inspect_assets(directory)
    if not assets["weights_ready"]:
        raise RuntimeError(assets["weights_error"])
    prepare_resources(resources, model, assets)
    if "generator" in resources:
        return
    with gpu_lease(directory):
        import torch
        from kimodo import load_model
        options = {}
        if assets.get("text_encoder_backend") == "local-nf4":
            from nf4_encoder import PromptEncoder
            options["text_encoder"] = PromptEncoder([], torch.empty(0, 4096))
        device = "cuda:0" if torch.cuda.is_available() else "cpu"
        resources["generator"] = load_model(modelname=model, device=device, **options)


def main(argv=None, resources=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("prompt")
    parser.add_argument("--duration", type=float, required=True)
    parser.add_argument("--seed", type=int, required=True)
    parser.add_argument("--diffusion_steps", type=int, required=True)
    parser.add_argument("--model", default="kimodo-soma-rp-v1")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--models-dir", type=Path, required=True)
    parser.add_argument("--no-postprocess", action="store_true")
    parser.add_argument("--path", type=Path, help="Validated bbs-kimodo-path/1 JSON")
    parser.add_argument("--segments", type=Path, help="JSON list of timed end/prompt segments")
    parser.add_argument("--continuation", type=Path, help="Frozen edited Star FK history")
    parser.add_argument("--native-conditions", type=Path, help="Sparse BBS poses and root nodes")
    parser.add_argument("--generation-options", type=Path, help="Versioned request-level options")
    parser.add_argument("--studio-edit", type=Path, help="Validated canonical Studio edit state")
    args = parser.parse_args(argv)
    assets = inspect_assets(args.models_dir)
    if not assets["weights_ready"]:
        raise SystemExit(assets["weights_error"])
    try:
        if not args.studio_edit:
            require_tick_duration(args.duration)
    except ValueError:
        raise SystemExit("Duration must be an integer BBS tick duration (1 tick/0.05..3600 seconds)")
    if (not 10 <= args.diffusion_steps <= 200 or not 0 <= args.seed <= 2147483647):
        raise SystemExit("Invalid generation parameters")
    if not args.prompt.strip() or len(args.prompt) > 2000 or args.model != "kimodo-soma-rp-v1":
        raise SystemExit("Invalid prompt or unsupported model")
    configure_cache(args.models_dir)
    os.environ["TEXT_ENCODER_MODE"] = "local"
    os.environ.setdefault("TEXT_ENCODER_DEVICE", "cpu")
    path = json.loads(args.path.read_text(encoding="utf-8")) if args.path else None
    segments = json.loads(args.segments.read_text(encoding="utf-8")) if args.segments else None
    continuation = json.loads(args.continuation.read_text(encoding="utf-8")) if args.continuation else None
    native = json.loads(args.native_conditions.read_text(encoding="utf-8")) if args.native_conditions else None
    options = validate_options(json.loads(args.generation_options.read_text(encoding="utf-8"))) if args.generation_options else None
    studio = json.loads(args.studio_edit.read_text(encoding="utf-8")) if args.studio_edit else None
    from gpu_lock import gpu_lease
    from generation_progress import GenerationProgress
    GenerationProgress(candidates=options["num_samples"] if options else 1).phase("waiting_gpu")
    with gpu_lease(args.models_dir):
        if resources is not None:
            prepare_resources(resources, args.model, assets)
        function = generate_candidates if options is not None else generate
        metrics = function(args.prompt, args.duration, args.seed, args.diffusion_steps, args.model, args.output,
                           postprocess=not args.no_postprocess, assets=assets, path=path, segments=segments,
                           continuation=continuation, native_conditions=native, studio_edit=studio, resources=resources, **({"options": options} if options else {}))
    if resources is not None and not resources["cache_prompts"]:
        resources.pop("embeddings", None)
        if assets.get("text_encoder_backend") == "local-nf4":
            resources["generator"].text_encoder = None
    metrics["weights"] = assets["repositories"]
    if "text_encoder" in assets:
        metrics["text_encoder"] = assets["text_encoder"]
    metrics_path = args.output.with_name("batch.inference.json") if options else args.output.with_suffix(".inference.json")
    metrics_path.write_text(json.dumps(metrics, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()

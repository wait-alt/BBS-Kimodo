"""Offline dependency checks and optional HF access checks; never downloads weights."""
from __future__ import annotations

import argparse
import contextlib
import importlib
import io
import json
import os
from pathlib import Path
import sys

from model_assets import DEFAULT_DIRECTORY, configure_cache, inspect_assets


MODEL = "kimodo-soma-rp-v1"
REPOSITORIES = {
    "nvidia/Kimodo-SOMA-RP-v1": "config.yaml",
    "McGill-NLP/LLM2Vec-Meta-Llama-3-8B-Instruct-mntp": "adapter_config.json",
    "McGill-NLP/LLM2Vec-Meta-Llama-3-8B-Instruct-mntp-supervised": "adapter_config.json",
    "meta-llama/Meta-Llama-3-8B-Instruct": "config.json",
}


def inspect_environment(postprocess=False, encoder_backend="official", device="auto"):
    report = {"python": sys.executable, "python_version": sys.version.split()[0],
              "dependencies_ready": False, "inference_verified": False,
              "postprocess_enabled": postprocess, "model": MODEL,
              "text_encoder_backend": encoder_backend,
              "text_encoder_device": "cuda-preencode" if encoder_backend == "local-nf4" else os.environ.get("TEXT_ENCODER_DEVICE", "auto"),
              "modules": {}, "errors": [], "cuda_available": False}
    if sys.version_info < (3, 10):
        report["errors"].append("Python 3.10+ required")
    modules = ["numpy", "scipy", "torch", "transformers", "peft", "huggingface_hub",
               "kimodo.scripts.generate", "kimodo.model.llm2vec.models.bidirectional_llama"]
    if postprocess:
        modules.append("motion_correction")
    if encoder_backend == "local-nf4":
        modules.append("bitsandbytes")
    # Keep stdout valid JSON even if an imported dependency prints diagnostics.
    for name in modules:
        try:
            with contextlib.redirect_stdout(io.StringIO()):
                module = importlib.import_module(name)
                report["modules"][name] = {"ok": True, "version": getattr(module, "__version__", None)}
                if name == "torch":
                    report["cuda_available"] = module.cuda.is_available()
                    report["torch_cuda"] = module.version.cuda
                    if report["cuda_available"]:
                        report["gpu"] = module.cuda.get_device_name(0)
                        report["gpu_memory_mib"] = module.cuda.get_device_properties(0).total_memory // 1048576
                        # Check allocation and computation, not only the driver listing.
                        report["cuda_compute_ok"] = (module.ones(1, device="cuda") * 2).item() == 2
        except Exception as error:
            message = f"{name}: {type(error).__name__}: {str(error)[:300]}"
            report["modules"][name] = {"ok": False}
            report["errors"].append(message)
    if encoder_backend == "local-nf4" and (not report["cuda_available"] or device == "cpu"):
        report["errors"].append("Local NF4 route requires CUDA; select device auto")
    report["dependencies_ready"] = not report["errors"]
    report["environment_error"] = "; ".join(report["errors"])
    return report


def inspect_access():
    from huggingface_hub import get_hf_file_metadata, get_token, hf_hub_url
    from huggingface_hub.constants import HF_HUB_CACHE

    token = get_token()
    result = {"token_present": bool(token), "cache": str(HF_HUB_CACHE), "repositories": {}}
    for repo, filename in REPOSITORIES.items():
        entry = {"cached_directory_present": (Path(HF_HUB_CACHE) / ("models--" + repo.replace("/", "--"))).is_dir()}
        try:
            metadata = get_hf_file_metadata(hf_hub_url(repo, filename), token=token, timeout=8)
            entry.update(access="accessible", revision=metadata.commit_hash)
        except Exception as error:
            response = getattr(error, "response", None)
            status = getattr(response, "status_code", None)
            entry["access"] = "authentication_or_permission_required" if status in (401, 403) else "network_or_repository_error"
            entry["http_status"] = status
            entry["error_type"] = type(error).__name__
        result["repositories"][repo] = entry
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--online", action="store_true", help="Check config access without downloading weights")
    parser.add_argument("--postprocess", action="store_true", help="Require the optional native correction module")
    parser.add_argument("--output", type=Path)
    parser.add_argument("--models-dir", type=Path, default=DEFAULT_DIRECTORY)
    parser.add_argument("--local-nf4", action="store_true", help="Check NF4 dependencies before importing local weights")
    args = parser.parse_args()
    configure_cache(args.models_dir, offline=not args.online)
    assets = inspect_assets(args.models_dir)
    report = inspect_environment(args.postprocess, "local-nf4" if args.local_nf4 else assets.get("text_encoder_backend", "official"))
    report["weights"] = assets
    if args.online:
        try:
            report["huggingface"] = inspect_access()
        except Exception as error:
            report["huggingface"] = {"error_type": type(error).__name__}
    text = json.dumps(report, ensure_ascii=True, indent=2)
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(text + "\n", encoding="utf-8")
    print(text)
    return 0 if report["dependencies_ready"] else 1


if __name__ == "__main__":
    raise SystemExit(main())

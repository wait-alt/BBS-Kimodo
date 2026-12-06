"""Prepare official HF snapshots and check an offline, revision-pinned model set."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import zipfile

MOTION_REPO = "nvidia/Kimodo-SOMA-RP-v1"
BASE_REPO = "McGill-NLP/LLM2Vec-Meta-Llama-3-8B-Instruct-mntp"
PEFT_REPO = BASE_REPO + "-supervised"
LLAMA_REPO = "meta-llama/Meta-Llama-3-8B-Instruct"
REQUIRED = (MOTION_REPO, BASE_REPO, PEFT_REPO)
DEFAULT_DIRECTORY = Path(__file__).resolve().parent.parent / "runtime/models"
NF4_REPO = "Aero-Ex/KIMODO-Meta3_llm2vec_NF4"
NF4_REVISION = "207f0c64a7325f6045d15c68c5ea9e961c18fafd"
NF4_WEIGHT_SHA = "3947648c1491a6c288ea95a94dff8f72babe965581a5bbbc1f68c6691bdfe222"
NF4_FILES = ("config.json", "llm2vec_config.json", "model.safetensors", "tokenizer.json",
             "tokenizer_config.json", "chat_template.jinja")


def checked_file(root, directory, name, info, verify_hashes):
    path = directory / name
    if Path(name).is_absolute() or ".." in Path(name).parts:
        raise ValueError(f"Invalid model path: {name}")
    if not path.resolve().is_relative_to(root):
        raise ValueError(f"Model path outside prepared directory: {name}")
    if not path.is_file() or path.stat().st_size != info["size"]:
        raise ValueError(f"Missing or incomplete file: {name}")
    if not re.fullmatch(r"[0-9a-f]{64}", info["sha256"]):
        raise ValueError(f"Invalid file digest: {name}")
    if verify_hashes and digest(path) != info["sha256"]:
        raise ValueError(f"Checksum mismatch: {name}")


def digest(path):
    result = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(8 * 1024 * 1024), b""):
            result.update(block)
    return result.hexdigest()


def configure_cache(directory, offline=True):
    # Call before importing HF/Transformers: their constants are cached at import.
    cache = str(Path(directory).resolve() / "hub")
    os.environ["HF_HUB_CACHE"] = cache
    os.environ["HUGGINGFACE_CACHE_DIR"] = cache
    os.environ["HF_HUB_OFFLINE"] = "1" if offline else "0"
    os.environ["TRANSFORMERS_OFFLINE"] = "1" if offline else "0"
    os.environ["LOCAL_CACHE"] = "True"
    for key in ("CHECKPOINT_DIR", "TEXT_ENCODERS_DIR"):
        os.environ.pop(key, None)


def read_manifest(directory):
    data = json.loads((Path(directory) / "manifest.json").read_text(encoding="utf-8"))
    if data.get("schema") != "bbs-kimodo-models/1" or data.get("model") != "kimodo-soma-rp-v1":
        raise ValueError("Unsupported model manifest")
    return data


def write_json(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(path.suffix + ".tmp")
    temporary.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
    temporary.replace(path)


def inspect_assets(directory, verify_hashes=False, manifest=None):
    root = Path(directory).resolve()
    report = {"weights_ready": False, "weights_error": "", "models_directory": str(root),
              "hashes_checked": verify_hashes, "repositories": {}, "inference_verified": False}
    try:
        if manifest is None and not (root / "manifest.json").is_file() and (root / "download-progress.json").is_file():
            progress = json.loads((root / "download-progress.json").read_text())
            pending = progress.get("pending", [])
            raise ValueError("Preparation incomplete; pending: " + ", ".join(pending) +
                             (". Obtain Llama access and run local hf auth login" if LLAMA_REPO in pending else ""))
        manifest = read_manifest(root) if manifest is None else manifest
        encoder = manifest.get("text_encoder")
        local_nf4 = encoder is not None
        report["text_encoder_backend"] = "local-nf4" if local_nf4 else "official"
        if local_nf4:
            if encoder["backend"] != "local-nf4" or encoder["source"] != NF4_REPO or encoder["revision"] != NF4_REVISION:
                raise ValueError("Unsupported local NF4 encoder")
            location = Path(encoder["directory"])
            encoder_root = root / location
            if location.is_absolute() or ".." in location.parts or not encoder_root.resolve().is_relative_to(root):
                raise ValueError("Invalid encoder directory")
            if not set(NF4_FILES).issubset(encoder["files"]):
                raise ValueError("Local NF4 encoder files are missing")
            if encoder["files"]["model.safetensors"]["sha256"] != NF4_WEIGHT_SHA:
                raise ValueError("Unknown local NF4 weight checksum")
            for name, info in encoder["files"].items():
                checked_file(root, encoder_root, name, info, verify_hashes)
            config = json.loads((encoder_root / "config.json").read_text())
            quant = config.get("quantization_config", {})
            if config.get("hidden_size") != 4096 or config.get("model_type") != "llama" or not quant.get("load_in_4bit") or quant.get("bnb_4bit_quant_type") != "nf4":
                raise ValueError("Encoder must be a 4096-dimensional NF4 Llama")
            pooling = json.loads((encoder_root / "llm2vec_config.json").read_text())
            if pooling.get("pooling_mode") != "mean":
                raise ValueError("Unsupported local encoder pooling")
            report["text_encoder"] = encoder
        repos = manifest["repositories"]
        if not isinstance(repos, dict):
            raise ValueError("Invalid repository manifest")
        required = (MOTION_REPO,) if local_nf4 else REQUIRED
        if not set(required).issubset(repos) or not set(repos).issubset((*REQUIRED, LLAMA_REPO)):
            raise ValueError("Required official repositories are missing or unexpected")
        for repo, entry in repos.items():
            revision = entry["revision"]
            if not re.fullmatch(r"[0-9a-f]{40}", revision):
                raise ValueError(f"Invalid revision: {repo}")
            repo_root = root / "hub" / ("models--" + repo.replace("/", "--"))
            snapshot = repo_root / "snapshots" / revision
            if (repo_root / "refs/main").read_text().strip() != revision:
                raise ValueError(f"Cache main revision differs from prepared snapshot: {repo}")
            files = entry["files"]
            if not isinstance(files, dict) or not files:
                raise ValueError(f"Empty snapshot: {repo}")
            required_file = "config.yaml" if repo == MOTION_REPO else "config.json" if repo in (BASE_REPO, LLAMA_REPO) else "adapter_config.json"
            if required_file not in files:
                raise ValueError(f"Missing {required_file}: {repo}")
            if not any(name.endswith((".safetensors", ".bin", ".ckpt", ".pt", ".pth")) for name in files):
                raise ValueError(f"No weights listed: {repo}")
            for name, info in files.items():
                checked_file(root, snapshot, name, info, verify_hashes)
            report["repositories"][repo] = {"revision": revision, "files": len(files)}
        base_entry = repos.get(BASE_REPO, {})
        if not local_nf4 and "adapter_config.json" in base_entry.get("files", {}):
            adapter_path = root / "hub" / ("models--" + BASE_REPO.replace("/", "--")) / "snapshots" / base_entry["revision"] / "adapter_config.json"
            dependency = json.loads(adapter_path.read_text())["base_model_name_or_path"]
            if dependency != LLAMA_REPO or dependency not in repos:
                raise ValueError("Base encoder adapter requires the prepared official Llama snapshot")
        report["weights_ready"] = True
    except (OSError, ValueError, KeyError, TypeError) as error:
        report["weights_error"] = f"{error}. Run bridge/model_assets.py download or import-nf4, then restart the service."
    return report


def import_nf4(directory, archive):
    """Extract only the supplied encoder; publish a manifest after full validation."""
    root = Path(directory).resolve()
    source = root / ("manifest.json" if (root / "manifest.json").exists() else "download-progress.json")
    previous = json.loads(source.read_text(encoding="utf-8"))
    manifest = {"schema": "bbs-kimodo-models/1", "model": "kimodo-soma-rp-v1",
                "repositories": {MOTION_REPO: previous["repositories"][MOTION_REPO]}}
    target = root / "llm2vec-nf4"
    target.mkdir(parents=True, exist_ok=True)
    files = {}
    with zipfile.ZipFile(archive) as packed:
        for name in NF4_FILES:
            entry = packed.getinfo("kimodo-venv/llm2vec-model/" + name)
            path = target / name
            if path.is_file() and path.stat().st_size == entry.file_size and name == "model.safetensors" and digest(path) == NF4_WEIGHT_SHA:
                sha = NF4_WEIGHT_SHA
                print(f"Reusing verified {name}", flush=True)
            else:
                print(f"Extracting {name}: {entry.file_size} bytes", flush=True)
                temporary = path.with_suffix(path.suffix + ".tmp")
                checksum = hashlib.sha256()
                try:
                    with packed.open(entry) as source_stream, temporary.open("wb") as output:
                        for block in iter(lambda: source_stream.read(8 * 1024 * 1024), b""):
                            checksum.update(block)
                            output.write(block)
                    sha = checksum.hexdigest()
                    if temporary.stat().st_size != entry.file_size or (name == "model.safetensors" and sha != NF4_WEIGHT_SHA):
                        raise ValueError(f"Unrecognized or incomplete NF4 file: {name}")
                    temporary.replace(path)
                finally:
                    temporary.unlink(missing_ok=True)
            files[name] = {"size": entry.file_size, "sha256": sha}
    manifest["text_encoder"] = {"backend": "local-nf4", "directory": target.name,
                                 "source": NF4_REPO, "revision": NF4_REVISION, "files": files}
    report = inspect_assets(root, verify_hashes=True, manifest=manifest)
    if not report["weights_ready"]:
        raise ValueError(report["weights_error"])
    write_json(root / "manifest.json", manifest)
    return report


def download(directory):
    root = Path(directory).resolve()
    configure_cache(root, offline=False)
    os.environ.setdefault("HF_HUB_ETAG_TIMEOUT", "10")
    os.environ.setdefault("HF_HUB_DOWNLOAD_TIMEOUT", "30")
    from huggingface_hub import HfApi, snapshot_download

    manifest = {"schema": "bbs-kimodo-models/1", "model": "kimodo-soma-rp-v1", "repositories": {}}
    api = HfApi()
    pending = list(REQUIRED)
    while pending:
        repo = pending.pop(0)
        print(f"Resolving official repository: {repo}", flush=True)
        metadata = api.model_info(repo, revision="main", files_metadata=True, timeout=10)
        print(f"Downloading {repo} at {metadata.sha}; existing HF partial files are reused", flush=True)
        # The Transformers loader uses safetensors; the original-format copy is redundant.
        ignore = ["original/*"] if repo == LLAMA_REPO else None
        snapshot = Path(snapshot_download(repo, revision="main", cache_dir=str(root / "hub"),
                                          max_workers=2, ignore_patterns=ignore))
        if snapshot.name != metadata.sha:
            raise ValueError("Repository changed during preparation; rerun to obtain a consistent snapshot")
        files = {}
        for item in metadata.siblings:
            if repo == LLAMA_REPO and item.rfilename.startswith("original/"):
                continue
            path = snapshot / item.rfilename
            if not path.is_file() or item.size is None or path.stat().st_size != item.size:
                raise ValueError(f"Incomplete download: {repo}/{item.rfilename}")
            sha = digest(path)
            if item.lfs and sha != item.lfs.sha256:
                raise ValueError(f"Official checksum mismatch: {repo}/{item.rfilename}")
            files[item.rfilename] = {"size": item.size, "sha256": sha}
        manifest["repositories"][repo] = {"revision": snapshot.name, "files": files}
        if repo == BASE_REPO and (snapshot / "adapter_config.json").is_file():
            dependency = json.loads((snapshot / "adapter_config.json").read_text())["base_model_name_or_path"]
            if dependency != LLAMA_REPO:
                raise ValueError("Unexpected encoder dependency; review the official adapter configuration")
            pending.append(dependency)
        write_json(root / "download-progress.json", {**manifest, "pending": pending,
                                                     "weights_ready": False, "inference_verified": False})
        print(f"Verified {repo}: {len(files)} files", flush=True)
    root.mkdir(parents=True, exist_ok=True)
    write_json(root / "manifest.json", manifest)
    report = inspect_assets(root)
    if not report["weights_ready"]:
        raise ValueError(report["weights_error"])
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("download", "check", "import-nf4"))
    parser.add_argument("--archive", type=Path, help="Supplied kimodo-venv ZIP, for import-nf4")
    parser.add_argument("--directory", type=Path, default=DEFAULT_DIRECTORY)
    parser.add_argument("--verify-hashes", action="store_true")
    parser.add_argument("--output", type=Path, help="Save this run's preparation/check report")
    args = parser.parse_args()
    try:
        if args.action == "import-nf4":
            if args.archive is None:
                parser.error("import-nf4 requires --archive")
            report = import_nf4(args.directory, args.archive)
        else:
            report = download(args.directory) if args.action == "download" else inspect_assets(args.directory, args.verify_hashes)
    except Exception as error:
        # Do not echo signed URLs or authentication details from third-party errors.
        response = getattr(error, "response", None)
        status = getattr(response, "status_code", None)
        report = {"weights_ready": False, "inference_verified": False, "error_type": type(error).__name__,
                  "http_status": status,
                  "detail": str(error)[:500] if isinstance(error, (ValueError, KeyError, zipfile.BadZipFile, FileNotFoundError)) else "",
                  "next_step": "Check the supplied ZIP and prepared motion snapshot; extracted files are retained" if args.action == "import-nf4" else
                  "Check official repository access and local hf auth login" if status in (401, 403) else "Check HF network connection, then rerun; partial downloads are retained"}
    if args.output:
        write_json(args.output, report)
    print(json.dumps(report, indent=2))
    return 0 if report["weights_ready"] else 1


if __name__ == "__main__":
    raise SystemExit(main())

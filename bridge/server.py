"""Loopback-only asynchronous Kimodo CLI service. Run with an inference-ready Python."""
from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import json
import os
import re
import shutil
from pathlib import Path
import subprocess
import sys
import threading
import time
import numpy as np
from uuid import uuid4

from star_bridge import ROOT, CONVERTER, COORDINATES, convert_npz, load_profile
from inference_environment import MODEL, inspect_environment
from inference_worker import Worker
from model_assets import DEFAULT_DIRECTORY, configure_cache, inspect_assets
from root_correction import correct_file, settings as correction_settings
from path_constraints import validate_path, measure
from prompt_timeline import validate_segments
from continuation import validate_continuation, convert_continuation
from native_conditions import validate_conditions, convert_native
from timing import require_tick_duration
from generation_options import validate_options, capabilities as options_capabilities
from generation_progress import SCHEMA as PROGRESS_SCHEMA, read_events


class ReadinessError(RuntimeError):
    pass


def stop_process(process):
    if process.poll() is None:
        if os.name == "nt":
            # Windows venv python.exe can launch a second Python process.
            subprocess.run(["taskkill.exe", "/PID", str(process.pid), "/T", "/F"],
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                           creationflags=subprocess.CREATE_NO_WINDOW, timeout=15)
        if process.poll() is None:
            process.kill()
    process.wait()


def validate_request(data, *, duration_validator=require_tick_duration):
    if not isinstance(data, dict):
        raise ValueError("Expected a JSON object")
    prompt = data.get("prompt", "")
    if not isinstance(prompt, str) or not prompt.strip() or len(prompt) > 2000:
        raise ValueError("prompt must contain 1..2000 characters")
    duration = data.get("duration", 4)
    seed = data.get("seed", 42)
    steps = data.get("steps", 50)
    duration_validator(duration)
    segments = validate_segments(data.get("segments"), duration)
    if type(seed) is not int or not 0 <= seed <= 2147483647:
        raise ValueError("seed must be a nonnegative 32-bit integer")
    if type(steps) is not int or not 10 <= steps <= 200:
        raise ValueError("steps must be 10..200")
    correction = data.get("root_correction", False)
    if type(correction) is not bool:
        raise ValueError("root_correction must be boolean")
    offset = data.get("max_root_offset", 2.)
    if type(offset) not in (int, float):
        raise ValueError("max_root_offset must be a number")
    correction_settings(offset)
    path = validate_path(data.get("path"), duration)
    options = validate_options(data.get("generation_options"))
    if options is not None and options["postprocess"] and (path is not None or data.get("continuation") is not None):
        raise ValueError("Disable request-level postprocessing for legacy path control or continuation")
    native = validate_conditions(data.get("native_conditions"), duration)
    if native is not None and (path is not None or correction or data.get("continuation") is not None):
        raise ValueError("Native conditions cannot be combined with legacy path, correction or continuation")
    continuation = validate_continuation(data.get("continuation"))
    if continuation is not None and (path is not None or segments is not None or correction):
        raise ValueError("Continuation currently requires one prompt, no path and no root correction")
    if path is not None and correction:
        raise ValueError("Path control and root correction cannot be combined yet")
    return {"prompt": prompt.strip(), "duration": duration, "seed": seed, "steps": steps,
            "root_correction": correction, "max_root_offset": float(offset), "path": path, "segments": segments,
            "continuation": continuation, "native_conditions": native, "generation_options": options}


class Jobs:
    validate = staticmethod(validate_request)

    def worker_arguments(self, folder, request):
        return []

    def __init__(self, directory, model, device, kimodo_root=ROOT / "kimodo-main", postprocess=True,
                 models_directory=DEFAULT_DIRECTORY, retarget_mode="auto"):
        if retarget_mode not in ("auto", "positions", "rotations"):
            raise ValueError("Unknown retarget mode")
        self.retarget_mode = retarget_mode
        self.directory = Path(directory).resolve()
        self.kimodo_root = Path(kimodo_root).resolve()
        self.model = model
        self.device = device
        self.postprocess = postprocess
        self.environment = None
        self.models_directory = Path(models_directory).resolve()
        self.assets = None
        self.lock = threading.Lock()
        self.pool = ThreadPoolExecutor(max_workers=1, thread_name_prefix="kimodo")
        self.jobs = {}
        self.cancellations = {}
        self.worker = Worker(stop_process)
        self.preloading = False
        self.stop_preload = threading.Event()
        self.preload_error = ""

    def worker_environment(self):
        environment = dict(os.environ)
        environment.update(PYTHONUNBUFFERED="1", PYTHONFAULTHANDLER="1", PYTHONUTF8="1")
        if self.device == "cpu":
            environment["CUDA_VISIBLE_DEVICES"] = ""
        return environment

    def cache_status(self):
        with self.lock:
            return dict(self.worker.status(), preloading=self.preloading, preload_error=self.preload_error)

    def configure_cache(self, request):
        with self.lock:
            if self.preloading:
                raise RuntimeError("Model preload is active")
            if any(job["status"] in ("running", "queued", "cancelling") for job in self.jobs.values()):
                raise RuntimeError("Inference is active")
            if request.get("release") is True:
                self.preload_error = ""
                return self.worker.release()
            self.worker.configure(request.get("mode"), request.get("minutes"), request.get("prompts"))
            self.preload_error = ""
            if request.get("preload") is True and self.worker.mode != "economy":
                self.preloading = True
                self.pool.submit(self.preload)
            return dict(self.worker.status(), preloading=self.preloading)

    def preload(self):
        import tempfile
        try:
            with tempfile.TemporaryDirectory(prefix="kimodo-warm-") as folder:
                self.worker.run(dict(model=self.model, directory=str(self.models_directory)),
                                self.kimodo_root, self.worker_environment(), Path(folder),
                                self.stop_preload, lambda: None)
        except Exception as error:
            with self.lock:
                self.preload_error = str(error)[:400]
        finally:
            with self.lock:
                self.preloading = False

    def submit(self, data):
        request = self.validate(data)
        key = data.get("request_id", uuid4().hex)
        if not isinstance(key, str) or not re.fullmatch(r"[0-9a-f]{32}", key):
            raise ValueError("request_id must be 32 lowercase hexadecimal characters")
        with self.lock:
            if key in self.jobs:
                if self.jobs[key]["request"] != request:
                    raise RuntimeError("request_id already belongs to a different request")
                return dict(self.jobs[key])
            if self.environment is not None and not self.environment["dependencies_ready"]:
                raise ReadinessError(self.environment["environment_error"])
            explicit_options = request["generation_options"] is not None
            if explicit_options and request["generation_options"]["postprocess"] and importlib.util.find_spec("motion_correction") is None:
                raise ReadinessError("Upstream postprocessing requires motion_correction; disable it or install the local dependency")
            if request["segments"] is not None and self.postprocess and not explicit_options:
                raise ReadinessError("Timed prompts require --no-postprocess; native segment postprocessing changes frame count")
            if request["native_conditions"] is not None and ((self.postprocess and not explicit_options) or self.retarget_mode == "positions"):
                raise ReadinessError("Native conditions require rotation retarget and --no-postprocess")
            if request["continuation"] is not None and ((self.postprocess and not explicit_options) or self.retarget_mode == "positions"):
                raise ReadinessError("Continuation requires rotation retarget and --no-postprocess")
            if self.assets is not None:
                self.assets = inspect_assets(self.models_directory)
                if not self.assets["weights_ready"]:
                    raise ReadinessError(self.assets["weights_error"])
            if any(job["status"] in ("queued", "running", "cancelling") for job in self.jobs.values()):
                raise RuntimeError("A generation job is already active")
            # Disk results remain available; in-memory polling history is bounded.
            if len(self.jobs) >= 32:
                oldest = next(iter(self.jobs))
                del self.jobs[oldest]
                self.cancellations.pop(oldest, None)
            self.jobs[key] = {"id": key, "status": "queued", "phase": "queued", "progress": None, "request": request}
            self.cancellations[key] = threading.Event()
            self.pool.submit(self.generate, key, request)
            return dict(self.jobs[key])

    def update(self, key, **fields):
        with self.lock:
            if "phase" in fields:
                fields.setdefault("progress", None)
                fields.setdefault("progress_detail", None)
            if fields.get("status") in ("failed", "cancelled", "cancelling"):
                fields.update(progress=None, progress_detail=None)
            elif fields.get("status") == "complete":
                fields.update(progress=1.0, progress_detail=None)
            self.jobs[key].update(fields)

    def stage(self, key, phase, candidate=1, candidates=1):
        self.update(key, phase=phase, progress_detail=dict(schema=PROGRESS_SCHEMA, candidate=candidate,
                    candidates=candidates, segment=0, segments=0, completed=0, total=0))

    def poll_progress(self, key, stream):
        fields = read_events(stream)
        if fields is not None:
            with self.lock:
                if self.jobs[key]["status"] == "running":
                    self.jobs[key].update(fields)

    def get(self, key):
        with self.lock:
            value = self.jobs.get(key)
            return dict(value) if value else None

    def cancel(self, key):
        with self.lock:
            job = self.jobs.get(key)
            if job is None:
                return None
            if job["status"] in ("queued", "running", "cancelling"):
                self.cancellations[key].set()
                job.update(status="cancelling", phase="stopping", progress=None, progress_detail=None)
            return dict(job)

    def log(self, key):
        if self.get(key) is None:
            return None
        path = self.directory / key / "inference.log"
        if not path.exists():
            return {"log": "", "truncated": False}
        with path.open("rb") as stream:
            size = stream.seek(0, 2)
            stream.seek(max(0, size - 16384))
            return {"log": stream.read(16384).decode("utf-8", errors="replace"), "truncated": size > 16384}

    def close(self):
        self.stop_preload.set()
        with self.lock:
            for key, job in self.jobs.items():
                if job["status"] in ("queued", "running", "cancelling"):
                    self.cancellations[key].set()
        self.pool.shutdown(wait=True)
        self.worker.release()

    def generate(self, key, request):
        folder = self.directory / key
        process = None
        cancelled = self.cancellations[key]
        try:
            folder.mkdir(parents=True)
            (folder / "request.json").write_text(json.dumps(request, ensure_ascii=False), encoding="utf-8")
            with self.lock:
                if cancelled.is_set():
                    self.jobs[key].update(status="cancelled", phase="cancelled")
                    return
                self.preload_error = ""
                self.jobs[key].update(status="running", phase="starting", progress=None, log_path=str(folder / "inference.log"))
            command = [sys.executable, "-B", str(Path(__file__).with_name("generate_motion.py")), request["prompt"],
                       "--duration", str(request["duration"]),
                       "--seed", str(request["seed"]), "--diffusion_steps", str(request["steps"]),
                       "--model", self.model, "--output", str(folder / "motion.npz"),
                       "--models-dir", str(self.models_directory)]
            if not self.postprocess:
                command.append("--no-postprocess")
            command.extend(self.worker_arguments(folder, request))
            if request["generation_options"] is not None:
                options_file = folder / "generation_options.json"
                options_file.write_text(json.dumps(request["generation_options"]), encoding="utf-8")
                command.extend(["--generation-options", str(options_file)])
            if request["path"] is not None:
                path_file = folder / "path.json"
                path_file.write_text(json.dumps(request["path"]), encoding="utf-8")
                command.extend(["--path", str(path_file)])
            if request["segments"] is not None:
                segment_file = folder / "segments.json"
                segment_file.write_text(json.dumps(request["segments"], ensure_ascii=False), encoding="utf-8")
                command.extend(["--segments", str(segment_file)])
            if request["native_conditions"] is not None:
                conditions_file = folder / "native_conditions.json"
                conditions_file.write_text(json.dumps(request["native_conditions"]), encoding="utf-8")
                command.extend(["--native-conditions", str(conditions_file)])
            if request["continuation"] is not None:
                continuation_file = folder / "continuation.json"
                continuation_file.write_text(json.dumps(request["continuation"]), encoding="utf-8")
                command.extend(["--continuation", str(continuation_file)])
            environment = self.worker_environment()
            with (folder / "inference.log").open("w", encoding="utf-8") as log, \
                    (folder / "inference.log").open("r", encoding="utf-8", errors="replace") as progress_log:
                if self.worker.mode != "economy" and not self.worker.degraded:
                    code = self.worker.run(command[3:], self.kimodo_root, environment, folder, cancelled,
                                           lambda: self.poll_progress(key, progress_log))
                else:
                    process = subprocess.Popen(command, cwd=self.kimodo_root, env=environment,
                                               stdout=log, stderr=subprocess.STDOUT,
                                               creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
                    deadline = time.monotonic() + 3600
                    while True:
                        if cancelled.is_set():
                            stop_process(process)
                            if request["generation_options"] is not None:
                                self.finalize_batch(key, request, folder, cancelled)
                            else:
                                self.update(key, status="cancelled", phase="cancelled")
                            return
                        if time.monotonic() >= deadline:
                            stop_process(process)
                            raise RuntimeError("Generation exceeded one hour; process stopped")
                        try:
                            code = process.wait(timeout=.25)
                            self.poll_progress(key, progress_log)
                            break
                        except subprocess.TimeoutExpired:
                            self.poll_progress(key, progress_log)
                            continue
            if request["generation_options"] is not None:
                if code and not (folder / "candidates.json").is_file() and not cancelled.is_set():
                    raise RuntimeError(f"Kimodo exited with code {code} (0x{code & 0xffffffff:08X}); see {folder / 'inference.log'}")
                self.finalize_batch(key, request, folder, cancelled)
                return
            if code:
                raise RuntimeError(f"Kimodo exited with code {code}; see {folder / 'inference.log'}")
            if cancelled.is_set():
                self.update(key, status="cancelled", phase="cancelled")
                return
            result = self.finalize_candidate(key, request, folder, cancelled)
            with self.lock:
                if cancelled.is_set():
                    self.jobs[key].update(status="cancelled", phase="cancelled", progress=None, progress_detail=None)
                else:
                    self.jobs[key].update(status="complete", phase="complete", progress=1.0, progress_detail=None, **result)
        except Exception as error:
            if process is not None:
                stop_process(process)
            # Keep completed outputs even on a timeout or parent-side error.
            if request.get("generation_options") is not None and (folder / "candidates.json").is_file():
                try:
                    self.finalize_batch(key, request, folder, cancelled)
                except Exception as finalization_error:
                    error = RuntimeError(f"{error}; candidate recovery failed: {finalization_error}")
            with self.lock:
                if cancelled.is_set():
                    self.jobs[key].update(status="cancelled", phase="cancelled", progress=None, progress_detail=None)
                else:
                    self.jobs[key].update(status="failed", phase="failed", error=str(error), progress=None, progress_detail=None)


    def finalize_candidate(self, key, request, folder, cancelled=None, candidate=1, candidates=1):
        cancelled = cancelled if cancelled is not None else threading.Event()
        self.stage(key, "retargeting", candidate, candidates)
        clip = (convert_native(folder / "motion.npz", request["native_conditions"], request["duration"], folder / "star_motion.json")
                if request["native_conditions"] is not None else
                convert_continuation(folder / "motion.npz", request["continuation"], folder / "star_motion.json")
                if request["continuation"] is not None else
                convert_npz(folder / "motion.npz", folder / "star_motion.json", retarget_mode=self.retarget_mode))
        path_result = {}
        if request["path"] is not None:
            with np.load(folder / "motion.npz", allow_pickle=False) as source:
                report = measure(request["path"], request["duration"], 30, source)
            report_file = folder / "path.result.json"
            report_file.write_text(json.dumps(report, indent=2), encoding="utf-8")
            path_result = {"path_status": "guided", "path_max_error_m": report["max_error_m"],
                           "path_mean_error_m": report["mean_error_m"], "path_report_path": str(report_file)}
            with (folder / "inference.log").open("a", encoding="utf-8") as log:
                log.write(f"\nPath guide: mean={report['mean_error_m']:.4f}m max={report['max_error_m']:.4f}m (SOMA smooth root; not exact lock)\n")
        correction_result = {"root_correction_status": "disabled"}
        if request["root_correction"] and not cancelled.is_set():
            self.stage(key, "root_correction", candidate, candidates)
            original = folder / "star_motion.original.json"
            shutil.copy2(folder / "star_motion.json", original)
            correction_result["original_motion_path"] = str(original)
            try:
                clip = correct_file(folder / "motion.npz", original, folder / "star_motion.json", request["max_root_offset"])
                correction_result["root_correction_status"] = clip["root_correction"]["status"]
            except Exception as error:
                shutil.copy2(original, folder / "star_motion.json")
                correction_result.update(root_correction_status="unavailable", root_correction_error=str(error))
            with (folder / "inference.log").open("a", encoding="utf-8") as log:
                log.write("\nRoot correction: " + str(correction_result) + "\n")
        return dict(frames=len(clip["frames"]), motion_path=str(folder / "star_motion.json"),
                    retarget=clip.get("retarget", {}), **correction_result, **path_result)

    def finalize_batch(self, key, request, folder, cancelled):
        source = folder / "candidates.json"
        if not source.is_file():
            if cancelled.is_set():
                self.update(key, status="cancelled", phase="cancelled")
                return
            raise RuntimeError("Inference produced no candidate manifest; see inference.log")
        manifest = json.loads(source.read_text(encoding="utf-8"))
        entries = []
        for index, item in enumerate(manifest["candidates"]):
            entry = dict(item)
            if entry["status"] == "complete":
                try:
                    result = self.finalize_candidate(key, request, Path(entry["npz_path"]).parent,
                                                     candidate=index+1, candidates=request["generation_options"]["num_samples"])
                    entry.update(result)
                except Exception as error:
                    entry.update(status="failed", error=str(error))
            entries.append(entry)
        # Missing entries represent interrupted work, not a vanished candidate.
        for index in range(len(entries), request["generation_options"]["num_samples"]):
            entries.append(dict(id=f"candidate-{index+1:02d}", index=index,
                                seed=(request["seed"]+index) % 2147483648,
                                status="cancelled" if cancelled.is_set() else "failed",
                                error="Inference interrupted before candidate completed"))
        profile = Path(__file__).with_name("profiles") / "star_welded_thick.json"
        import hashlib
        manifest.update(job_id=key, candidates=entries, rig="star-3.6-welded-thick",
                        profile_sha256=hashlib.sha256(profile.read_bytes()).hexdigest(),
                        target_profile=request["native_conditions"].get("target_profile") if request.get("native_conditions") else None,
                        source=({k: request["native_conditions"][k] for k in ("snapshot_sha256", "start_tick", "end_tick")}
                                | request["native_conditions"].get("identity", {}) if request.get("native_conditions") else None))
        target = folder / "candidate_manifest.json"
        target.write_text(json.dumps(manifest, indent=2), encoding="utf-8")
        usable = [entry for entry in entries if entry["status"] == "complete"]
        status = "cancelled" if cancelled.is_set() else "complete" if usable else "failed"
        result = {k: v for k, v in usable[0].items() if k not in ("id", "index", "seed", "status")} if usable else {}
        self.update(key, **result, status=status, phase=status,
                    candidates=entries, manifest_path=str(target),
                    error="" if usable else "No usable candidates; inspect candidate errors")


class Handler(BaseHTTPRequestHandler):
    jobs: Jobs

    def reply(self, code, data):
        # Job requests can contain hundreds of sampled poses. Keep poll/submit
        # responses small; the canonical request remains in Jobs and request.json.
        if isinstance(data, dict) and "id" in data and "status" in data:
            data = {k: v for k, v in data.items() if k not in ("request", "candidates")}
        body = json.dumps(data, ensure_ascii=True, allow_nan=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        try:
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionAbortedError, ConnectionResetError):
            # The Java client may retry an idempotent request after a local channel closes.
            return

    def do_GET(self):
        if self.path == "/health":
            health = {"service": "bbs-kimodo", "bridge_version": "1.0.0", "protocol": 1, "protocol_revision": 4,
                             "rig": load_profile()["id"],
                             "converter": CONVERTER, "coordinates": COORDINATES.copy(),
                             "retarget_mode": self.jobs.retarget_mode,
                             "retarget_modes": ["auto", "rotations", "positions"],
                             "bridge_path": str(Path(__file__).resolve()),
                             "torch_installed": importlib.util.find_spec("torch") is not None,
                             "inference_verified": False, "capabilities": ["cancel", "log", "request_id", "progress", "measured_progress_v1", "root_correction", "path_constraints", "timed_prompts", "motion_continuation", "native_conditions", "continuation_transition"],
                             "kimodo_source_present": (self.jobs.kimodo_root / "kimodo/scripts/generate.py").is_file(),
                             "model": self.jobs.model, "postprocess_enabled": self.jobs.postprocess}
            health["capabilities"].extend(["generation_options_v1", "multi_candidates_v1", "whole_sequence_postprocess", "local_channel_protection", "target_profile_contract_v1", "soma77_joint_tracks_v1", "local_freeze_merge_v2", "native_full_body_rotations_v1"])
            health["generation_options"] = options_capabilities(importlib.util.find_spec("motion_correction") is not None)
            health["models"] = [self.jobs.model]
            health["profiles"] = [{"id": load_profile()["id"], "builtin": True, "dynamic": False}]
            health["target_profile_contract"] = {"schema": "bbs-kimodo-target-profile/1",
                                                  "mode": "canonical-retarget",
                                                  "backends": ["star-cubic", "cubic", "bobj"]}
            if self.jobs.environment is not None:
                health.update({key: self.jobs.environment[key] for key in (
                    "python", "dependencies_ready", "environment_error", "cuda_available", "text_encoder_device")})
            if self.jobs.assets is not None:
                health.update({key: self.jobs.assets[key] for key in (
                    "weights_ready", "weights_error", "models_directory", "hashes_checked")})
                health["text_encoder_backend"] = self.jobs.assets.get("text_encoder_backend", "official")
            health["capabilities"].append("inference_cache_v1")
            health["cache"] = self.jobs.cache_status()
            self.reply(200, health)
            return
        if self.path.startswith("/jobs/"):
            if self.path.endswith("/log"):
                result = self.jobs.log(self.path[len("/jobs/"):-len("/log")])
                self.reply(200 if result is not None else 404, result if result is not None else {"error": "Unknown job"})
                return
            job = self.jobs.get(self.path.removeprefix("/jobs/"))
            self.reply(200 if job else 404, job or {"error": "Unknown job"})
            return
        self.reply(404, {"error": "Not found"})

    def do_POST(self):
        cancel = self.path.startswith("/jobs/") and self.path.endswith("/cancel")
        if self.path not in ("/jobs", "/cache") and not cancel:
            self.reply(404, {"error": "Not found"})
            return
        try:
            # No CORS access: browser pages cannot trigger costly local inference.
            if self.headers.get("Origin"):
                raise ValueError("Browser-origin requests are not accepted")
            if cancel:
                job = self.jobs.cancel(self.path[len("/jobs/"):-len("/cancel")])
                self.reply(200 if job else 404, job or {"error": "Unknown job"})
                return
            length = int(self.headers.get("Content-Length", "0"))
            if not 0 < length <= 4 * 1048576:
                raise ValueError("Request body must be 1..4194304 bytes")
            request = json.loads(self.rfile.read(length))
            if self.path == "/cache":
                if not isinstance(request, dict):
                    raise ValueError("Expected cache settings")
                self.reply(200, self.jobs.configure_cache(request))
                return
            self.reply(202, self.jobs.submit(request))
        except ReadinessError as error:
            self.reply(503, {"error": str(error)})
        except RuntimeError as error:
            self.reply(409, {"error": str(error)})
        except (ValueError, UnicodeError) as error:
            self.reply(400, {"error": str(error)})

    def log_message(self, message, *args):
        print(message % args, flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--jobs-dir", type=Path, default=ROOT / "bridge/jobs")
    parser.add_argument("--model", default=MODEL)
    parser.add_argument("--device", choices=["auto", "cpu"], default="auto")
    parser.add_argument("--kimodo-root", type=Path, default=ROOT / "kimodo-main")
    parser.add_argument("--no-postprocess", action="store_true", help="Explicitly disable optional native foot correction")
    parser.add_argument("--models-dir", type=Path, default=DEFAULT_DIRECTORY)
    parser.add_argument("--retarget-mode", choices=("auto", "rotations", "positions"), default="auto")
    args = parser.parse_args()
    configure_cache(args.models_dir)
    assets = inspect_assets(args.models_dir)
    environment = inspect_environment(postprocess=not args.no_postprocess,
                                      encoder_backend=assets.get("text_encoder_backend", "official"), device=args.device)
    if not environment["dependencies_ready"]:
        print("Inference dependencies unavailable: " + environment["environment_error"], flush=True)
    Handler.jobs = Jobs(args.jobs_dir, args.model, args.device, args.kimodo_root, postprocess=not args.no_postprocess,
                        models_directory=args.models_dir, retarget_mode=args.retarget_mode)
    Handler.jobs.worker.configure(os.environ.get("KIMODO_CACHE_MODE", "smart"),
                                  int(os.environ.get("KIMODO_CACHE_MINUTES", "5")),
                                  os.environ.get("KIMODO_CACHE_PROMPTS", "1") == "1")
    Handler.jobs.environment = environment
    Handler.jobs.assets = assets
    if not Handler.jobs.assets["weights_ready"]:
        print("Model weights unavailable: " + Handler.jobs.assets["weights_error"], flush=True)
    server = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    print(f"BBS Kimodo: http://127.0.0.1:{args.port}/health", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
        Handler.jobs.close()


if __name__ == "__main__":
    main()

"""One serial worker per Bridge. A cancelled task takes its entire worker with it."""
import contextlib
import json
import os
from pathlib import Path
import subprocess
import sys
import threading
import time
import traceback


class Worker:
    def __init__(self, stop):
        self.stop = stop
        self.lock = threading.RLock()
        self.process = self.timer = None
        self.mode = "economy"
        self.minutes = 5
        self.prompts = True
        self.busy = False
        self.stats = {}
        self.degraded = False

    def status(self):
        with self.lock:
            alive = self.process is not None and self.process.poll() is None
            return dict(mode=self.mode, minutes=self.minutes, prompts=self.prompts,
                        running=alive, busy=self.busy, degraded=self.degraded, **(self.stats if alive else {}))

    def configure(self, mode, minutes, prompts):
        if mode not in ("smart", "resident", "economy") or type(minutes) is not int or not 1 <= minutes <= 120 or type(prompts) is not bool:
            raise ValueError("Invalid inference cache settings")
        with self.lock:
            if (mode, minutes, prompts) != (self.mode, self.minutes, self.prompts):
                self.release()
                self.mode, self.minutes, self.prompts = mode, minutes, prompts
            return self.status()

    def release(self):
        with self.lock:
            if self.busy:
                raise RuntimeError("Inference is active")
            self._stop()
            self.degraded = False
            return self.status()

    def _stop(self):
        if self.timer:
            self.timer.cancel()
            self.timer = None
        if self.process:
            if self.process.poll() is None:
                self.stop(self.process)
            with contextlib.suppress(BrokenPipeError):
                self.process.stdin.close()
            self.process = None
        self.stats = {}

    def _expire(self):
        with self.lock:
            if self.timer is threading.current_thread() and not self.busy:
                self._stop()

    def run(self, args, cwd, env, folder, cancelled, progress):
        with self.lock:
            if cancelled.is_set():
                return 1
            if self.busy:
                raise RuntimeError("Inference is active")
            if self.timer:
                self.timer.cancel()
                self.timer = None
            if self.process is None or self.process.poll() is not None:
                self._stop()
                self.process = subprocess.Popen([sys.executable, "-B", "-u", str(Path(__file__).resolve())],
                    cwd=cwd, env=env, stdin=subprocess.PIPE, stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
            process = self.process
            self.busy = True
        done = folder / "worker-result.json"
        success = False
        try:
            message = dict(args=args, folder=str(folder), prompts=self.prompts)
            process.stdin.write((json.dumps(message) + "\n").encode("ascii"))
            process.stdin.flush()
            deadline = time.monotonic() + 3600
            while not done.exists():
                if cancelled.wait(.2):
                    return 1
                progress()
                if process.poll() is not None and not done.exists():
                    raise RuntimeError(f"Inference worker exited ({process.returncode}); see {folder / 'inference.log'}")
                if time.monotonic() >= deadline:
                    raise RuntimeError("Generation exceeded one hour; process stopped")
            progress()
            result = json.loads(done.read_text(encoding="utf-8"))
            if result.pop("memory_pressure", False):
                with self.lock:
                    self.degraded = True
            if result.get("error"):
                raise RuntimeError(result["error"])
            with self.lock:
                self.stats = result
            success = True
            return 0
        finally:
            with self.lock:
                self.busy = False
                if not success or self.degraded or self.mode == "economy" or cancelled.is_set():
                    self._stop()
                elif self.mode == "smart":
                    self.timer = threading.Timer(self.minutes * 60, self._expire)
                    self.timer.daemon = True
                    self.timer.start()


def serve():
    resources = {}
    for line in sys.stdin.buffer:
        job = json.loads(line)
        folder = Path(job["folder"])
        resources["cache_prompts"] = job["prompts"]
        with (folder / "inference.log").open("a", encoding="utf-8", buffering=1) as log, \
                contextlib.redirect_stdout(log), contextlib.redirect_stderr(log):
            try:
                from generate_motion import main, preload
                if isinstance(job["args"], dict):
                    preload(job["args"]["model"], Path(job["args"]["directory"]), resources)
                else:
                    main(job["args"], resources)
                import torch
                low = resources.pop("memory_pressure", False)
                if torch.cuda.is_available():
                    torch.cuda.empty_cache()
                    low = low or torch.cuda.mem_get_info()[0] < 512 * 1048576
                result = dict(memory_pressure=low, loaded="generator" in resources, pid=os.getpid(),
                              cached_prompts=len(resources.get("embeddings", {})),
                              allocated_mib=round(torch.cuda.memory_allocated() / 1048576))
            except (Exception, SystemExit) as error:
                traceback.print_exc()
                result = {"error": f"{type(error).__name__}: {error}"[:1000],
                          "memory_pressure": resources.get("memory_pressure", False) or "out of memory" in str(error).lower()}
        temporary = folder / "worker-result.tmp"
        temporary.write_text(json.dumps(result), encoding="utf-8")
        temporary.replace(folder / "worker-result.json")
        if "error" in result:
            return


if __name__ == "__main__":
    serve()

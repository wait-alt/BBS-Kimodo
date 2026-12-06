"""Keep the original editor available while its controls migrate to Studio."""
import json
from pathlib import Path
import subprocess
import sys
import threading
from urllib.request import urlopen


class LegacyEditor:
    def __init__(self, root, models, directory):
        self.root, self.models, self.directory = Path(root), Path(models), Path(directory)
        self.process = None
        self.lock = threading.Lock()

    def status(self):
        result = dict(ready=False, starting=False, url="http://127.0.0.1:18080/", port=18080, control_port=8766)
        try:
            with urlopen("http://127.0.0.1:8766/health", timeout=1) as response:
                health = json.load(response)
            if health.get("service") != "bbs-kimodo-native-editor" or health.get("editor") == "kimodo-studio":
                result["error"] = "8766 已被其他服务占用"
                return result
            port = int(health["editor_port"])
            with urlopen(f"http://127.0.0.1:{port}/", timeout=2) as response:
                response.read(1)
            result.update(ready=True, port=port, url=f"http://127.0.0.1:{port}/")
        except (OSError, ValueError, KeyError):
            if self.process:
                result["starting"] = self.process.poll() is None
                if not result["starting"]:
                    result["error"] = "旧版启动未完成，请查看 runtime/studio/legacy-editor.log"
        return result

    def start(self):
        with self.lock:
            state = self.status()
            if state.get("error") or state["ready"] or state["starting"]:
                return state
            log = self.directory / "legacy-editor.log"
            with log.open("ab") as output:
                self.process = subprocess.Popen([sys.executable, "-B", str(Path(__file__).with_name("native_editor.py")),
                    "--kimodo-root", str(self.root), "--models-dir", str(self.models),
                    "--exports-dir", str(self.directory / "legacy-exports"), "--port", "18080", "--control-port", "8766"],
                    cwd=self.root.parent, stdout=output, stderr=subprocess.STDOUT,
                    creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
            return dict(state, starting=True)

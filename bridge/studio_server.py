"""Independent offline Kimodo Studio service; reuses the existing inference worker."""
from __future__ import annotations

import argparse
import copy
import importlib.util
import json
import mimetypes
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, unquote, urlparse
from uuid import uuid4
import webbrowser

from editor_exports import ExportStore, control_server
from editor_imports import ImportStore, reconstruct_import
from generation_options import capabilities
from model_assets import DEFAULT_DIRECTORY, configure_cache, inspect_assets
from server import Jobs, ReadinessError, validate_request
from studio_edit import validate_edit, prepare, apply_pose_keys, resample, import_constraints
from studio_legacy import LegacyEditor
from studio_package import export_package, import_package
from star_bridge import ROOT
from studio_motion import load_motion, motion_packet, rest_packet, skin_data, skeleton

VERSION = "0.2.0-alpha.2"
PROJECT_SCHEMA = "kimodo-studio-project/1"
ID = re.compile(r"^[0-9a-f]{32}$")


def identity(value):
    if not isinstance(value, str) or not ID.fullmatch(value):
        raise ValueError("无效的资源 ID")
    return value


def atomic_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_name(path.name + "." + uuid4().hex + ".tmp")
    try:
        temporary.write_text(json.dumps(value, ensure_ascii=False, allow_nan=False), encoding="utf-8")
        os.replace(temporary, path)
    finally:
        temporary.unlink(missing_ok=True)


def validate_project(value):
    if not isinstance(value, dict) or value.get("schema") != PROJECT_SCHEMA:
        raise ValueError("不支持的 Studio 工程版本")
    identity(value.get("id"))
    if not isinstance(value.get("name"), str) or not 1 <= len(value["name"]) <= 120:
        raise ValueError("工程名称必须为 1～120 个字符")
    if type(value.get("revision")) is not int or value["revision"] < 0:
        raise ValueError("无效的工程修订号")
    actors = value.get("actors")
    if not isinstance(actors, list) or not 1 <= len(actors) <= 32:
        raise ValueError("工程需要 1～32 个场景对象")
    seen = set()
    for actor in actors:
        key = identity(actor.get("id"))
        if key in seen:
            raise ValueError("场景对象 ID 重复")
        seen.add(key)
        for channel in ("position", "rotation", "scale"):
            vector = actor.get(channel)
            if not isinstance(vector, list) or len(vector) != 3 or any(type(v) not in (int, float) or not -10000 <= v <= 10000 for v in vector):
                raise ValueError("无效的场景变换")
        if any(v <= 0 for v in actor["scale"]):
            raise ValueError("场景缩放必须大于零")
        if actor.get("clipId") is not None:
            identity(actor["clipId"])
        model = actor.get("model")
        if model:
            identity(model.get("main"))
            for asset in model.get("files", []):
                identity(asset.get("id"))
        if not isinstance(actor.get("prompt"), str) or len(actor["prompt"]) > 2000:
            raise ValueError("提示词长度超过限制")
        if type(actor.get("duration")) not in (int, float) or not .05 <= actor["duration"] <= 60:
            raise ValueError("动作时长需要在 0.05～60 秒之间")
        validate_edit(actor.get("edit"), actor["duration"])
        rig=actor.get("rig")
        if rig:
            if rig.get("schema")!="kimodo-studio-rig/1" or not isinstance(rig.get("mapping"),dict):
                raise ValueError("骨架适配格式无效")
            mapping=rig["mapping"]
            if set(mapping)-set(skeleton()["names"]) or any(not isinstance(v,str) or not 1<=len(v)<=1024 for v in mapping.values()) or len(set(mapping.values()))!=len(mapping):
                raise ValueError("骨架映射包含未知关节或重复目标")
            if type(rig.get("yaw")) not in (int,float) or not -360000<=rig["yaw"]<=360000 or type(rig.get("rootScale")) not in (int,float) or not .01<=rig["rootScale"]<=100:
                raise ValueError("骨架校准参数无效")
    return copy.deepcopy(value)


class StudioStore:
    def __init__(self, directory):
        self.directory = Path(directory).resolve()
        self.lock = threading.RLock()
        for name in ("projects", "motions", "assets", "bindings"):
            (self.directory / name).mkdir(parents=True, exist_ok=True)

    def path(self, category, key, suffix=".json"):
        return self.directory / category / (identity(key) + suffix)

    def list(self, category):
        values = []
        for file in sorted((self.directory / category).glob("*.json"), key=lambda p: p.stat().st_mtime, reverse=True):
            try:
                values.append(json.loads(file.read_text(encoding="utf-8")))
            except (OSError, ValueError):
                continue
        return values

    def read(self, category, key):
        return json.loads(self.path(category, key).read_text(encoding="utf-8"))

    def save_project(self, value, expected):
        project = validate_project(value)
        with self.lock:
            file = self.path("projects", project["id"])
            old = json.loads(file.read_text(encoding="utf-8")) if file.exists() else None
            version = old.get("storageVersion", 0) if old else 0
            if type(expected) is not int or expected != version:
                raise RuntimeError("工程已在其他窗口更新，请重新打开后再保存")
            for actor in project["actors"]:
                if actor.get("clipId"):
                    self.read("motions", actor["clipId"])
                if actor.get("model"):
                    for asset in actor["model"]["files"]:
                        self.read("assets", asset["id"])
            project["storageVersion"] = version + 1
            atomic_json(file, project)
        return project

    def add_motion(self, path, name, *, key=None, **metadata):
        motion, fps = load_motion(path)
        key = key or uuid4().hex
        with self.lock:
            target = self.path("motions", key, ".npz")
            if not target.exists():
                temporary = target.with_suffix(".tmp")
                shutil.copyfile(path, temporary)
                os.replace(temporary, target)
            record = dict(id=key, name=name[:120], frames=len(motion["posed_joints"]), fps=fps,
                          duration=(len(motion["posed_joints"]) - 1) / fps, **metadata)
            atomic_json(self.path("motions", key), record)
        return record


class StudioJobs(Jobs):
    def validate(self, data):
        def studio_duration(value):
            if type(value) not in (int, float) or not .05 <= value <= 60:
                raise ValueError("Studio 动作时长需要在 0.05～60 秒之间")
        request = validate_request(data, duration_validator=studio_duration)
        if data.get("studio_edit"):
            request["studio_edit"] = copy.deepcopy(data["studio_edit"])
            prepare(request["studio_edit"]["edit"], request["duration"], request["studio_edit"].get("source_path"))
        return request

    def worker_arguments(self, folder, request):
        if not request.get("studio_edit"):
            return []
        path = folder / "studio-edit.json"
        atomic_json(path, request["studio_edit"])
        return ["--studio-edit", str(path)]


class Studio:
    def __init__(self, directory, models_dir, kimodo_root, device="auto"):
        self.store = StudioStore(directory)
        self.kimodo_root = Path(kimodo_root)
        configure_cache(models_dir)
        self.assets = inspect_assets(models_dir)
        self.jobs = StudioJobs(self.store.directory / "jobs", "kimodo-soma-rp-v1", device, kimodo_root,
                         postprocess=False, models_directory=models_dir, retarget_mode="rotations")
        self.jobs.assets = self.assets
        from editor_exchange import exchange_peers
        export_peers, import_peers = exchange_peers(self.store.directory, studio=True)
        self.exports = ExportStore(self.store.directory / "bbs-exports", export_peers)
        self.imports = ImportStore(self.store.directory / "bbs-imports", import_peers)
        self.control_port = None
        self.control_error = None
        self.legacy = LegacyEditor(kimodo_root, models_dir, self.store.directory)
        self.collect_lock = threading.Lock()
        # A browser need not stay open for completed results to survive a restart.
        for file in (self.store.directory / "bindings").glob("*.json"):
            try:
                binding = self.store.read("bindings", file.stem)
                manifest_file = self.jobs.directory / file.stem / "candidate_manifest.json"
                if binding.get("result") or not manifest_file.is_file():
                    continue
                manifest = json.loads(manifest_file.read_text(encoding="utf-8"))
                request = json.loads((manifest_file.parent / "request.json").read_text(encoding="utf-8"))
                entries = manifest["candidates"]
                status = "cancelled" if any(c["status"] == "cancelled" for c in entries) else "complete" if any(c["status"] == "complete" for c in entries) else "failed"
                self.jobs.jobs[file.stem] = dict(id=file.stem, status=status, phase=status, request=request, candidates=entries)
                self.job(file.stem)
                self.jobs.jobs.pop(file.stem, None)
            except (OSError, ValueError, KeyError) as error:
                print(f"Studio result recovery: {file.stem}: {error}", flush=True)

    def health(self):
        return dict(service="kimodo-studio", version=VERSION, protocol=1,
                    weights_ready=self.assets["weights_ready"], weights_error=self.assets["weights_error"],
                    generation_options=capabilities(importlib.util.find_spec("motion_correction") is not None),
                    control_port=self.control_port, control_error=self.control_error,
                    storage_directory=str(self.store.directory))

    def submit(self, data):
        binding = data.get("binding", {})
        for field in ("projectId", "actorId"):
            identity(binding.get(field))
        if type(binding.get("revision")) is not int or binding["revision"] < 0:
            raise ValueError("生成请求缺少工程版本")
        request = dict(data.get("request", {}))
        request.pop("studio_edit", None)
        if not 0.05 <= request.get("duration", 0) <= 60:
            raise ValueError("当前编辑器支持 0.05～60 秒动作")
        request["request_id"] = identity(data.get("id"))
        source_id = data.get("sourceClipId")
        if source_id:
            self.store.read("motions", identity(source_id))
        edit = validate_edit(data.get("edit") or dict(schema="kimodo-studio-edit/1"), request["duration"])
        if edit:
            request["studio_edit"] = dict(edit=edit, source_path=str(self.store.path("motions", source_id, ".npz")) if source_id else None)
        binding_path = self.store.path("bindings", request["request_id"])
        with self.store.lock:
            if binding_path.exists() and self.store.read("bindings", request["request_id"])["binding"] != binding:
                raise RuntimeError("任务 ID 已属于其他工程版本")
            job = self.jobs.submit(request)
            if not binding_path.exists():
                atomic_json(binding_path, dict(binding=binding, name=data.get("name", "生成动作"), sourceClipId=source_id))
        return self.job(job["id"])

    def job(self, key):
        identity(key)
        binding = self.store.read("bindings", key)
        job = self.jobs.get(key)
        if job is None:
            cached = binding.get("result")
            if cached:
                return cached
            return dict(id=key, status="interrupted", phase="interrupted", binding=binding["binding"],
                        error="服务重启前任务未完成；工程和已保存动作仍保留", candidates=[])
        result = {k: job[k] for k in ("id", "status", "phase", "progress", "progress_detail", "error") if k in job}
        result["binding"] = binding["binding"]
        result["candidates"] = []
        if job["status"] in ("complete", "cancelled", "failed"):
            with self.collect_lock:
                binding = self.store.read("bindings", key)
                if binding.get("result"):
                    return binding["result"]
                entries = job.get("candidates", [])
                if not entries and job.get("motion_path"):
                    entries = [dict(status="complete", index=0, npz_path=str(Path(job["motion_path"]).with_name("motion.npz")))]
                for candidate in entries:
                    if candidate["status"] != "complete":
                        result["candidates"].append({k: candidate[k] for k in ("index", "status", "error") if k in candidate})
                        continue
                    inherited = {}
                    if binding.get("sourceClipId"):
                        source_record = self.store.read("motions", binding["sourceClipId"])
                        if source_record.get("bbsImport"):
                            inherited["bbsImport"] = source_record["bbsImport"]
                    record = self.store.add_motion(candidate["npz_path"], f'{binding["name"]} · {candidate["index"]+1}',
                                                   jobId=key, candidateIndex=candidate["index"],
                                                   binding=binding["binding"], request=job["request"], **inherited)
                    result["candidates"].append(dict(index=candidate["index"], status="complete", motion=record))
                binding["result"] = result
                atomic_json(self.store.path("bindings", key), binding)
        return result

    def import_bbs(self, key, constraint_mode="mapped"):
        summary, payload = self.imports.get(key)
        motion, offset, report = reconstruct_import(payload)
        import numpy as np
        temporary = self.store.directory / (uuid4().hex + ".npz")
        try:
            np.savez_compressed(temporary, **motion, mocap_frame_rate=30.)
            source = dict(id=summary["id"], start_tick=summary["start_tick"], source_root_offset_pixels=offset.tolist())
            source["keyframe_indices"] = payload.get("keyframe_indices")
            source["constraint_mode"] = constraint_mode
            if payload.get("source"):
                source["source_identity"] = payload["source"]
                source["endpoint_frames"] = [payload["frames"][0], payload["frames"][-1]]
            initial_edit = import_constraints(motion, 30., payload.get("keyframe_indices"), constraint_mode)
            return self.store.add_motion(temporary, "BBS 回传动作", bbsImport=source, fit=report, initialEdit=initial_edit)
        finally:
            temporary.unlink(missing_ok=True)

    def initial_edit(self, key):
        record = self.store.read("motions", key)
        if record.get("initialEdit") is not None:
            return validate_edit(record["initialEdit"], record["duration"])
        source = record.get("bbsImport")
        if not source or record.get("jobId"):
            return None
        indices = source.get("keyframe_indices")
        if indices is None and source.get("id"):
            try:
                _, payload = self.imports.get(source["id"])
                indices = payload.get("keyframe_indices")
            except FileNotFoundError:
                pass
        motion, fps = load_motion(self.store.path("motions", key, ".npz"))
        return import_constraints(motion, fps, indices, source.get("constraint_mode", "mapped"))

    def bake(self, key, edit, apply=True):
        record = self.store.read("motions", key)
        motion, fps = load_motion(self.store.path("motions", key, ".npz"))
        edit = validate_edit(edit, record["duration"])
        if edit is not None and apply:
            motion = apply_pose_keys(motion, edit, record["duration"])
        return record, motion, fps, edit

    def convert_format(self, mode, source, target, standard=False):
        command=[sys.executable,"-B",str(Path(__file__).with_name("studio_formats.py")),mode,"--input",str(source),"--output",str(target)]
        if standard:command.append("--standard-tpose")
        result=subprocess.run(command,cwd=ROOT,capture_output=True,text=True,encoding="utf-8",errors="replace",timeout=120,
                              creationflags=getattr(subprocess,"CREATE_NO_WINDOW",0))
        if result.returncode:
            raise ValueError("格式转换失败："+(result.stderr or result.stdout)[-1800:])


def make_handler(studio, frontend):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def reply(self, code, value, content_type="application/json; charset=utf-8"):
            body = value if isinstance(value, bytes) else json.dumps(value, ensure_ascii=False, allow_nan=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.end_headers()
            try:
                self.wfile.write(body)
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
                pass

        def body(self, limit=4 * 1024 * 1024):
            self.connection.settimeout(30)
            length = int(self.headers.get("Content-Length", 0))
            if not 0 < length <= limit:
                raise ValueError("文件或请求大小超出限制")
            body = self.rfile.read(length)
            if len(body) != length:
                raise ValueError("接收到的文件不完整")
            return body

        def do_GET(self):
            try:
                self.get()
            except FileNotFoundError:
                self.reply(404, dict(error="文件或动作不存在"))
            except (ValueError, KeyError, TypeError) as error:
                self.reply(400, dict(error=str(error)))
            except Exception as error:
                self.reply(500, dict(error=f"{type(error).__name__}: {error}"))

        def get(self):
            path = unquote(urlparse(self.path).path)
            parts = path.strip("/").split("/")
            if path == "/api/health":
                return self.reply(200, studio.health())
            if path == "/api/legacy":
                return self.reply(200, studio.legacy.status())
            if path == "/api/reference":
                return self.reply(200, rest_packet(), "application/octet-stream")
            if path == "/api/skin":
                return self.reply(200, skin_data(str(studio.kimodo_root)))
            if path == "/api/projects":
                return self.reply(200, [dict(id=p["id"], name=p["name"], revision=p["revision"]) for p in studio.store.list("projects")])
            if path == "/api/motions":
                # Listing the library must not transfer every full-body pose array.
                return self.reply(200, [dict(
                    **{k: r[k] for k in ("id", "name", "frames", "fps", "duration", "jobId", "candidateIndex") if k in r},
                    hasInitialEdit=bool(r.get("initialEdit") or (r.get("bbsImport") and not r.get("jobId"))),
                    prompt=r.get("request", {}).get("prompt", ""),
                    segments=r.get("request", {}).get("segments"))
                    for r in studio.store.list("motions")])
            if path == "/api/bbs/imports":
                return self.reply(200, studio.imports.list())
            if len(parts) == 3 and parts[:2] == ["api", "projects"]:
                return self.reply(200, studio.store.read("projects", parts[2]))
            if len(parts) == 3 and parts[:2] == ["api", "jobs"]:
                return self.reply(200, studio.job(parts[2]))
            if len(parts) == 4 and parts[:2] == ["api", "jobs"] and parts[3] == "log":
                return self.reply(200, studio.jobs.log(identity(parts[2])) or dict(log=""))
            if len(parts) == 3 and parts[:2] == ["api", "motions"]:
                record = studio.store.read("motions", parts[2])
                motion, fps = load_motion(studio.store.path("motions", parts[2], ".npz"))
                return self.reply(200, motion_packet(motion, fps, id=record["id"], name=record["name"]), "application/octet-stream")
            if len(parts) == 4 and parts[:2] == ["api", "motions"] and parts[3] == "npz":
                return self.reply(200, studio.store.path("motions", parts[2], ".npz").read_bytes(), "application/octet-stream")
            if len(parts) == 4 and parts[:2] == ["api", "motions"] and parts[3] == "initial-edit":
                return self.reply(200, studio.initial_edit(identity(parts[2])))
            if len(parts) == 3 and parts[:2] == ["api", "assets"]:
                record = studio.store.read("assets", parts[2])
                mime = mimetypes.guess_type(record["name"])[0] or "application/octet-stream"
                return self.reply(200, studio.store.path("assets", parts[2], ".bin").read_bytes(), mime)
            if path.startswith("/api/"):
                return self.reply(404, dict(error="接口不存在"))
            file = (frontend / (path.lstrip("/") or "index.html")).resolve()
            if not file.is_relative_to(frontend.resolve()) or not file.is_file():
                return self.reply(404, b"Build the Studio frontend first: npm run build", "text/plain")
            mime = "application/javascript" if file.suffix == ".js" else mimetypes.guess_type(file.name)[0] or "application/octet-stream"
            return self.reply(200, file.read_bytes(), mime)

        def do_POST(self):
            try:
                # Same-origin browser writes use this service, never relax the old Bridge API.
                origin = self.headers.get("Origin")
                if origin and origin not in {f"http://127.0.0.1:{self.server.server_port}", f"http://localhost:{self.server.server_port}", "http://127.0.0.1:5173"}:
                    return self.reply(403, dict(error="请从本地 Studio 页面操作"))
                self.post()
            except FileNotFoundError:
                self.reply(404, dict(error="文件或动作不存在"))
            except ReadinessError as error:
                self.reply(503, dict(error=str(error)))
            except RuntimeError as error:
                self.reply(409, dict(error=str(error)))
            except (ValueError, KeyError, TypeError, TimeoutError) as error:
                self.reply(400, dict(error=str(error)))
            except Exception as error:
                self.reply(500, dict(error=f"{type(error).__name__}: {error}"))

        def post(self):
            url = urlparse(self.path)
            parts = url.path.strip("/").split("/")
            if url.path == "/api/assets":
                name = Path(parse_qs(url.query).get("name", ["model.glb"])[0]).name
                if Path(name).suffix.lower() not in {".glb", ".gltf", ".bin", ".fbx", ".bobj", ".json", ".png", ".jpg", ".jpeg", ".webp"}:
                    raise ValueError("当前支持 GLB、glTF、FBX、BOBJ、Cubic JSON 及其贴图文件")
                body = self.body(100 * 1024 * 1024)
                key = uuid4().hex
                record = dict(id=key, name=name, size=len(body))
                studio.store.path("assets", key, ".bin").write_bytes(body)
                atomic_json(studio.store.path("assets", key), record)
                return self.reply(201, record)
            if url.path == "/api/motions/import":
                body = self.body(64 * 1024 * 1024)
                query=parse_qs(url.query)
                name=query.get("name",["导入动作.npz"])[0]
                suffix=".bvh" if name.lower().endswith(".bvh") else ".npz"
                temporary = studio.store.directory / (uuid4().hex + suffix)
                converted=temporary.with_suffix(".converted.npz")
                try:
                    temporary.write_bytes(body)
                    if suffix==".bvh":
                        studio.convert_format("bvh-import",temporary,converted,query.get("standard",["false"])[0]=="true")
                    return self.reply(201, studio.store.add_motion(converted if suffix==".bvh" else temporary, name))
                finally:
                    temporary.unlink(missing_ok=True)
                    converted.unlink(missing_ok=True)
            if url.path == "/api/projects/import":
                body=self.body(256*1024*1024)
                return self.reply(201,import_package(studio.store,body,validate_project,atomic_json))
            data = json.loads(self.body())
            if url.path == "/api/constraints/validate":
                duration = data["duration"]
                if type(duration) not in (int, float) or not .05 <= duration <= 60:
                    raise ValueError("动作时长需要在 0.05～60 秒之间")
                return self.reply(200, validate_edit(data["edit"], duration))
            if url.path == "/api/projects/export":
                return self.reply(200,export_package(studio.store,data["project"],validate_project),"application/zip")
            if url.path == "/api/legacy/start":
                return self.reply(200, studio.legacy.start())
            if url.path == "/api/motions/bake":
                record, motion, fps, edit = studio.bake(identity(data["clipId"]), data.get("edit"), data.get("applyEdits",True))
                import numpy as np
                temporary = studio.store.directory / (uuid4().hex + ".npz")
                try:
                    np.savez_compressed(temporary, **motion, mocap_frame_rate=fps)
                    inherited = {"bbsImport": record["bbsImport"]} if record.get("bbsImport") else {}
                    return self.reply(201, studio.store.add_motion(temporary, record["name"] + " · 姿势编辑", **inherited))
                finally:
                    temporary.unlink(missing_ok=True)
            if url.path == "/api/motions/bvh":
                record,motion,fps,edit=studio.bake(identity(data["clipId"]),data.get("edit"),data.get("applyEdits",True))
                import numpy as np
                temporary=studio.store.directory/(uuid4().hex+".npz")
                target=temporary.with_suffix(".bvh")
                try:
                    np.savez_compressed(temporary,**motion,mocap_frame_rate=fps)
                    studio.convert_format("bvh-export",temporary,target,bool(data.get("standard")))
                    return self.reply(200,target.read_bytes(),"text/plain; charset=utf-8")
                finally:
                    temporary.unlink(missing_ok=True);target.unlink(missing_ok=True)
            if url.path == "/api/projects":
                return self.reply(200, studio.store.save_project(data["project"], data.get("expectedVersion", 0)))
            if url.path == "/api/jobs":
                return self.reply(202, studio.submit(data))
            if len(parts) == 4 and parts[:2] == ["api", "jobs"] and parts[3] == "cancel":
                studio.jobs.cancel(identity(parts[2]))
                return self.reply(200, studio.job(parts[2]))
            if url.path == "/api/bbs/import":
                return self.reply(201, studio.import_bbs(identity(data["id"]), data.get("constraintMode", "mapped")))
            if url.path == "/api/bbs/export":
                key = identity(data["clipId"])
                record, motion, fps, edit = studio.bake(key, data.get("edit"), data.get("applyEdits",True))
                metadata = dict(studio_version=VERSION, prompts=[record.get("request", {}).get("prompt", "")],
                                studio_clip=key, full_body_keyframes=[round(p["time"] * fps) for p in edit["poses"]] if edit else [])
                if record.get("bbsImport"):
                    imported=copy.deepcopy(record["bbsImport"])
                    if imported.get("source_identity"):
                        import numpy as np
                        source=imported["source_identity"]
                        duration=(source["end_tick"]-source["start_tick"])/20
                        if abs(record["duration"]-duration)>1e-4:
                            raise ValueError("动作时长已改变，请重新从 BBS 回传绑定区间")
                        if not imported.get("endpoint_frames"):
                            raise ValueError("此旧版回传缺少首末姿势，请从 BBS 重新回传一次")
                        count=int(duration*30+.5)+1
                        motion=resample(motion,fps,np.linspace(0,duration,count))
                        fps=(count-1)/duration
                        binding=data.get("binding",{})
                        project_id=identity(binding.get("projectId"))
                        revision=binding.get("revision")
                        if type(revision) is not int or revision<0:
                            raise ValueError("写回缺少工程修订号")
                        imported.update(source=source,project_range=[0,count-1],project_id=project_id,edit_revision=max(1,revision),project_root_offset_meters=[0,0,0])
                        metadata["full_body_keyframes"]=[round(p["time"]*fps) for p in edit["poses"]] if edit else []
                    metadata["bbs_import"] = imported
                return self.reply(201, studio.exports.publish(motion, fps=fps, metadata=metadata))
            return self.reply(404, dict(error="接口不存在"))
    return Handler


def studio_control_server(studio, port, editor_port):
    listener = control_server(studio.exports, port, editor_port, studio.imports)
    legacy = listener.RequestHandlerClass

    class StudioControlHandler(legacy):
        def do_GET(self):
            if self.path == "/health":
                self.respond(200, dict(service="bbs-kimodo-native-editor", protocol=1, release=VERSION,
                                       rig="star-3.6-welded-thick", editor_port=editor_port,
                                       capabilities=["editor_export", "editor_import", "edit_range"], editor="kimodo-studio"))
            else:
                super().do_GET()
    listener.RequestHandlerClass = StudioControlHandler
    return listener


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=18090)
    parser.add_argument("--bbs-port", type=int, default=8768, help="0 disables the separate BBS compatibility listener")
    parser.add_argument("--data-dir", type=Path, default=ROOT / "runtime/studio")
    parser.add_argument("--models-dir", type=Path, default=DEFAULT_DIRECTORY)
    parser.add_argument("--kimodo-root", type=Path, default=ROOT / "kimodo-main")
    parser.add_argument("--device", choices=["auto", "cpu"], default="auto")
    parser.add_argument("--open", action="store_true")
    args = parser.parse_args()
    frontend = ROOT / "studio/dist"
    if not (frontend / "index.html").is_file():
        raise SystemExit("请先在 studio 目录运行 npm install 和 npm run build。")
    studio = Studio(args.data_dir, args.models_dir, args.kimodo_root, args.device)
    server = ThreadingHTTPServer(("127.0.0.1", args.port), make_handler(studio, frontend))
    control = None
    try:
        if args.bbs_port:
            try:
                control = studio_control_server(studio, args.bbs_port, args.port)
                threading.Thread(target=control.serve_forever, daemon=True).start()
                studio.control_port = args.bbs_port
            except OSError as error:
                studio.control_error = f"BBS 控制端口 {args.bbs_port} 不可用：{error}"
        print(f"Kimodo Studio {VERSION}: http://127.0.0.1:{args.port}", flush=True)
        if args.open:
            webbrowser.open(f"http://127.0.0.1:{args.port}")
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
        if control:
            control.shutdown()
            control.server_close()
        studio.jobs.close()


if __name__ == "__main__":
    main()

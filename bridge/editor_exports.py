"""Immutable native-editor exports and a read-only local discovery API."""
from __future__ import annotations

import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import threading
import uuid
import copy
from urllib.parse import urlparse, parse_qs

import numpy as np
from star_bridge import convert_npz, write_json


def _apply_root_offset(path: Path, offset):
    """Restore the BBS Star root offset captured before model-space normalization."""
    if offset is None:
        return
    if not isinstance(offset, (list, tuple)) or len(offset) != 3:
        raise ValueError("Invalid source root offset")
    values = [float(value) for value in offset]
    if not all(np.isfinite(values)) or max(abs(value) for value in values) > 4096:
        raise ValueError("Invalid source root offset")
    data = json.loads(path.read_text(encoding="utf-8"))
    frames = data.get("frames")
    if not isinstance(frames, list):
        raise ValueError("Converted Star motion has no frames")
    for frame in frames:
        root = frame.get("bones", {}).get("Move_X")
        if not isinstance(root, dict) or not isinstance(root.get("t"), list) or len(root["t"]) != 3:
            raise ValueError("Converted Star motion has no root translation")
        root["t"] = [float(a) + b for a, b in zip(root["t"], values)]
    path.write_text(json.dumps(data, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")


class ExportStore:
    def __init__(self, directory, search_directories=()):
        self.directory = Path(directory).resolve()
        self.directory.mkdir(parents=True, exist_ok=True)
        self.directories = [self.directory, *map(Path, search_directories)]
        self._lock = threading.RLock()
        self._cache = {}

    def _records(self):
        from editor_exchange import published_files
        files = published_files(self.directories, "export.json")
        result = []
        for stamp, filename, size in files:
            key = (filename, stamp, size)
            try:
                if key not in self._cache:
                    value = json.loads(Path(filename).read_text(encoding="utf-8"))
                    if not isinstance(value, dict) or value.get("schema") != "bbs-kimodo-editor-export/1":
                        continue
                    if value.get("id") != Path(filename).parent.name:
                        continue
                    if not all(Path(value[k]).is_file() for k in ("motion_path", "npz_path")):
                        continue
                    self._cache[key] = value
                result.append(self._cache[key])
            except (ValueError, OSError, KeyError, TypeError):
                continue
        live = {(f, t, n) for t, f, n in files}
        self._cache = {k: v for k, v in self._cache.items() if k in live}
        return result

    def matching(self, *, import_id=None, film_id=None, actor_id=None):
        with self._lock:
            for value in self._records():
                binding=value.get("generation",{}).get("bbs_import") or {}
                source=binding.get("source") or {}
                if import_id is not None and binding.get("id")!=import_id: continue
                if film_id is not None and source.get("film_id")!=film_id: continue
                if actor_id is not None and source.get("actor_id")!=actor_id: continue
                return copy.deepcopy(value)
        return None

    def publish(self, motion, *, fps, metadata):
        metadata=copy.deepcopy(metadata)
        imported=metadata.get("bbs_import")
        ranged=isinstance(imported,dict) and "source" in imported
        if ranged:
            from edit_range import crop_export
            motion=crop_export(motion,imported)
        positions = np.asarray(motion["posed_joints"])
        rotations = np.asarray(motion["global_rot_mats"])
        frames = len(positions)
        if positions.shape != (frames, 77, 3) or rotations.shape != (frames, 77, 3, 3) or not 2 <= frames <= 1800:
            raise ValueError("A single finite SOMA77 candidate is required")
        if not np.isfinite(fps) or fps <= 0:
            raise ValueError("Invalid native motion frame rate")
        for value in motion.values():
            array = np.asarray(value)
            if array.dtype.hasobject or not np.isfinite(array).all():
                raise ValueError("Invalid native motion data")
        identity = uuid.uuid4().hex
        folder = self.directory / identity
        folder.mkdir()
        npz = folder / "motion.npz"
        clip = folder / "star_motion.json"
        np.savez_compressed(npz, **motion, mocap_frame_rate=float(fps))
        convert_npz(npz, clip, retarget_mode="rotations")
        imported = metadata.get("bbs_import") if isinstance(metadata, dict) else None
        root_offset = imported.get("source_root_offset_pixels") if isinstance(imported, dict) else None
        _apply_root_offset(clip, root_offset)
        if ranged:
            source=imported["source"]
            data=json.loads(clip.read_text(encoding="utf-8"))
            duration=source["end_tick"]-source["start_tick"]
            for i,frame in enumerate(data["frames"]): frame["tick"]=duration*i/(frames-1)
            # Restore exact Star endpoints to avoid the SOMA round-trip seam error.
            for index,original in ((0,imported["endpoint_frames"][0]),(-1,imported["endpoint_frames"][1])):
                data["frames"][index]["bones"]=copy.deepcopy(original["bones"])
            data["edit_range"]={"schema":"bbs-kimodo-edit-range/1","import_id":imported["id"],
                "source":source,"project_id":imported["project_id"],"edit_revision":imported["edit_revision"],
                "project_range":imported["project_range"],"context_range":[source["start_tick"],source["end_tick"]],
                "target_range":[source["start_tick"],source["end_tick"]],"duration_policy":"fixed",
                "endpoint_policy":"preserve-star",
                "reference_context_project_range":metadata.get("range_plan",{}).get("context_range") if metadata.get("range_plan") else imported["project_range"],
                "transition_project_ranges":metadata.get("range_plan",{}).get("transition_ranges",[]) if metadata.get("range_plan") else []}
            write_json(clip,data)
        # Authored full-body times label keys; generated poses remain unchanged.
        indices = metadata.get("full_body_keyframes", [])
        if not isinstance(indices, list) or len(indices) > 1800 or any(type(i) is not int or not 0 <= i < 1800 for i in indices):
            raise ValueError("Invalid full-body keyframe indices")
        begin = imported["project_range"][0] if ranged else 0
        data = json.loads(clip.read_text(encoding="utf-8"))
        data["full_body_key_ticks"] = sorted({data["frames"][i-begin]["tick"] for i in indices if begin <= i < begin+frames})
        write_json(clip, data)
        start_tick = imported.get("start_tick") if isinstance(imported, dict) else None
        if start_tick is not None:
            if type(start_tick) not in (int, float) or not np.isfinite(start_tick) or not 0 <= start_tick <= 1000000:
                raise ValueError("Invalid source start tick")
        result = {"schema": "bbs-kimodo-editor-export/1", "id": identity, "release": "0.5.8",
                  "motion_path": str(clip), "npz_path": str(npz), "frames": frames, "fps": float(fps),
                  "npz_sha256": hashlib.sha256(npz.read_bytes()).hexdigest(),
                  "motion_sha256": hashlib.sha256(clip.read_bytes()).hexdigest(), "generation": metadata}
        if start_tick is not None:
            result["start_tick"] = float(start_tick)
            result["source_root_offset_pixels"] = [float(value) for value in root_offset]
        write_json(folder / "export.tmp", result)
        (folder / "export.tmp").replace(folder / "export.json")
        # Publish only after conversion and all files have completed successfully.
        return copy.deepcopy(result)

    def latest(self):
        with self._lock:
            records = self._records()
            return copy.deepcopy(records[0]) if records else None


def public_export(value):
    """The game needs paths/hashes, not megabytes of per-joint diagnostics.

    Full generation metadata stays in export.json and .npz on disk. The BBS
    HTTP client intentionally rejects responses larger than 64 KB.
    """
    if value is None:
        return None
    return {k: copy.deepcopy(v) for k, v in value.items() if k != "generation"}


def control_server(store, port, editor_port, imports=None):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def respond(self, code, value):
            body = json.dumps(value, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            try:
                self.wfile.write(body)
            except (BrokenPipeError, ConnectionAbortedError, ConnectionResetError):
                # A local client may close after receiving headers; no response retry is needed.
                return

        def do_GET(self):
            query=parse_qs(urlparse(self.path).query)
            path=urlparse(self.path).path
            if path=="/exports":
                if not (query.get("import_id") or query.get("film_id") and query.get("actor_id")):
                    self.respond(400,{"error":"Specify import_id or film_id and actor_id"})
                    return
                value=public_export(store.matching(**{k:query[k][0] for k in ("import_id","film_id","actor_id") if k in query}))
                self.respond(200 if value else 404,value or {"error":"此来源尚无已发送结果，请在网页选择对应回传并生成"})
                return
            if path=="/imports" and imports is not None:
                self.respond(200,{"imports":imports.list()})
                return
            if self.path == "/health":
                self.respond(200, {"service": "bbs-kimodo-native-editor", "protocol": 1,
                                   "release": "0.5.8", "rig": "star-3.6-welded-thick",
                                   "editor_port": editor_port,
                                   "capabilities": ["native_timeline", "native_constraints", "native_postprocess", "editor_export", "edit_range"] + (["editor_import"] if imports is not None else [])})
            elif self.path == "/latest":
                value = public_export(store.latest())
                self.respond(200 if value else 404, value or {"error": "Generate, select a candidate, then send to BBS in the editor"})
            else:
                self.respond(404, {"error": "Not found"})

        def do_POST(self):
            if self.path != "/imports" or imports is None:
                self.respond(405, {"error": "不支持此写入接口"})
                return
            # Only the game client sends JSON: reject browser cross-origin requests.
            if self.headers.get("Origin") or self.headers.get("Transfer-Encoding"):
                self.respond(403, {"error": "仅接受本机游戏客户端回传"})
                return
            from editor_imports import MAX_BODY
            try:
                self.connection.settimeout(5)
                length = int(self.headers.get("Content-Length", "0"))
                if not 0 < length <= MAX_BODY:
                    self.respond(413, {"error": "回传大小必须为 1～1048576 字节"})
                    return
                payload = self.rfile.read(length)
                if len(payload) != length:
                    raise ValueError("回传正文不完整")
                value = imports.publish(json.loads(payload))
                self.respond(201, value)
            except (ValueError, UnicodeError, TimeoutError, TypeError, KeyError, OverflowError) as error:
                self.respond(400, {"error": str(error)})
            except OSError as error:
                self.respond(500, {"error": "保存回传失败，请检查磁盘空间和目录权限：" + str(error)})

    return ThreadingHTTPServer(("127.0.0.1", port), Handler)

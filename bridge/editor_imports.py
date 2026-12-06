"""Frozen BBS model-space ranges; validation/storage never loads GPU models."""
from __future__ import annotations
import copy
import hashlib
import json
import math
from pathlib import Path
import re
import threading
import uuid

from continuation import validate_continuation, reconstruct_frames

SCHEMA = "bbs-kimodo-editor-import/1"
MAX_BODY = 1024 * 1024


def validate_import(data):
    required = {"schema", "rig", "snapshot_sha256", "start_tick", "fps", "frames"}
    if not isinstance(data, dict) or not required <= set(data) or set(data) - required - {"keyframe_indices", "source"}:
        raise ValueError("回传字段不完整或包含未知字段")
    if data["schema"] != SCHEMA or data["rig"] != "star-3.6-welded-thick":
        raise ValueError("不支持的回传协议或骨架")
    start = data["start_tick"]
    if type(start) not in (float, int) or not math.isfinite(start) or not 0 <= start <= 1000000:
        raise ValueError("无效的影片起始刻度")
    if type(data["fps"]) not in (float, int) or data["fps"] != 30:
        raise ValueError("回传采样率必须是 30 FPS")
    frames = data["frames"]
    if not isinstance(frames, list) or not 15 <= len(frames) <= 301:
        raise ValueError("回传区间需要 15～301 帧（最长 10 秒，包含结束端点）")
    if "source" in data:
        from edit_range import validate_source
        validate_source(data["source"], len(frames), start)
        if data["source"]["range_sha256"] != data["snapshot_sha256"]:
            raise ValueError("来源与回传校验和不符")
    elif start + (len(frames)-1)*20/30 > 1000000:
        raise ValueError("回传结束刻度超出影片范围")
    if "keyframe_indices" in data:
        indices = data["keyframe_indices"]
        if (not isinstance(indices, list) or len(indices) > len(frames)
            or any(type(i) is not int or not 0 <= i < len(frames) for i in indices)
            or indices != sorted(set(indices))):
            raise ValueError("映射轨道关键帧索引必须递增、唯一且位于回传区间内")
    # Reuse the strict quaternion/translation validator in independent chunks.
    normalized = []
    for offset in range(0, len(frames), 15):
        group = frames[offset:offset+15]
        padded = group + [group[-1]] * max(0, 5-len(group))
        checked = validate_continuation({"schema": "bbs-kimodo-continuation/1", "rig": data["rig"],
            "snapshot_sha256": data["snapshot_sha256"], "join_tick": 1000, "frames": padded})
        normalized.extend(checked["frames"][:len(group)])
    # Keep exact source endpoints for Star writeback. Reconstruction normalizes
    # quaternions internally; persisting normalization would alter float samples.
    return copy.deepcopy({**data, "start_tick": float(start), "fps": 30,
                          "frames": frames if "source" in data else normalized})


class ImportStore:
    def __init__(self, directory, search_directories=()):
        self.directory = Path(directory).resolve()
        self.directory.mkdir(parents=True, exist_ok=True)
        self.directories = [self.directory, *map(Path, search_directories)]
        self._lock = threading.RLock()
        self._cache = {}

    def _records(self):
        from editor_exchange import published_files
        records = []
        for stamp, filename, size in published_files(self.directories, "request.json"):
            if size > MAX_BODY:
                continue
            key = (filename, stamp, size)
            try:
                if key not in self._cache:
                    payload = Path(filename).read_bytes()
                    data = validate_import(json.loads(payload))
                    self._cache[key] = (self._summary(Path(filename).parent.name, data, payload), data)
                records.append(self._cache[key])
            except (ValueError, OSError, KeyError, TypeError, OverflowError):
                continue
        live = {(f, t, n) for t, f, n in published_files(self.directories, "request.json")}
        self._cache = {k: v for k, v in self._cache.items() if k in live}
        return records

    def get(self, identity):
        if not isinstance(identity, str) or not re.fullmatch(r"[0-9a-f]{32}", identity):
            raise ValueError("无效的回传 ID")
        with self._lock:
            for record in self._records():
                if record[0]["id"] == identity:
                    return copy.deepcopy(record)
        raise ValueError("该回传已不存在或文件损坏，请刷新列表或从 BBS 重新发送")

    def list(self):
        with self._lock:
            unique = {}
            for summary, _ in self._records():
                unique.setdefault(summary["id"], summary)
            return copy.deepcopy(list(unique.values())[:100])

    @staticmethod
    def _summary(identity,data,payload):
        result = {"id":identity,"schema":SCHEMA,"snapshot_sha256":data["snapshot_sha256"],
            "request_sha256":hashlib.sha256(payload).hexdigest(),"frames":len(data["frames"]),
            "fps":30,"start_tick":data["start_tick"]}
        if "source" in data: result["source"]=copy.deepcopy(data["source"])
        return result

    def publish(self, data):
        data = validate_import(data)
        payload = json.dumps(data, ensure_ascii=False, allow_nan=False).encode("utf-8")
        if len(payload) > MAX_BODY:
            raise ValueError("回传超过 1 MB")
        identity = uuid.uuid4().hex
        folder = self.directory / identity
        folder.mkdir()
        (folder / "request.tmp").write_bytes(payload)
        (folder / "request.tmp").replace(folder / "request.json")
        result = self._summary(identity,data,payload)
        return copy.deepcopy(result)

    def latest(self):
        with self._lock:
            records = self._records()
            return copy.deepcopy(records[0]) if records else None


def reconstruct_import(data):
    return reconstruct_frames(validate_import(data))

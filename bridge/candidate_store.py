"""Persistent native-editor candidate history.

The browser session keeps candidate arrays in memory so the preview remains fast.  This
store is the small durable layer used when the editor process or browser session is
restarted.  Each candidate owns one compressed ``npz`` file; the index is updated last so a
partial write cannot make the whole history unreadable.
"""
from __future__ import annotations

import copy
import json
import os
from pathlib import Path
import shutil
import tempfile
import threading
from typing import Any

import numpy as np

from editor_project import validate_motion


SCHEMA = "bbs-kimodo-candidate-store/1"
INDEX_NAME = "index.json"
MAX_ENTRY_BYTES = 512 * 1024 * 1024


def _jsonable(value: Any):
    """Convert metadata scalars without allowing arbitrary object serialization."""
    if isinstance(value, np.generic):
        return value.item()
    if isinstance(value, dict):
        return {str(k): _jsonable(v) for k, v in value.items()}
    if isinstance(value, (list, tuple)):
        return [_jsonable(v) for v in value]
    if isinstance(value, (str, int, float, bool)) or value is None:
        return value
    raise ValueError("候选历史元数据包含不支持的值")


class CandidateStore:
    """A bounded, process-local durable store for generated candidates."""

    def __init__(self, directory, max_entries=4):
        if type(max_entries) is not int or not 1 <= max_entries <= 16:
            raise ValueError("候选历史上限必须是 1～16")
        self.directory = Path(directory).resolve()
        self.directory.mkdir(parents=True, exist_ok=True)
        self.index_path = self.directory / INDEX_NAME
        self.max_entries = max_entries
        self._lock = threading.RLock()
        self._entries = self._read_disk()

    @staticmethod
    def _valid_id(identity):
        return isinstance(identity, str) and len(identity) == 32 and all(
            char in "0123456789abcdef" for char in identity
        )

    def _read_disk(self):
        """Read valid entries and quietly discard interrupted/corrupt ones."""
        try:
            document = json.loads(self.index_path.read_text(encoding="utf-8"))
            if document.get("schema") != SCHEMA or not isinstance(document.get("entries"), list):
                return []
        except (OSError, ValueError, TypeError):
            return []

        result = []
        seen = set()
        for item in document["entries"][: self.max_entries]:
            if not isinstance(item, dict):
                continue
            identity = item.get("id")
            if not self._valid_id(identity) or identity in seen:
                continue
            try:
                entry = self._read_entry(identity)
            except (OSError, ValueError, TypeError, KeyError):
                continue
            seen.add(identity)
            result.append(entry)
        return result

    def _read_entry(self, identity):
        folder = self.directory / identity
        metadata = json.loads((folder / "metadata.json").read_text(encoding="utf-8"))
        if (metadata.get("schema") != SCHEMA or metadata.get("id") != identity
                or type(metadata.get("created")) is not int
                or not isinstance(metadata.get("metadata"), dict)):
            raise ValueError("候选历史元数据无效")
        motion_path = folder / "motion.npz"
        if motion_path.stat().st_size > MAX_ENTRY_BYTES:
            raise ValueError("候选历史数组过大")
        with np.load(motion_path, allow_pickle=False) as arrays:
            raw = {key: arrays[key].copy() for key in arrays.files}
        validate_motion(raw, batched=True)
        return {"id": identity, "created": metadata["created"],
                "raw": raw, "metadata": copy.deepcopy(metadata["metadata"])}

    def list(self):
        with self._lock:
            return copy.deepcopy(self._entries)

    def _write_index(self, entries):
        payload = json.dumps({"schema": SCHEMA, "entries": [
            {"id": entry["id"], "created": int(entry["created"])} for entry in entries
        ]}, ensure_ascii=False, allow_nan=False, indent=2)
        handle, temporary = tempfile.mkstemp(prefix=INDEX_NAME + ".", dir=self.directory)
        try:
            with os.fdopen(handle, "w", encoding="utf-8") as stream:
                stream.write(payload)
                stream.flush()
                os.fsync(stream.fileno())
            os.replace(temporary, self.index_path)
        finally:
            if os.path.exists(temporary):
                os.unlink(temporary)

    def _write_entry(self, entry):
        identity = entry.get("id")
        if not self._valid_id(identity):
            raise ValueError("候选历史标识无效")
        if type(entry.get("created")) is not int or not isinstance(entry.get("metadata"), dict):
            raise ValueError("候选历史元数据无效")
        raw = {key: np.asarray(value).copy() for key, value in entry.get("raw", {}).items()}
        validate_motion(raw, batched=True)
        metadata = {"schema": SCHEMA, "id": identity, "created": entry["created"],
                    "metadata": _jsonable(entry["metadata"])}
        temporary = Path(tempfile.mkdtemp(prefix="candidate-", dir=self.directory))
        try:
            (temporary / "metadata.json").write_text(
                json.dumps(metadata, ensure_ascii=False, allow_nan=False), encoding="utf-8")
            np.savez_compressed(temporary / "motion.npz", **raw)
            if (temporary / "motion.npz").stat().st_size > MAX_ENTRY_BYTES:
                raise ValueError("候选历史数组过大")
            target = self.directory / identity
            if target.exists():
                shutil.rmtree(target)
            os.replace(str(temporary), str(target))
            temporary = None
        finally:
            if temporary is not None and temporary.exists():
                shutil.rmtree(temporary, ignore_errors=True)

    def prepend(self, entry):
        """Persist one newest entry and return the bounded resulting history."""
        with self._lock:
            # Validate and write the new entry before changing the index.  If the write fails,
            # the previous index/history remains usable.
            self._write_entry(entry)
            entries = [copy.deepcopy(entry)] + [
                old for old in self._entries if old.get("id") != entry.get("id")
            ]
            entries = entries[: self.max_entries]
            self._write_index(entries)
            keep = {item["id"] for item in entries}
            for child in self.directory.iterdir():
                if child.is_dir() and self._valid_id(child.name) and child.name not in keep:
                    shutil.rmtree(child, ignore_errors=True)
            self._entries = entries
            return copy.deepcopy(entries)

    def replace(self, entries):
        """Replace the durable history, used when restoring a saved project."""
        if not isinstance(entries, list) or len(entries) > self.max_entries:
            raise ValueError("工程候选历史数量无效")
        with self._lock:
            # Write entries first; only then publish the new index.
            for entry in entries:
                self._write_entry(entry)
            self._write_index(entries)
            keep = {item["id"] for item in entries}
            for child in self.directory.iterdir():
                if child.is_dir() and self._valid_id(child.name) and child.name not in keep:
                    shutil.rmtree(child, ignore_errors=True)
            self._entries = copy.deepcopy(entries)
            return copy.deepcopy(self._entries)

    def clear(self):
        with self._lock:
            self._write_index([])
            for child in self.directory.iterdir():
                if child.is_dir() and self._valid_id(child.name):
                    shutil.rmtree(child, ignore_errors=True)
            self._entries = []


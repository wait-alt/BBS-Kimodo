"""Portable Studio projects. Validate all entries before publishing a new project."""
import hashlib
import io
import json
import re
from uuid import uuid4
import zipfile

from studio_motion import load_motion

LIMIT=256*1024*1024
SCHEMA="kimodo-studio-package/1"
ENTRY=re.compile(r"^(project\.json|(?:motions|assets)/[a-f0-9]{32}\.(?:json|npz|bin))$")


def export_package(store,project,validator):
    project=validator(project)
    files={"project.json":json.dumps(project,ensure_ascii=False,allow_nan=False).encode("utf-8")}
    for actor in project["actors"]:
        if actor.get("clipId"):
            key=actor["clipId"]
            for suffix in (".json",".npz"):
                files[f"motions/{key}{suffix}"]=store.path("motions",key,suffix).read_bytes()
        if actor.get("model"):
            for asset in actor["model"]["files"]:
                for suffix in (".json",".bin"):
                    files[f'assets/{asset["id"]}{suffix}']=store.path("assets",asset["id"],suffix).read_bytes()
    if sum(len(v) for v in files.values())>LIMIT:
        raise ValueError("便携工程超过 256 MB；请减少模型资源后再导出")
    manifest=dict(schema=SCHEMA,files={k:hashlib.sha256(v).hexdigest() for k,v in files.items()})
    output=io.BytesIO()
    with zipfile.ZipFile(output,"w",zipfile.ZIP_DEFLATED) as archive:
        for name,body in files.items(): archive.writestr(name,body)
        archive.writestr("manifest.json",json.dumps(manifest))
    return output.getvalue()


def import_package(store,body,validator,atomic_json):
    with zipfile.ZipFile(io.BytesIO(body)) as archive:
        entries=archive.infolist()
        if len(entries)>4096 or len({f.filename for f in entries})!=len(entries) or sum(f.file_size for f in entries)>LIMIT:
            raise ValueError("便携工程资源数量或大小超限")
        if any(f.filename!="manifest.json" and not ENTRY.fullmatch(f.filename) for f in entries):
            raise ValueError("便携工程包含不支持的文件；原版 .kimodo 工程请在完整旧版打开")
        manifest=json.loads(archive.read("manifest.json"))
        if manifest.get("schema")!=SCHEMA:raise ValueError("不支持的便携工程版本")
        files={f.filename:archive.read(f) for f in entries if f.filename!="manifest.json"}
    if set(files)!=set(manifest["files"]) or any(hashlib.sha256(v).hexdigest()!=manifest["files"][k] for k,v in files.items()):
        raise ValueError("便携工程完整性校验失败")
    project=validator(json.loads(files["project.json"]))
    resources={}
    for actor in project["actors"]:
        if actor.get("clipId"):resources[("motions",actor["clipId"])]=( ".json",".npz")
        for asset in (actor.get("model") or {}).get("files",[]):resources[("assets",asset["id"])]=( ".json",".bin")
    expected={"project.json"}|{f"{category}/{key}{suffix}" for (category,key),suffixes in resources.items() for suffix in suffixes}
    if expected!=set(files):raise ValueError("工程资源引用不完整或包含未引用文件")
    remap={key:uuid4().hex for _,key in resources}
    created=[]
    try:
        for (category,key),suffixes in resources.items():
            record=json.loads(files[f"{category}/{key}.json"])
            if record.get("id")!=key:raise ValueError("资源元数据与标识不一致")
            suffix=suffixes[1];target=store.path(category,remap[key],suffix)
            target.write_bytes(files[f"{category}/{key}{suffix}"]);created.append(target)
            if category=="motions":load_motion(target)
            record["id"]=remap[key]
            atomic_json(store.path(category,remap[key]),record);created.append(store.path(category,remap[key]))
        project["id"]=uuid4().hex;project["storageVersion"]=0;project["revision"]=0
        project["name"]=(project["name"]+" · 导入")[:120]
        for actor in project["actors"]:
            actor["id"]=uuid4().hex
            if actor.get("clipId"):actor["clipId"]=remap[actor["clipId"]]
            if actor.get("appliedEditClipId") in remap:actor["appliedEditClipId"]=remap[actor["appliedEditClipId"]]
            if actor.get("model"):
                actor["model"]["main"]=remap[actor["model"]["main"]]
                for asset in actor["model"]["files"]:asset["id"]=remap[asset["id"]]
        return store.save_project(project,0)
    except Exception:
        for path in created:path.unlink(missing_ok=True)
        raise

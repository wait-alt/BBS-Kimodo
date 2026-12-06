import hashlib
import io
import json
import tempfile
import unittest
from uuid import uuid4
import zipfile
from pathlib import Path

import numpy as np
from studio_package import export_package, import_package
from studio_server import StudioStore, validate_project, atomic_json
from test_studio import project
from test_studio_edit import fixture


class PackageTests(unittest.TestCase):
    def test_portable_project_restores_all_assets_with_new_identities(self):
        with tempfile.TemporaryDirectory() as a,tempfile.TemporaryDirectory() as b:
            first,second=StudioStore(a),StudioStore(b)
            p=project();path=Path(a)/"synthetic.npz";np.savez(path,**fixture(),mocap_frame_rate=30.)
            record=first.add_motion(path,"Portable isolated fixture")
            p["actors"][0].update(clipId=record["id"],appliedEditClipId=record["id"],duration=1.)
            key=uuid4().hex;asset=dict(id=key,name="isolated-model.bbs.json",size=16)
            binary=b'{"groups":{},"texture":[16,16]}'
            first.path("assets",key,".bin").write_bytes(binary);atomic_json(first.path("assets",key),asset)
            p["actors"][0]["model"]=dict(main=key,format="json",files=[asset])
            packed=export_package(first,p,validate_project)
            imported=import_package(second,packed,validate_project,atomic_json)
            actor=imported["actors"][0]
            self.assertNotEqual(imported["id"],p["id"])
            self.assertNotEqual(actor["clipId"],record["id"])
            self.assertEqual(actor["appliedEditClipId"],actor["clipId"])
            self.assertNotEqual(actor["model"]["main"],key)
            self.assertEqual(second.path("assets",actor["model"]["main"],".bin").read_bytes(),binary)
            self.assertEqual(second.path("motions",actor["clipId"],".npz").read_bytes(),first.path("motions",record["id"],".npz").read_bytes())
            # Importing twice creates independent projects and does not overwrite resources.
            other=import_package(second,packed,validate_project,atomic_json)
            self.assertNotEqual(other["id"],imported["id"])
            self.assertEqual(len(second.list("projects")),2)

    def test_corrupt_manifest_and_extra_file_are_rejected_without_publish(self):
        with tempfile.TemporaryDirectory() as directory:
            store=StudioStore(directory);p=project();packed=export_package(store,p,validate_project)
            for name,body in (("project.json",b'{}'),("../outside.json",b'{}')):
                output=io.BytesIO()
                with zipfile.ZipFile(io.BytesIO(packed)) as source,zipfile.ZipFile(output,"w") as target:
                    for item in source.infolist():target.writestr(item.filename,body if item.filename==name else source.read(item))
                    if name.startswith("../"):target.writestr(name,body)
                with self.assertRaises(ValueError):import_package(store,output.getvalue(),validate_project,atomic_json)
            self.assertEqual(store.list("projects"),[])


if __name__=="__main__":unittest.main()

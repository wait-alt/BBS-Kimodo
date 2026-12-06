"""Range isolation, persistent provenance and exact writeback endpoints."""
import copy
import json
from pathlib import Path
import tempfile
import threading
import unittest
from urllib.request import urlopen
from urllib.error import HTTPError
import numpy as np
from edit_range import overlay_state, crop_export, validate_project_bindings, import_key_indices
from editor_imports import ImportStore, validate_import, reconstruct_import
from editor_exports import ExportStore, control_server
from editor_project import save_project, load_project
from test_editor_imports import fixture


def request(ticks=60,actor="actor-A"):
    data=fixture()
    data.update(start_tick=100,source={"film_id":"film-A","actor_id":actor,
        "start_tick":100,"end_tick":100+ticks,"range_sha256":"a"*64})
    data["frames"]=[copy.deepcopy(data["frames"][0]) for _ in range(int(ticks*1.5+.5)+1)]
    data["frames"][-1]["bones"]["Move_X"]["t"]=[6,0,3]
    return data


class RangeChecks(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        # Fit one legal neutral pose; repetition keeps these tests CPU-only.
        neutral=reconstruct_import(fixture())[0]
        cls.motion={k:np.repeat(v[:1],180,axis=0) for k,v in neutral.items()}

    def binding(self,data=None):
        data=data or request()
        return {"id":"b"*32,"start_tick":100,"source":data["source"],"project_id":"c"*32,
            "edit_revision":1,"project_range":[30,30+len(data["frames"])-1],
            "endpoint_frames":[data["frames"][0],data["frames"][-1]],"source_root_offset_pixels":[2,3,4]}

    def test_integer_endpoint_grid_and_bad_bindings(self):
        for ticks in (10,11,60,199,200):
            data=validate_import(request(ticks))
            self.assertEqual(len(data["frames"]),int(ticks*1.5+.5)+1)
        for change in ({"start_tick":100.5},{"end_tick":159},{"actor_id":""},{"range_sha256":"0"*64}):
            data=request();data["source"].update(change)
            with self.assertRaises(ValueError): validate_import(data)

    def test_restart_and_defensive_import_lookup(self):
        with tempfile.TemporaryDirectory() as folder:
            store=ImportStore(folder)
            a=store.publish(request());b=store.publish(request(actor="actor-B"))
            restarted=ImportStore(folder)
            self.assertEqual(restarted.latest()[0],b)
            self.assertEqual(restarted.get(a["id"])[0]["source"]["actor_id"],"actor-A")
            restarted.get(a["id"])[1]["source"]["actor_id"]="wrong"
            self.assertEqual(restarted.get(a["id"])[1]["source"]["actor_id"],"actor-A")
            with self.assertRaises(ValueError): restarted.get("../request")

    def test_original_float_quaternions_survive_validation_restart_and_export(self):
        data=request()
        data["frames"][0]["bones"]["left_arm"]["q"]=[0,0,.001,.9999996]
        self.assertEqual(validate_import(data)["frames"][0],data["frames"][0])
        with tempfile.TemporaryDirectory() as folder:
            ack=ImportStore(Path(folder)/"imports").publish(data)
            restored=ImportStore(Path(folder)/"imports").get(ack["id"])[1]
            self.assertEqual(restored["frames"][0],data["frames"][0])
            result=ExportStore(Path(folder)/"exports").publish(self.motion,fps=30,
                metadata={"bbs_import":self.binding(restored)})
            clip=json.loads(Path(result["motion_path"]).read_text())
            self.assertEqual(clip["frames"][0]["bones"],data["frames"][0]["bones"])

    def test_full_body_style_times_export_all_authored_keys_without_protecting_poses(self):
        binding=self.binding()
        metadata={"bbs_import":binding,"full_body_keyframes":[0,30,45,60,61,75,120,150]}
        with tempfile.TemporaryDirectory() as folder:
            result=ExportStore(folder).publish(self.motion,fps=30,metadata=metadata)
            clip=json.loads(Path(result["motion_path"]).read_text())
            self.assertEqual(clip["full_body_key_ticks"],[0,10,20,60*31/90,30,60])
            self.assertNotIn("preserved_frames",clip)
            self.assertNotIn("preserve_original_frames",clip["edit_range"])
            self.assertEqual(result["generation"]["full_body_keyframes"],metadata["full_body_keyframes"])
            for invalid in ([True],[1.5],[-1],[1800]):
                with self.assertRaises(ValueError):
                    ExportStore(folder).publish(self.motion,fps=30,metadata={**metadata,"full_body_keyframes":invalid})

    def state(self):
        return {"reference":copy.deepcopy(self.motion),"project_id":"c"*32,"edit_revision":0,
            "frozen_ranges":[],"generated":None,"candidate":None,"bbs_import":None,
            "prompts":[{"text":"Walk","start":0,"end":179}],
            "entries":[{"kind":"intervals","name":"2D Root","start":20,"end":140,
                "poses":[self.motion["root_positions"][i].copy() for i in range(20,141)],"joint_names":None,"locked":False,"opacity":1.}]}

    def test_overlay_retains_exterior_prompts_constraints_and_binding(self):
        old=self.state()
        incoming={k:v[:91].copy() for k,v in self.motion.items()}
        incoming["root_positions"][:,0]+=np.linspace(0,1,91)
        incoming["posed_joints"][:,:,0]+=np.linspace(0,1,91)[:,None]
        updated=overlay_state(old,incoming,self.binding(),30)
        self.assertEqual(updated["prompts"],old["prompts"])
        for k,v in old["reference"].items():
            np.testing.assert_array_equal(updated["reference"][k][:30],v[:30])
            np.testing.assert_array_equal(updated["reference"][k][121:],v[121:])
        self.assertEqual([(e["start"],e["end"]) for e in updated["entries"]],[(20,29),(121,140),(30,30),(120,120)])
        self.assertEqual(updated["source_bindings"][0]["project_range"],[30,120])
        self.assertEqual(updated["region"],[True,30,120])
        with tempfile.TemporaryDirectory() as folder:
            loaded=load_project(save_project(Path(folder)/"range",updated))
            self.assertEqual(loaded["bbs_import"],updated["bbs_import"])
            self.assertEqual(loaded["source_bindings"],updated["source_bindings"])
        self.assertFalse(np.array_equal(updated["reference"]["root_positions"],old["reference"]["root_positions"]))

    def test_overlay_rejects_freeze_and_overflow_without_mutation(self):
        old=self.state();old["frozen_ranges"]=[[50,60]]
        before=old["reference"]["root_positions"].copy()
        with self.assertRaises(ValueError): overlay_state(old,{k:v[:91] for k,v in self.motion.items()},self.binding(),30)
        old["frozen_ranges"]=[]
        with self.assertRaises(ValueError): overlay_state(old,{k:v[:91] for k,v in self.motion.items()},self.binding(),120)
        np.testing.assert_array_equal(old["reference"]["root_positions"],before)

    def test_sparse_bound_overlay_keys_channels_and_root_rebase(self):
        old=self.state()
        old['reference']['root_positions'][:,0]+=7
        old['reference']['posed_joints'][:,:,0]+=7
        old['reference']['foot_contacts']=np.ones((180,6),bool)
        old['reference']['smooth_root_pos']=old['reference']['root_positions'].copy()
        old['reference']['global_root_heading']=np.tile([1.,0.],(180,1))
        incoming={k:v[:91].copy() for k,v in self.motion.items()}
        binding=self.binding()
        binding.update(import_mode='mapped-keyframes',keyframe_indices=[0,17,45,90])
        self.assertEqual(import_key_indices(binding,91),[0,17,45,90])
        updated=overlay_state(old,incoming,binding,30)
        for name in ('Full-Body','2D Root'):
            keys=[e for e in updated['entries'] if e['name']==name and e['kind']=='keyframes']
            self.assertEqual([e['start'] for e in keys],[30,47,75,120])
            self.assertEqual([e['locked'] for e in keys],[True,False,False,True])
        for key,array in old['reference'].items():
            np.testing.assert_array_equal(updated['reference'][key][:30],array[:30])
            np.testing.assert_array_equal(updated['reference'][key][121:],array[121:])
        self.assertTrue((updated['reference']['foot_contacts'][30:121]==-1).all())
        self.assertTrue(old['reference']['foot_contacts'].all())
        cropped=crop_export(updated['reference'],updated['bbs_import'])
        for key in incoming:
            np.testing.assert_allclose(cropped[key],incoming[key],atol=1e-6)
        from kimodo.constraints import compute_global_heading
        from kimodo.skeleton import SOMASkeleton77
        import torch
        expected=compute_global_heading(torch.as_tensor(incoming['posed_joints'][None]),SOMASkeleton77())[0].numpy()
        np.testing.assert_allclose(cropped['global_root_heading'],expected,atol=1e-6)
        with tempfile.TemporaryDirectory() as folder:
            updated['range_options']=[24,8]
            restored=load_project(save_project(Path(folder)/'sparse',updated))
            validate_project_bindings(restored)
            self.assertEqual(restored['range_options'],[24,8])
            self.assertEqual(restored['entries'][3]['locked'],updated['entries'][3]['locked'])

    def test_real_conversion_crops_rebases_and_preserves_star_endpoints(self):
        with tempfile.TemporaryDirectory() as folder:
            binding=self.binding(request(11));store=ExportStore(folder)
            result=store.publish(self.motion,fps=30,metadata={"bbs_import":binding})
            clip=json.loads(Path(result["motion_path"]).read_text())
            self.assertEqual(result["frames"],18)
            self.assertEqual(clip["frames"][-1]["tick"],11)
            self.assertEqual(clip["frames"][0]["bones"],binding["endpoint_frames"][0]["bones"])
            self.assertEqual(clip["frames"][-1]["bones"],binding["endpoint_frames"][1]["bones"])
            self.assertEqual(clip["edit_range"]["target_range"],[100,111])
            self.assertEqual(clip["edit_range"]["project_range"],[30,47])
            with np.load(result["npz_path"]) as stored:
                np.testing.assert_array_equal(stored["root_positions"],self.motion["root_positions"][30:48])
            self.assertEqual(ExportStore(folder).matching(import_id=binding["id"]),result)

    def test_source_queries_never_return_other_actor_or_import(self):
        with tempfile.TemporaryDirectory() as folder:
            store=ExportStore(folder)
            first=store.publish(self.motion,fps=30,metadata={"bbs_import":self.binding()})
            second=self.binding(request(actor="actor-B"));second["id"]="d"*32
            store.publish(self.motion,fps=30,metadata={"bbs_import":second})
            server=control_server(store,0,18084,ImportStore(Path(folder)/"imports"))
            thread=threading.Thread(target=server.serve_forever,daemon=True);thread.start()
            try:
                url=f"http://127.0.0.1:{server.server_port}"
                with urlopen(url+"/exports?film_id=film-A&actor_id=actor-A") as response:
                    self.assertEqual(json.load(response)["id"],first["id"])
                with self.assertRaises(HTTPError): urlopen(url+"/exports?import_id="+"e"*32)
                with urlopen(url+"/health") as response: self.assertIn("edit_range",json.load(response)["capabilities"])
            finally: server.shutdown();server.server_close();thread.join(2)

    def test_changed_duration_or_invalid_project_range_rejected(self):
        binding=self.binding();binding["project_range"][1]-=1
        with self.assertRaises(ValueError): crop_export(self.motion,binding)

    def test_persisted_bindings_reject_stale_foreign_and_overlapping_ranges(self):
        old=self.state()
        state=overlay_state(old,{k:v[:91].copy() for k,v in self.motion.items()},self.binding(),30)
        validate_project_bindings(state)
        for key,value in (("project_id","e"*32),("edit_revision",2),("project_range",[30,119]),("endpoint_frames",[])):
            bad=copy.deepcopy(state);bad["source_bindings"][0][key]=value
            with self.assertRaises(ValueError): validate_project_bindings(bad)
        bad=copy.deepcopy(state);bad["source_bindings"].append(copy.deepcopy(bad["source_bindings"][0]))
        bad["source_bindings"][-1]["id"]="d"*32
        with self.assertRaises(ValueError): validate_project_bindings(bad)
        bad=copy.deepcopy(state);bad["bbs_import"]=copy.deepcopy(state["bbs_import"]);bad["bbs_import"]["id"]="d"*32
        with self.assertRaises(ValueError): validate_project_bindings(bad)


if __name__=="__main__": unittest.main()

"""Run the actual Kimodo timeline editor with offline NF4 encoding and BBS export."""
from __future__ import annotations

import argparse
import gc
import os
from pathlib import Path
import sys
import threading
import copy
import uuid

from editor_exports import ExportStore, control_server
from editor_imports import ImportStore, reconstruct_import
from gpu_lock import gpu_lease
from model_assets import configure_cache, inspect_assets
from editor_workflow import EditorWorkflowMixin
from editor_project import preservation_mask, merge_preserved, seam_report
from candidate_store import CandidateStore


class OfflineNF4Encoder:
    """Native disk cache calls this only for missing, sanitized prompts."""
    def __init__(self, directory):
        self.directory = directory
        self.model = None

    def __call__(self, texts):
        import torch
        from nf4_encoder import preencode
        if all(not text.strip() for text in texts):
            return torch.zeros(len(texts), 1, 4096), [1] * len(texts)
        # Denoiser shares its motion_rep/skeleton with the editor. Only offload
        # parameters; moving the whole module would move live UI skeleton buffers.
        parameters = list(self.model.parameters()) if self.model is not None else []
        devices = [p.device for p in parameters]
        try:
            for p in parameters:
                p.data = p.data.cpu()
            gc.collect()
            torch.cuda.empty_cache()
            return preencode(texts, self.directory)(texts)
        finally:
            for p, device in zip(parameters, devices):
                p.data = p.data.to(device)


def move_weights(model, device):
    for parameter in model.parameters():
        parameter.data = parameter.data.to(device)


def create_demo(assets, store, imports=None, candidate_store=None):
    import numpy as np
    import torch
    from kimodo.demo.app import Demo
    from kimodo.demo.state import ModelBundle
    from kimodo.demo.embedding_cache import CachedTextEncoder
    from kimodo.model.load_model import load_model
    from kimodo.skeleton import SOMASkeleton30

    class BBSDemo(EditorWorkflowMixin, Demo):
        def __init__(self):
            self.generated = {}
            self.export_status = {}
            self.import_sources = {}
            self.bbs_inboxes = {}
            self._inbox_poll_at = 0.
            self.candidate_store = candidate_store
            self._encoding_lock = threading.Lock()
            self.available_model_names = ["kimodo-soma-rp-v1"]
            self.offline_encoder = OfflineNF4Encoder(Path(assets["models_directory"]) / assets["text_encoder"]["directory"])
            super().__init__("kimodo-soma-rp-v1")

        def load_model(self, model_name):
            if model_name != "kimodo-soma-rp-v1":
                raise ValueError("BBS 0.4.2 supports the prepared SOMA-RP model only")
            if model_name in self.models:
                return self.models[model_name]
            with gpu_lease(assets["models_directory"]):
                model = load_model(modelname=model_name, device=self.device, text_encoder=self.offline_encoder)
                move_weights(model, "cpu")
                torch.cuda.empty_cache()
            self.offline_encoder.model = model
            model.text_encoder = CachedTextEncoder(self.offline_encoder, model_name=model_name)
            skeleton = model.motion_rep.skeleton
            if isinstance(skeleton, SOMASkeleton30):
                skeleton = skeleton.somaskel77.to(model.device)
            bundle = ModelBundle(model=model, motion_rep=model.motion_rep, skeleton=skeleton, model_fps=model.fps)
            self.models[model_name] = bundle
            return bundle

        def _setup_demo_for_client(self, client):
            super()._setup_demo_for_client(client)
            if client.client_id not in self.client_sessions:
                return  # The browser may disconnect while the model is loading.
            self.client_sessions[client.client_id].bbs_duration_label = self._bbs_duration_handles.pop(client.client_id)
            with client.gui.add_folder("BBS Kimodo 0.5.8 / 原生时间轴", order=-100, expand_by_default=True):
                client.gui.add_markdown("双击时间轴提示词编辑，拖动右边缘改变时长。先生成；多候选请点击人物选定，再发送。游戏内点击 **载入编辑器结果** → 预览 → 应用。")
                send = client.gui.add_button("发送到 BBS / Send to BBS")
                overwrite = client.gui.add_checkbox("允许回传覆盖当前时间轴", initial_value=False)
                sparse = client.gui.add_checkbox("按映射轨道关键帧导入全身关键帧", initial_value=True)
                source_choice = client.gui.add_dropdown("BBS 回传来源 ID",options=("最新回传（自动）",),initial_value="最新回传（自动）")
                refresh = client.gui.add_button("刷新回传列表")
                overlay = client.gui.add_checkbox("更新到现有工程区间",initial_value=False)
                insertion = client.gui.add_number("工程插入起始帧",initial_value=0,min=0,max=1799,step=1)
                inbox_status = client.gui.add_markdown("正在检查 BBS 回传…")
                self.bbs_inboxes[client.client_id] = (source_choice, inbox_status)

                @overwrite.on_update
                def _replace_mode(_event):
                    if overwrite.value:
                        overlay.value = False

                @overlay.on_update
                def _overlay_mode(_event):
                    insertion.disabled = not overlay.value
                    if overlay.value:
                        overwrite.value = False

                insertion.disabled = True

                @refresh.on_click
                def _refresh(_event):
                    self.refresh_bbs_inboxes(force=True)
                receive = client.gui.add_button("载入 BBS 回传", disabled=imports is None)
                client.gui.add_markdown("游戏选择人物和区间后发送。列表自动更新，默认载入最新回传；也可指定历史 ID。勾选 **允许回传覆盖当前时间轴** 可替换当前动作、提示词与约束。只有勾选 **更新到现有工程区间** 才会保留工程外部内容。绑定回传保持首末姿势和写回时长；取消按映射关键帧导入时，仅建立首末姿势约束。")
                status = client.gui.add_markdown("尚未生成。原生后处理默认开启。")
                self.export_status[client.client_id] = status

                @receive.on_click
                def _receive(_event):
                    # GUI callbacks run asynchronously. Explicit replacement
                    # consent wins even if the overlay checkbox update is still
                    # on its way back to the browser.
                    use_overlay = overlay.value and not overwrite.value
                    if not use_overlay and not overwrite.value:
                        status.content = "载入失败：请先勾选允许回传覆盖当前时间轴（将替换当前动作、提示词和约束）。"
                        return
                    receive.disabled = True
                    status.content = "正在载入 BBS 回传并拟合骨架，请稍候…"
                    try:
                        with self._encoding_lock, self._generation_lock:
                            self.load_bbs_import(client, sparse=sparse.value,
                                identity=None if source_choice.value=="最新回传（自动）" else source_choice.value,
                                overlay=use_overlay,begin=int(insertion.value) if use_overlay else 0)
                        overwrite.value = False
                    except Exception as error:
                        import traceback
                        traceback.print_exc()
                        status.content = "载入失败：" + str(error)
                    finally:
                        receive.disabled = False

                @send.on_click
                def _(_event):
                    try:
                        status.content = "正在校验并发送当前选定动作到 BBS…"
                        result = self.send_to_bbs(client.client_id)
                        status.content = f"已发送 {result['frames']} 帧。\n\n`{result['motion_path']}`"
                    except Exception as error:
                        status.content = "发送失败：" + str(error)

            self.install_workflow_ui(client)
            self.refresh_bbs_inboxes(force=True)

        def refresh_bbs_inboxes(self, force=False):
            import time
            if not force and time.monotonic() < self._inbox_poll_at:
                return
            self._inbox_poll_at = time.monotonic() + 2.
            try:
                records = imports.list() if imports is not None else []
            except OSError:
                return  # A transient disk error must not stop playback.
            choices = ("最新回传（自动）", *[r["id"] for r in records])
            for client_id, (choice, label) in list(self.bbs_inboxes.items()):
                if client_id not in self.client_sessions:
                    continue
                selected = choice.value
                if choice.options != choices:
                    choice.options = choices
                    choice.value = selected if selected in choices else choices[0]
                record = next((r for r in records if r["id"] == choice.value), None)
                if choice.value == choices[0] and records:
                    record = records[0]
                if record is None:
                    label.content = "尚无回传。旧网页控制地址为 http://127.0.0.1:8766；同一安装目录的 Studio 回传也会在此显示。"
                else:
                    source = record.get("source") or {}
                    label.content = (f"已收到 {len(records)} 条回传；当前：`{record['id']}`，{record['frames']} 帧。\n\n"
                        + (f"影片 `{source['film_id']}` / 人物 `{source['actor_id']}`，tick {source['start_tick']}～{source['end_tick']}。" if source else "旧协议回传。"))

        def build_constraint_tracks(self, client, skeleton):
            tracks = super().build_constraint_tracks(client, skeleton)
            for name, label in {"Full-Body": "全身", "End-Effectors": "手脚目标", "2D Root": "水平根轨迹"}.items():
                tracks[name].display_name = label
            return tracks

        def _cleanup_session_for_client(self, client_id):
            self.bbs_inboxes.pop(client_id, None)
            self.generated.pop(client_id, None)
            self.export_status.pop(client_id, None)
            self.import_sources.pop(client_id, None)
            super()._cleanup_session_for_client(client_id)

        def load_bbs_import(self, client, sparse=False, identity=None, overlay=False, begin=0):
            session = self.client_sessions[client.client_id]
            if session.edit_mode:
                raise ValueError("请先退出姿势编辑，再载入 BBS 回传")
            # Validation/fitting happens before mutation. Keep the current project
            # for rollback if rebuilding the live controls unexpectedly fails.
            backup = self.capture_project(client.client_id) if len(session.motions) == 1 else None
            session.bbs_import_mutating = False
            try:
                return self._load_bbs_import(client, sparse, identity, overlay, begin)
            except Exception:
                if session.bbs_import_mutating and backup is not None:
                    self.restore_project(client, backup)
                raise
            finally:
                session.bbs_import_mutating = False

        def _load_bbs_import(self, client, sparse=False, identity=None, overlay=False, begin=0):
            if not overlay:
                begin = 0
            if self.client_sessions[client.client_id].edit_mode:
                raise ValueError("请先退出姿势编辑，再载入 BBS 回传")
            frozen = (imports.get(identity) if identity else imports.latest()) if imports is not None else None
            if frozen is None:
                raise ValueError("尚未收到游戏回传，请先在 BBS 面板发送动作")
            source, data = frozen
            if sparse and "keyframe_indices" not in data:
                raise ValueError("此回传缺少原关键帧位置，请更新游戏插件并重新发送，或取消按关键帧导入")
            if overlay and "source" not in data:
                raise ValueError("此旧协议回传没有影片来源，不能更新工程区间；请使用覆盖载入或从新版 BBS 重新发送")
            motion, base, report = reconstruct_import(data)
            from continuation import history_fit
            skeleton = self.models[self.client_sessions[client.client_id].model_name].model.skeleton
            local = torch.as_tensor(motion["local_rot_mats"], dtype=torch.float32, device=self.device)
            native_local = skeleton.from_SOMASkeleton77(local)
            native = skeleton.output_to_SOMASkeleton77({"local_rot_mats": native_local,
                "root_positions": torch.as_tensor(motion["root_positions"], dtype=torch.float32, device=self.device)})
            report["native_fit"] = history_fit(data, native["posed_joints"].cpu().numpy(),
                native["global_rot_mats"].cpu().numpy(), motion, base)
            if report["native_fit"]["max_rotation_error_degrees"] > 15:
                raise ValueError("回传姿势在原生骨架中旋转损失超过 15°，请调整姿势")
            positions = torch.as_tensor(motion["posed_joints"], dtype=torch.float32, device=self.device)
            rotations = torch.as_tensor(motion["global_rot_mats"], dtype=torch.float32, device=self.device)
            roots = torch.as_tensor(motion["root_positions"], dtype=torch.float32, device=self.device)
            session = self.client_sessions[client.client_id]
            binding={**source,"fit":report,"source_root_offset_pixels":base.tolist(),
                "import_mode":"mapped-keyframes" if sparse else "full-interval",
                "keyframe_indices":data.get("keyframe_indices"),
                "role":"source-reference; current constraints may be edited or removed",
                "normalization":"model-space relative to first root; actor placement excluded"}
            if "source" in data:
                binding.update(endpoint_frames=[data["frames"][0],data["frames"][-1]],
                    project_id=session.bbs_project_id,edit_revision=session.bbs_edit_revision+1,
                    project_range=[begin,begin+len(positions)-1])
                if overlay and session.motions:
                    from edit_range import overlay_state
                    state=self.capture_project(client.client_id)
                    updated=overlay_state(state,motion,binding,begin)
                    self.validate_project_state(updated,session)
                    try: self.restore_project(client,updated)
                    except Exception:
                        self.restore_project(client,state)
                        raise
                    self.export_status[client.client_id].content=f"已更新工程帧 {begin}～{begin+len(positions)-1}；写回 {data['source']['film_id']} / {data['source']['actor_id']}，tick {data['source']['start_tick']}～{data['source']['end_tick']}。区间外提示词和约束保留，首末姿势保护。"
                    return
                if begin!=0: raise ValueError("空工程的首个回传需从工程帧 0 开始")
                binding["project_range"]=[0,len(positions)-1]
            session.bbs_import_mutating = True
            timeline = session.timeline_data
            session.playing = False
            session.frame_idx = 0
            self.set_constraint_tracks_visible(session, True)
            with timeline["keyframe_update_lock"]:
                for timer in timeline["keyframe_move_timers"].values():
                    timer.cancel()
                timeline["keyframe_move_timers"].clear()
                timeline["pending_keyframe_moves"].clear()
                timer = timeline.get("dense_path_after_release_timer")
                if timer:
                    timer.cancel()
                for track in session.constraints.values():
                    track.clear()
                for identity in list(timeline["keyframes"]):
                    client.timeline.remove_keyframe(identity)
                for identity in list(timeline["intervals"]):
                    client.timeline.remove_interval(identity)
                timeline["keyframes"].clear()
                timeline["intervals"].clear()
                self.clear_motions(client.client_id)
                client.timeline.clear_prompts()
                frames = len(positions)
                client.timeline.set_zoom_settings(default_num_frames_zoom=max(30, round(frames * 1.1)))
                # Native Demo defaults to a two-second minimum prompt. Imported
                # ranges can be shorter; match the generator's 15-frame limit.
                client.timeline._min_prompt_duration = 14
                client.timeline._max_prompt_duration = 300
                session.cur_duration = frames/session.model_fps
                session.max_frame_idx = frames-1
                session.bbs_duration_label.content = f"总时长：{session.cur_duration:.1f} 秒"
                self.add_character_motion(client, session.skeleton, positions, rotations)
                client.timeline.add_prompt("A person continues the motion.", 0, frames-1)
                for name in ("Full-Body", "2D Root"):
                    track_id = timeline["tracks_ids"][name]
                    track = session.constraints[name]
                    from edit_range import import_key_indices
                    indices = (import_key_indices(binding, frames) if "source" in data else
                               data["keyframe_indices"] if sparse else [0, frames-1])
                    for index in indices:
                        locked = "source" in data and index in (0, frames-1)
                        key_id = client.timeline.add_keyframe(track_id, index, locked=locked)
                        timeline["keyframes"][key_id] = {"track_id": track_id, "frame": index,
                            "locked": locked, "opacity": 1., "value": None}
                        if name == "Full-Body":
                            track.add_keyframe(key_id, index, positions[index], rotations[index])
                        else:
                            track.add_keyframe(key_id, index, roots[index])
                    if name == "Full-Body":
                        track.preserve_rotations = True
                # A previous dense path must not silently constrain every frame
                # of this newly imported reference.
                roots_track = session.constraints["2D Root"]
                roots_track.set_dense_path(False)
                session.gui_elements.gui_dense_path_checkbox.value = False
                session.edit_mode_snapshot = None
                session.undo_drag_snapshot = None
                session.bbs_frozen_ranges = []
                session.bbs_freeze_reference = None
                session.bbs_freeze_source = None
                self.refresh_freeze_visuals(session)
                session.bbs_region_controls[0].value = False
                session.bbs_source_bindings = []
                session.bbs_edit_revision += 1
                self.generated.pop(client.client_id, None)
                session.bbs_candidate_history = []
                session.bbs_candidate_selected = 0
                if self.candidate_store is not None:
                    try:
                        self.candidate_store.clear()
                    except Exception:
                        pass
                self._refresh_candidate_history(session)
                self.import_sources[client.client_id] = copy.deepcopy(binding)
                if "source" in data:
                    self.import_sources[client.client_id].update(binding)
                    session.bbs_source_bindings=[copy.deepcopy(binding)]
                    session.bbs_edit_revision=binding["edit_revision"]
                    session.bbs_region_controls[0].value=True
                    session.bbs_region_controls[1].value=0
                    session.bbs_region_controls[2].value=frames-1
                    self.refresh_binding_control(session)
                else:
                    self.refresh_binding_control(session)
                self.reset_generation_controls(session)
                self.refresh_range_visuals(session)
                self.set_frame(client.client_id, 0)
            self.export_status[client.client_id].content = (f"已载入 BBS 回传 {frames} 帧，影片起点 {data['start_tick']:g} tick。"
                f"最大姿势映射误差 {report['max_rotation_error_degrees']:.3f}°。\n\n"
                + (f"写回 {data['source']['film_id']} / {data['source']['actor_id']}，tick {data['source']['start_tick']}～{data['source']['end_tick']}。首末姿势保护，请保持固定时长局部生成。" + (f"已按映射并集建立 {len(import_key_indices(binding,frames))} 个全身及根关键帧（含保护端点）。" if sparse else "") if "source" in data else
                   (f"已建立 {len(data['keyframe_indices'])} 个全身关键帧及对应根关键帧。" if sparse else "已建立首末全身与根关键帧，内部可重新生成。") +
                   "根位移相对片段首帧；演员世界位置未回传。可直接生成，也可调整提示词后生成，再发送到 BBS。"))

        def generate(self, client, *args, **kwargs):
            session = self.client_sessions[client.client_id]
            if session.edit_mode or len(session.motions) != 1:
                raise ValueError("请先退出姿势编辑并选定一个候选，再生成动作")
            backup = self.capture_project(client.client_id)
            try:
                return self._generate_native(client, *args, **kwargs)
            except Exception as error:
                # Native generation replaces the displayed motion before our
                # validation/export stage; failure must not leave a half-result.
                if client.client_id in self.client_sessions:
                    with self._encoding_lock, self._generation_lock:
                        self.restore_project(client, backup)
                if client.client_id in self.export_status:
                    self.export_status[client.client_id].content = "生成失败：" + str(error)
                raise

        def _lock_full_body_keyframes(self, raw, session, total_frames, protected=None):
            """Copy BBS full-body constraint poses into every generated candidate.

            The native constraint is deliberately kept in the model request so it can
            guide diffusion between keys.  It is still a hard BBS authoring point: the
            final candidate must contain the exact edited global pose at that frame,
            including after post-processing.  Applying the lock here also keeps the
            browser preview, candidate matching, and Star export on the same values.
            """
            track = session.constraints.get("Full-Body") if getattr(session, "constraints", None) else None
            if track is None:
                return {"enabled": False, "frames": [], "count": 0}
            info = track.get_constraint_info(device="cpu")
            indices = [int(value) for value in info.get("frame_idx", [])]
            positions = info.get("joints_pos")
            rotations = info.get("joints_rot")
            if not indices or positions is None or rotations is None:
                return {"enabled": False, "frames": [], "count": 0}
            positions = positions.detach().cpu().numpy() if hasattr(positions, "detach") else np.asarray(positions)
            rotations = rotations.detach().cpu().numpy() if hasattr(rotations, "detach") else np.asarray(rotations)
            if positions.shape != (len(indices), 77, 3) or rotations.shape != (len(indices), 77, 3, 3):
                raise ValueError("全身关键帧约束骨架必须是 SOMA77")
            available = []
            for row, frame in enumerate(indices):
                if frame < 0 or frame >= total_frames or (protected is not None and protected[frame]):
                    continue
                available.append((row, frame))
            if not available:
                return {"enabled": True, "frames": [], "count": 0}
            for row, frame in available:
                raw["posed_joints"][:, frame] = positions[row]
                raw["global_rot_mats"][:, frame] = rotations[row]
                if "root_positions" in raw:
                    raw["root_positions"][:, frame] = positions[row, session.skeleton.root_idx]

            # Keep auxiliary channels coherent with the exact global pose.  Export only
            # consumes posed_joints/global_rot_mats, but saved candidate projects also
            # validate local rotations and root channels.
            if "local_rot_mats" in raw:
                from kimodo.skeleton.transforms import global_rots_to_local_rots
                import torch
                # Skeleton parent indices live on its device (CUDA in the real
                # editor). CPU-only tests previously missed this mismatch.
                global_rots = torch.as_tensor(raw["global_rot_mats"], device=session.skeleton.device)
                local_rots = global_rots_to_local_rots(global_rots, session.skeleton).detach().cpu().numpy()
                for _, frame in available:
                    raw["local_rot_mats"][:, frame] = local_rots[:, frame]
            if "smooth_root_pos" in raw and "root_positions" in raw:
                for _, frame in available:
                    raw["smooth_root_pos"][:, frame] = raw["root_positions"][:, frame]
            if "global_root_heading" in raw:
                from kimodo.constraints import compute_global_heading
                import torch
                headings = compute_global_heading(
                    torch.as_tensor(raw["posed_joints"], device=session.skeleton.device), session.skeleton
                ).detach().cpu().numpy()
                for _, frame in available:
                    raw["global_root_heading"][:, frame] = headings[:, frame]
            return {"enabled": True, "frames": [frame for _, frame in available], "count": len(available),
                    "exact": True}

        def _generate_native(self, client, prompts, num_frames, num_samples, seed, diffusion_steps,
                     cfg_weight=None, cfg_type=None, postprocess_parameters=None,
                     transitions_parameters=None, real_robot_rotations=False):
            if not prompts or len(prompts) != len(num_frames) or any(n < 15 for n in num_frames):
                raise ValueError("每段至少 15 帧；提示词和时长必须一一对应")
            if sum(num_frames) > 1800:
                raise ValueError("本版最多生成 1800 帧（60 秒）；请缩短时间轴")
            transition = (transitions_parameters or {}).get("num_transition_frames", 5)
            if transition < 1 or transition > min(num_frames):
                raise ValueError("原生重叠帧数不能超过任意一段的长度")
            model = self.load_model(self.client_sessions[client.client_id].model_name).model
            with gpu_lease(assets["models_directory"]), self._encoding_lock:
                self.export_status[client.client_id].content = "正在原生时间轴生成…"
                session = self.client_sessions[client.client_id]
                constraints = self.compute_model_constraints_lst(session, self.models[session.model_name], sum(num_frames))
                local, begin, end = session.bbs_region_controls
                binding=self.import_sources.get(client.client_id) or {}
                if "source" in binding:
                    a,b=binding["project_range"]
                    if not local.value:
                        raise ValueError("此动作绑定 BBS 写回区间，请启用“仅重生成所选区间”；或重新选择“工程写回区间”恢复范围")
                    if not a <= int(begin.value) < int(end.value) <= b:
                        raise ValueError(f"生成选区需位于当前 BBS 写回区间 {a}～{b} 帧内；可选择其内部的较小区间")
                reference = session.bbs_freeze_reference
                # A freeze is a snapshot of a concrete project/source revision.  Do not
                # silently replace changed protected poses with the old snapshot: surface
                # the conflict before allocating the model or starting diffusion.
                current_reference = None
                if session.bbs_freeze_source is not None:
                    current_reference, _ = self.selected_reference(client.client_id)
                    self._verify_freeze_source(session, current_reference, binding)
                if local.value:
                    reference = current_reference or self.selected_reference(client.client_id)[0]
                    if session.bbs_freeze_reference is not None:
                        old = session.bbs_freeze_reference
                        ids = np.flatnonzero(preservation_mask(session.bbs_frozen_ranges, len(old['posed_joints']), len(reference['posed_joints'])))
                        for k in reference:
                            if k in old: reference[k][ids] = old[k][ids]
                mask = preservation_mask(session.bbs_frozen_ranges, len(reference['posed_joints']), sum(num_frames),
                    [int(begin.value), int(end.value)] if local.value else None) if reference is not None else np.zeros(sum(num_frames), dtype=bool)
                if "source" in binding: mask[[a,b]]=True
                from range_transition import range_plan, condition_mask, blend_transition
                plan = range_plan([int(begin.value),int(end.value)],sum(num_frames),
                    *[int(c.value) for c in session.bbs_range_controls]) if local.value else None
                conditioned = condition_mask(mask, session.bbs_frozen_ranges, plan) if plan else mask
                # Native model receives preserved poses as conditions. Exact frame
                # copying happens after its diffusion and postprocessing stages.
                session.bbs_preservation_constraints = []
                if conditioned.any():
                    from kimodo.demo.generation import EditedFullBodyConstraintSet
                    ids = np.flatnonzero(conditioned)
                    native_skel = model.skeleton
                    subset = native_skel.get_skel_slice(session.skeleton)
                    session.bbs_preservation_constraints = [EditedFullBodyConstraintSet(native_skel,
                        torch.as_tensor(ids),
                        torch.as_tensor(reference['posed_joints'][ids][:,subset], device=self.device),
                        torch.as_tensor(reference['global_rot_mats'][ids][:,subset], device=self.device))]
                constraints += session.bbs_preservation_constraints
                constraint_snapshot = [{key: value.detach().cpu().tolist() if isinstance(value, torch.Tensor) else value
                    for key, value in c.get_save_info().items()} for c in constraints]
                # Encode the complete schedule before any diffusion state is allocated.
                model.text_encoder.prewarm([*prompts, ""])
                try:
                    move_weights(model, self.device)
                    def preserve(output):
                        if reference is None: return output
                        values = {k:v.detach().cpu().numpy() for k,v in output.items()}
                        if plan:
                            values = blend_transition(values, reference, plan, session.skeleton, mask)
                        merged = merge_preserved(values, reference, mask)
                        return {k:torch.as_tensor(v, device=self.device) for k,v in merged.items()}
                    session.bbs_preserve_output = preserve
                    with torch.inference_mode():
                        result = super().generate(client, prompts, num_frames, num_samples, seed, diffusion_steps,
                            cfg_weight=cfg_weight, cfg_type=cfg_type, postprocess_parameters=postprocess_parameters,
                            transitions_parameters=transitions_parameters, real_robot_rotations=real_robot_rotations)
                finally:
                    session.bbs_preserve_output = None
                    session.bbs_preservation_constraints = []
                    move_weights(model, "cpu")
                    torch.cuda.empty_cache()
                if result["posed_joints"].shape != (num_samples, sum(num_frames), 77, 3):
                    raise ValueError("Native generation returned a different duration; no BBS export was published")
                cpu = {key: value.detach().cpu().numpy().copy() for key, value in result.items()
                       if key in {"posed_joints", "global_rot_mats", "local_rot_mats", "root_positions",
                                  "foot_contacts", "smooth_root_pos", "global_root_heading"}}
                # Validate the exact project/export contract before exposing a candidate.  This
                # also makes candidate history portable across model versions that add auxiliary
                # tensors to the raw inference result.
                cpu = self._canonical_batched_motion(cpu)
                contact_diagnostics = {"enabled": False, "available": False}
                if getattr(session, "bbs_contact_lock", False):
                    from contact_lock import lock_contacts
                    cpu, contact_diagnostics = lock_contacts(
                        cpu, protected=mask,
                        strength=float(getattr(session, "bbs_contact_strength", .75)))
                # Full-body markers are hard BBS authoring points.  Apply this after
                # every model/post-processing stage (including optional contact lock)
                # and validate once more before exposing candidates.
                full_body_lock = self._lock_full_body_keyframes(cpu, session, sum(num_frames), mask)
                cpu = self._canonical_batched_motion(cpu)
                # Postprocessing above changes the authoritative result. Rebuild
                # preview from that result, including the native candidate spacing.
                self.clear_motions(client.client_id)
                for index in range(num_samples):
                    display = torch.as_tensor(cpu["posed_joints"][index], device=self.device).clone()
                    display[..., 0] += index - num_samples // 2
                    self.add_character_motion(client, session.skeleton, display,
                        torch.as_tensor(cpu["global_rot_mats"][index], device=self.device),
                        torch.as_tensor(cpu["foot_contacts"][index], device=self.device) if "foot_contacts" in cpu else None)
                result = {key: torch.as_tensor(value, device=self.device) for key, value in cpu.items()}
                diagnostics = seam_report(cpu, reference, mask) if reference is not None else None
                metadata = {"prompts": prompts, "segment_frames": num_frames,
                    "num_samples": num_samples, "seed": seed, "diffusion_steps": diffusion_steps,
                    "cfg_weight": cfg_weight, "cfg_type": cfg_type,
                    "postprocess": postprocess_parameters or {}, "transitions": transitions_parameters or {},
                    "constraints": constraint_snapshot,
                    "full_body_lock": full_body_lock,
                    "range_plan": plan,
                    "bbs_import": copy.deepcopy(self.import_sources.get(client.client_id)),
                    "preservation": {"frozen_ranges": session.bbs_frozen_ranges.copy(),
                        "local_region": [int(begin.value), int(end.value)] if local.value else None,
                        "frames": int(mask.sum()), "exact_after_postprocess": bool(mask.any()), "diagnostics": diagnostics},
                    "contact_lock": contact_diagnostics,
                    "pipeline": "native-demo-multiprompt", "text_encoder": "local-nf4"}
                self.generated[client.client_id] = (cpu, metadata)
                self._remember_candidate(client.client_id, cpu, metadata)
            self.export_status[client.client_id].content = "生成完成。多候选请点击人物选定；确认后点击发送到 BBS。"
            session.bbs_workflow_status.content = f"生成完成；精确保留 {int(mask.sum())} 帧。" + ("接缝诊断已写入导出工程元数据。" if diagnostics else "")
            return result

        def send_to_bbs(self, client_id):
            session = self.client_sessions[client_id]
            if self._generation_lock.locked() or self._encoding_lock.locked():
                raise ValueError("请等待生成完成")
            if client_id not in self.generated:
                raise ValueError("请先在原生时间轴生成动作；载入工程后也需要重新生成")
            if len(session.motions) != 1:
                raise ValueError("请先点击一个候选人物，选定结果")
            raw, metadata = self.generated[client_id]
            motion = next(iter(session.motions.values()))
            rotations = motion.joints_rot.detach().cpu().numpy()
            positions = motion.joints_pos.detach().cpu().numpy()
            candidates = []
            for i in range(len(raw["posed_joints"])):
                if rotations.shape != raw["global_rot_mats"][i].shape:
                    continue
                delta = positions - raw["posed_joints"][i]
                # Native candidate selection re-centers X only. Reject edited or
                # loaded unrelated motions rather than send stale raw data.
                expected = np.zeros_like(delta)
                expected[..., 0] = delta[0, 0, 0]
                if np.allclose(rotations, raw["global_rot_mats"][i], atol=1e-6, rtol=0) and np.allclose(delta, expected, atol=1e-5, rtol=0):
                    candidates.append(i)
            if not candidates:
                raise ValueError("动作已修改或替换，请重新生成后发送，以同步约束与原生结果")
            index = candidates[0]
            active=self.import_sources.get(client_id) or {}
            if "source" in active and metadata.get("bbs_import")!=active:
                raise ValueError("写回来源或工程区间已改变，请重新生成")
            return store.publish({key: value[index].copy() for key, value in raw.items()},
                                 fps=session.model_fps, metadata={**metadata, "candidate": index,
                                     "full_body_keyframes": sorted({v["frame"] for v in session.timeline_data["keyframes"].values()
                                         if v["track_id"] == session.timeline_data["tracks_ids"]["Full-Body"]})})

    demo = BBSDemo()
    return demo


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    root = Path(__file__).resolve().parent.parent
    parser.add_argument("--kimodo-root", type=Path, default=root / "kimodo-main")
    parser.add_argument("--models-dir", type=Path, default=root / "runtime/models")
    parser.add_argument("--exports-dir", type=Path, default=root / "runtime/editor-exports")
    parser.add_argument("--port", type=int, default=18080)
    parser.add_argument("--control-port", type=int, default=8766)
    args = parser.parse_args()
    if not (1 <= args.port <= 65535 and 1 <= args.control_port <= 65535) or args.port == args.control_port:
        parser.error("Use two different valid ports")
    assets = inspect_assets(args.models_dir)
    if not assets["weights_ready"] or assets.get("text_encoder_backend") != "local-nf4":
        raise RuntimeError("Prepare the local NF4 assets first: " + assets.get("weights_error", "NF4 required"))
    configure_cache(args.models_dir)
    os.environ.update(SERVER_NAME="127.0.0.1", SERVER_PORT=str(args.port), HF_MODE="")
    sys.path.insert(0, str(args.kimodo_root.resolve()))
    # Install this release's built UI when reusing an older Python environment.
    # No network or npm is needed, and restarting the editor loads the new UI.
    frontend = root / "tools/editor_client_build.zip"
    if frontend.is_file():
        sys.path.insert(0, str(root / "tools"))
        from setup_editor import install_frontend
        install_frontend(frontend)
    from viser._client_autobuild import build_dir
    if not (build_dir / "index.html").is_file():
        raise RuntimeError("Install the offline editor frontend with tools/setup_editor.py before starting")
    from editor_exchange import exchange_peers
    export_peers, import_peers = exchange_peers(args.exports_dir)
    store = ExportStore(args.exports_dir, export_peers)
    imports = ImportStore(args.exports_dir / "imports", import_peers)
    candidates = CandidateStore(args.exports_dir / "candidates")
    # Bind discovery before model loading to fail clearly if another instance is running.
    control = control_server(store, args.control_port, args.port, imports)
    try:
        demo = create_demo(assets, store, imports, candidates)
        threading.Thread(target=control.serve_forever, daemon=True).start()
        print(f"NATIVE_EDITOR_READY http://127.0.0.1:{args.port} API http://127.0.0.1:{args.control_port}", flush=True)
        demo.run()
    finally:
        control.server_close()


if __name__ == "__main__":
    main()

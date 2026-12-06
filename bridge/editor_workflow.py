"""BBS-specific project, range preservation and candidate operations for native Demo."""
from __future__ import annotations
import copy
from pathlib import Path
import time
import uuid
import numpy as np
from editor_project import load_project, save_project, validate_motion, range_mask, masked_motion_digest

SETTINGS = ("gui_num_samples_slider", "gui_cfg_checkbox", "gui_cfg_text_weight_slider",
    "gui_cfg_constraint_weight_slider", "gui_diffusion_steps_slider", "gui_seed",
    "gui_postprocess_checkbox", "gui_root_margin", "gui_num_transition_frames_slider")
EE = {"Left Hand": ("LeftHand", "left-hand"), "Right Hand": ("RightHand", "right-hand"),
      "Left Foot": ("LeftFoot", "left-foot"), "Right Foot": ("RightFoot", "right-foot")}
MAX_CANDIDATE_HISTORY = 4


class EditorWorkflowMixin:
    def _candidate_store_entries(self):
        """Load durable history without making a damaged cache block the editor."""
        store = getattr(self, "candidate_store", None)
        if store is None:
            return []
        try:
            return store.list()
        except Exception:
            return []

    def _persist_candidate_history(self, history):
        store = getattr(self, "candidate_store", None)
        if store is None:
            return
        try:
            store.replace(history[:MAX_CANDIDATE_HISTORY])
        except Exception:
            # Candidate persistence is recoverable convenience state. Generation and
            # project save must continue to work when a disk quota or stale cache blocks it.
            pass

    @staticmethod
    def _canonical_batched_motion(raw):
        """Keep only the motion channels that the project/export contract owns.

        Kimodo may return auxiliary tensors in addition to the channels used by BBS.  Those
        tensors are useful during one generation call but must not make a saved candidate
        impossible to restore after a release changes the model output dictionary.
        """
        allowed = {key: np.asarray(value).copy() for key, value in raw.items()
                   if key in {"posed_joints", "global_rot_mats", "local_rot_mats", "root_positions",
                              "foot_contacts", "smooth_root_pos", "global_root_heading"}}
        validate_motion(allowed, batched=True)
        return allowed

    def _remember_candidate(self, client_id, raw, metadata):
        session = self.client_sessions[client_id]
        canonical = self._canonical_batched_motion(raw)
        entry = {"id": uuid.uuid4().hex, "created": int(time.time()),
                 "raw": canonical, "metadata": copy.deepcopy(metadata)}
        history = list(getattr(session, "bbs_candidate_history", []))
        # A new generation is the newest item.  Keep a small bounded history so a long
        # browser session cannot retain unbounded GPU-sized snapshots.
        history.insert(0, entry)
        session.bbs_candidate_history = history[:MAX_CANDIDATE_HISTORY]
        store = getattr(self, "candidate_store", None)
        if store is not None:
            try:
                # The store writes only this new compressed array and updates its small
                # index; do not rewrite older GPU-sized snapshots on every generation.
                session.bbs_candidate_history = store.prepend(entry)
            except Exception:
                # Keep the in-memory history even when persistence is unavailable.
                pass
        self._refresh_candidate_history(session)

    def _refresh_candidate_history(self, session):
        control = getattr(session, "bbs_candidate_control", None)
        if control is None:
            return
        history = list(getattr(session, "bbs_candidate_history", []))
        labels = ["当前生成"]
        for index, entry in enumerate(history):
            raw = entry.get("raw", {})
            frames = int(np.asarray(raw.get("posed_joints", np.empty((0,)))).shape[1]) if np.asarray(raw.get("posed_joints", np.empty((0,)))).ndim >= 2 else 0
            metadata = entry.get("metadata", {})
            seed = metadata.get("seed", "?")
            labels.append(f"历史 {index + 1} · {frames} 帧 · seed {seed}")
        control.options = tuple(labels)
        selected = getattr(session, "bbs_candidate_selected", 0)
        selected = max(0, min(int(selected), len(labels) - 1))
        session.bbs_candidate_selected = selected
        control.value = labels[selected]
        status = getattr(session, "bbs_candidate_status", None)
        if status is not None:
            status.content = f"已保留 {len(history)} 条候选历史；生成结果会自动进入历史。"

    def restore_candidate_history(self, client, index):
        """Restore a complete candidate batch without changing prompts or constraints."""
        import torch
        session = self.client_sessions[client.client_id]
        history = list(getattr(session, "bbs_candidate_history", []))
        if index < 0 or index >= len(history):
            raise ValueError("候选历史不存在")
        if session.edit_mode:
            raise ValueError("请先退出姿势编辑")
        entry = history[index]
        raw = self._canonical_batched_motion(entry["raw"])
        frames = int(raw["posed_joints"].shape[1])
        if frames != session.max_frame_idx + 1:
            raise ValueError("候选历史与当前工程时长不一致，请先恢复对应工程")
        self.clear_motions(client.client_id)
        num_samples = int(raw["posed_joints"].shape[0])
        center = (num_samples - 1) / 2.0
        contacts = raw.get("foot_contacts")
        for i in range(num_samples):
            positions = torch.as_tensor(raw["posed_joints"][i], device=self.device)
            rotations = torch.as_tensor(raw["global_rot_mats"][i], device=self.device)
            # Match the normal generation preview: candidates are separated visually, while
            # the stored raw channels remain untouched for export and candidate matching.
            positions = positions.clone()
            positions[..., 0] += (i - center)
            foot = torch.as_tensor(contacts[i], device=self.device) if contacts is not None else None
            self.add_character_motion(client, session.skeleton, positions, rotations, foot)
        self.generated[client.client_id] = (raw, copy.deepcopy(entry["metadata"]))
        session.bbs_candidate_selected = index + 1
        self._refresh_candidate_history(session)
        self.set_frame(client.client_id, min(session.frame_idx, frames - 1))
        if hasattr(session, "bbs_candidate_status"):
            session.bbs_candidate_status.content = f"已恢复历史候选 {index + 1}；请点击一个人物后再发送到 BBS。"

    def selected_reference(self, client_id):
        import torch
        from kimodo.skeleton import global_rots_to_local_rots
        session = self.client_sessions[client_id]
        if session.edit_mode or len(session.motions) != 1:
            raise ValueError("请先退出姿势编辑并选定一个候选")
        motion = next(iter(session.motions.values()))
        # Keep canonical model coordinates when this is a native candidate.
        if client_id in self.generated:
            raw, _ = self.generated[client_id]
            for i in range(len(raw["posed_joints"])):
                if self.matches_candidate(motion, raw, i):
                    reference = {k:v[i].copy() for k,v in raw.items()}
                    motion.bbs_reference_channels = reference
                    return reference, i
        positions = motion.joints_pos.detach().cpu().numpy().copy()
        rotations = motion.joints_rot.detach().cpu().numpy().copy()
        reference = {"posed_joints": positions, "global_rot_mats": rotations,
            "local_rot_mats": global_rots_to_local_rots(motion.joints_rot, session.skeleton).detach().cpu().numpy().copy(),
            "root_positions": positions[:, session.skeleton.root_idx].copy()}
        if motion.foot_contacts is not None:
            reference["foot_contacts"] = motion.foot_contacts.detach().cpu().numpy().copy()
        previous = getattr(motion, "bbs_reference_channels", None)
        if previous is not None and previous["posed_joints"].shape == positions.shape:
            # Restoring/overlaying a reference must not numerically rederive its
            # untouched local rotations. Repeated FK inversion can drift and
            # invalidate an otherwise unchanged frozen-range fingerprint.
            if "local_rot_mats" in previous and "global_rot_mats" in previous:
                unchanged = np.all(rotations == previous["global_rot_mats"], axis=(1, 2, 3))
                reference["local_rot_mats"][unchanged] = previous["local_rot_mats"][unchanged]
            delta = reference["root_positions"] - previous["root_positions"]
            if "smooth_root_pos" in previous:
                reference["smooth_root_pos"] = previous["smooth_root_pos"].copy() + delta
            if "global_root_heading" in previous:
                from kimodo.constraints import compute_global_heading
                reference["global_root_heading"] = previous["global_root_heading"].copy()
                changed = np.any(positions != previous["posed_joints"], axis=(1,2))
                if changed.any():
                    reference["global_root_heading"][changed] = compute_global_heading(
                        torch.as_tensor(positions[None, changed], device=self.device), session.skeleton)[0].cpu().numpy()
        validate_motion(reference)
        return reference, None

    @staticmethod
    def matches_candidate(motion, raw, index):
        positions = motion.joints_pos.detach().cpu().numpy()
        rotations = motion.joints_rot.detach().cpu().numpy()
        if positions.shape != raw["posed_joints"][index].shape: return False
        delta = positions - raw["posed_joints"][index]
        expected = np.zeros_like(delta)
        expected[..., 0] = delta[0, 0, 0]
        return np.allclose(rotations, raw["global_rot_mats"][index], atol=1e-6, rtol=0) and np.allclose(delta, expected, atol=1e-5, rtol=0)

    @staticmethod
    def _freeze_binding_signature(binding):
        """Keep only source identity fields relevant to a frozen range.

        The import payload also contains fit diagnostics and transient paths.  Those
        values may change when the bridge is restarted, so they must not make a valid
        freeze unusable.  Film, actor, source ticks and the project revision are the
        fields that determine which BBS interval the frozen poses came from.
        """
        if not isinstance(binding, dict) or "source" not in binding:
            return None
        source = binding.get("source")
        if not isinstance(source, dict):
            return None
        result = {
            "id": binding.get("id"),
            "film_id": source.get("film_id"),
            "actor_id": source.get("actor_id"),
            "start_tick": source.get("start_tick"),
            "end_tick": source.get("end_tick"),
            "project_id": binding.get("project_id"),
            "edit_revision": binding.get("edit_revision"),
            "project_range": list(binding.get("project_range", [])),
        }
        return result if all(value is not None for value in result.values()) else None

    def _make_freeze_source(self, session, reference):
        ranges = [list(pair) for pair in session.bbs_frozen_ranges]
        mask = range_mask(ranges, len(reference["posed_joints"]))
        return {
            "schema": "bbs-kimodo-freeze-source/1",
            "project_id": session.bbs_project_id,
            "edit_revision": int(session.bbs_edit_revision),
            "frames": int(len(reference["posed_joints"])),
            "ranges": ranges,
            "reference_sha256": masked_motion_digest(reference, mask),
            "binding": self._freeze_binding_signature(
                self.import_sources.get(session.client.client_id) or {}),
        }

    def _verify_freeze_source(self, session, reference, binding):
        """Reject stale protected frames before sending a new native request."""
        provenance = getattr(session, "bbs_freeze_source", None)
        if provenance is None or not session.bbs_frozen_ranges:
            return
        if provenance.get("project_id") != session.bbs_project_id:
            raise ValueError("冻结所属工程已改变，请重新冻结区间")
        if provenance.get("frames") != len(reference["posed_joints"]):
            raise ValueError("冻结动作长度已改变，请解除冻结后重新冻结")
        ranges = [list(pair) for pair in session.bbs_frozen_ranges]
        if provenance.get("ranges") != ranges:
            raise ValueError("冻结区间已改变，请重新冻结")
        mask = range_mask(ranges, len(reference["posed_joints"]))
        current = masked_motion_digest(reference, mask)
        if current != provenance.get("reference_sha256"):
            raise ValueError("冻结来源动作已改变；请重新冻结，或先恢复保存的工程")
        expected_binding = provenance.get("binding")
        current_binding = self._freeze_binding_signature(binding)
        if expected_binding != current_binding:
            raise ValueError("冻结来源区间已改变；请重新载入来源并重新冻结")

    def install_workflow_ui(self, client):
        session = self.client_sessions[client.client_id]
        session.bbs_frozen_ranges = []
        session.bbs_freeze_reference = None
        session.bbs_freeze_source = None
        session.bbs_freeze_visuals = []
        session.bbs_preview_fps = 30
        session.bbs_project_id = uuid.uuid4().hex
        session.bbs_edit_revision = 0
        session.bbs_source_bindings = []
        # Recover the bounded durable history when a browser reconnects or the editor
        # service is restarted.  A saved .kimodo project's history can still replace it
        # later through restore_project().
        session.bbs_candidate_history = self._candidate_store_entries()
        session.bbs_candidate_selected = 0
        session.bbs_contact_lock = False
        session.bbs_contact_strength = .75
        with client.gui.add_folder("工程与局部编辑", order=-99, expand_by_default=False):
            path = client.gui.add_text("工程路径（.kimodo）", initial_value=str(Path("runtime/editor-projects/project.kimodo").resolve()))
            save = client.gui.add_button("保存完整工程")
            load = client.gui.add_button("恢复完整工程")
            overwrite = client.gui.add_checkbox("允许恢复工程覆盖当前时间轴", initial_value=False)
            begin = client.gui.add_number("编辑起始帧", initial_value=0, min=0, max=1799, step=1)
            end = client.gui.add_number("编辑结束帧（包含）", initial_value=29, min=0, max=1799, step=1)
            freeze = client.gui.add_button("冻结所选区间")
            thaw = client.gui.add_button("解除全部冻结")
            local = client.gui.add_checkbox("仅重生成所选区间", initial_value=False)
            active = client.gui.add_dropdown("工程写回区间", options=("无绑定",), initial_value="无绑定")
            session.bbs_binding_control = active
            @active.on_update
            def _binding(_event):
                binding=next((b for b in session.bbs_source_bindings if b["id"]==active.value),None)
                if binding is not None:
                    self.import_sources[client.client_id]=copy.deepcopy(binding)
                    local.value=True
                    begin.value,end.value=binding["project_range"]
                    status.content=f"写回：{binding['source']['film_id']} / {binding['source']['actor_id']}，tick {binding['source']['start_tick']}～{binding['source']['end_tick']}"
            session.bbs_region_controls = (local, begin, end)
            context = client.gui.add_number("前后参考上下文帧数", initial_value=30, min=0, max=120, step=1)
            transition = client.gui.add_number("区间内接缝过渡帧数", initial_value=0, min=0, max=60, step=1)
            contact_lock = client.gui.add_checkbox("生成后脚掌接触锁定", initial_value=False)
            contact_strength = client.gui.add_number("脚掌锁定强度", initial_value=.75, min=0., max=1., step=.05)
            session.bbs_range_controls = (context, transition)
            session.bbs_contact_controls = (contact_lock, contact_strength)
            session.bbs_range_visuals = []
            for control in (context, transition, begin, end, local, active):
                control.on_update(lambda _event: self.refresh_range_visuals(session))
            @contact_lock.on_update
            def _contact_lock(_event): session.bbs_contact_lock = bool(contact_lock.value)
            @contact_strength.on_update
            def _contact_strength(_event): session.bbs_contact_strength = float(contact_strength.value)
            client.gui.add_markdown("上下文读取已有工程的前后动作，仅作为生成参考，不扩大写回区间。过渡区在时间轴标示，0 关闭；过渡在区间内混合原动作的根与局部旋转，再重算骨架，首末和冻结区保持。此操作不自动锁定脚掌接触。")
            client.gui.add_markdown("帧从 0 开始，首末帧均包含。冻结捕获当前选定动作；原生 AI 使用冻结姿势作为条件，后处理后再精确保留冻结帧。局部模式保留区间外动作，总帧数须保持不变。接缝数据用于诊断，不代表观感评分。脚掌锁定只在模型提供接触标签时生效，分别参考脚跟、脚趾和脚趾端，限制水平根位移，不修改旋转或执行 IK；保护帧前后不会串用接触锚点。")
            status = client.gui.add_markdown("尚无冻结区间。")
            session.bbs_workflow_status = status
            @freeze.on_click
            def _freeze(_event):
                try:
                    with self._encoding_lock, self._generation_lock:
                        reference, _ = self.selected_reference(client.client_id)
                        pair = [int(begin.value), int(end.value)]
                        range_mask([pair], len(reference["posed_joints"]))
                        # Preserve existing frozen data when adding a second range.
                        if session.bbs_freeze_reference is not None:
                            self._verify_freeze_source(
                                session, reference,
                                self.import_sources.get(client.client_id) or {})
                            previous = session.bbs_freeze_reference
                            if len(previous["posed_joints"]) != len(reference["posed_joints"]):
                                raise ValueError("动作长度改变，请先解除全部冻结")
                            ids = np.flatnonzero(range_mask(session.bbs_frozen_ranges, len(previous["posed_joints"])))
                            for k in reference:
                                if k in previous: reference[k][ids] = previous[k][ids]
                        session.bbs_freeze_reference = reference
                        session.bbs_frozen_ranges.append(pair)
                        session.bbs_freeze_source = self._make_freeze_source(session, reference)
                        self.refresh_freeze_visuals(session)
                        binding = session.bbs_freeze_source.get("binding")
                        suffix = "，已绑定当前来源区间" if binding is not None else "，来源为当前工程动作"
                        status.content = "已冻结区间：" + str(session.bbs_frozen_ranges) + suffix
                except Exception as error: status.content = "冻结失败：" + str(error)
            @thaw.on_click
            def _thaw(_event):
                with self._encoding_lock, self._generation_lock:
                    session.bbs_frozen_ranges = []
                    session.bbs_freeze_reference = None
                    session.bbs_freeze_source = None
                    self.refresh_freeze_visuals(session)
                    status.content = "已解除全部冻结。"
            @save.on_click
            def _save(_event):
                try:
                    with self._encoding_lock, self._generation_lock, session.timeline_data["keyframe_update_lock"]:
                        saved = save_project(path.value, self.capture_project(client.client_id))
                    status.content = "工程已保存：`" + str(saved) + "`"
                except Exception as error: status.content = "保存失败：" + str(error)
            @load.on_click
            def _load(_event):
                if not overwrite.value:
                    status.content = "恢复失败：请先勾选允许恢复工程覆盖当前时间轴"
                    return
                try:
                    state = load_project(path.value)
                    self.validate_project_state(state, session)
                    with self._encoding_lock, self._generation_lock:
                        if session.edit_mode: raise ValueError("请先退出姿势编辑")
                        backup = self.capture_project(client.client_id)
                        try: self.restore_project(client, state)
                        except Exception:
                            self.restore_project(client, backup)
                            raise
                    overwrite.value = False
                    status.content = "完整工程已恢复，可直接预览、发送或继续编辑生成。"
                except Exception as error: status.content = "恢复失败：" + str(error)
        with client.gui.add_folder("预览性能", order=-98, expand_by_default=False):
            preview_fps = client.gui.add_dropdown("预览刷新率", options=("15 FPS", "30 FPS", "60 FPS"), initial_value="30 FPS")
            current = client.gui.add_checkbox("只显示当前帧的约束骨架", initial_value=True)
            client.gui.add_markdown("预览刷新率只影响网页播放，生成、导出和游戏烘焙精度保持原设置。低刷新率播放按真实时间跳帧；暂停拖动仍显示指定帧。")
            @preview_fps.on_update
            def _fps(_event): session.bbs_preview_fps = int(preview_fps.value.split()[0])
            @current.on_update
            def _current(_event):
                session.show_only_current_constraint = current.value
                self._apply_constraint_overlay_visibility(session)
            session.show_only_current_constraint = True
            self._apply_constraint_overlay_visibility(session)

        with client.gui.add_folder("候选历史", order=-97, expand_by_default=False):
            candidate = client.gui.add_dropdown("候选历史", options=("当前生成",), initial_value="当前生成")
            restore = client.gui.add_button("恢复历史候选")
            clear = client.gui.add_button("清除候选历史")
            history_status = client.gui.add_markdown("尚无候选历史。")
            session.bbs_candidate_control = candidate
            session.bbs_candidate_status = history_status
            @candidate.on_update
            def _candidate(_event):
                labels = tuple(candidate.options)
                session.bbs_candidate_selected = labels.index(candidate.value) if candidate.value in labels else 0
            @restore.on_click
            def _restore(_event):
                try:
                    selected = int(getattr(session, "bbs_candidate_selected", 0))
                    if selected <= 0:
                        raise ValueError("请选择一条历史候选")
                    with self._encoding_lock, self._generation_lock:
                        self.restore_candidate_history(client, selected - 1)
                except Exception as error:
                    history_status.content = "恢复失败：" + str(error)
            @clear.on_click
            def _clear(_event):
                session.bbs_candidate_history = []
                session.bbs_candidate_selected = 0
                store = getattr(self, "candidate_store", None)
                if store is not None:
                    try:
                        store.clear()
                    except Exception:
                        pass
                self._refresh_candidate_history(session)
                history_status.content = "候选历史已清除。"
            self._refresh_candidate_history(session)

    def refresh_freeze_visuals(self, session):
        for identity in session.bbs_freeze_visuals: session.client.timeline.remove_interval(identity)
        if not hasattr(session, "bbs_freeze_track"):
            session.bbs_freeze_track = session.client.timeline.add_track("冻结区间", color=(90,160,220), height_scale=.75)
        session.bbs_freeze_visuals = [session.client.timeline.add_interval(session.bbs_freeze_track, a, b, locked=True) for a,b in session.bbs_frozen_ranges]

    def refresh_range_visuals(self, session):
        from range_transition import range_plan
        if not hasattr(session, "bbs_range_controls"): return
        for identity in session.bbs_range_visuals: session.client.timeline.remove_interval(identity)
        session.bbs_range_visuals = []
        if not hasattr(session, "bbs_context_track"):
            session.bbs_context_track=session.client.timeline.add_track("生成参考上下文", color=(130,150,180), height_scale=.6)
            session.bbs_transition_track=session.client.timeline.add_track("接缝过渡区", color=(230,150,60), height_scale=.6)
        local,begin,end=session.bbs_region_controls
        if not local.value: return
        try:
            plan=range_plan([int(begin.value),int(end.value)],session.max_frame_idx+1,
                int(session.bbs_range_controls[0].value),int(session.bbs_range_controls[1].value))
        except ValueError: return
        session.bbs_range_visuals.append(session.client.timeline.add_interval(session.bbs_context_track,*plan["context_range"],locked=True))
        for pair in plan["transition_ranges"]:
            session.bbs_range_visuals.append(session.client.timeline.add_interval(session.bbs_transition_track,*pair,locked=True))

    def capture_project(self, client_id):
        session = self.client_sessions[client_id]
        reference, candidate = self.selected_reference(client_id)
        timeline = session.timeline_data
        names = {v:k for k,v in timeline["tracks_ids"].items()}
        entries = []
        for kind in ("keyframes", "intervals"):
            for identity, value in timeline[kind].items():
                name = names[value["track_id"]]
                a = value["frame"] if kind=="keyframes" else value["start_frame_idx"]
                b = a if kind=="keyframes" else value["end_frame_idx"]
                track = session.constraints["End-Effectors" if name in EE else name]
                joint_names = None
                if name in EE:
                    joint_names = next((list(joints) for key,joints in track.frame2keyid[a] if key==identity), None)
                    if joint_names is None: raise ValueError("手脚约束关联数据缺失")
                entries.append({"kind":kind, "name":name, "start":a, "end":b, "joint_names":joint_names,
                    "poses":[copy.deepcopy(track.keyframes[i]) for i in range(a,b+1)],
                    "locked":value.get("locked",False), "opacity":value.get("opacity",1.)})
        local, begin, end = session.bbs_region_controls
        history = copy.deepcopy(getattr(session, "bbs_candidate_history", []))
        return {"model":"kimodo-soma-rp-v1", "fps":30, "reference":reference,
            "project_id":session.bbs_project_id,"edit_revision":session.bbs_edit_revision,
            "source_bindings":copy.deepcopy(session.bbs_source_bindings),
            "generated":copy.deepcopy(self.generated.get(client_id)) if candidate is not None else None,
            "candidate":candidate, "bbs_import":copy.deepcopy(self.import_sources.get(client_id)),
            "candidate_history":history,
            "prompts":[{"text":p.text,"start":p.start_frame,"end":p.end_frame} for p in session.client.timeline._prompts.values()],
            "entries":entries, "preserve_rotations":getattr(session.constraints["Full-Body"],"preserve_rotations",False),
            "dense_path":session.constraints["2D Root"].dense_path,
            "settings":{k:getattr(session.gui_elements,k).value for k in SETTINGS},
            "frame":session.frame_idx, "frozen_ranges":copy.deepcopy(session.bbs_frozen_ranges),
            "freeze_reference":copy.deepcopy(session.bbs_freeze_reference),
            "freeze_source":copy.deepcopy(getattr(session, "bbs_freeze_source", None)),
            "region":[local.value,int(begin.value),int(end.value)],
            "range_options":[int(c.value) for c in session.bbs_range_controls],
            "contact_options":[bool(session.bbs_contact_lock), float(session.bbs_contact_strength)]}

    def validate_project_state(self, state, session):
        from edit_range import validate_project_bindings
        validate_project_bindings(state)
        context,transition=state.get("range_options",[30,0])
        if type(context) is not int or not 0<=context<=120 or type(transition) is not int or not 0<=transition<=60:
            raise ValueError("工程上下文或过渡设置无效")
        if state["model"]!="kimodo-soma-rp-v1" or state["fps"]!=30: raise ValueError("工程模型或帧率不兼容")
        if state.get("freeze_reference") is not None:
            validate_motion(state["freeze_reference"])
            range_mask(state["frozen_ranges"], len(state["freeze_reference"]["posed_joints"]))
            freeze_source = state.get("freeze_source")
            if freeze_source is not None:
                if freeze_source.get("schema") != "bbs-kimodo-freeze-source/1":
                    raise ValueError("冻结来源记录版本不受支持")
                if freeze_source.get("frames") != len(state["freeze_reference"]["posed_joints"]):
                    raise ValueError("冻结来源记录与动作长度不一致")
                if freeze_source.get("ranges") != [list(pair) for pair in state["frozen_ranges"]]:
                    raise ValueError("冻结来源记录与冻结区间不一致")
                mask = range_mask(state["frozen_ranges"], freeze_source["frames"])
                if freeze_source.get("reference_sha256") != masked_motion_digest(state["freeze_reference"], mask):
                    raise ValueError("冻结来源指纹校验失败，请重新保存工程")
                if freeze_source.get("project_id") != state.get("project_id"):
                    raise ValueError("冻结来源所属工程不一致")
                if type(freeze_source.get("edit_revision")) is not int or freeze_source["edit_revision"] < 0:
                    raise ValueError("冻结来源版本无效")
        elif state["frozen_ranges"]: raise ValueError("冻结区间缺少动作")
        elif state.get("freeze_source") is not None:
            raise ValueError("冻结来源记录缺少冻结动作")
        prompts = sorted(state["prompts"], key=lambda p:p["start"])
        if not prompts or prompts[0]["start"]!=0 or prompts[-1]["end"]>=1800: raise ValueError("工程提示词区间无效")
        for i,p in enumerate(prompts):
            if not isinstance(p["text"],str) or any(type(p[k]) is not int for k in ("start","end")) or p["end"]-p["start"]+(i==len(prompts)-1)<15:
                raise ValueError("工程提示词至少 15 帧")
            if i and p["start"]!=prompts[i-1]["end"]: raise ValueError("工程提示词时间不连续")
        for entry in state["entries"]:
            if entry["name"] not in session.timeline_data["tracks_ids"] or entry["kind"] not in ("keyframes","intervals"):
                raise ValueError("未知工程轨道")
            a,b=entry["start"],entry["end"]
            range_mask([[a,b]],1800)
            if len(entry["poses"])!=b-a+1: raise ValueError("约束区间数据不完整")
            for pose in entry["poses"]:
                arrays = [pose] if entry["name"]=="2D Root" else [pose["joints_pos"],pose["joints_rot"]]
                expected = [(3,)] if entry["name"]=="2D Root" else [(77,3),(77,3,3)]
                if any(np.asarray(v).shape!=shape or not np.isfinite(v).all() for v,shape in zip(arrays,expected)):
                    raise ValueError("工程约束姿势无效")
        if state["generated"] is not None:
            raw,_ = state["generated"]
            i=state["candidate"]
            if type(i) is not int or not 0<=i<len(raw["posed_joints"]): raise ValueError("工程候选索引无效")
            if any(not np.array_equal(v,raw[k][i]) for k,v in state["reference"].items()): raise ValueError("工程候选与当前动作不一致")
        history = state.get("candidate_history", [])
        if not isinstance(history, list) or len(history) > MAX_CANDIDATE_HISTORY:
            raise ValueError("工程候选历史数量无效")
        ids = set()
        for entry in history:
            if not isinstance(entry, dict) or not isinstance(entry.get("id"), str) or not entry["id"] or entry["id"] in ids:
                raise ValueError("工程候选历史标识无效")
            ids.add(entry["id"])
            if type(entry.get("created")) is not int or not isinstance(entry.get("metadata"), dict):
                raise ValueError("工程候选历史元数据无效")
            self._canonical_batched_motion(entry.get("raw", {}))
        contact = state.get("contact_options", [False, .75])
        if (not isinstance(contact, list) or len(contact) != 2 or type(contact[0]) is not bool
                or not isinstance(contact[1], (int, float)) or not np.isfinite(contact[1]) or not 0 <= contact[1] <= 1):
            raise ValueError("工程脚掌锁定设置无效")
        for k,v in state["settings"].items():
            if k not in SETTINGS or not isinstance(v,(bool,int,float)) or not np.isfinite(v): raise ValueError("工程生成设置无效")
            h=getattr(session.gui_elements,k)
            low,high=getattr(h,"min",None),getattr(h,"max",None)
            if (low is not None and v<low) or (high is not None and v>high): raise ValueError("工程生成设置超范围")

    def clear_editor_state(self, session):
        timeline=session.timeline_data
        session.playing=False
        for timer in timeline["keyframe_move_timers"].values(): timer.cancel()
        timeline["keyframe_move_timers"].clear()
        timeline["pending_keyframe_moves"].clear()
        if timeline.get("dense_path_after_release_timer"): timeline["dense_path_after_release_timer"].cancel()
        for track in session.constraints.values(): track.clear()
        session.client.timeline.clear_keyframes()
        session.client.timeline.clear_intervals()
        timeline["keyframes"].clear(); timeline["intervals"].clear()
        self.clear_motions(session.client.client_id)
        session.client.timeline.clear_prompts()
        session.edit_mode_snapshot=None; session.undo_drag_snapshot=None

    @staticmethod
    def reset_generation_controls(session):
        gui = session.gui_elements
        for name in ("gui_generate_button", "gui_edit_constraint_button", "gui_snap_to_constraint_button",
                     "gui_load_example_button", "gui_save_example_button", "gui_save_motion_button",
                     "gui_download_button", "gui_save_constraints_button"):
            control = getattr(gui, name, None)
            if control is not None:
                control.disabled = False
        gui.gui_generate_button.label = "Generate"
        session.client.timeline.enable_constraints()

    def restore_project(self, client, state):
        import torch
        session=self.client_sessions[client.client_id]
        with session.timeline_data["keyframe_update_lock"], client.atomic():
            self.clear_editor_state(session)
            session.frame_idx=0
            session.bbs_project_id=state.get("project_id",uuid.uuid4().hex)
            session.bbs_edit_revision=state.get("edit_revision",0)
            session.bbs_source_bindings=copy.deepcopy(state.get("source_bindings",[]))
            session.max_frame_idx=max(len(state["reference"]["posed_joints"])-1,max(p["end"] for p in state["prompts"]))
            session.cur_duration=(session.max_frame_idx+1)/30
            session.bbs_duration_label.content=f"总时长：{session.cur_duration:.2f} 秒"
            client.timeline._min_prompt_duration=14
            client.timeline._max_prompt_duration=300
            ref=state["reference"]
            self.add_character_motion(client,session.skeleton,torch.as_tensor(ref["posed_joints"],device=self.device),
                torch.as_tensor(ref["global_rot_mats"],device=self.device),
                torch.as_tensor(ref["foot_contacts"],device=self.device) if "foot_contacts" in ref else None)
            next(iter(session.motions.values())).bbs_reference_channels = copy.deepcopy(ref)
            for p in state["prompts"]: client.timeline.add_prompt(p["text"],p["start"],p["end"])
            for e in state["entries"]:
                name=e["name"]; track_id=session.timeline_data["tracks_ids"][name]
                a,b=e["start"],e["end"]; single=e["kind"]=="keyframes"
                identity=client.timeline.add_keyframe(track_id,a,locked=e["locked"],opacity=e["opacity"]) if single else client.timeline.add_interval(track_id,a,b,locked=e["locked"],opacity=e["opacity"])
                value={"track_id":track_id,"locked":e["locked"],"opacity":e["opacity"],"value":None}
                value.update({"frame":a} if single else {"start_frame_idx":a,"end_frame_idx":b})
                session.timeline_data[e["kind"]][identity]=value
                track=session.constraints["End-Effectors" if name in EE else name]
                poses=e["poses"]
                if name=="2D Root": args=[np.stack(poses)]
                else: args=[np.stack([p["joints_pos"] for p in poses]),np.stack([p["joints_rot"] for p in poses])]
                if single: args=[v[0] for v in args]
                if name in EE:
                    joint,eff=EE[name]
                    # Actual joint subset saved from the native per-id association.
                    args.extend((e["joint_names"],eff))
                (track.add_keyframe(identity,a,*args) if single else track.add_interval(identity,a,b,*args))
            session.constraints["Full-Body"].preserve_rotations=state["preserve_rotations"]
            session.constraints["2D Root"].set_dense_path(state["dense_path"])
            session.gui_elements.gui_dense_path_checkbox.value = state["dense_path"]
            for k,v in state["settings"].items(): getattr(session.gui_elements,k).value=v
            if state["generated"] is None: self.generated.pop(client.client_id,None)
            else: self.generated[client.client_id]=state["generated"]
            session.bbs_candidate_history = copy.deepcopy(state.get("candidate_history", []))
            self._persist_candidate_history(session.bbs_candidate_history)
            session.bbs_candidate_selected = 0
            self._refresh_candidate_history(session)
            contact = state.get("contact_options", [False, .75])
            session.bbs_contact_lock, session.bbs_contact_strength = bool(contact[0]), float(contact[1])
            if hasattr(session, "bbs_contact_controls"):
                session.bbs_contact_controls[0].value = session.bbs_contact_lock
                session.bbs_contact_controls[1].value = session.bbs_contact_strength
            if state["bbs_import"] is None: self.import_sources.pop(client.client_id,None)
            else: self.import_sources[client.client_id]=state["bbs_import"]
            self.refresh_binding_control(session)
            session.bbs_frozen_ranges=state["frozen_ranges"]
            session.bbs_freeze_reference=state["freeze_reference"]
            session.bbs_freeze_source=copy.deepcopy(state.get("freeze_source"))
            if session.bbs_freeze_reference is not None and session.bbs_freeze_source is None:
                # Projects written before 0.5.7 did not contain provenance.  Seed a
                # snapshot from their exact saved freeze so the next edit is guarded.
                session.bbs_freeze_source=self._make_freeze_source(session, session.bbs_freeze_reference)
            self.refresh_freeze_visuals(session)
            local,begin,end=session.bbs_region_controls
            local.value,begin.value,end.value=state["region"]
            for control,value in zip(session.bbs_range_controls,state.get("range_options",[30,0])): control.value=value
            self.refresh_range_visuals(session)
            self.reset_generation_controls(session)
            self.set_frame(client.client_id,min(state["frame"],len(ref["posed_joints"])-1))

    def refresh_binding_control(self,session):
        control=session.bbs_binding_control
        ids=tuple(b["id"] for b in session.bbs_source_bindings) or ("无绑定",)
        control.options=ids
        current=self.import_sources.get(session.client.client_id) or {}
        control.value=current.get("id") if current.get("id") in ids else ids[-1]

    def run(self):
        """Use monotonic playback; slow browsers skip frames instead of slowing time."""
        deadlines={}
        while True:
            now=time.monotonic()
            poll_inbox = getattr(self, "refresh_bbs_inboxes", None)
            if poll_inbox is not None:
                poll_inbox()
            for client_id,session in list(self.client_sessions.items()):
                if not session.playing:
                    deadlines.pop(client_id,None)
                    continue
                if client_id not in deadlines:
                    deadlines[client_id]=(float(session.frame_idx),now,now,session.frame_idx)
                cursor,previous,last_sent,frame_sent=deadlines[client_id]
                if session.frame_idx!=frame_sent: cursor=float(session.frame_idx)
                cursor=(cursor+(now-previous)*session.model_fps*session.playback_speed)%(session.max_frame_idx+1)
                if now-last_sent < 1/session.bbs_preview_fps:
                    deadlines[client_id]=(cursor,now,last_sent,frame_sent)
                    continue
                frame=int(cursor)
                deadlines[client_id]=(cursor,now,now,frame)
                if frame!=session.frame_idx:
                    with session.client.atomic(): self.set_frame(client_id,frame)
            # Idle editor does not allocate CUDA tensors or re-send unchanged poses.
            time.sleep(.008 if deadlines else .05)

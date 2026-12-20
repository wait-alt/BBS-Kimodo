package com.waitye.bbskimodo;

import java.nio.file.Path;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import mchorse.bbs_mod.BBSModClient;
import mchorse.bbs_mod.cubic.data.model.Model;
import mchorse.bbs_mod.cubic.ModelInstance;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.l10n.keys.IKey;
import mchorse.bbs_mod.ui.film.UIFilmPanel;
import mchorse.bbs_mod.ui.framework.UIContext;
import mchorse.bbs_mod.ui.framework.elements.UISection;
import mchorse.bbs_mod.ui.framework.elements.buttons.UIButton;
import mchorse.bbs_mod.ui.framework.elements.buttons.UIToggle;
import mchorse.bbs_mod.ui.framework.elements.buttons.UIIcon;
import mchorse.bbs_mod.ui.framework.elements.input.UITrackpad;
import mchorse.bbs_mod.ui.framework.elements.input.text.UITextbox;
import mchorse.bbs_mod.ui.framework.elements.input.text.UITextarea;
import mchorse.bbs_mod.ui.framework.elements.input.text.utils.TextLine;
import mchorse.bbs_mod.ui.framework.elements.overlay.UIOverlay;
import mchorse.bbs_mod.ui.framework.elements.overlay.UITextareaOverlayPanel;
import mchorse.bbs_mod.ui.utils.UI;
import mchorse.bbs_mod.ui.utils.icons.Icons;
import net.minecraft.client.MinecraftClient;

public final class KimodoControls extends UISection {
    private static final Map<UIFilmPanel, Session> SESSIONS = new WeakHashMap<>();
    private static final Map<UIFilmPanel, java.lang.ref.WeakReference<KimodoControls>> CONTROLS = new WeakHashMap<>();
    static ScenePath path(UIFilmPanel panel) { return SESSIONS.computeIfAbsent(panel, unused -> new Session()).path; }
    static double duration(UIFilmPanel panel) { return SESSIONS.computeIfAbsent(panel, unused -> new Session()).duration; }
    private static final class MainPreviewEntry {
        final Replay owner;
        final MotionClip clip;
        final int origin;
        final KimodoNativeResult binding;
        final String version;
        final Object film;
        Object token;
        String metadata = null;
        java.util.List<KimodoTimelineModel.PromptStrip> strips = java.util.List.of();
        MainPreviewEntry(Replay owner, MotionClip clip, int origin, KimodoNativeResult binding, String version, Object film) {
            this.owner=owner;this.clip=clip;this.origin=origin;this.binding=binding;this.version=version;this.film=film;
        }
        boolean enabled(double tick) {
            if (binding==null || clip.editRange()==null || !"native-bbs".equals(clip.editRange().projectId())) return true;
            if (!(owner instanceof KimodoReplayAccess access)) return false;
            String current = access.kimodo$timelineData().get();
            if (!java.util.Objects.equals(current,metadata)) { strips=KimodoTimelineModel.fromJson(current).strips(); metadata=current; }
            return strips.stream().anyMatch(strip -> strip.previewEnabled() && strip.resultVersion().equals(version)
                && tick >= strip.startTick() && (tick < strip.endTick() || tick == binding.end()));
        }
    }
    private static final class Session {
        final Map<Replay, MainPreviewEntry> previews = new java.util.IdentityHashMap<>();
        final GenerationTask task = new GenerationTask();
        final Map<String,Boolean> folds = new java.util.HashMap<>();
        final ScenePath path = new ScenePath();
        final KimodoTimelineModel nativeTimeline = new KimodoTimelineModel();
        Replay nativeTimelineOwner;
        String nativeTimelineData;
        boolean transitionShortcut;
        String constraintSummary = "";
        boolean submittedPoses, submittedRoots;
        Replay nativeGenerationOwner;
        KimodoNativeResult nativeResult;
        boolean nativeStagePending;
        mchorse.bbs_mod.data.types.BaseType nativeGenerationRootData;
        Object nativeGenerationFilm;
        int nativeStripIndex;
        /** Indices participating in the currently running native strip request. */
        final java.util.List<Integer> nativeGenerationIndices = new java.util.ArrayList<>();
        String nativeGenerationTaskId = "";
        String nativeGenerationObservedState = "";
        /** The completed ordinary-generation task that has already been loaded into the
         * detached main-viewport preview. Native strips use their own binding path. */
        String autoPreviewTaskId = "";
        Replay generationOwner;
        int nativeGenerationStartTick;
        boolean nativeGenerationMode;
        GenerationOptions nativeGenerationOptions;
        boolean refreshingNativeTimeline;
        String endpoint = KimodoSettings.bridgeEndpoint.get(), file = "", health = KimodoText.text("disconnected");
        String editorEndpoint = KimodoSettings.editorEndpoint.get();
        boolean editorChecking, bridgeStarting;
        final Map<String,String> editorImports=new java.util.HashMap<>();
        double editorStart, editorDuration = KimodoSettings.returnTicks.get();
        double duration = 4, bakeInterval = KimodoSettings.bakeInterval.get(), continuationTransition = 10D / 30D;
        boolean originalSampling = KimodoSettings.originalSampling.get(), disableIK = KimodoSettings.disableIK.get(),
            keepEndReset = KimodoSettings.keepEndReset.get(), clearMappedKeys = KimodoSettings.clearMappedKeys.get(), replace;
        boolean followSourceRange = KimodoSettings.followSourceRange.get(), preserveFullBodyStyle = KimodoSettings.preserveFullBodyStyle.get(), fillMissingFullBodyKeys = KimodoSettings.fillMissingFullBodyKeys.get();
        boolean rootGizmo = KimodoSettings.rootGizmo.get();
        boolean continuation;
        boolean nativePoseConditions = KimodoSettings.nativePoseConditions.get(), nativeRootConditions = KimodoSettings.nativeRootConditions.get();
        float join = 6;
        MotionContinuation capture;
        int transition = 5;
        int seed = 42, steps = 50;
        boolean checking;
        com.google.gson.JsonObject healthData;
        String healthEndpoint;
    }
    private final UIFilmPanel panel;
    private final Session session;
    private final Supplier<Replay> selected;
    private final UIButton editorOpen, editorLoad, editorSend;
    private final UITrackpad editorStart, editorDuration;
    private final UITrackpad seed, steps;
    private final UITrackpad numSamples,textWeight,constraintWeight,transitionFrames,rootMargin;
    private final UIToggle cfg,upstreamPostprocess;
    private final UIButton candidatePrevious,candidateNext,candidatePreview,candidateAdopt,candidateCancel,candidateClear,candidateWindow;
    private final UITrackpad bakeInterval;
    private final UITrackpad nativeStripIndex, nativeStripStart, nativeStripEnd;
    private final UITextarea<TextLine> nativeStripPrompt;
    private String nativePromptDisplayed="";
    private final UIButton nativeGenerate, nativeTransition;
    private final UIButton nativeStripAdd, nativeStripDelete, nativeUnitCycle, nativeTrackViewCycle;
    private final UIToggle nativePoseConditions, nativeRootConditions;
    private final UIToggle rootGizmo;
    private final UIToggle originalSampling, disableIK, keepEndReset;
    private final UIToggle replace, clearMappedKeys;
    private final UIToggle rangeOverwrite, followSourceRange, preserveFullBodyStyle, fillMissingFullBodyKeys;
    private String reviewedRangeHash;
    private mchorse.bbs_mod.data.types.BaseType reviewedRootData;
    private String storedStripId;
    private final UITrackpad transition;
    private final UIButton validate, previewButton, applyButton, loadOriginalButton;
    private final KimodoGenerationProgress generationProgress;
    private final UIIcon cancel, load, health;
    private String status = "";
    private MotionClip staged;
    private MotionClip libraryPreviewClip;
    private boolean previewAfterStage;
    private mchorse.bbs_mod.utils.keyframes.KeyframeStyle stagedStyle;
    private Replay actor;
    /** Runtime-only direct preview token; no BBS keyframes are written. */
    private Object mainPreviewToken;
    private Object formData;
    private Object propertiesData;
    private int start;
    private boolean busy;
    private long revision;

    public KimodoControls(UIFilmPanel panel, Supplier<Replay> selected) {
        super(KimodoText.key("section"));
        this.panel = panel;
        this.selected = selected;
        this.session = SESSIONS.computeIfAbsent(panel, unused -> new Session());
        CONTROLS.put(panel, new java.lang.ref.WeakReference<>(this));
        this.editorOpen = new UIButton(KimodoText.key("editor_open"), button -> nativeEditor(false));
        this.editorLoad = new UIButton(KimodoText.key("editor_load"), button -> nativeEditor(true));
        this.editorOpen.tooltip(KimodoText.key("editor_hint"));
        this.editorLoad.tooltip(KimodoText.key("editor_load_hint"));
        this.editorStart = new UITrackpad(value -> session.editorStart = value).limit(0, 1000000).integer().increment(1);
        this.editorStart.setValue(session.editorStart);
        this.editorDuration = new UITrackpad(value -> session.editorDuration = value).limit(10, 200).integer().increment(1);
        this.editorDuration.setValue(session.editorDuration);
        this.editorStart.context(menu -> menu.action(Icons.TIME, KimodoText.key("cursor_fill"), () -> {
            if (!editorStart.isEnabled()) return;
            session.editorStart = panel.getCursor(); editorStart.setValue(session.editorStart);
        }));
        this.editorDuration.context(menu -> {
            menu.action(Icons.TIME, KimodoText.key("cursor_fill"), () -> {
                if (!editorDuration.isEnabled()) return;
                try {
                    EditorRangeTiming.seconds(panel.getCursor());
                    session.editorDuration = panel.getCursor(); editorDuration.setValue(session.editorDuration);
                } catch (IllegalArgumentException error) { status = KimodoText.text("cursor_value_invalid"); }
            });
            menu.action(Icons.TIME, KimodoText.key("cursor_duration"), () -> {
            if (!editorDuration.isEnabled()) return;
            try {
                session.editorDuration = EditorRangeTiming.durationToCursor(session.editorStart, panel.getCursor());
                editorDuration.setValue(session.editorDuration);
            } catch (IllegalArgumentException error) { status = KimodoText.text("cursor_duration_invalid"); }
            });
        });
        this.editorStart.tooltip(KimodoText.key("editor_start_hint"));
        this.editorDuration.tooltip(KimodoText.key("editor_duration_hint"));
        this.editorSend = new UIButton(KimodoText.key("editor_send"), button -> sendEditorRange());
        this.editorSend.tooltip(KimodoText.key("editor_send_hint"));
        this.nativeStripIndex = new UITrackpad(value -> {
            if (session.refreshingNativeTimeline) return;
            session.nativeStripIndex = Math.max(0, Math.min(value.intValue() - 1, session.nativeTimeline.strips().size() - 1));
            session.nativeTimeline.selectAdjacent(session.nativeStripIndex,false);
            refreshNativeStrip();
        }).limit(1, 64).integer();
        this.nativeStripStart = new UITrackpad(value -> updateNativeStripBounds(value, null)).limit(0, 1000000).increment(1);
        this.nativeStripEnd = new UITrackpad(value -> updateNativeStripBounds(null, value)).limit(0, 1000000).increment(1);
        this.nativeStripPrompt = new UITextarea<TextLine>(this::updateNativeStripPrompt) {
            @Override public boolean subTextInput(UIContext context) {
                String before=getText();boolean handled=super.subTextInput(context);if(!before.equals(getText()))updateNativeStripPrompt(getText());return handled;
            }
            @Override public boolean subKeyPressed(UIContext context) {
                String before=getText();boolean handled=super.subKeyPressed(context);if(!before.equals(getText()))updateNativeStripPrompt(getText());return handled;
            }
        }.background().wrap().padding(6);
        this.nativeStripPrompt.h(72);
        this.nativeStripPrompt.tooltip(KimodoText.key("strip_prompt_hint"));
        this.nativeGenerate = new UIButton(KimodoText.key("native_generate"), button -> generateNativeStrip(selected.get(),session.nativeStripIndex));
        this.nativeTransition = new UIButton(KimodoText.key("native_transition"), button -> generateNativeTransition(selected.get(),session.nativeStripIndex));
        this.nativeGenerate.h(26); this.nativeTransition.h(26);
        this.nativeTransition.tooltip(KimodoText.key("native_transition_hint"));
        this.nativeStripAdd = new UIButton(KimodoText.key("segment_add"), button -> addNativeStrip());
        this.nativeStripDelete = new UIButton(KimodoText.key("segment_delete"), button -> deleteNativeStrip());
        this.nativeUnitCycle = new UIButton(KimodoText.key("native_unit_cycle"), button -> cycleNativeUnit());
        this.nativeTrackViewCycle = new UIButton(KimodoText.key("native_track_view_cycle"), button -> cycleNativeTrackView());
        this.nativePoseConditions = new UIToggle(KimodoText.key("native_pose_conditions"), session.nativePoseConditions, toggle -> {
            session.nativePoseConditions = toggle.getValue(); KimodoSettings.nativePoseConditions.set(toggle.getValue());
        });
        this.nativeRootConditions = new UIToggle(KimodoText.key("native_root_conditions"), session.nativeRootConditions, toggle -> {
            session.nativeRootConditions = toggle.getValue(); KimodoSettings.nativeRootConditions.set(toggle.getValue());
        });
        this.rootGizmo = new UIToggle(KimodoText.key("root_gizmo"), session.rootGizmo,
            toggle -> { session.rootGizmo = toggle.getValue(); KimodoSettings.rootGizmo.set(toggle.getValue()); });
        this.rootGizmo.tooltip(KimodoText.key("root_gizmo_hint"));
        nativePoseConditions.tooltip(KimodoText.key("native_conditions_hint"));
        nativeRootConditions.tooltip(KimodoText.key("native_conditions_hint"));
        this.seed = new UITrackpad(value -> { session.seed = value.intValue(); updateGenerationOptions("seed"); }).limit(0, Integer.MAX_VALUE).integer();
        this.seed.setValue(session.seed);
        this.steps = new UITrackpad(value -> { session.steps = value.intValue(); updateGenerationOptions("steps"); }).limit(10, 200).integer();
        this.steps.setValue(session.steps);
        this.numSamples=new UITrackpad(v -> updateGenerationOptions("numSamples")).limit(1,10).integer();
        this.textWeight=new UITrackpad(v -> updateGenerationOptions("textWeight")).limit(0,5).increment(.1);
        this.constraintWeight=new UITrackpad(v -> updateGenerationOptions("constraintWeight")).limit(0,5).increment(.1);
        this.transitionFrames=new UITrackpad(v -> updateGenerationOptions("transitionFrames")).limit(1,10).integer();
        this.rootMargin=new UITrackpad(v -> updateGenerationOptions("rootMargin")).limit(0,Double.MAX_VALUE).increment(.01);
        this.cfg=new UIToggle(KimodoText.key("cfg"),true,t -> updateGenerationOptions("cfg"));
        this.upstreamPostprocess=new UIToggle(KimodoText.key("upstream_postprocess"),true,t -> updateGenerationOptions("upstreamPostprocess"));
        this.candidatePrevious=new UIButton(KimodoText.key("candidate_previous"),b -> selectCandidate(-1));
        this.candidateNext=new UIButton(KimodoText.key("candidate_next"),b -> selectCandidate(1));
        this.candidateWindow=new UIButton(IKey.raw("窗口预览 / 多候选对比"),b -> openCandidateWindow());
        this.candidatePreview=new UIButton(KimodoText.key("candidate_preview"),b -> previewCandidate());
        this.candidateAdopt=new UIButton(KimodoText.key("candidate_adopt"),b -> adoptCandidate());
        this.candidateCancel=new UIButton(KimodoText.key("candidate_cancel"),b -> cancelCandidatePreview());
        this.candidateClear=new UIButton(KimodoText.key("candidate_clear"),b -> clearCandidates());
        refreshNativeStrip();
        this.bakeInterval = new UITrackpad(value -> {
            session.bakeInterval = value;
            invalidateBake();
        }).limit(.25, 20).increment(.25);
        this.bakeInterval.setValue(session.bakeInterval);
        this.bakeInterval.tooltip(KimodoText.key("bake_interval_hint"));
        this.originalSampling = new UIToggle(KimodoText.key("original_sampling"), session.originalSampling, toggle -> {
            session.originalSampling = toggle.getValue();
            invalidateBake();
        });
        this.disableIK = new UIToggle(KimodoText.key("disable_ik"), session.disableIK, toggle -> {
            session.disableIK = toggle.getValue();
            invalidateBake();
        });
        this.disableIK.tooltip(KimodoText.key("disable_ik_hint"));
        this.keepEndReset = new UIToggle(KimodoText.key("keep_end_reset"), session.keepEndReset, toggle -> {
            session.keepEndReset = toggle.getValue();
            invalidateBake();
        });
        this.keepEndReset.tooltip(KimodoText.key("keep_end_reset_hint"));
        this.replace = new UIToggle(KimodoText.key("replace_interval"), session.replace, toggle -> {
            session.replace = toggle.getValue();
            invalidateBake();
        });
        this.replace.tooltip(KimodoText.key("replace_interval_hint"));
        this.clearMappedKeys = new UIToggle(KimodoText.key("clear_mapped_keys"), session.clearMappedKeys, toggle -> {
            session.clearMappedKeys = toggle.getValue(); invalidateBake();
        });
        this.clearMappedKeys.tooltip(KimodoText.key("clear_mapped_keys_hint"));
        this.followSourceRange = new UIToggle(KimodoText.key("follow_source_range"),session.followSourceRange,toggle -> {
            session.followSourceRange=toggle.getValue(); invalidateBake();
        });
        this.followSourceRange.tooltip(KimodoText.key("follow_source_range_hint"));
        this.preserveFullBodyStyle = new UIToggle(KimodoText.key("preserve_full_body_style"),session.preserveFullBodyStyle,toggle -> {
            session.preserveFullBodyStyle=toggle.getValue(); invalidateBake();
        });
        this.preserveFullBodyStyle.tooltip(KimodoText.key("preserve_full_body_style_hint"));
        this.fillMissingFullBodyKeys = new UIToggle(KimodoText.key("fill_missing_full_body_keys"), session.fillMissingFullBodyKeys, toggle -> {
            session.fillMissingFullBodyKeys = toggle.getValue(); invalidateBake();
        });
        this.fillMissingFullBodyKeys.tooltip(KimodoText.key("fill_missing_full_body_keys_hint"));
        this.rangeOverwrite = new UIToggle(KimodoText.key("range_overwrite"),false,toggle -> invalidateBake());
        this.rangeOverwrite.tooltip(KimodoText.key("range_overwrite_tip"));
        this.transition = new UITrackpad(value -> {
            session.transition = value.intValue();
            invalidateBake();
        }).limit(1, 100).integer();
        this.transition.setValue(session.transition);
        this.transition.tooltip(KimodoText.key("transition_hint"));
        this.generationProgress = new KimodoGenerationProgress(session.task::snapshot);
        this.cancel = new UIIcon(Icons.STOP, button -> session.task.cancel());
        this.cancel.tooltip(KimodoText.key("cancel_generation"));
        this.health = new UIIcon(Icons.SERVER, button -> health());
        this.health.tooltip(KimodoText.key("check_service"));
        UIIcon logs = new UIIcon(Icons.FILE, button -> logs());
        logs.tooltip(KimodoText.key("task_log"));
        this.load = new UIIcon(Icons.DOWNLOAD, button -> loadResult());
        this.load.tooltip(KimodoText.key("load_motion"));
        this.validate = new UIButton(KimodoText.key("validate"), button -> stage());
        this.previewButton = new UIButton(KimodoText.key("preview"), button -> preview());
        this.applyButton = new UIButton(KimodoText.key("apply"), button -> apply());
        this.loadOriginalButton = new UIButton(KimodoText.key("load_original"), button -> loadResult(true));
        this.loadOriginalButton.tooltip(KimodoText.key("load_original_hint"));
        var taskRow = UI.row(cancel, health, logs, load);
        UISection nativeTimeline = section("native_timeline", true);
        nativeTimeline.fields.add(new UIButton(IKey.raw("骨架适配器"),b -> KimodoRigEditor.open(getContext(),selected.get()!=null && selected.get().form.get() instanceof ModelForm f?f.model.get():null)), UI.label(this::nativeTimelineStatus).tooltip((IKey) this::nativeTimelineStatus),
            UI.row(nativeStripAdd, nativeStripDelete),
            UI.labelRow(KimodoText.key("segment_index"), nativeStripIndex),
            UI.labelRow(KimodoText.key("editor_start"), nativeStripStart),
            UI.labelRow(KimodoText.key("segment_end"), nativeStripEnd),
            UI.label(KimodoText.key("segment_prompt")), nativeStripPrompt,
            nativeGenerate, nativeTransition,
            new UIButton(KimodoText.key("constraint_report"), b -> showConstraints()),
            new mchorse.bbs_mod.ui.framework.elements.utils.UIText((IKey)() ->
                selected.get() == session.nativeGenerationOwner && !session.nativeGenerationIndices.isEmpty()
                    ? session.constraintSummary : "").updates(),
            new UIButton(IKey.raw("肢体冻结"),b -> openFreeze(selected.get(),session.nativeStripIndex)),
            new mchorse.bbs_mod.ui.framework.elements.utils.UIText((IKey)this::candidateStatus).updates().tooltip((IKey)this::candidateStatus),
            UI.row(candidatePrevious,candidateNext), UI.row(candidatePreview,candidateCancel),
            UI.row(candidateAdopt,candidateClear),candidateWindow,
            new UIButton(KimodoText.key("motion_library"),b -> openLibrary(selected.get(),session.nativeStripIndex)));
        UISection generation = section("generation_options", false);
        generation.fields.add(nativePoseConditions, nativeRootConditions,
            new mchorse.bbs_mod.ui.framework.elements.utils.UIText((IKey)this::generationOptionsStatus).updates(),
            new UIButton(KimodoText.key("generation_defaults"),b -> setGenerationOptions(GenerationOptions.defaults())),
            UI.labelRow(KimodoText.key("num_samples"),numSamples), cfg,
            UI.labelRow(KimodoText.key("text_weight"),textWeight),UI.labelRow(KimodoText.key("constraint_weight"),constraintWeight),
            UI.labelRow(KimodoText.key("transition_frames"),transitionFrames),upstreamPostprocess,
            UI.labelRow(KimodoText.key("root_margin"),rootMargin),
            UI.labelRow(KimodoText.key("seed"), seed), UI.labelRow(KimodoText.key("steps"), steps));
        UISection viewport = section("viewport_options", true);
        var skeletonWidth=new UITrackpad(v->KimodoSettings.skeletonWidth.set(v.floatValue())).limit(1,8);skeletonWidth.setValue(KimodoSettings.skeletonWidth.get());
        var nodeSize=new UITrackpad(v->KimodoSettings.skeletonNodeSize.set(v.floatValue())).limit(2,16);nodeSize.setValue(KimodoSettings.skeletonNodeSize.get());
        viewport.fields.add(rootGizmo,
            new UIToggle(KimodoText.key("constraint_view"),KimodoSettings.constraintView.get(),
                t -> KimodoSettings.constraintView.set(t.getValue())),
            new UIToggle(KimodoText.key("root_trajectory"),KimodoSettings.rootTrajectory.get(),t -> KimodoSettings.rootTrajectory.set(t.getValue())),
            new UIToggle(KimodoText.key("skeleton"),KimodoSettings.skeleton.get(),t -> KimodoSettings.skeleton.set(t.getValue())),
            new UIToggle(KimodoText.key("skeleton_ghosts"),KimodoSettings.skeletonGhosts.get(),t -> KimodoSettings.skeletonGhosts.set(t.getValue())),
            UI.labelRow(KimodoText.key("skeleton_width"),skeletonWidth),
            new UIToggle(KimodoText.key("skeleton_nodes"),KimodoSettings.skeletonNodes.get(),t->KimodoSettings.skeletonNodes.set(t.getValue())),
            new UIToggle(KimodoText.key("skeleton_nodes_fixed"),KimodoSettings.skeletonNodesFixed.get(),t->KimodoSettings.skeletonNodesFixed.set(t.getValue())),
            UI.labelRow(KimodoText.key("skeleton_node_size"),nodeSize),
            nativeUnitCycle, nativeTrackViewCycle);
        UISection baking = section("baking_options", false);
        baking.fields.add(originalSampling, UI.labelRow(KimodoText.key("bake_interval"), bakeInterval),
            clearMappedKeys, disableIK, keepEndReset, replace, UI.labelRow(KimodoText.key("transition"), transition),
            rangeOverwrite, UI.label(KimodoText.key("mapped_bake_hint")).tooltip(KimodoText.key("mapped_bake_hint")));
        UISection web = section("web_exchange", false);
        web.fields.add(new UIButton(KimodoText.key("start_editor"),b -> startService(true)),UI.row(editorOpen, editorLoad),
            UI.labelRow(KimodoText.key("editor_start"), editorStart),
            UI.labelRow(KimodoText.key("editor_duration"), editorDuration), editorSend);
        UISection importing = section("import_apply", false);
        importing.fields.add(followSourceRange, preserveFullBodyStyle, fillMissingFullBodyKeys,
            UI.label(this::targetStatus).tooltip((IKey)this::targetStatus), validate, UI.row(previewButton, applyButton));
        // File selection belongs beside its validation/apply actions, not service paths.
        fields.add(UI.label(KimodoText.key("panel_workflow")).tooltip(KimodoText.key("panel_workflow")),
            generationProgress, UI.label(this::taskStatus).tooltip((IKey)this::taskStatus),
            UI.label(() -> status).tooltip((IKey)() -> status), taskRow,
            loadOriginalButton, nativeTimeline, generation, viewport, importing, baking, web);
        title.h(18);
    }
    private UISection section(String key, boolean expanded) {
        var result = new UISection(KimodoText.key(key)).remember(session.folds,key,expanded);
        result.title.h(18);
        result.fields.column(4).stretch().vertical().height(22);
        return result;

    }
    private void setMotionFile(String path) {
        session.file = path == null ? "" : path;
        staged = null;
        revision++;
    }
    @Override
    public void render(UIContext context) {
        syncNativeTimeline();
        session.task.tick();
        handleNativeGenerationTask();
        autoLoadCompletedTask();
        restoreMainPreviews();
        var task = session.task.snapshot();
        editorOpen.setEnabled(!session.editorChecking && !task.active() && !busy);
        editorLoad.setEnabled(!session.editorChecking && !task.active() && !busy);
        editorSend.setEnabled(!session.editorChecking && !task.active() && !busy);
        editorStart.setEnabled(!session.editorChecking && !busy);
        editorDuration.setEnabled(!session.editorChecking && !busy);
        cancel.setEnabled(task.active());
        load.setEnabled(task.state().equals("complete") && task.manifestPath().isBlank() && !task.path().isBlank() && !busy);
        loadOriginalButton.setEnabled(task.state().equals("complete") && !task.originalPath().isBlank() && !busy);
        if(!session.checking && !KimodoSettings.bridgeEndpoint.get().equals(session.healthEndpoint))health();
        health.setEnabled(!session.checking);
        boolean routeIdle = !task.active() && !task.inFlight() && !busy && !session.bridgeStarting && !session.editorChecking;
        boolean nativeReady = routeIdle && !session.nativeTimeline.strips().isEmpty();
        nativeStripIndex.limit(1, Math.max(1, session.nativeTimeline.strips().size()));
        nativeStripIndex.setEnabled(nativeReady);
        nativeStripStart.setEnabled(nativeReady);
        nativeStripEnd.setEnabled(nativeReady);
        nativeStripPrompt.setEnabled(nativeReady);
        nativeStripDelete.setEnabled(nativeReady);
        nativeGenerate.setEnabled(nativeReady);
        nativeTransition.setEnabled(nativeReady);
        nativeStripAdd.setEnabled(routeIdle && session.nativeTimeline.strips().size() < 64);
        nativePoseConditions.setEnabled(routeIdle);
        nativeRootConditions.setEnabled(routeIdle);
        var currentStrip=currentStrip(); boolean optionsReady=nativeReady;
        numSamples.setEnabled(optionsReady); cfg.setEnabled(optionsReady);
        textWeight.setEnabled(optionsReady && cfg.getValue()); constraintWeight.setEnabled(optionsReady && cfg.getValue());
        
        transitionFrames.setEnabled(optionsReady);
        // Settings remain editable before connection; server preflight reports missing dependencies.
        upstreamPostprocess.setEnabled(optionsReady);
        rootMargin.setEnabled(optionsReady && upstreamPostprocess.getValue());
        boolean pending=nativeReady && currentStrip.pending()!=null;
        candidatePrevious.setEnabled(pending&&currentStrip.pending().candidates().size()>1);candidateNext.setEnabled(pending&&currentStrip.pending().candidates().size()>1);candidateClear.setEnabled(pending);
        boolean usable=pending && currentStrip.pending().candidates().get(currentStrip.pending().selected()).usable();
        candidateWindow.setEnabled(pending && currentStrip.pending().candidates().stream().anyMatch(CandidateBatch.Candidate::usable));candidatePreview.setEnabled(usable);candidateAdopt.setEnabled(usable&&!currentCandidateAdopted(currentStrip));candidateCancel.setEnabled(!busy);
        followSourceRange.setEnabled(!busy && !session.editorChecking);
        preserveFullBodyStyle.setEnabled(!busy && !session.editorChecking);
        fillMissingFullBodyKeys.setEnabled(!busy && !session.editorChecking);
        rangeOverwrite.setEnabled(!busy && session.followSourceRange);
        validate.setEnabled(!busy && !session.editorChecking);
        previewButton.setEnabled(staged != null && !busy);
        applyButton.setEnabled(staged != null && !busy);
        bakeInterval.setEnabled(!session.originalSampling && !busy);
        originalSampling.setEnabled(!busy);
        boolean bound=staged!=null && staged.editRange()!=null;
        disableIK.setEnabled(!busy && !bound);
        keepEndReset.setEnabled(!busy && !bound && !session.replace);
        replace.setEnabled(!busy && !bound && !session.continuation);
        clearMappedKeys.setEnabled(!busy && !bound && !session.replace && !session.continuation);
        transition.setEnabled(session.replace && !busy);
        super.render(context);
    }
    private String targetStatus() {
        if(staged!=null && staged.editRange()!=null) {
            var range=staged.editRange();
            return KimodoText.text("target_source",range.filmId(),range.actorId(),range.start(),range.end());
        }
        var target=selected.get();
        return session.followSourceRange ? KimodoText.text("target_follow_pending") :
            KimodoText.text("target_cursor",target==null ? "—" : target.getId(),panel.getCursor());
    }
    private String taskStatus() {
        var task = session.task.snapshot();
        if (!task.error().isEmpty()) return KimodoText.state(task.state()) + ": " + KimodoText.error(task.error());
        if (task.state().equals("idle")) return KimodoText.text("no_task");
        if (task.state().equals("complete")) {
            String correction = task.correctionStatus();
            if (!java.util.Set.of("applied", "disabled", "missing_contact_labels", "no_eligible_ankle_contact",
                "no_joint_improvement", "unavailable", "").contains(correction)) correction = "unknown";
            return KimodoText.text("ready", task.frames()) + (correction.isEmpty() ? "" : " / " + KimodoText.text("correction." + correction))
                + (task.pathErrorMeters() < 0 ? "" : " / " + KimodoText.text("path_result", String.format(java.util.Locale.ROOT, "%.3f", task.pathErrorMeters())));
        }
        return KimodoGenerationProgress.label(task)+" / "+task.elapsedSeconds()+" s";
    }
    private BakeSettings bakeSettings() { return bakeSettings(staged); }
    private BakeSettings bakeSettings(MotionClip clip) {
        boolean bound=clip!=null && clip.editRange()!=null;
        return new BakeSettings(session.originalSampling ? 0 : (float)session.bakeInterval,
            !bound && session.disableIK, !bound && session.keepEndReset);
    }
    private String newIKStatus() {
        var compat = NewIKCompat.runtime();
        return KimodoText.text("newik_status", compat.installed() ? compat.version : "—",
            KimodoText.text("newik." + compat.state(panel)));
    }
    private ImportSettings importSettings() {
        return importSettings(staged);
    }

    private void refreshNativeStrip() {
        var strips = session.nativeTimeline.strips();
        var current=currentStrip();
        KimodoMainPreview.retainCandidate(selected.get(),current==null?null:current.id());
        session.refreshingNativeTimeline = true;
        try {
            if (strips.isEmpty()) {
                nativeStripIndex.setValue(1);
                nativeStripStart.setValue(0);
                nativeStripEnd.setValue(40);
                nativePromptDisplayed="";nativeStripPrompt.setText("");
                return;
            }
            session.nativeStripIndex = Math.max(0, Math.min(session.nativeStripIndex, strips.size() - 1));
            var strip = strips.get(session.nativeStripIndex);
            nativeStripIndex.setValue(session.nativeStripIndex + 1);
            nativeStripStart.setValue(strip.startTick());
            nativeStripEnd.setValue(strip.endTick());
            nativePromptDisplayed=strip.prompt();nativeStripPrompt.setText(nativePromptDisplayed);
            refreshGenerationOptions(strip.options());
        } finally {
            session.refreshingNativeTimeline = false;
        }
    }

    private KimodoTimelineModel.PromptStrip currentStrip() {
        var strips=session.nativeTimeline.strips();
        return strips.isEmpty()?null:strips.get(Math.max(0,Math.min(session.nativeStripIndex,strips.size()-1)));
    }
    private void refreshGenerationOptions(GenerationOptions value) {
        if(numSamples==null) return;
        var o=value==null?GenerationOptions.defaults():value;
        numSamples.setValue(o.numSamples());cfg.setValue(o.cfg());textWeight.setValue(o.textWeight());constraintWeight.setValue(o.constraintWeight());
        transitionFrames.setValue(o.transitionFrames());upstreamPostprocess.setValue(o.postprocess());rootMargin.setValue(o.rootMargin());
        if(value!=null) {session.seed=o.seed();session.steps=o.steps();seed.setValue(o.seed());steps.setValue(o.steps());}
    }
    private boolean postprocessAvailable() {
        if(session.healthData==null || !KimodoSettings.bridgeEndpoint.get().equals(session.healthEndpoint)) return false;
        var options=session.healthData.get("generation_options");
        return options!=null && options.isJsonObject() && options.getAsJsonObject().has("postprocess_available")
            && options.getAsJsonObject().get("postprocess_available").isJsonPrimitive()
            && options.getAsJsonObject().getAsJsonPrimitive("postprocess_available").isBoolean()
            && options.getAsJsonObject().get("postprocess_available").getAsBoolean();
    }
    private String generationOptionsStatus() {
        return KimodoText.text(currentStrip()==null || currentStrip().options()==null?"generation_legacy":"generation_explicit")
            + (postprocessAvailable()?"":" · "+KimodoText.text("postprocess_check_connection"));
    }
    private void updateGenerationOptions(String field) {
        if(session.refreshingNativeTimeline || numSamples==null || rootMargin==null || upstreamPostprocess==null || !nativeEditIdle() || currentStrip()==null) return;
        try {
            var value=new GenerationOptions((int)numSamples.getValue(),cfg.getValue(),textWeight.getValue(),constraintWeight.getValue(),
                (int)transitionFrames.getValue(),upstreamPostprocess.getValue(),rootMargin.getValue(),session.seed,session.steps);
            var copy=new java.util.ArrayList<>(session.nativeTimeline.strips());
            for(int index:editIndices()) {
                var strip=copy.get(index);var original=strip.options()==null?GenerationOptions.defaults():strip.options();
                copy.set(index,strip.withOptions(original.withField(value,field)));
            }
            commitStripMetadata(copy);refreshNativeStrip();
        }
        catch(IllegalArgumentException error) { status=KimodoText.text("error",error.getMessage()); }
    }
    private void setGenerationOptions(GenerationOptions value) {
        if(!nativeEditIdle() || currentStrip()==null) return;
        var copy=new java.util.ArrayList<>(session.nativeTimeline.strips());
        for(int index : editIndices()) copy.set(index,copy.get(index).withOptions(value));
        commitStripMetadata(copy);refreshNativeStrip();
    }
    private java.util.Set<Integer> editIndices() {
        var selection=session.nativeTimeline.selected();
        return selection.isEmpty() ? (currentStrip()==null?java.util.Set.of():java.util.Set.of(session.nativeStripIndex)) : selection;
    }
    private void commitStripMetadata(java.util.List<KimodoTimelineModel.PromptStrip> strips) {
        panel.flushUndo();session.nativeTimeline.replaceStripsPreservingSelection(strips);saveNativeTimeline();panel.flushUndo();
    }
    static void openFreeze(Replay replay,int index) {
        var controls=forReplay(replay);
        if(controls==null || !controls.nativeEditIdle() || index<0 || index>=controls.session.nativeTimeline.strips().size())return;
        var original=controls.session.nativeTimeline.strips().get(index);var film=controls.panel.getData();
        UIOverlay.addOverlay(controls.panel.getContext(),new KimodoFreezePanel(replay,original,controls.filmId(),value -> {
            if(!controls.nativeEditIdle() || controls.panel.getData()!=film || controls.selected.get()!=replay
                || index>=controls.session.nativeTimeline.strips().size() || !original.equals(controls.session.nativeTimeline.strips().get(index)))
                throw new IllegalArgumentException("影片或条带已改变，请重新打开冻结面板");
            if (java.util.Objects.equals(original.freeze(),value)) return;
            var copy=new java.util.ArrayList<>(controls.session.nativeTimeline.strips());copy.set(index,original.withFreeze(value));
            controls.commitStripMetadata(copy);KimodoMainPreview.closeCandidate(replay);controls.staged=null;controls.storedStripId=null;
            controls.refreshNativeStrip();controls.restoreMainPreviews();
        },() -> {controls.session.nativeTimeline.selectAdjacent(index,false);generateNativeStrip(replay,index,true);}),.72F,.78F);
    }
    private String candidateStatus() {
        var strip=currentStrip(); if(strip==null || strip.pending()==null) return KimodoText.text("candidate_none");
        var batch=strip.pending();var c=batch.candidates().get(batch.selected());var o=batch.options();
        return String.format(java.util.Locale.ROOT,"%d/%d · seed %d · %.2f s · %.1f KiB · %s\nCFG %s · text %.1f · constraint %.1f · transition %d · postprocess %s · margin %.2f · steps %d",
            batch.selected()+1,batch.candidates().size(),c.seed(),(batch.end()-batch.start())/20D,batch.bytes()/1024D,
            c.usable()?(currentCandidateAdopted(strip)?"已采用":KimodoText.text("candidate_pending")):c.error(),o.cfg(),o.textWeight(),o.constraintWeight(),o.transitionFrames(),o.postprocess(),o.rootMargin(),o.steps());
    }
    private static boolean currentCandidateAdopted(KimodoTimelineModel.PromptStrip strip) {
        if(strip==null||strip.pending()==null)return false;var batch=strip.pending();
        return strip.resultVersion().equals(batch.jobId()+"/"+batch.candidates().get(batch.selected()).id());
    }
    private void cancelCandidatePreview() {
        KimodoMainPreview.closeCandidate(selected.get());
        restoreMainPreviews();
        var model=selected.get()!=null && selected.get().form.get() instanceof ModelForm f?BBSModClient.getModels().getModel(f.model.get()):null;
        if(model!=null)model.clearChannels();
        status="已退出候选预览，恢复条带原动作";
    }
    private void selectCandidate(int delta) {
        if(!nativeEditIdle() || currentStrip()==null || currentStrip().pending()==null) return;
        var batch=currentStrip().pending();int index=Math.floorMod(batch.selected()+delta,batch.candidates().size());
        var copy=new java.util.ArrayList<>(session.nativeTimeline.strips());copy.set(session.nativeStripIndex,currentStrip().withPending(batch.select(index)));
        commitStripMetadata(copy);KimodoMainPreview.closeCandidate(selected.get());
        if(batch.candidates().get(index).usable()) previewCandidate();
    }
    private void previewCandidate() {
        try {
            var strip=currentStrip();if(strip==null || strip.pending()==null || !nativeEditIdle()) return;
            var replay=selected.get();var batch=strip.pending();
            if(strip.freeze()!=null)strip.freeze().verify(replay,strip,filmId());
            batch.requireOwner(strip,filmId(),replay.getId(),MotionRange.hash(replay,(int)strip.startTick(),(int)strip.endTick()),
                CandidateBatch.rootHash(((KimodoReplayAccess)replay).kimodo$root().toData()),RigProfiles.hash((ModelForm)replay.form.get()));
            var candidate=batch.candidates().get(batch.selected());if(!candidate.usable()) throw new IllegalArgumentException(candidate.error());
            if(!(replay.form.get() instanceof ModelForm form)) throw new IllegalArgumentException("Root ModelForm required");
            var clip=MotionClip.parse(candidate.motion());RigProfiles.validateClip(form,clip);validateModel(form,clip.bind());
            NewIKCompat.runtime().ensureIdle(panel);
            closeMainPreview();
            KimodoMainPreview.previewCandidate(replay,strip,clip);
            if(panel.getCursor(0)<strip.startTick()||panel.getCursor(0)>strip.endTick())panel.setCursor((float)strip.startTick());
            status=KimodoText.text("candidate_preview_hint");
        } catch(Exception error) { status=KimodoText.text("error",error.getMessage()); }
    }
    private void openCandidateWindow() {
        try {
            var strip=currentStrip();if(strip==null||strip.pending()==null||!nativeEditIdle())return;
            var replay=selected.get();String stripId=strip.id(),job=strip.pending().jobId();
            java.util.function.Supplier<String> valid=()->{try{
                if(selected.get()!=replay||currentStrip()==null||!currentStrip().id().equals(stripId)||currentStrip().pending()==null||!currentStrip().pending().jobId().equals(job))return "人物、条带或候选批次已变化，请重新打开预览";
                var current=currentStrip();if(current.freeze()!=null)current.freeze().verify(replay,current,filmId());
                current.pending().requireOwner(current,filmId(),replay.getId(),MotionRange.hash(replay,(int)current.startTick(),(int)current.endTick()),CandidateBatch.rootHash(((KimodoReplayAccess)replay).kimodo$root().toData()),RigProfiles.hash((ModelForm)replay.form.get()));
                return null;
            }catch(RuntimeException error){return error.getMessage();}};
            String error=valid.get();if(error!=null)throw new IllegalArgumentException(error);
            NewIKCompat.runtime().ensureIdle(panel);cancelCandidatePreview();
            var window=new KimodoCandidatePanel(replay,strip,index->{
                String failure=valid.get();if(failure!=null)throw new IllegalArgumentException(failure);
                var copy=new java.util.ArrayList<>(session.nativeTimeline.strips());copy.set(session.nativeStripIndex,currentStrip().withPending(currentStrip().pending().select(index)));commitStripMetadata(copy);
            },this::adoptCandidate,valid);
            mchorse.bbs_mod.ui.framework.elements.overlay.UIOverlay.addOverlay(getContext(),window,.96F,.94F);
        }catch(Exception error){status=KimodoText.text("error",error.getMessage());}
    }
    private boolean adoptCandidate() {
        try {
            var strip=currentStrip();if(strip==null || strip.pending()==null || !nativeEditIdle()) return false;
            var replay=selected.get();if(strip.freeze()!=null)strip.freeze().verify(replay,strip,filmId());
            strip.pending().requireOwner(strip,filmId(),replay.getId(),MotionRange.hash(replay,(int)strip.startTick(),(int)strip.endTick()),
                CandidateBatch.rootHash(((KimodoReplayAccess)replay).kimodo$root().toData()),RigProfiles.hash((ModelForm)replay.form.get()));
            var candidate=strip.pending().candidates().get(strip.pending().selected());
            if(!(replay.form.get() instanceof ModelForm form)) throw new IllegalArgumentException("Root ModelForm required");
            RigProfiles.validateClip(form,MotionClip.parse(candidate.motion()));validateModel(form,MotionClip.parse(candidate.motion()).bind());NewIKCompat.runtime().ensureIdle(panel);
            var copy=new java.util.ArrayList<>(session.nativeTimeline.strips());copy.set(session.nativeStripIndex,strip.adoptCandidate());commitStripMetadata(copy);
            KimodoMainPreview.closeCandidate(replay);staged=null;storedStripId=null;restoreMainPreviews();status=KimodoText.text("candidate_adopted");
            return true;
        } catch(Exception error) { status=KimodoText.text("error",error.getMessage()); }
        return false;
    }
    private void clearCandidates() {
        if(!nativeEditIdle() || currentStrip()==null) return;
        var copy=new java.util.ArrayList<>(session.nativeTimeline.strips());copy.set(session.nativeStripIndex,currentStrip().withPending(null));
        commitStripMetadata(copy);cancelCandidatePreview();
    }

    private void updateNativeStripBounds(Double start, Double end) {
        if (session.refreshingNativeTimeline || !nativeEditIdle()) return;
        var strips = session.nativeTimeline.strips();
        if (strips.isEmpty()) return;
        var old = strips.get(Math.min(session.nativeStripIndex, strips.size() - 1));
        try {
            panel.flushUndo();
            session.nativeTimeline.transformSelected(session.nativeStripIndex,start==null?1:-1,
                start==null?end-old.endTick():start-old.startTick());
            saveNativeTimeline();
            panel.flushUndo();
            refreshNativeStrip();
            if(old.pending()!=null && (start!=null && start!=old.startTick() || end!=null && end!=old.endTick())) status=KimodoText.text("candidate_bounds_cleared");
        } catch (IllegalArgumentException error) {
            status = KimodoText.text("error", KimodoText.error(error.getMessage()));
            refreshNativeStrip();
        }
    }

    private void updateNativeStripPrompt(String promptValue) {
        if (session.refreshingNativeTimeline || !nativeEditIdle()) return;
        // BBS dispatches delayed callbacks even for cursor/selection keys. Only a
        // text change should replace differing prompts in a multi-selection.
        if(java.util.Objects.equals(nativePromptDisplayed,promptValue))return;
        var strips = session.nativeTimeline.strips();
        if (strips.isEmpty()) return;
        try {
            var copy = new java.util.ArrayList<>(strips);
            boolean changed=false;
            for(int index:editIndices()) {
                var value=copy.get(index).withPrompt(promptValue);
                changed|=!value.equals(copy.get(index));copy.set(index,value);
            }
            nativePromptDisplayed=promptValue;
            if(!changed)return;
            session.nativeTimeline.replaceStripsPreservingSelection(copy);
            saveNativeTimeline();
        } catch (IllegalArgumentException error) {
            status = KimodoText.text("error", KimodoText.error(error.getMessage()));
            refreshNativeStrip();
        }
    }

    private void addNativeStrip() {
        addNativeStrip(selected.get(), panel.getCursor());
    }

    static int addNativeStrip(Replay replay, double tick) {
        KimodoControls controls = forReplay(replay);
        if (controls == null || !controls.nativeEditIdle()) return -1;
        try {
            int index = controls.session.nativeTimeline.addAt(tick, 40, "");
            controls.session.nativeStripIndex = index;
            controls.saveNativeTimeline();
            controls.refreshNativeStrip();
            return index;
        } catch (IllegalArgumentException error) {
            controls.status = KimodoText.text("error", KimodoText.error(error.getMessage()));
            return -1;
        }
    }

    private void deleteNativeStrip() {
        deleteNativeStrip(selected.get(),session.nativeStripIndex);
    }

    private String nativeTimelineStatus() {
        var strips = session.nativeTimeline.strips();
        if (strips.isEmpty()) return KimodoText.text("native_timeline_empty");
        return (session.nativeTimeline.selected().size()>1 ? "已选择 "+session.nativeTimeline.selected().size()+" 个条带；字段显示当前条带，修改将批量应用。\n" : "")
            + "[" + session.nativeTimeline.displayUnit().name() + "] " + strips.stream().map(strip ->
            session.nativeTimeline.displayUnit().format(strip.startTick()) + "–" + session.nativeTimeline.displayUnit().format(strip.endTick()) + ": " + strip.prompt())
            .collect(java.util.stream.Collectors.joining(" / "));
    }

    private void cycleNativeUnit() {
        KimodoTimeUnit[] units = KimodoTimeUnit.values();
        int next = (session.nativeTimeline.displayUnit().ordinal() + 1) % units.length;
        session.nativeTimeline.displayUnit(units[next]);
        saveNativeTimeline();
    }
    private void cycleNativeTrackView() {
        var next = session.nativeTimeline.trackView() == KimodoTimelineModel.TrackView.TWELVE_BONES
            ? KimodoTimelineModel.TrackView.FOUR_LIMBS : KimodoTimelineModel.TrackView.TWELVE_BONES;
        session.nativeTimeline.trackView(next); saveNativeTimeline();
        /* The view is persisted on the replay, but the native editor has already built its
         * DopeSheet.  Rebuild it now so the 4/12 choice changes the actual rows immediately. */
        if (panel.replayEditor != null) panel.replayEditor.updateChannelsList();
    }

    /** Load the role-local 0.5 timeline when the selected BBS replay changes. */
    private void syncNativeTimeline() {
        Replay current = selected.get();
        if(current!=session.nativeTimelineOwner) KimodoMainPreview.closeCandidate(session.nativeTimelineOwner);
        if (current == null || !(current instanceof KimodoReplayAccess access)) return;
        if (current == session.nativeTimelineOwner && access.kimodo$timelineData().get().equals(session.nativeTimelineData)) return;
        try {
            KimodoTimelineModel loaded = access.kimodo$timeline();
            String activeId=current==session.nativeTimelineOwner && currentStrip()!=null?currentStrip().id():null;
            if (current == session.nativeTimelineOwner) session.nativeTimeline.replaceStripsPreservingSelection(loaded.strips());
            else session.nativeTimeline.replaceStrips(loaded.strips());
            if(activeId!=null) for(int i=0;i<loaded.strips().size();i++) if(loaded.strips().get(i).id().equals(activeId))session.nativeStripIndex=i;
            session.nativeTimeline.displayUnit(loaded.displayUnit());
            session.nativeTimeline.trackView(loaded.trackView());
            session.nativeTimelineOwner = current;
            session.nativeTimelineData = access.kimodo$timelineData().get();
            refreshNativeStrip();
        } catch (RuntimeException ignored) {
            // A malformed optional 0.5 field must not prevent the legacy panel from opening.
            session.nativeTimeline.replaceStrips(java.util.List.of());
            session.nativeTimeline.displayUnit(KimodoTimeUnit.TICK);
            session.nativeTimeline.trackView(KimodoTimelineModel.TrackView.TWELVE_BONES);
            session.nativeTimelineOwner = current;
            session.nativeTimelineData = access.kimodo$timelineData().get();
        }
    }

    /** Persist the role-local 0.5 metadata alongside a successful motion apply. */
    private void saveNativeTimeline() {
        Replay current = selected.get();
        if (current instanceof KimodoReplayAccess access) { access.kimodo$timeline(session.nativeTimeline); session.nativeTimelineData = access.kimodo$timelineData().get(); }
    }

    private static KimodoControls forReplay(Replay replay) {
        if (replay == null) return null;
        for (var reference : CONTROLS.values()) {
            KimodoControls controls = reference.get();
            if (controls != null && controls.selected.get() == replay) { controls.syncNativeTimeline(); return controls; }
        }
        return null;
    }

    static mchorse.bbs_mod.ui.film.controller.UIFilmController controller(Replay replay) { var c=forReplay(replay); return c==null?null:c.panel.getController(); }
    static void seek(Replay replay,int tick) { seek(replay,(float)tick); }
    static void seek(Replay replay,float tick) {var c=forReplay(replay);if(c!=null)c.panel.setCursor(tick);}
    static void flush(Replay replay) {var c=forReplay(replay);if(c!=null)c.panel.flushUndo();}
    static void notice(Replay replay,String text) {var c=forReplay(replay);if(c!=null)c.status=text;}

    private void startService(boolean editor) {
        if (editor ? session.editorChecking || busy || session.task.snapshot().active() : session.bridgeStarting) return;
        if (editor) session.editorChecking = true; else session.bridgeStarting = true;
        status=KimodoText.text("service_starting");
        KimodoServiceLauncher.start(editor,editor?KimodoSettings.editorEndpoint.get():KimodoSettings.bridgeEndpoint.get()).whenComplete((result,error) ->
            MinecraftClient.getInstance().execute(() -> {
                if (editor) session.editorChecking = false; else session.bridgeStarting = false;
                if (error != null) { status=KimodoText.text("error",MotionServiceClient.errorMessage(error)); return; }
                if (editor) {
                    session.editorEndpoint=result.endpoint();
                    KimodoSettings.editorEndpoint.set(result.endpoint());
                    KimodoSettings.editorWebPort.set(result.page().getPort());
                    if (!mchorse.bbs_mod.ui.utils.UIUtils.openWebLink(result.page().toString())) {
                        status=result.message()+" / "+KimodoText.text("report_open_failed",result.page().toString()); return;
                    }
                } else {
                    session.endpoint=result.endpoint();
                    KimodoSettings.bridgeEndpoint.set(result.endpoint());
                }
                status=result.message();
            }));
    }
    private void launcherLog(boolean editor) {
        try {
            var path=KimodoServiceLauncher.log(editor);
            String text=path.toString();
            if(java.nio.file.Files.exists(path)) try(var file=java.nio.channels.FileChannel.open(path)) {
                long size=file.size();file.position(Math.max(0,size-48000));
                var buffer=java.nio.ByteBuffer.allocate((int)Math.min(size,48000));
                while(buffer.hasRemaining() && file.read(buffer)>0) {}
                buffer.flip();text=java.nio.charset.StandardCharsets.UTF_8.decode(buffer).toString();
            }
            var logPanel=new UITextareaOverlayPanel(KimodoText.key("task_log"),IKey.EMPTY);logPanel.text.setText(text);
            UIOverlay.addOverlay(getContext(),logPanel,.85F,.8F);
        } catch(Exception e) {status=KimodoText.text("error",e.getMessage());}
    }
    static void openLibrary(Replay replay,int index) {
        var controls=forReplay(replay);
        if(controls==null || !controls.nativeEditIdle()) return;
        var strips=controls.session.nativeTimeline.strips();
        String id=index>=0 && index<strips.size()?strips.get(index).id():null;
        UIOverlay.addOverlay(controls.getContext(),new KimodoLibraryPanel(path -> controls.libraryMotion(replay,id,path,true),
            path -> controls.libraryMotion(replay,id,path,false)),.9F,.85F);
    }
    private void libraryMotion(Replay replay,String stripId,Path path,boolean preview) {
        if(!nativeEditIdle()) return;
        if(preview) {
            session.nativeResult=null; storedStripId=null; setMotionFile(path.toString());
            previewAfterStage=true; stage(true); return;
        }
        busy=true;
        CompletableFuture.supplyAsync(() -> {try{return MotionClip.read(path);}catch(Exception e){throw new IllegalArgumentException(e.getMessage(),e);}})
            .whenComplete((clip,error) -> MinecraftClient.getInstance().execute(() -> {
                busy=false;
                if(error!=null) {status=KimodoText.text("error",MotionServiceClient.errorMessage(error));return;}
                try {
                    if(selected.get()!=replay || !panel.getData().replays.getList().contains(replay)) throw new IllegalArgumentException(KimodoText.text("path_changed"));
                    syncNativeTimeline();
                    var copy=new java.util.ArrayList<>(session.nativeTimeline.strips());
                    int target=-1;
                    for(int i=0;i<copy.size();i++) if(copy.get(i).id().equals(stripId)) target=i;
                    if(target<0) throw new IllegalArgumentException(KimodoText.text("library_select_strip"));
                    copy.set(target,copy.get(target).withMotion(KimodoStoredMotion.encode(clip),java.util.UUID.randomUUID().toString()));
                    panel.flushUndo(); session.nativeTimeline.replaceStripsPreservingSelection(copy);saveNativeTimeline();panel.flushUndo();
                    loadStoredStrip(replay,target);restoreMainPreviews(); status=KimodoText.text("library_loaded");
                }catch(Exception e){status=KimodoText.text("error",e.getMessage());}
            }));
    }

    static KimodoConstraints.View constraintView(Replay replay) {
        if (!KimodoSettings.constraintView.get()) return null;
        var controls = forReplay(replay);
        if (controls == null) return null;
        var session = controls.session;
        if (session.nativeGenerationOwner == replay && session.nativeResult != null &&
                (session.task.snapshot().active() || session.bridgeStarting))
            return new KimodoConstraints.View(session.nativeResult.strips(),session.submittedPoses,session.submittedRoots);
        var current = controls.currentStrip();
        if (current == null) return null;
        try {
            var strips = session.nativeTimeline.selectedContiguous();
            return new KimodoConstraints.View(strips.isEmpty() ? java.util.List.of(current) : strips,
                session.nativePoseConditions,session.nativeRootConditions);
        } catch (IllegalArgumentException invalidSelection) {
            return new KimodoConstraints.View(java.util.List.of(),false,false);
        }
    }

    private void showConstraints() {
        Replay actor = selected.get();
        var strip = currentStrip();
        if (actor == null || strip == null) { status=KimodoText.text("library_select_strip"); return; }
        try {
            var audit = KimodoConstraints.capture(actor,strip,session.nativePoseConditions,session.nativeRootConditions);
            var report = new UITextareaOverlayPanel(KimodoText.key("constraint_report"),IKey.EMPTY);
            report.text.setText(KimodoText.text("reading"));
            UIOverlay.addOverlay(getContext(),report,.85F,.8F);
            CompletableFuture.supplyAsync(audit::report).whenComplete((result,error) -> MinecraftClient.getInstance().execute(
                () -> report.text.setText(error == null ? result : MotionServiceClient.errorMessage(error))));
        } catch (RuntimeException error) { status=KimodoText.error(error.getMessage()); }
    }

    static boolean nativeStripSelected(Replay replay, int index) {
        var controls = forReplay(replay);
        return controls != null && controls.session.nativeTimeline.selected().contains(index);
    }

    /** Whether the optional viewport root gizmo is enabled for this film panel. */
    static boolean rootGizmoEnabled(UIFilmPanel panel) {
        Session session = SESSIONS.get(panel);
        return session != null && session.rootGizmo;
    }

    static boolean canEdit(Replay replay) { var controls=forReplay(replay); return controls!=null && controls.nativeEditIdle(); }

    private boolean nativeEditIdle() {
        var controller=panel.getController();
        return !busy && !session.bridgeStarting && !session.editorChecking && !session.task.snapshot().active() && !session.task.snapshot().inFlight()
            && !controller.isPlaying() && !controller.isRecording() && !controller.canControl() && !panel.isFlying();
    }

    static boolean selectNativeStrip(Replay replay, int index, boolean extend) {
        return selectNativeStrip(replay,index,false,extend,false);
    }
    static boolean selectNativeStrip(Replay replay, int index, boolean toggle, boolean range, boolean preserveSelected) {
        KimodoControls controls = forReplay(replay);
        if (controls == null) return false;
        controls.panel.flushUndo();
        boolean valid=controls.session.nativeTimeline.selectFromCanvas(index,toggle,range,preserveSelected);
        var selection=controls.session.nativeTimeline.selected();
        controls.session.nativeStripIndex = selection.contains(index)?index:selection.stream().min(Integer::compareTo).orElse(Math.max(0,index));
        controls.refreshNativeStrip();
        return valid;
    }

    static java.util.Set<String> nativeEditIds(Replay replay,int index) {
        var controls=forReplay(replay);
        if(controls==null || index<0 || index>=controls.session.nativeTimeline.strips().size()) return java.util.Set.of();
        return controls.session.nativeTimeline.selected().contains(index) ? controls.session.nativeTimeline.selectedIds()
            : java.util.Set.of(controls.session.nativeTimeline.strips().get(index).id());
    }

    static void editNativePrompt(Replay replay, int index, String value) {
        editNativePrompt(replay,nativeEditIds(replay,index),value);
    }
    static void editNativePrompt(Replay replay, java.util.Set<String> ids, String value) {
        KimodoControls controls = forReplay(replay);
        if (controls == null || !controls.nativeEditIdle() || !(replay instanceof KimodoReplayAccess access)) return;
        try {
            var copy = new java.util.ArrayList<>(access.kimodo$timeline().strips());
            if(ids.isEmpty() || copy.stream().filter(s->ids.contains(s.id())).count()!=ids.size())
                throw new IllegalArgumentException("条带已改变，请重新打开提示词编辑");
            for(int i=0;i<copy.size();i++) if(ids.contains(copy.get(i).id())) copy.set(i,copy.get(i).withPrompt(value));
            controls.commitStripMetadata(copy);
            controls.refreshNativeStrip();
        } catch (IllegalArgumentException error) { controls.status = KimodoText.text("error", KimodoText.error(error.getMessage())); }
    }

    static void deleteNativeStrip(Replay replay, int index) {
        KimodoControls controls = forReplay(replay);
        if (controls == null || !controls.nativeEditIdle()) return;
        var copy = new java.util.ArrayList<>(controls.session.nativeTimeline.strips());
        if (index < 0 || index >= copy.size()) return;
        var ids=nativeEditIds(replay,index);
        copy.removeIf(s->ids.contains(s.id()));
        controls.commitStripMetadata(copy);
        controls.session.nativeStripIndex = Math.max(0, Math.min(index, copy.size() - 1));
        controls.session.nativeTimeline.select(controls.session.nativeStripIndex,false);
        controls.refreshNativeStrip();
        controls.restoreMainPreviews();
    }

    static void generateNativeStrip(Replay replay, int index) {
        generateNativeStrip(replay,index,false);
    }
    private static void generateNativeStrip(Replay replay,int index,boolean selectionOnly) {
        KimodoControls controls = forReplay(replay);
        if (controls == null || !controls.nativeEditIdle() || index < 0 || index >= controls.session.nativeTimeline.strips().size()) return;
        // Ordinary generation edits every unlocked part of the strip. Only the
        // explicit regenerate-selection action protects the outside range.
        if(!selectionOnly) {
            var expanded=new java.util.ArrayList<>(controls.session.nativeTimeline.strips());boolean changed=false;
            var selection=controls.session.nativeTimeline.selected();
            for(int i=0;i<expanded.size();i++)if(i==index || selection.contains(index)&&selection.contains(i)) {
                var item=expanded.get(i);if(item.freeze()==null)continue;
                var full=item.freeze().wholeStrip(item.endTick()-item.startTick());
                if (full.locks().isEmpty()) full = null;
                if (!item.freeze().equals(full)) { expanded.set(i,item.withFreeze(full)); changed=true; }
            }
            if(changed)controls.commitStripMetadata(expanded);
        }
        var strips = controls.session.nativeTimeline.strips();
        /* Preserve an existing adjacent multi-selection when the context menu is opened on one
         * of its members.  A right-click on an unselected strip intentionally starts a new range. */
        if (!controls.session.nativeTimeline.selected().contains(index)) {
            controls.session.nativeTimeline.selectAdjacent(index, false);
        }
        java.util.List<KimodoTimelineModel.PromptStrip> selected;
        try { selected = controls.session.nativeTimeline.selectedContiguous(); }
        catch (IllegalArgumentException error) {
            controls.status = KimodoText.text("error", KimodoText.error(error.getMessage())); return;
        }
        if (selected.isEmpty()) return;
        var strip = selected.get(0);
        if(selected.stream().anyMatch(s -> !java.util.Objects.equals(strip.options(),s.options()))) {
            controls.status=KimodoText.text("error","相邻条带的生成参数必须一致；请逐条设置后重试");return;
        }
        controls.session.nativeGenerationOptions=strip.options();
        if(strip.options()!=null) {controls.session.seed=strip.options().seed();controls.session.steps=strip.options().steps();controls.seed.setValue(strip.options().seed());controls.steps.setValue(strip.options().steps());}
        int firstIndex = controls.session.nativeTimeline.selected().stream().min(Integer::compareTo).orElse(index);
        int lastIndex = controls.session.nativeTimeline.selected().stream().max(Integer::compareTo).orElse(index);
        double duration = (selected.get(selected.size() - 1).endTick() - strip.startTick()) / 20D;
        if (!EditorRangeTiming.isGenerationDuration(duration)) {
            controls.status = KimodoText.text("error", "原生条带联合区间须为整数 BBS tick（1 tick = 0.05 秒，范围 0.05～3600 秒）"); return;
        }
        try {
            for(var item:selected)if(item.freeze()!=null)item.freeze().verify(replay,item,controls.filmId());
            if(selected.stream().allMatch(s -> s.freeze()!=null && s.freeze().allFrozen())) {
                var copy=new java.util.ArrayList<>(controls.session.nativeTimeline.strips());
                for(int i=0;i<copy.size();i++)if(selected.contains(copy.get(i)))copy.set(i,copy.get(i).withPreviewEnabled(true));
                controls.commitStripMetadata(copy);controls.restoreMainPreviews();controls.panel.setCursor((float)strip.startTick());
                controls.status="选区已全部冻结，直接预览原动作；没有需要重新生成的轨道";return;
            }
            if (strip.startTick() != Math.rint(strip.startTick()) || selected.get(selected.size()-1).endTick() != Math.rint(selected.get(selected.size()-1).endTick())
                || selected.get(selected.size()-1).endTick() > 1000000)
                throw new IllegalArgumentException(KimodoText.text("native_integer_range"));
            int left = (int)strip.startTick(), right = (int)selected.get(selected.size()-1).endTick();
            controls.session.nativeResult = KimodoNativeResult.capture(controls.session.nativeTimeline, replay,
                controls.filmId(), replay.getId(), MotionRange.hash(replay, left, right), KimodoTimelineOverlay.mappedKeyTimes(replay));
        } catch (Exception error) { controls.status = KimodoText.text("error", KimodoText.error(error.getMessage())); return; }
        controls.session.nativeGenerationIndices.clear();
        for (int i = firstIndex; i <= lastIndex; i++) controls.session.nativeGenerationIndices.add(i);
        controls.session.nativeGenerationStartTick = (int)Math.round(strip.startTick());
        controls.session.nativeGenerationOwner = replay;
        controls.session.nativeGenerationFilm=controls.panel.getData();
        controls.session.nativeGenerationRootData=((KimodoReplayAccess)replay).kimodo$root().toData().copy();
        controls.storedStripId=null;
        controls.session.nativeGenerationMode = true;
        controls.session.continuation = false;
        controls.session.capture = null;
        controls.session.nativeStripIndex = index;
        controls.nativeStripIndex.setValue(index + 1);
        controls.panel.setCursor(controls.session.nativeGenerationStartTick);
        controls.status = KimodoText.text("native_generation_panel");
        controls.updateNativeGenerationState(KimodoTimelineModel.GenerationState.QUEUED, "");
        controls.generate();
    }

    static void toggleNativePreview(Replay replay, int index) {
        toggleNativePreview(replay,index,false);
    }
    static void toggleNativePreview(Replay replay,int index,boolean selection) {
        if (!(replay instanceof KimodoReplayAccess access)) return;
        var model = access.kimodo$timeline();
        var strips = new java.util.ArrayList<>(model.strips());
        if (index < 0 || index >= strips.size()) return;
        boolean enabled = !strips.get(index).previewEnabled();
        var ids=selection?nativeEditIds(replay,index):java.util.Set.of(strips.get(index).id());
        for(int i=0;i<strips.size();i++) if(ids.contains(strips.get(i).id())) strips.set(i,strips.get(i).withPreviewEnabled(enabled));
        model.replaceStripsPreservingSelection(strips);
        flush(replay); access.kimodo$timeline(model); flush(replay);
        var controls = forReplay(replay);
        if (controls != null) {
            controls.syncNativeTimeline(); controls.restoreMainPreviews();
            if(strips.get(index).motionJson().isBlank() && enabled && !KimodoMainPreview.isActive(replay) && controls.nativeResultMatches(replay,index)) {
                if (controls.hasStagedNativeResult()) controls.activateMainPreview(controls.staged);
                else controls.loadResult(false);
            }
        }
    }

    static void previewNativeStrip(Replay replay, int index) {
        KimodoControls controls = forReplay(replay);
        if (controls != null && controls.loadStoredStrip(replay,index)) {
            controls.activateMainPreview(controls.staged);
            controls.previewButton.clickItself();
        } else if (controls != null && controls.nativeResultMatches(replay, index)) {
            controls.status = KimodoText.text("native_preview_panel");
            if (!controls.hasStagedNativeResult()) { controls.previewAfterStage = true; controls.loadResult(false); }
            else { controls.activateMainPreview(controls.staged); controls.previewButton.clickItself(); }
        }
    }

    static void applyNativeStrip(Replay replay, int index) {
        KimodoControls controls = forReplay(replay);
        if (controls != null && controls.loadStoredStrip(replay,index)) {
            controls.applyButton.clickItself();
        } else if (controls != null && controls.nativeResultMatches(replay, index)) {
            controls.status = KimodoText.text("native_apply_panel");
            if (!controls.hasStagedNativeResult()) controls.loadResult(false);
            else controls.applyButton.clickItself();
        }
    }

    /** Remove only the non-full-body keys written by the selected native strip result. */
    static void clearNativeBake(Replay replay, int index) {
        KimodoControls controls = forReplay(replay);
        if (controls == null || !(replay instanceof KimodoReplayAccess access) || index < 0) return;
        var timeline = access.kimodo$timeline();
        if (index >= timeline.strips().size()) return;
        var strip = timeline.strips().get(index);
        boolean hasBakedKeys = strip.generatedKeys().stream()
            .anyMatch(generated -> KimodoTimelineModel.GeneratedKey.isBakedCategory(generated.category()));
        if (!hasBakedKeys) {
            controls.status = KimodoText.text("native_no_baked_keys");
            return;
        }
        int[] removed = {0};
        var updated = KimodoTimelineModel.fromJson(timeline.toJson().toString());
        var strips = new java.util.ArrayList<>(updated.strips());
        strips.set(index, strip.withGeneratedKeys(strip.generatedKeys().stream()
            .filter(generated -> !KimodoTimelineModel.GeneratedKey.isBakedCategory(generated.category())).toList()));
        updated.replaceStripsPreservingSelection(strips);
        /* A generated key can be shared by two records when a result was produced for adjacent
         * strips or when an older metadata file was written before per-strip ownership existed.
         * Keep it while another strip still claims the same bone/tick. */
        var ownedElsewhere = new java.util.HashSet<String>();
        for (int other = 0; other < timeline.strips().size(); other++) {
            if (other == index) continue;
            for (var generated : timeline.strips().get(other).generatedKeys())
                if (KimodoTimelineModel.GeneratedKey.isBakedCategory(generated.category()))
                    ownedElsewhere.add(generated.bone() + "@" + Float.toString((float)generated.tick()));
        }
        /* Own the motion and metadata changes by the Replay.  Editing only
         * replay.properties used to produce two separate notifications: the
         * track deletion could be undone, while clearing generated_keys was
         * left behind.  Replay is the undo owner for the BBS replay editor,
         * so both parts must be inside one edit transaction. */
        mchorse.bbs_mod.settings.values.base.BaseValue.edit(replay,
            mchorse.bbs_mod.settings.values.IValueListener.FLAG_UNMERGEABLE, owner -> {
                var destination = owner.properties;
                for (var generated : strip.generatedKeys()) {
                    if (!KimodoTimelineModel.GeneratedKey.isBakedCategory(generated.category())) continue;
                    String ownership = generated.bone() + "@" + Float.toString((float)generated.tick());
                    if (ownedElsewhere.contains(ownership)) continue;
                    var channel = destination.get(mchorse.bbs_mod.film.replays.tracks.TrackId.bone("", generated.bone()));
                    if (channel == null) continue;
                    for (int i = channel.getKeyframes().size() - 1; i >= 0; i--) {
                        var key = channel.get(i);
                        if (Math.abs(key.getTick() - generated.tick()) > .0001F) continue;
                        if (!(key.getValue() instanceof mchorse.bbs_mod.utils.pose.PoseTransform value)) continue;
                        var q = RigProfiles.rotation(RigProfiles.configured((ModelForm)replay.form.get()),generated.bone(),value).normalize();
                        float dot = Math.abs(q.x * generated.q().get(0) + q.y * generated.q().get(1)
                            + q.z * generated.q().get(2) + q.w * generated.q().get(3));
                        if (1F - dot > .00001F
                            || Math.abs(value.translate.x - generated.t().get(0)) > .0005F
                            || Math.abs(value.translate.y - generated.t().get(1)) > .0005F
                            || Math.abs(value.translate.z - generated.t().get(2)) > .0005F
                            || value.scale.distance(generated.s().get(0),generated.s().get(1),generated.s().get(2))>.0005F) continue;
                        channel.remove(i); removed[0]++;
                    }
                }
                access.kimodo$timelineData().set(updated.toJson().toString());
            });
        controls.session.nativeTimeline.replaceStripsPreservingSelection(updated.strips());
        controls.status = KimodoText.text("native_baked_keys_cleared", removed[0]);
        try { controls.panel.replayEditor.updateChannelsList(); controls.panel.getController().createEntities(); }
        catch (RuntimeException ignored) { }
    }

    private boolean hasStagedNativeResult() {
        return staged != null && staged.editRange() != null && "native-bbs".equals(staged.editRange().projectId())
            && staged.editRange().importId().equals(session.task.snapshot().id());
    }

    private boolean loadStoredStrip(Replay replay, int index) {
        if (!nativeEditIdle() || !(replay instanceof KimodoReplayAccess access)) return false;
        var strips = access.kimodo$timeline().strips();
        if (index<0 || index>=strips.size() || strips.get(index).motionJson().isBlank()) return false;
        try {
            var strip = strips.get(index);
            session.continuation=false; session.capture=null;
            actor = replay; start = (int)strip.startTick();
            formData = actor.form.toData(); propertiesData = actor.properties.toData();
            staged = KimodoStoredMotion.bind(strip,filmId(),actor.getId(),MotionRange.hash(actor,start,(int)strip.endTick()));
            reviewedRootData=access.kimodo$root().toData().copy();
            storedStripId = strip.id(); stagedStyle = KimodoSettings.style();
            reviewedRangeHash = MotionRange.hash(actor,start,(int)strip.endTick());
            check(staged); panel.setCursor(start); return true;
        } catch (Exception error) { staged=null; status=KimodoText.text("error",error.getMessage()); return false; }
    }

    static void generateNativeTransition(Replay replay, int index) {
        var controls = forReplay(replay);
        if (controls==null || !controls.nativeEditIdle()) return;
        var strip=controls.session.nativeTimeline.strips().get(index);
        long poses=KimodoTimelineOverlay.mappedKeyTimes(replay).stream().filter(t -> t>=strip.startTick() && t<=strip.endTick()).count();
        if (poses<2) { controls.status=KimodoText.text("transition_requires_poses"); return; }
        controls.session.nativeTimeline.selectAdjacent(index,false);
        controls.session.transitionShortcut=true;
        try { generateNativeStrip(replay,index); } finally { controls.session.transitionShortcut=false; }
    }

    private boolean nativeResultMatches(Replay replay, int index) {
        var strips = session.nativeTimeline.strips();
        var task = session.task.snapshot();
        boolean matches = session.nativeGenerationOptions==null && task.manifestPath().isBlank()
            && replay == session.nativeGenerationOwner && session.nativeGenerationIndices.contains(index)
            && session.nativeResult != null && session.nativeResult.matches(session.nativeTimeline)
            && index >= 0 && index < strips.size() && task.state().equals("complete")
            && strips.get(index).state() == KimodoTimelineModel.GenerationState.READY
            && strips.get(index).resultVersion().equals(task.id());
        if (!matches) status = KimodoText.text("native_result_unavailable");
        return matches;
    }

    private void updateNativeStripState(int index, KimodoTimelineModel.GenerationState state, String version) {
        var strips = new java.util.ArrayList<>(session.nativeTimeline.strips());
        if (index < 0 || index >= strips.size()) return;
        strips.set(index, strips.get(index).withResult(state, version));
        session.nativeTimeline.replaceStripsPreservingSelection(strips);
        saveNativeTimeline();
    }

    private void updateNativeGenerationState(KimodoTimelineModel.GenerationState state, String version) {
        if (session.nativeGenerationIndices.isEmpty()) return;
        Replay owner = session.nativeGenerationOwner;
        if (!(owner instanceof KimodoReplayAccess access)) return;
        var model = owner == selected.get() ? session.nativeTimeline : access.kimodo$timeline();
        if (session.nativeResult == null || !session.nativeResult.matches(model)) return;
        var strips = new java.util.ArrayList<>(model.strips());
        for (int index : session.nativeGenerationIndices) {
            if (index >= 0 && index < strips.size()) strips.set(index, strips.get(index).withResult(state, version));
        }
        model.replaceStripsPreservingSelection(strips);
        access.kimodo$timeline(model);
    }

    /** Turn the selected native strips into one timed-prompt request. Gaps are retained as context
     * using the preceding prompt; the generated file still covers exactly the selected union. */
    private PromptTimeline.Request nativePromptRequest(java.util.List<KimodoTimelineModel.PromptStrip> selected, double duration) {
        double origin = selected.get(0).startTick();
        java.util.List<PromptTimeline.Segment> segments = new java.util.ArrayList<>();
        for (int i = 0; i < selected.size(); i++) {
            var strip = selected.get(i);
            double end = i + 1 < selected.size() ? selected.get(i + 1).startTick() : strip.endTick();
            segments.add(new PromptTimeline.Segment((end - origin) / 20D, strip.prompt()));
        }
        try {
            PromptTimeline.Request request = new PromptTimeline.Request(segments);
            /* Validate at the point where the native request is assembled.  This keeps the
             * timed-prompt constraints deterministic and lets the fallback below handle short
             * strips before MotionServiceClient is constructed. */
            request.json(duration);
            return request;
        }
        catch (IllegalArgumentException ignored) {
            String merged = selected.stream().map(KimodoTimelineModel.PromptStrip::prompt)
                .collect(java.util.stream.Collectors.joining("; "));
            if (merged.codePointCount(0, merged.length()) > 2000)
                merged = merged.substring(0, merged.offsetByCodePoints(0, 2000));
            PromptTimeline.Request fallback = new PromptTimeline.Request(
                java.util.List.of(new PromptTimeline.Segment(duration, merged)));
            fallback.json(duration);
            return fallback;
        }
    }

    /** Called by the timeline mixin while a native strip edge/body is being dragged. */
    static boolean dragNativeStrip(Replay replay, int index, int mode, double tick) {
        KimodoControls controls = forReplay(replay);
        if (controls == null || !controls.nativeEditIdle() || !Double.isFinite(tick)) return false;
        var strips = new java.util.ArrayList<>(controls.session.nativeTimeline.strips());
        if (index < 0 || index >= strips.size()) return false;
        boolean changed;
        try {
            double delta=mode==0?tick:tick-(mode<0?strips.get(index).startTick():strips.get(index).endTick());
            changed=controls.session.nativeTimeline.transformSelected(index,mode,delta)!=0;
        } catch(IllegalArgumentException error) { controls.status=KimodoText.text("error",error.getMessage());return false; }
        if (changed) { controls.session.nativeStripIndex = index; controls.saveNativeTimeline(); controls.refreshNativeStrip();
            controls.status=KimodoText.text("candidate_bounds_cleared");KimodoMainPreview.closeCandidate(replay); }
        return changed;
    }

    /** Bind progress to the original film, actor and strip IDs, never to current selection. */
    static GenerationTask.Snapshot nativeStripProgress(Replay replay,String stripId) {
        for(var reference:CONTROLS.values()) {
            var c=reference.get();if(c==null)continue;
            var s=c.session;
            if(s.nativeGenerationOwner!=replay || s.nativeGenerationFilm!=c.panel.getData() || s.nativeResult==null) continue;
            if(!s.nativeResult.strips().stream().anyMatch(strip->strip.id().equals(stripId))) continue;
            var task=s.task.snapshot();
            if(task.active() || c.busy) return task;
        }
        return null;
    }

    static void clearNativeGenerationState(Session session) {
        session.nativeGenerationMode = false;
        session.nativeGenerationIndices.clear();
        session.nativeGenerationTaskId = "";
        session.nativeGenerationObservedState = "";
        session.nativeGenerationOwner = null;
        session.nativeResult = null;
        session.nativeStagePending = false;
        session.nativeGenerationRootData=null; session.nativeGenerationFilm=null;
        session.nativeGenerationOptions=null;
    }

    /** Promote a completed native request into the normal file/stage pipeline and keep strip state
     * synchronized even when the user leaves the panel open while the bridge is running. */
    private void handleNativeGenerationTask() {
        // While the Bridge starts, task still holds the previous job's terminal state.
        if (session.bridgeStarting || session.nativeGenerationIndices.isEmpty()) return;
        var task = session.task.snapshot();
        if (session.nativeStagePending && selected.get() == session.nativeGenerationOwner && !busy) {
            session.nativeStagePending = false;
            loadResult(false);
        }
        if (!task.id().isEmpty() && !task.id().equals(session.nativeGenerationTaskId)) {
            session.nativeGenerationTaskId = task.id();
            session.nativeGenerationObservedState = "";
        }
        if (task.state().equals(session.nativeGenerationObservedState)) return;
        session.nativeGenerationObservedState = task.state();
        if (task.state().equals("queued") || task.state().equals("running") || task.state().equals("submitting")) {
            updateNativeGenerationState(task.state().equals("running") ? KimodoTimelineModel.GenerationState.RUNNING : KimodoTimelineModel.GenerationState.QUEUED, task.id());
        } else if (task.state().equals("complete")) {
            updateNativeGenerationState(KimodoTimelineModel.GenerationState.READY, task.id());
            if(session.nativeGenerationOptions!=null) storeCompletedCandidates(task.manifestPath(),task.id());
            else storeCompletedNativeMotion(task.path(),task.id());
        } else if (task.state().equals("failed") || task.state().equals("cancelled")) {
            if(session.nativeGenerationOptions!=null && !task.manifestPath().isBlank()) { storeCompletedCandidates(task.manifestPath(),task.id());return; }
            updateNativeGenerationState(KimodoTimelineModel.GenerationState.FAILED, task.error());
            status = KimodoText.text("error", KimodoText.error(task.error().isBlank() ? task.state() : task.error()));
            clearNativeGenerationState(session);
        }
    }
    private void storeCompletedCandidates(String path,String taskId) {
        var owner=session.nativeGenerationOwner;var binding=session.nativeResult;var options=session.nativeGenerationOptions;
        var film=session.nativeGenerationFilm;var root=session.nativeGenerationRootData;
        var rootHash=CandidateBatch.rootHash(root);
        busy=true;
        CompletableFuture.supplyAsync(() -> {
            try { return CandidateImporter.read(Path.of(path),taskId,binding,options,rootHash,RigProfiles.targetProfileContract((ModelForm)owner.form.get())); }
            catch(Exception error) { throw new java.util.concurrent.CompletionException(error); }
        }).whenComplete((batch,error) -> MinecraftClient.getInstance().execute(() -> {
            try {
                if(!taskId.equals(session.task.snapshot().id()) || binding!=session.nativeResult) return;
                if(error!=null) throw new IllegalArgumentException(MotionServiceClient.errorMessage(error));
                if(panel.getData()!=film || panel.getData()==null || !panel.getData().replays.getList().contains(owner)
                    || !(owner instanceof KimodoReplayAccess access) || !binding.matches(access.kimodo$timeline())
                    || !binding.sourceHash().equals(MotionRange.hash(owner,binding.start(),binding.end())) || !root.equals(access.kimodo$root().toData()))
                    throw new IllegalArgumentException(KimodoText.text("native_result_unavailable"));
                if(batch.candidates().stream().noneMatch(CandidateBatch.Candidate::usable)) throw new IllegalArgumentException("本批次没有可用候选；旧动作和旧待选批次已保留");
                var model=KimodoTimelineModel.fromJson(access.kimodo$timelineData().get());var strips=new java.util.ArrayList<>(model.strips());
                for(int index:binding.indices()) {
                    var strip=strips.get(index);var candidates=new java.util.ArrayList<CandidateBatch.Candidate>();
                    if(strip.freeze()!=null)strip.freeze().verify(owner,strip,binding.film());
                    for(var candidate:batch.candidates()) candidates.add(candidate.usable()?new CandidateBatch.Candidate(candidate.id(),candidate.seed(),
                        storeStripMotion(RigProfiles.targetSource(owner,MotionClip.parse(candidate.motion()),binding.start()),strip,binding.start()),candidate.error()):candidate);
                    int chosen=0;while(!candidates.get(chosen).usable()) chosen++;
                    var pending=new CandidateBatch(taskId,RigProfiles.hash((ModelForm)owner.form.get()),MotionRange.hash(owner,(int)strip.startTick(),(int)strip.endTick()),rootHash,strip.id(),binding.film(),binding.actor(),
                        strip.startTick(),strip.endTick(),options,candidates,chosen);
                    strips.set(index,adoptFirstCandidate(strip,pending));
                }
                model.replaceStripsPreservingSelection(strips);panel.flushUndo();access.kimodo$timeline(model);panel.flushUndo();
                syncNativeTimeline();releaseTemporaryPreviews(owner);staged=null;storedStripId=null;restoreMainPreviews();
                status="已自动采用并预览第一个成功候选；可继续比较其他候选。";
            } catch(Exception failure) {
                updateNativeGenerationState(KimodoTimelineModel.GenerationState.FAILED,taskId);
                status=KimodoText.text("error",failure.getMessage());
            } finally { busy=false; }
        }));
    }
    /** A completed batch is immediately usable; failed slots remain visible for diagnostics. */
    static KimodoTimelineModel.PromptStrip adoptFirstCandidate(KimodoTimelineModel.PromptStrip strip,CandidateBatch batch) {
        for(int i=0;i<batch.candidates().size();i++)if(batch.candidates().get(i).usable())
            return strip.withPending(batch.select(i)).adoptCandidate().withPreviewEnabled(true);
        throw new IllegalArgumentException("本批次没有可用候选");
    }
    /** Commit to the original replay even when another actor is selected. */
    private void storeCompletedNativeMotion(String path,String taskId) {
        var owner=session.nativeGenerationOwner; var binding=session.nativeResult;
        var film=session.nativeGenerationFilm; var root=session.nativeGenerationRootData;
        CompletableFuture.supplyAsync(() -> {
            try { return binding.bind(MotionClip.read(Path.of(path)),taskId); }
            catch(Exception e) { throw new java.util.concurrent.CompletionException(e); }
        }).whenComplete((clip,error) -> MinecraftClient.getInstance().execute(() -> {
            if(!taskId.equals(session.task.snapshot().id()) || binding!=session.nativeResult) return;
            try {
                if(error!=null) throw new IllegalArgumentException(MotionServiceClient.errorMessage(error));
                if(panel.getData()!=film || panel.getData()==null || !panel.getData().replays.getList().contains(owner)
                    || !(owner instanceof KimodoReplayAccess access) || !binding.matches(access.kimodo$timeline())
                    || !binding.sourceHash().equals(MotionRange.hash(owner,binding.start(),binding.end()))
                    || root!=null && !root.equals(access.kimodo$root().toData()))
                    throw new IllegalArgumentException(KimodoText.text("native_result_unavailable"));
                var model=KimodoTimelineModel.fromJson(access.kimodo$timelineData().get());
                var strips=new java.util.ArrayList<>(model.strips());
                for(int index:binding.indices()) {
                    var strip=strips.get(index);
                    if(strip.freeze()!=null)strip.freeze().verify(owner,strip,binding.film());
                    strips.set(index,strip.withMotion(storeStripMotion(RigProfiles.targetSource(owner,clip,binding.start()),strip,binding.start()),taskId).withPreviewEnabled(true));
                }
                model.replaceStripsPreservingSelection(strips);
                panel.flushUndo(); access.kimodo$timeline(model); panel.flushUndo();
                syncNativeTimeline(); releaseTemporaryPreviews(owner); restoreMainPreviews();
                session.nativeStagePending=selected.get()!=owner;
                if(!session.nativeStagePending && !busy) loadResult(false);
                status=KimodoText.text("native_ready");
            } catch(Exception e) {
                updateNativeGenerationState(KimodoTimelineModel.GenerationState.FAILED,"");
                status=KimodoText.text("error",e.getMessage());
            }
        }));
    }

    private ImportSettings importSettings(MotionClip clip) {
        return clip!=null && clip.editRange()!=null ? new ImportSettings(true,0,true,session.preserveFullBodyStyle,session.fillMissingFullBodyKeys) : new ImportSettings(session.replace, session.transition, session.clearMappedKeys,session.preserveFullBodyStyle,session.fillMissingFullBodyKeys);
    }
    private String filmId() {
        if (panel.getData()==null || panel.getData().getId()==null || panel.getData().getId().isBlank())
            throw new IllegalArgumentException("Save the film before range editing");
        return panel.getData().getId();
    }
    private String sourceKey(Replay target) { return filmId()+"\n"+target.getId(); }
    private void invalidateBake() {
        staged = null;
        revision++;
        status = KimodoText.text("settings_changed");
    }
    private void health() {
        if (session.checking) return;
        MotionServiceClient service;
        String bridgeEndpoint=KimodoSettings.bridgeEndpoint.get();
        try { service = new MotionServiceClient(bridgeEndpoint); }
        catch (Exception error) { session.healthEndpoint=bridgeEndpoint;session.healthData=null;session.health = KimodoText.error(error.getMessage()); return; }
        session.checking = true;
        String checkedEndpoint=bridgeEndpoint;
        session.health = KimodoText.text("connecting");
        service.health().whenComplete((data, error) -> MinecraftClient.getInstance().execute(() -> {
            session.checking = false;
            Throwable failure=error;
            if(failure==null)try{BridgeCompatibility.requireNative(data,checkedEndpoint);BridgeCompatibility.requireReady(data);}catch(Exception incompatible){failure=incompatible;}
            session.healthData=failure==null?data:null;
            session.healthEndpoint=checkedEndpoint;
            if (failure != null) session.health = KimodoText.text("service_error", KimodoText.error(MotionServiceClient.errorMessage(failure)));
            else if (!data.get("torch_installed").getAsBoolean()) session.health = KimodoText.text("torch_missing");
            else if (data.has("dependencies_ready") && !data.get("dependencies_ready").getAsBoolean())
                session.health = KimodoText.text("dependencies", MotionServiceClient.string(data, "environment_error"));
            else session.health = "Bridge 已连接；"+BridgeCompatibility.describe(data)+"；推理结果仍需预览确认";
        }));
    }
    private void sendEditorRange() {
        if (session.editorChecking || busy || session.task.snapshot().active()) return;
        try {
            var controller = panel.getController();
            if (controller.isPlaying() || controller.isRecording() || controller.canControl() || panel.isFlying())
                throw new IllegalArgumentException("Pause scene playback before continuation");
            NewIKCompat.runtime().ensureIdle(panel);
            Replay target = selected.get();
            if (target == null || !(target.form.get() instanceof ModelForm form)) throw new IllegalArgumentException("Root ModelForm required");
            validateModel(form, MotionClip.baseline(), true);
            if (session.editorStart!=Math.rint(session.editorStart)) throw new IllegalArgumentException("Range start must be an integer tick");
            EditorRangeTiming.seconds(session.editorDuration);
            String key=sourceKey(target);
            var capture = MotionRange.capture(target,filmId(),(int)session.editorStart,(int)(session.editorStart+session.editorDuration));
            var service = new MotionServiceClient(KimodoSettings.editorEndpoint.get());
            session.editorChecking = true;
            status = KimodoText.text("editor_sending");
            service.nativeEditorImport(capture).whenComplete((data, error) -> MinecraftClient.getInstance().execute(() -> {
                session.editorChecking = false;
                if (error==null) session.editorImports.put(key,data.get("id").getAsString());
                status = error == null ? KimodoText.text("editor_sent", data.get("frames").getAsInt())
                    : KimodoText.text("editor_error", MotionServiceClient.errorMessage(error));
            }));
        } catch (Exception error) { status = KimodoText.text("error", KimodoText.error(error.getMessage())); }
    }
    private void nativeEditor(boolean loadExport) {
        if (session.editorChecking || busy || session.task.snapshot().active()) return;
        MotionServiceClient service;
        try { service = new MotionServiceClient(KimodoSettings.editorEndpoint.get()); }
        catch (Exception error) { status = KimodoText.error(error.getMessage()); return; }
        session.editorChecking = true;
        status = KimodoText.text("editor_connecting");
        if (!loadExport) {
            service.nativeEditorUrl().whenComplete((uri, error) -> MinecraftClient.getInstance().execute(() -> {
                session.editorChecking = false;
                if (error != null) status = KimodoText.text("editor_error", MotionServiceClient.errorMessage(error));
                else { status = mchorse.bbs_mod.ui.utils.UIUtils.openWebLink(uri.toString())
                    ? KimodoText.text("editor_opened") : KimodoText.text("report_open_failed",uri.toString()); }
            }));
        } else {
            Replay target=selected.get();
            if (target==null) {session.editorChecking=false;status=KimodoText.text("select_actor");return;}
            final boolean followRange=session.followSourceRange;
            final String source=sourceKey(target);
            final float cursor=panel.getCursor();
            CompletableFuture<com.google.gson.JsonObject> exported;
            try { exported=followRange ? service.nativeEditorRange(session.editorImports.get(source),filmId(),target.getId()) : service.nativeEditorLatest(); }
            catch(Exception error) {session.editorChecking=false;status=error.getMessage();return;}
            exported.thenApply(data -> {
                try {
                    Path path = Path.of(MotionServiceClient.string(data, "motion_path"));
                    if (java.nio.file.Files.size(path) > 16 * 1024 * 1024)
                        throw new IllegalArgumentException("Motion exceeds 16 MB");
                    String actual = java.util.HexFormat.of().formatHex(
                        java.security.MessageDigest.getInstance("SHA-256").digest(java.nio.file.Files.readAllBytes(path)));
                    if (!actual.equals(MotionServiceClient.string(data, "motion_sha256")))
                        throw new IllegalArgumentException("Native export checksum mismatch");
                    if (followRange && data.has("start_tick")) {
                        double tick = data.get("start_tick").getAsDouble();
                        if (tick != Math.rint(tick) || tick > Integer.MAX_VALUE)
                            throw new IllegalArgumentException("Native export start tick must be an integer BBS tick");
                    }
                    return data;
                } catch (Exception error) {
                    throw new java.util.concurrent.CompletionException(error);
                }
            }).whenComplete((data, error) -> MinecraftClient.getInstance().execute(() -> {
                session.editorChecking = false;
                if (error != null) {
                    status = KimodoText.text("editor_error", MotionServiceClient.errorMessage(error));
                    return;
                }
                if (selected.get() != target || !source.equals(sourceKey(target))) {
                    status = "影片或角色已切换，请重新载入对应来源的结果";
                    return;
                }
                var controller = panel.getController();
                if (controller.isPlaying() || controller.isRecording() || controller.canControl() || panel.isFlying()) {
                    status = "请暂停播放或录制后重新载入网页结果";
                    return;
                }
                if (!followRange && panel.getCursor() != cursor) {
                    status = "时间轴位置已改变，请在目标位置重新载入结果";
                    return;
                }
                if (followRange && data.has("start_tick")) panel.setCursor(data.get("start_tick").getAsInt());
                session.continuation = false;
                session.capture = null;
                setMotionFile(MotionServiceClient.string(data, "motion_path"));
                invalidateBake();
                stage();
            }));
        }
    }
    private void generate() {
        if (session.bridgeStarting || session.task.snapshot().active() || busy
            || !session.nativeGenerationMode || session.nativeGenerationIndices.isEmpty()) return;
        previewAfterStage = false;
        session.autoPreviewTaskId = "";
        try {
            session.nativeGenerationMode = false;
            var selectedNative = session.nativeTimeline.selectedContiguous();
            double requestDuration = (selectedNative.get(selectedNative.size() - 1).endTick() - selectedNative.get(0).startTick()) / 20D;
            PromptTimeline.Request timeline = session.transitionShortcut ? null : nativePromptRequest(selectedNative, requestDuration);
            String requestPrompt = session.transitionShortcut
                ? "A person moves naturally and smoothly between the specified poses, with fluid continuous transitions and stable balance."
                : selectedNative.get(0).prompt();
            var source = session.nativeResult;
            if (source == null || selected.get() != session.nativeGenerationOwner)
                throw new IllegalArgumentException("Native source actor changed; select the strip again");
            if (!(selected.get().form.get() instanceof ModelForm sourceForm)) throw new IllegalArgumentException("Root ModelForm required");
            validateModel(sourceForm, MotionClip.baseline());
            session.submittedPoses = session.transitionShortcut || session.nativePoseConditions;
            session.submittedRoots = session.transitionShortcut || session.nativeRootConditions;
            var nativeConditions = NativeGenerationConditions.capture(selected.get(), source.start(), source.end(),
                source.sourceHash(), session.submittedPoses, session.submittedRoots);
            var protection = LimbFreeze.request(selected.get(), selectedNative, filmId());
            if (protection != null) nativeConditions.add("local_protection", protection);
            session.constraintSummary = KimodoConstraints.summary(nativeConditions);
            if (session.nativeGenerationOptions != null) {
                var identity = new com.google.gson.JsonObject();
                identity.addProperty("film_id", source.film());
                identity.addProperty("actor_id", source.actor());
                var ids = new com.google.gson.JsonArray();
                source.strips().forEach(strip -> ids.add(strip.id()));
                identity.add("strip_ids", ids);
                identity.addProperty("root_sha256", CandidateBatch.rootHash(session.nativeGenerationRootData));
                nativeConditions.add("identity", identity);
            }
            if (requestPrompt == null || requestPrompt.isBlank())
                throw new IllegalArgumentException("请先为动作条带填写提示词");
            var request = new MotionServiceClient.Request(requestPrompt, requestDuration,
                (int) seed.getValue(), (int) steps.getValue(), false, .1, null, timeline,
                null, nativeConditions, session.nativeGenerationOptions);
            startBridgeForGeneration(true, request, session.nativeGenerationOwner, null);
        } catch (Exception error) {
            updateNativeGenerationState(KimodoTimelineModel.GenerationState.FAILED, "");
            clearNativeGenerationState(session);
            status = KimodoText.text("error", KimodoText.error(error.getMessage()));
        }
    }
    private void startBridgeForGeneration(boolean nativeRequest, MotionServiceClient.Request request,
                                          Replay owner, MotionContinuation captured) {
        session.bridgeStarting = true;
        String requestedEndpoint = KimodoSettings.bridgeEndpoint.get();
        int requestedPort;
        try { requestedPort = java.net.URI.create(new MotionServiceClient(requestedEndpoint).endpoint()).getPort(); }
        catch (RuntimeException error) {
            session.bridgeStarting = false;
            if (nativeRequest) {
                updateNativeGenerationState(KimodoTimelineModel.GenerationState.FAILED, "");
                clearNativeGenerationState(session);
            }
            status = KimodoText.error(error.getMessage());
            return;
        }
        status = KimodoText.text("bridge_starting_port", requestedPort);
        KimodoCacheSettings.start(requestedEndpoint, false).whenComplete((result, failure) ->
            MinecraftClient.getInstance().execute(() -> {
                session.bridgeStarting = false;
                if (failure != null) {
                    String message = MotionServiceClient.errorMessage(failure);
                    status = KimodoText.text("error", message);
                    if (nativeRequest) {
                        updateNativeGenerationState(KimodoTimelineModel.GenerationState.FAILED, "");
                        clearNativeGenerationState(session);
                    }
                    return;
                }
                if (nativeRequest && (selected.get() != owner || owner != session.nativeGenerationOwner)) {
                    status = "生成启动期间当前人物或来源发生变化，请重新选择条带后生成";
                    updateNativeGenerationState(KimodoTimelineModel.GenerationState.FAILED, "");
                    clearNativeGenerationState(session);
                    return;
                }
                try {
                    KimodoSettings.bridgeEndpoint.set(result.endpoint());
                    session.endpoint = result.endpoint();
                    session.healthEndpoint = "";
                    health();
                    session.task.start(new MotionServiceClient(result.endpoint()), request);
                    session.generationOwner = owner;
                    session.capture = captured;
                    if (nativeRequest) {
                        session.nativeGenerationTaskId = "";
                        session.nativeGenerationObservedState = "submitting";
                        updateNativeGenerationState(KimodoTimelineModel.GenerationState.RUNNING, "");
                    }
                    staged = null;
                    revision++;
                    status = result.message();
                } catch (RuntimeException error) {
                    status = KimodoText.text("error", KimodoText.error(error.getMessage()));
                    if (nativeRequest) {
                        updateNativeGenerationState(KimodoTimelineModel.GenerationState.FAILED, "");
                        clearNativeGenerationState(session);
                    }
                }
            }));
    }
    private void loadResult() {
        loadResult(false);
    }
    private void loadResult(boolean original) {
        var task = session.task.snapshot();
        if(!task.manifestPath().isBlank() || session.nativeGenerationOptions!=null) {
            status=KimodoText.text("candidate_use_controls");return;
        }
        String result = original ? task.originalPath() : task.path();
        if (!task.state().equals("complete") || result.isBlank() || busy) return;
        setMotionFile(result);
        staged = null;
        revision++;
        stage();
    }

    /**
     * A normal generation is immediately staged as a detached main-film preview. This keeps the
     * replay-editor cursor useful without requiring the user to click Load/Validate first. The
     * generated file is still not written to any BBS track until Apply is pressed.
     */
    private void autoLoadCompletedTask() {
        var task = session.task.snapshot();
        if (!task.state().equals("complete") || task.path().isBlank() || busy || session.editorChecking
            || !session.nativeGenerationIndices.isEmpty() || task.id().equals(session.autoPreviewTaskId)
            || session.generationOwner == null || selected.get() != session.generationOwner) return;
        session.autoPreviewTaskId = task.id();
        if (task.path().equals(session.file) && staged != null) return;
        setMotionFile(task.path());
        staged = null;
        revision++;
        stage();
    }
    private void logs() {
        session.task.log().whenComplete((text, error) -> MinecraftClient.getInstance().execute(() -> {
            UIContext context = getContext();
            if (context == null) return;
            UITextareaOverlayPanel overlay = new UITextareaOverlayPanel(KimodoText.key("log_title"), IKey.EMPTY);
            overlay.text.setText(error == null ? text : MotionServiceClient.errorMessage(error));
            UIOverlay.addOverlay(context, overlay, .9F, .8F);
        }));
    }
    private void stage() {
        stage(false);
    }
    private void stage(boolean libraryMotion) {
        if (busy) return;
        staged = null;
        libraryPreviewClip = null;
        storedStripId = null;
        reviewedRangeHash = null;
        reviewedRootData = null;
        try { NewIKCompat.runtime().ensureIdle(panel); }
        catch (IllegalArgumentException e) { status = KimodoText.text("error", KimodoText.error(e.getMessage())); return; }
        actor = selected.get();
        if (actor == null) { status = KimodoText.text("select_actor"); return; }
        var nativeBinding = session.nativeResult != null && session.file.equals(session.task.snapshot().path()) ? session.nativeResult : null;
        if(nativeBinding!=null && session.nativeGenerationOptions!=null) {
            status=KimodoText.text("candidate_use_controls");return;
        }
        if (nativeBinding != null && (actor != session.nativeGenerationOwner || !nativeBinding.matches(session.nativeTimeline))) {
            status = KimodoText.text("native_result_unavailable"); previewAfterStage = false; return;
        }
        formData = actor.form.toData();
        propertiesData = actor.properties.toData();
        start = nativeBinding == null ? panel.getCursor() : nativeBinding.start();
        Path path;
        try { path = Path.of(session.file); }
        catch (Exception e) { status = KimodoText.text("invalid_path"); return; }
        busy = true;
        long requestRevision = revision;
        final Replay requestActor = actor;
        final boolean followSourceRange = session.followSourceRange;
        status = KimodoText.text("reading");
        CompletableFuture.supplyAsync(() -> {
            try {
                var loaded = MotionClip.read(path);
                return libraryMotion ? loaded.forLibrary() : nativeBinding == null ? loaded.forTarget(followSourceRange) : nativeBinding.bind(loaded, session.nativeGenerationTaskId);
            }
            catch (Exception e) { throw new IllegalArgumentException(e.getMessage(), e); }
        }).whenComplete((loadedClip, error) -> MinecraftClient.getInstance().execute(() -> {
            busy = false;
            if (revision != requestRevision || actor != requestActor || selected.get() != requestActor) { previewAfterStage = false; status = KimodoText.text("path_changed"); return; }
            if (error != null) { previewAfterStage = false; status = KimodoText.text("error", KimodoText.error(MotionServiceClient.errorMessage(error))); return; }
            try {
                MotionClip clip=RigProfiles.targetSource(requestActor,loadedClip,start);
                if (libraryMotion) libraryPreviewClip = clip;
                if (clip.editRange()!=null) {start=clip.editRange().start();panel.setCursor(start);}
                check(clip);
                staged = clip;
                if (nativeBinding != null && session.nativeGenerationOptions==null) persistNativeMotion(clip);
                activateMainPreview(clip);
                if (clip.editRange()!=null) { reviewedRangeHash=MotionRange.hash(actor,clip.editRange().start(),clip.editRange().end()); reviewedRootData=((KimodoReplayAccess)actor).kimodo$root().toData().copy(); }
                stagedStyle = KimodoSettings.style();
                status = KimodoText.text("validated", clip.frames().size(), bakeSettings().frames(clip).size(), start);
                if (clip.editRange()!=null) status+=" / 区间写回 "+clip.editRange().filmId()+" / "+clip.editRange().actorId()+"，tick "+start+"～"+clip.editRange().end()+"（首末姿势保护，其他轨道保留）";
                if (clip.continuation() != null) status += KimodoText.text("continuation_result", session.capture.join,
                    String.format(java.util.Locale.ROOT, "%.3f", clip.continuation().rootDistance()),
                    String.format(java.util.Locale.ROOT, "%.3f", clip.continuation().rotationStep()),
                    String.format(java.util.Locale.ROOT, "%.3f", clip.continuation().fitError()),
                    String.format(java.util.Locale.ROOT, "%.3f", clip.continuation().transitionFrames() / 30D));
                if (session.replace) {
                    var imports = importSettings();
                    status += KimodoText.text("replacement_range", imports.left(start), imports.right(start, clip),
                        MotionInterval.removedKeys(actor.properties, imports.left(start), imports.right(start, clip),clip.bones()));
                }
                if (previewAfterStage) { previewAfterStage = false; preview(); }
            } catch (Exception e) { previewAfterStage = false; status = KimodoText.text("error", KimodoText.error(e.getMessage())); }
        }));
    }

    static String storeStripMotion(MotionClip clip, KimodoTimelineModel.PromptStrip strip, double start) {
        var slice = KimodoStoredMotion.slice(clip,strip.startTick()-start,strip.endTick()-start);
        if (strip.freeze()!=null) slice = strip.freeze().restoreTarget(slice);
        return KimodoStoredMotion.encode(slice);
    }

    private void persistNativeMotion(MotionClip clip) {
        var copy = new java.util.ArrayList<>(session.nativeTimeline.strips());
        boolean changed=false;
        for (int index : session.nativeGenerationIndices) {
            var strip=copy.get(index);
            if(strip.resultVersion().equals(session.nativeGenerationTaskId) && !strip.motionJson().isBlank()) continue;
            String json=storeStripMotion(clip,strip,start);
            copy.set(index,strip.withMotion(json,session.nativeGenerationTaskId));
            changed=true;
        }
        if(!changed) return;
        session.nativeTimeline.replaceStripsPreservingSelection(copy); saveNativeTimeline();
    }

    private void activateMainPreview(MotionClip clip) {
        if (clip!=null && clip.editRange()!=null && ("native-bbs".equals(clip.editRange().projectId()) || "stored-bbs".equals(clip.editRange().projectId()))) {
            var old=session.previews.remove(actor); if(old!=null) KimodoMainPreview.close(old.token);
            restoreMainPreviews(); return;
        }
        if (actor == null || clip == null || clip.continuation() != null) return;
        // BBS timeline scrubbing can retain fractional ticks. Use its actual paused
        // cursor instead of getCursor(), which rounds/truncates to an integer tick.
        var previous = session.previews.get(actor);
        if (previous != null) KimodoMainPreview.close(previous.token);
        var entry = new MainPreviewEntry(actor,clip,start,session.nativeResult,session.nativeGenerationTaskId,panel.getData());
        session.previews.put(actor,entry);
        openMainPreview(entry);
        mainPreviewToken = entry.token;
    }

    private void openMainPreview(MainPreviewEntry entry) {
        KimodoMainPreview.close(entry.token);
        entry.token = KimodoMainPreview.open(entry.owner,entry.clip,entry.origin,panel.getController().getEntities(),
            transition -> panel.getCursor(transition)-entry.origin,entry::enabled);
    }

    void restoreMainPreviews() {
        KimodoMainPreview.syncStored(panel.getController().editorController,
            transition -> panel.getCursor(transition));
        session.previews.values().removeIf(entry -> {
            boolean stale = entry.film != panel.getData();
            if (stale) KimodoMainPreview.close(entry.token);
            return stale;
        });
        for (var entry : session.previews.values())
            if (!KimodoMainPreview.isBoundTo(entry.token,panel.getController().getEntities())) openMainPreview(entry);
    }

    private void closeMainPreview() {
        var entry = session.previews.remove(actor);
        if (entry != null) KimodoMainPreview.close(entry.token);
        mainPreviewToken = null;
    }
    private void releaseTemporaryPreviews(Replay owner) {
        KimodoMainPreview.closeCandidate(owner);
        var previous=session.previews.remove(owner);
        if(previous!=null){KimodoMainPreview.close(previous.token);if(mainPreviewToken==previous.token)mainPreviewToken=null;}
    }
    static void validateFreeze(Replay replay) {
        var controls=forReplay(replay);
        if(controls==null || !(replay.form.get() instanceof ModelForm form))throw new IllegalArgumentException("请打开人物 Kimodo 面板");
        controls.validateModel(form,MotionClip.baseline());
    }
    private void validateModel(ModelForm form, java.util.Map<String, MotionClip.Bind> binds) {
        validateModel(form, binds, false);
    }
    private void validateModel(ModelForm form, java.util.Map<String, MotionClip.Bind> binds, boolean mappedOnly) {
        ModelInstance instance = BBSModClient.getModels().getModel(form.model.get());
        if(instance==null||instance.model==null)throw new IllegalArgumentException("模型未加载");
        var profile=RigProfiles.resolve(form);
        if (profile==null && (instance.config.procedural.get() || instance.config.lookAt.isActive()
            || !instance.config.defaultPose.get().isEmpty() || !instance.config.sneakingPose.get().isEmpty()))
            throw new IllegalArgumentException("Use star_kimodo_fk_corrected: disable automatic model drivers");
        if (profile==null && ((!mappedOnly && !form.pose.getOriginalValue().isEmpty()) || !form.poseOverlay.getOriginalValue().isEmpty()
            || form.additionalOverlays.stream().anyMatch(p -> !p.getOriginalValue().isEmpty())))
            throw new IllegalArgumentException("Clear base pose and overlay on an actor copy");
        if (!form.boneTracks.get()) {
            if(RigProfiles.configured(form)==null)throw new IllegalArgumentException("请启用骨骼轨道");
            form.boneTracks.set(true);
        }
    }
    static void validateBind(Model model, java.util.Map<String, MotionClip.Bind> binds) {
        for (var entry : binds.entrySet()) {
            var group = model.getGroup(entry.getKey());
            var bind = entry.getValue();
            if (group == null || !java.util.Objects.equals(bind.parent(), group.parent == null ? null : group.parent.id)
                || group.initial.translate.distance(bind.origin()[0], bind.origin()[1], bind.origin()[2]) > .001F
                || group.initial.rotate.distance(bind.rotate()[0], bind.rotate()[1], bind.rotate()[2]) > .001F)
                throw new IllegalArgumentException("Rig mismatch: " + entry.getKey());
        }
    }
    private void check(MotionClip clip) {
        NewIKCompat.runtime().ensureIdle(panel);
        if (clip.editRange() != null && "native-bbs".equals(clip.editRange().projectId()) && session.nativeResult != null &&
            (actor != session.nativeGenerationOwner || !session.nativeResult.matches(session.nativeTimeline)))
            throw new IllegalArgumentException(KimodoText.text("native_result_unavailable"));
        if(clip.editRange()!=null && "native-bbs".equals(clip.editRange().projectId()) && session.nativeGenerationRootData!=null
            && !session.nativeGenerationRootData.equals(((KimodoReplayAccess)actor).kimodo$root().toData()))
            throw new IllegalArgumentException("Horizontal root changed since generation; generate again");
        if (staged != null && stagedStyle != null && !stagedStyle.equals(KimodoSettings.style()))
            throw new IllegalArgumentException(KimodoText.text("style_changed"));
        if (clip.continuation() != null || (session.continuation && clip != libraryPreviewClip)) {
            if (!session.continuation || session.capture == null || Math.abs(session.join - session.capture.join) > .0001F)
                throw new IllegalArgumentException("Continuation requires its generation snapshot; generate again");
            if (Math.abs(session.continuationTransition - MotionContinuation.transitionSeconds(session.capture.request)) > 1e-9)
                throw new IllegalArgumentException("Continuation transition changed; generate again");
            session.capture.verify(selected.get(), clip);
            if (session.replace) throw new IllegalArgumentException("Continuation cannot replace existing keys");
        }
        if (clip.editRange()!=null) {
            if (selected.get()!=actor) throw new IllegalArgumentException("Select the source actor again");
            MotionRange.verify((ModelForm)actor.form.get(),actor.properties,filmId(),actor.getId(),clip.editRange(),rangeOverwrite.getValue());
            if(reviewedRootData!=null && !reviewedRootData.equals(((KimodoReplayAccess)actor).kimodo$root().toData()))
                throw new IllegalArgumentException("Horizontal root changed after validation; validate again");
            if (reviewedRangeHash!=null && !reviewedRangeHash.equals(MotionRange.hash(actor,clip.editRange().start(),clip.editRange().end())))
                throw new IllegalArgumentException("Source changed after validation; validate and preview again");
        } else if (selected.get() != actor || !formData.equals(actor.form.toData())
            || !propertiesData.equals(actor.properties.toData()))
            throw new IllegalArgumentException("Actor changed; validate again");
        if (!(actor.form.get() instanceof ModelForm form)) throw new IllegalArgumentException("Root ModelForm required");
        NewIKCompat.runtime().configuration(form);
        if (clip.continuation() != null) validateModel(form, clip.bind());
        else {
            RigProfiles.validateClip(form,clip);
        }
        MotionWriter.ensureCompatibleTracks(actor.properties, bakeSettings(clip).disableIK());
        if (!form.boneTracks.get()) {
            if(RigProfiles.configured(form)==null)throw new IllegalArgumentException("请启用骨骼轨道");
            form.boneTracks.set(true);
        }
        // Full detached preparation also detects recovery conflicts before enabling Apply.
        if (clip.continuation() == null) MotionWriter.prepare(actor.properties, clip, start,
            bakeSettings(clip),
            importSettings(clip), form);
        else MotionAppend.prepare(actor.properties, clip, session.capture.join, bakeSettings(), form);
    }
    private void preview() {
        if (staged == null) { status = KimodoText.text("validate_first"); return; }
        try {
            check(staged);
            MotionClip clip = staged;
            long openedRevision = revision;
            var overlay = new KimodoPreviewPanel((ModelForm) actor.form.get(), actor.properties, clip, start, bakeSettings(), importSettings(),
                clip.continuation() == null ? null : session.capture.join, actor, () -> {
                if (staged != clip || revision != openedRevision) {
                    status = KimodoText.text("motion_changed");
                    return false;
                }
                return apply();
            }, () -> status);
            UIOverlay.addOverlay(getContext(), overlay, .85F, .85F);
        } catch (Exception e) { status = KimodoText.text("error", KimodoText.error(e.getMessage())); }
    }
    private boolean apply() {
        if (staged == null) { status = KimodoText.text("validate_first"); return false; }
        try {
            check(staged);
            panel.flushUndo();
            BakeSettings settings = bakeSettings();
            int frames = settings.frames(staged).size();
            boolean nativeApply = staged.editRange() != null && "native-bbs".equals(staged.editRange().projectId())
                && actor == session.nativeGenerationOwner && session.nativeResult != null && actor instanceof KimodoReplayAccess;
            if (storedStripId != null && actor instanceof KimodoReplayAccess access) {
                var applied=access.kimodo$timeline(); var strips=new java.util.ArrayList<>(applied.strips());
                var protectedStrip=strips.stream().filter(s -> s.id().equals(storedStripId)).findFirst().orElseThrow();
                if(protectedStrip.freeze()!=null)protectedStrip.freeze().verify(actor,protectedStrip,filmId());
                var generated=nativeGeneratedKeys(staged,start,settings,actor.properties,importSettings(),(ModelForm)actor.form.get());
                generated=editableGenerated(generated,protectedStrip);
                for(int i=0;i<strips.size();i++) if(strips.get(i).id().equals(storedStripId))
                    strips.set(i,strips.get(i).withResult(KimodoTimelineModel.GenerationState.APPLIED,strips.get(i).resultVersion()).withGeneratedKeys(generated));
                applied.replaceStrips(strips);
                var prepared=MotionWriter.prepare(actor.properties,staged,start,settings,importSettings(),(ModelForm)actor.form.get());
                if(protectedStrip.freeze()!=null)protectedStrip.freeze().protect(prepared,protectedStrip);
                KimodoNativeResult.commit(actor,actor.properties,access.kimodo$timelineData(),prepared,applied);
                session.nativeTimeline.replaceStripsPreservingSelection(applied.strips());
            } else if (nativeApply) {
                var applied = KimodoTimelineModel.fromJson(session.nativeTimeline.toJson().toString());
                var strips = new java.util.ArrayList<>(applied.strips());
                var generated = nativeGeneratedKeys(staged, start, settings, actor.properties,
                    importSettings(), (ModelForm) actor.form.get());
                for (int index : session.nativeGenerationIndices) {
                    var strip=strips.get(index);if(strip.freeze()!=null)strip.freeze().verify(actor,strip,filmId());
                    strips.set(index, strips.get(index).withResult(KimodoTimelineModel.GenerationState.APPLIED, session.nativeGenerationTaskId)
                        .withGeneratedKeys(editableGenerated(generated.stream().filter(key -> key.tick() >= strip.startTick()
                            && key.tick() <= strip.endTick()).toList(),strip)));
                }
                applied.replaceStrips(strips);
                var prepared = MotionWriter.prepare(actor.properties, staged, start, settings, importSettings(), (ModelForm)actor.form.get());
                for(int index:session.nativeGenerationIndices) {var strip=strips.get(index);if(strip.freeze()!=null)strip.freeze().protect(prepared,strip);}
                KimodoNativeResult.commit(actor, actor.properties, ((KimodoReplayAccess)actor).kimodo$timelineData(), prepared, applied);
                session.nativeTimeline.replaceStripsPreservingSelection(applied.strips());
            }
            else if (staged.continuation() == null) MotionWriter.commit(actor.properties, staged, start, settings, importSettings(), (ModelForm) actor.form.get());
            else {
                MotionAppend.commit(actor.properties, staged, session.capture.join, settings, (ModelForm) actor.form.get());
                start = (int)Math.ceil(session.capture.join);
                session.join = SegmentLedger.suggestedJoin(actor.properties, (float)(session.capture.join + MotionContinuation.STEP + staged.frames().get(staged.frames().size() - 1).tick()));
                session.capture = null;
            }
            staged = null;
            closeMainPreview();
            session.nativeGenerationMode = false;
            panel.flushUndo();
            status = KimodoText.text("applied", frames);
        } catch (Exception e) { status = KimodoText.text("error", KimodoText.error(e.getMessage())); return false; }
        try {
            panel.replayEditor.getExpandedTracks().set(mchorse.bbs_mod.film.replays.tracks.TrackId.property("", "pose").toKey(), true);
            panel.replayEditor.updateChannelsList();
            panel.getController().createEntities();
            panel.setCursor(start);
        } catch (Exception e) { status += KimodoText.text("refresh_failed", KimodoText.error(e.getMessage())); }
        return true;
    }

    private static java.util.List<KimodoTimelineModel.GeneratedKey> editableGenerated(java.util.List<KimodoTimelineModel.GeneratedKey> keys,KimodoTimelineModel.PromptStrip strip) {
        return strip.freeze()==null?keys:keys.stream().filter(k -> !strip.freeze().protectedAt(k.bone(),k.tick()-strip.startTick())).toList();
    }
    private static java.util.List<KimodoTimelineModel.GeneratedKey> nativeGeneratedKeys(MotionClip clip, int start,
            BakeSettings settings, mchorse.bbs_mod.film.replays.FormProperties source, ImportSettings imports,
            ModelForm form) {
        var full = new java.util.HashSet<Float>();
        for (float tick : clip.fullBodyKeyTicks()) full.add(tick);
        var result = new java.util.ArrayList<KimodoTimelineModel.GeneratedKey>();
        float end = start + clip.frames().get(clip.frames().size() - 1).tick();
        var frames = new java.util.ArrayList<MotionClip.Frame>(settings.frames(clip));
        // The optional white-circle fill at derived Full-Body times is authored
        // outside bake density, so record these keys too for the strip's clear action.
        if (imports.fillMissingFullBodyKeys()) for (float relative : clip.fullBodyKeyTicks())
            clip.frames().stream().filter(frame -> Math.abs(frame.tick() - relative) < .0001F).findFirst()
                .ifPresent(frame -> { if (frames.stream().noneMatch(value -> Math.abs(value.tick() - relative) < .0001F)) frames.add(frame); });
        for (MotionClip.Frame frame : frames) {
            float absolute = start + frame.tick();
            if (clip.editRange() != null && !java.util.Set.of("native-bbs","stored-bbs").contains(clip.editRange().projectId())
                && (absolute <= start || absolute >= end)) continue;
            boolean fullBodyMarker = full.stream().anyMatch(tick -> Math.abs(tick - frame.tick()) < .0001F);
            for (String bone : clip.bones()) {
                MotionClip.Value value = frame.bones().get(bone);
                if (value == null) continue;
                String category = KimodoTimelineModel.BAKED_NON_FULL_BODY;
                if (fullBodyMarker) {
                    var channel = source.get(mchorse.bbs_mod.film.replays.tracks.TrackId.bone("", bone));
                    boolean hadKey = false;
                    if (channel != null) for (Object rawKey : channel.getKeyframes()) {
                        var key = (mchorse.bbs_mod.utils.keyframes.Keyframe<?>) rawKey;
                        if (Math.abs(key.getTick() - absolute) < .0001F) { hadKey = true; break; }
                    }
                    if (!imports.fillMissingFullBodyKeys() || hadKey) continue;
                    var authoredPose = MotionWriter.authoredPose(source, form, bone, absolute, value);
                    var q = RigProfiles.rotation(clip.profile(),bone,authoredPose).normalize();
                    value = new MotionClip.Value(new float[]{q.x,q.y,q.z,q.w},
                        new float[]{authoredPose.translate.x,authoredPose.translate.y,authoredPose.translate.z},new float[]{authoredPose.scale.x,authoredPose.scale.y,authoredPose.scale.z});
                    category = "baked_full_body_fill";
                }
                result.add(new KimodoTimelineModel.GeneratedKey(bone, absolute,
                    java.util.List.of(value.q()[0], value.q()[1], value.q()[2], value.q()[3]),
                    java.util.List.of(value.t()[0], value.t()[1], value.t()[2]),
                    java.util.List.of(value.s()[0], value.s()[1], value.s()[2]),
                    category));
            }
        }
        return java.util.List.copyOf(result);
    }
}

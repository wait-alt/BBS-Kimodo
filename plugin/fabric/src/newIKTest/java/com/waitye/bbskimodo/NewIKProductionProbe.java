package com.waitye.bbskimodo;

import com.waitye.bbsnewik.NewIKConfig;
import com.waitye.bbsnewik.NewIKFilmSession;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.Map;
import mchorse.bbs_mod.data.types.MapType;
import mchorse.bbs_mod.forms.FormUtils;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.ui.dashboard.UIDashboard;
import mchorse.bbs_mod.ui.film.UIFilmPanel;
import net.fabricmc.api.ClientModInitializer;

/** Runs only in a disposable Fabric instance. Never included in the release mod. */
public final class NewIKProductionProbe implements ClientModInitializer {
    private static int checks;
    private static void check(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    @Override public void onInitializeClient() {
        try {
            Class<?> events = Class.forName("net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents");
            Class<?> listener = Class.forName("net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents$ClientStarted");
            Object started = events.getField("CLIENT_STARTED").get(null);
            Object callback = java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{listener},
                (proxy, method, args) -> {
                    if (method.getName().equals("onClientStarted")) {
                        try { run(); System.out.println("BBS_KIMODO_NEW_IK_PRODUCTION_OK " + checks); System.out.flush(); System.exit(0); }
                        catch (Throwable error) { error.printStackTrace(); System.out.flush(); System.err.flush(); System.exit(2); }
                    }
                    return null;
                });
            Class.forName("net.fabricmc.fabric.api.event.Event").getMethod("register", Object.class).invoke(started, callback);
        } catch (Exception e) { throw new IllegalStateException("Cannot register Kimodo compatibility probe",e); }
    }
    private static Field field(Class<?> owner, String name) throws Exception {
        Field field=owner.getDeclaredField(name); field.setAccessible(true); return field;
    }
    private static void blocked(NewIKCompat.Adapter compat, UIFilmPanel panel, String state) {
        check(compat.state(panel).equals(state), "expected state " + state + ", got " + compat.state(panel));
        try { compat.ensureIdle(panel); throw new AssertionError("accepted busy " + state); }
        catch (IllegalArgumentException expected) { check(expected.getMessage().endsWith(state), "busy explained"); }
    }
    private static void run() throws Exception {
        checkEditRange();
        NativeTimelineProductionChecks.run();
        StripEditingProductionChecks.run();
        NativeFeature060Checks.run();
        NativeFeature061Checks.run();
        CandidateProductionChecks.run();
        LocalProtectionChecks.run(true);
        FreezeProductionChecks.run();
        RigProductionChecks.run();
        PreviewEditingProductionChecks.run();
        PreviewTransformProductionChecks.run();
        NativeEditingChecks.run(MotionClip.read(Path.of(System.getProperty("kimodo.test.clip"))), true);
        RangeCurveChecks.run(System.getProperty("kimodo.test.clip"), true);
        MotionContinuationSamplingChecks.run(Path.of(System.getProperty("kimodo.test.real")));
        NewIKRegressionChecks.run(Path.of(System.getProperty("kimodo.test.clip")), Path.of(System.getProperty("kimodo.test.model")));
        NewIKRegressionChecks.run(Path.of(System.getProperty("kimodo.test.real")), Path.of(System.getProperty("kimodo.test.model")));
        NewIKRegressionChecks.run(Path.of(System.getProperty("kimodo.test.corrected")), Path.of(System.getProperty("kimodo.test.model")));
        var compat = NewIKCompat.runtime();
        check(compat.installed() && compat.compatible(), "Fabric metadata discovery and actual API compatibility");
        var form = new ModelForm();
        check(form.get("$new_ik") != null, "actual model mixin registers data");
        MapType chain = new MapType(); chain.putString("target","controller_left_arm");
        MapType config = new MapType(); config.put("left_arm_end",chain); NewIKConfig.setData(form,config);
        var copy = (ModelForm) FormUtils.copy(form);
        compat.verifyCopy(form,copy); check(compat.configuration(copy).equals(config), "actual FormUtils copy preserves config");
        UIFilmPanel panel = new UIFilmPanel((UIDashboard)null);
        check(panel.getController().getChildren(KimodoRootGizmoTool.class).size() == 1, "root gizmo registered exactly once");
        check(panel.getController().getChildren(KimodoSkeletonTool.class).size() == 1, "skeleton tool registered exactly once");
        check(panel.getController().getChildren(ScenePathTool.class).isEmpty()
            && panel.preview.getChildren(ScenePathOverlay.class).isEmpty(), "retired scene route controls stay hidden");
        var route = KimodoControls.path(panel);
        check(!route.enabled && !route.headingEnabled && route.points.isEmpty(), "route starts disabled with natural facing");
        Field sessions = field(NewIKFilmSession.class,"SESSIONS");
        Map<?,?> map = (Map<?,?>)sessions.get(null);
        int count=map.size();
        compat.ensureIdle(panel); check(map.size()==count,"inspection does not create a session");
        var session=NewIKFilmSession.get(panel);
        compat.ensureIdle(panel);
        for (var entry : Map.of("continuous","recording","rangeActive","range","pendingAnchorKey","pending",
                "releaseBakeQueued","pending","anchorSelected","selected").entrySet()) {
            Field f=field(NewIKFilmSession.class,entry.getKey()); f.setBoolean(session,true);
            blocked(compat,panel,entry.getValue());
            check(f.getBoolean(session),"guard never cancels user state");
            f.setBoolean(session,false);
        }
        Field pending=field(NewIKFilmSession.class,"pendingSingleTick"); pending.setInt(session,20);
        blocked(compat,panel,"pending"); check(pending.getInt(session)==20,"queued tick retained"); pending.setInt(session,-1);
        var gesture=session.anchorTransform().getGesture();
        Field editing=field(gesture.getClass(),"editing"); editing.setBoolean(gesture,true);
        blocked(compat,panel,"dragging"); editing.setBoolean(gesture,false);
        // NativeIKBakeJob has constructor dependencies; allocate only a marker for the non-null state check.
        Field unsafeField=sun.misc.Unsafe.class.getDeclaredField("theUnsafe"); unsafeField.setAccessible(true);
        var unsafe=(sun.misc.Unsafe)unsafeField.get(null);
        Field single=field(NewIKFilmSession.class,"singleJob"); single.set(session,unsafe.allocateInstance(single.getType()));
        blocked(compat,panel,"baking"); single.set(session,null);
        compat.ensureIdle(panel); check(compat.state(panel).equals("idle"),"session ready after operation completes");
        var controls=new KimodoControls(panel,()->null);
        check(controls!=null,"Kimodo controls instantiate beside New IK");
        var nativePrompt = KimodoControls.class.getDeclaredMethod("nativePromptRequest", java.util.List.class, double.class);
        nativePrompt.setAccessible(true);
        var gappedPrompts = (PromptTimeline.Request)nativePrompt.invoke(controls, java.util.List.of(
            new KimodoTimelineModel.PromptStrip(100, 140, "walk"),
            new KimodoTimelineModel.PromptStrip(160, 200, "turn")), 5D);
        check(gappedPrompts.segments().size()==2 && gappedPrompts.segments().get(0).end()==3D,
            "gap keeps preceding prompt until the next strip starts");
        check(gappedPrompts.segments().get(1).end()==5D && gappedPrompts.json(5D).size()==2,
            "nonzero strip origin produces exact request duration");
        var shortPrompts = (PromptTimeline.Request)nativePrompt.invoke(controls, java.util.List.of(
            new KimodoTimelineModel.PromptStrip(0, 2, "walk"),
            new KimodoTimelineModel.PromptStrip(2, 40, "turn")), 2D);
        check(shortPrompts.segments().size()==1 && shortPrompts.json(2D).size()==1
            && shortPrompts.summary().contains("walk") && shortPrompts.summary().contains("turn"),
            "too short native segments fall back to a valid combined request");
        var manyPrompts = new java.util.ArrayList<KimodoTimelineModel.PromptStrip>();
        for (int i=0; i<10; i++) manyPrompts.add(new KimodoTimelineModel.PromptStrip(i*20, (i+1)*20, "walk "+i));
        var mergedPrompts = (PromptTimeline.Request)nativePrompt.invoke(controls, manyPrompts, 10D);
        check(mergedPrompts.segments().size()==1 && mergedPrompts.json(10D).size()==1,
            "native selection beyond backend segment limit still produces a valid request");
        var configModule = mchorse.bbs_mod.BBSMod.getSettings().modules.get("kimodo");
        check(configModule != null && configModule.categories.size() == 6, "independent native BBS settings registered");
        check(configModule.get("performance","cache_mode") == KimodoSettings.cacheMode
            && configModule.get("appearance","constraint_view") == KimodoSettings.constraintView,
            "cache and constraint controls registered");
        var cacheWidgets = mchorse.bbs_mod.settings.ui.UIValueMap.create(KimodoSettings.cacheMode,controls);
        check(cacheWidgets.size()==4 && KimodoCacheSettings.options().get("mode").getAsString().equals("smart"),
            "smart cache defaults and native cache widgets");
        check(configModule.get("support", "homepage") instanceof KimodoSupport.Homepage,
            "support homepage registered in native settings");
        var supportWidgets = mchorse.bbs_mod.settings.ui.UIValueMap.create(configModule.get("support", "homepage"), controls);
        check(supportWidgets.stream().anyMatch(widget -> widget instanceof mchorse.bbs_mod.ui.framework.elements.utils.UIText text
            && text.getText().get().equals(KimodoSupport.URL)), "support card shows the current homepage");
        check(supportWidgets.stream().anyMatch(widget -> widget instanceof mchorse.bbs_mod.ui.framework.elements.buttons.UIButton button
            && button.label.get().equals(KimodoText.text("support_latest"))), "support card links to the public sponsor list");
        check(configModule.get("generation", "native_pose_conditions") == KimodoSettings.nativePoseConditions
            && configModule.get("generation", "native_root_conditions") == KimodoSettings.nativeRootConditions,
            "pose/root condition switches registered independently");
        check(KimodoSettings.nativePoseConditions.get() && KimodoSettings.nativeRootConditions.get(), "native conditions default enabled");
        check(configModule.get("appearance", "keyframe_style") == KimodoSettings.keyframeStyle, "native keyframe style registered");
        check(!mchorse.bbs_mod.settings.ui.UIValueMap.create(KimodoSettings.keyframeStyle, controls).isEmpty(), "native style picker visible");
        check(KimodoSettings.style().equals(KimodoSettings.defaultStyle()), "production white circle default");
        check(!KimodoSettings.disableIK.get(), "non-bone controls preserved by default");
        var settingsData = configModule.toData().copy();
        configModule.fromData(settingsData.copy());
        check(configModule.toData().equals(settingsData), "settings serialization stable");
        var startPad = (mchorse.bbs_mod.ui.framework.elements.input.UITrackpad) field(KimodoControls.class, "editorStart").get(controls);
        var durationPad = (mchorse.bbs_mod.ui.framework.elements.input.UITrackpad) field(KimodoControls.class, "editorDuration").get(controls);
        check(durationPad.getValue() == 40 && durationPad.min == 10 && durationPad.max == 200, "return ticks default and limits");
        var startMenu = (mchorse.bbs_mod.ui.framework.elements.context.UISimpleContextMenu) startPad.createContextMenu(null);
        var durationMenu = (mchorse.bbs_mod.ui.framework.elements.context.UISimpleContextMenu) durationPad.createContextMenu(null);
        check(startMenu != null && durationMenu != null, "cursor context menus registered");
        check(startMenu.actions.getList().size() == 1 && durationMenu.actions.getList().size() == 2, "literal cursor and range duration choices");
        panel.getRunner().ticks = 30;
        startMenu.actions.getList().get(0).runnable.run();
        check(startPad.getValue() == 30, "right-click cursor fills start");
        panel.getRunner().ticks = 70;
        durationMenu.actions.getList().get(0).runnable.run();
        check(durationPad.getValue() == 70, "literal cursor fills duration");
        durationMenu.actions.getList().get(1).runnable.run();
        check(durationPad.getValue() == 40, "range duration fills cursor minus start");
        var timingSession = field(KimodoControls.class, "session").get(controls);
        check(field(timingSession.getClass(), "editorStart").getDouble(timingSession) == 30
            && field(timingSession.getClass(), "editorDuration").getDouble(timingSession) == 40, "cursor values stored in session");
        KimodoSettings.returnTicks.set(60);
        var defaultsPanel = new UIFilmPanel((UIDashboard)null);
        var defaultsControls = new KimodoControls(defaultsPanel, ()->null);
        check(((mchorse.bbs_mod.ui.framework.elements.input.UITrackpad)field(KimodoControls.class,"editorDuration").get(defaultsControls)).getValue()==60, "new film reads configured defaults");
        check(durationPad.getValue()==40, "settings do not overwrite current film choice");
        configModule.fromData(settingsData.copy());
        check(configModule.save(configModule.file), "native settings save");
        KimodoSettings.returnTicks.set(80);
        check(mchorse.bbs_mod.BBSMod.getSettings().load(configModule,configModule.file) && KimodoSettings.returnTicks.get()==40, "native settings reload");
        Object resetToggle = field(KimodoControls.class, "keepEndReset").get(controls);
        check(!(boolean) resetToggle.getClass().getMethod("getValue").invoke(resetToggle), "end reset disabled by default");
        check(!KimodoSettings.originalSampling.get() && !KimodoSettings.clearMappedKeys.get() && !KimodoSettings.disableIK.get(), "all four import switches default off");
        check(KimodoSettings.followSourceRange.get() && KimodoSettings.preserveFullBodyStyle.get(), "source following and full-body styling default on");
        var missingFill = field(KimodoControls.class,"fillMissingFullBodyKeys").get(controls);
        check(KimodoSettings.fillMissingFullBodyKeys.get()
            && (boolean)missingFill.getClass().getMethod("getValue").invoke(missingFill),
            "missing full-body limb key fill defaults on in UI");
        Object controlsSession = field(KimodoControls.class, "session").get(controls);
        field(controlsSession.getClass(), "keepEndReset").setBoolean(controlsSession, false);
        var rebuilt = new KimodoControls(panel, () -> null);
        Object rebuiltToggle = field(KimodoControls.class, "keepEndReset").get(rebuilt);
        check(!(boolean) rebuiltToggle.getClass().getMethod("getValue").invoke(rebuiltToggle), "end reset choice survives controls rebuild");
        check(Math.abs(field(controlsSession.getClass(), "continuationTransition").getDouble(controlsSession) - 10D / 30D) < 1e-9, "default continuation transition");
        for (double seconds : new double[]{.8, 0, 2}) {
            field(controlsSession.getClass(), "continuationTransition").setDouble(controlsSession, seconds);
            var restored = new KimodoControls(panel, () -> null);
            var restoredSession = field(KimodoControls.class, "session").get(restored);
            double actual = field(restoredSession.getClass(), "continuationTransition").getDouble(restoredSession);
            check(Math.abs(actual - seconds) < 1e-9, "continuation duration survives controls rebuild");
        }
        ScenePathRenderProbe.run(panel);
        String language=mchorse.bbs_mod.BBSSettings.language.get();
        mchorse.bbs_mod.BBSSettings.language.set("zh_cn");
        KimodoText.reload(mchorse.bbs_mod.BBSModClient.getL10n());
        check(KimodoText.text("apply_actor").equals("应用到角色"),"Chinese in real runtime");
        check(KimodoText.text("continuation_transition").equals("续接过渡时长（秒）"), "continuation duration localized");
        check(KimodoText.error("Continuation transition must be 0..2 seconds").contains("0～2"), "transition validation localized");
        check(KimodoText.error("Update bridge to adjust continuation transition").contains("重启"), "old bridge duration warning localized");
        check(KimodoText.text("keep_end_reset").equals("保留末尾重置帧"), "end reset localized");
        check(KimodoText.text("root_correction").contains("减少滑步"),"root correction localized");
        check(KimodoText.text("path_enabled").equals("启用场景路线约束"), "scene route localized");
        check(KimodoText.text("path_heading").equals("指定初始朝向"), "initial heading localized");
        check(KimodoText.text("timeline_enabled").equals("分时间段提示词"), "timed prompts localized");
        check(KimodoText.text("path_time").contains("末点可改"), "final waypoint editable hint");
        check(KimodoText.error("Each segment requires at least 15 generated frames").contains("15"), "timed prompt validation localized");
        check(KimodoText.text("load_original").equals("载入修正前原动作"),"original loading localized");
        check(KimodoText.text("correction.unavailable").contains("保留原动作"),"correction failure explained");
        check(KimodoText.error("New IK session busy: selected").contains("普通骨骼"),"localized session conflict");
        mchorse.bbs_mod.BBSSettings.language.set(language);
        KimodoText.reload(mchorse.bbs_mod.BBSModClient.getL10n());
        var clip=MotionClip.read(Path.of(System.getProperty("kimodo.test.clip")));
        var properties=new mchorse.bbs_mod.film.replays.FormProperties("properties");
        var preview=new KimodoPreviewPanel(form,properties,clip,10,new BakeSettings(1,true),()->false,()->"");
        check(preview!=null,"preview constructs and verifies persistent config"); preview.onClose();
        map.remove(panel);
    }

    private static void checkEditRange() throws Exception {
        var actor=new mchorse.bbs_mod.film.replays.Replay("actor-A");
        actor.form.set(new ModelForm());
        for(String bone:MotionClip.BONES) {
            mchorse.bbs_mod.utils.keyframes.KeyframeChannel<mchorse.bbs_mod.utils.pose.PoseTransform> channel=actor.properties.getOrCreate(mchorse.bbs_mod.film.replays.tracks.TrackId.bone("",bone));
            for(int tick:new int[]{0,100,130,160,250}) {
                var pose=new mchorse.bbs_mod.utils.pose.PoseTransform();
                if(bone.equals("Move_X"))pose.translate.x=tick/100F;
                if(bone.equals("left_elbow"))pose.rotate.x=tick/30F;
                channel.get(channel.insert(tick,pose)).getInterpolation().setInterp(mchorse.bbs_mod.utils.interps.Interpolations.LINEAR);
            }
        }
        var capture=MotionRange.capture(actor,"film-A",100,160);
        check(capture.getAsJsonArray("frames").size()==91,"range inclusive 91 samples");
        check(capture.getAsJsonArray("frames").get(90).getAsJsonObject().getAsJsonObject("bones").getAsJsonObject("Move_X").getAsJsonArray("t").get(0).getAsFloat()==1.6F,"range exact last tick");
        java.nio.file.Files.writeString(Path.of(System.getProperty("kimodo.test.range")),new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(capture));
        System.out.println("BBS_KIMODO_EDIT_RANGE_CAPTURE_OK 2");
    }
}

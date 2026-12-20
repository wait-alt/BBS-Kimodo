package com.waitye.bbskimodo;

import java.util.*;
import mchorse.bbs_mod.ui.framework.elements.UIElement;
import mchorse.bbs_mod.ui.framework.elements.buttons.UIToggle;
import mchorse.bbs_mod.film.*;
import mchorse.bbs_mod.film.replays.*;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.forms.entities.StubEntity;
import mchorse.bbs_mod.ui.dashboard.UIDashboard;
import mchorse.bbs_mod.ui.dashboard.panels.UIDataDashboardPanel;
import mchorse.bbs_mod.ui.film.UIFilmPanel;
import mchorse.bbs_mod.ui.film.controller.FilmEditorController;
import mchorse.bbs_mod.ui.film.utils.undo.ValueChangeUndo;
import mchorse.bbs_mod.utils.undo.UndoManager;
import mchorse.bbs_mod.utils.pose.PoseTransform;
import mchorse.bbs_mod.api.client.events.*;

/** Real transformed capture, local-curve playback, film persistence and native undo. */
final class FreezeProductionChecks {
    static int checks;
    static void check(boolean ok,String why){checks++;if(!ok)throw new AssertionError("Freeze production: "+why);}
    static void same(PoseTransform a,PoseTransform b,String why){check(a.translate.distance(b.translate)<1e-5&&Math.abs(a.createRotation().normalize().dot(b.createRotation().normalize()))>1-1e-6,why);}
    static void run() throws Exception {
        var model=new mchorse.bbs_mod.cubic.data.model.Model(null);
        var groups=new LinkedHashMap<String,mchorse.bbs_mod.cubic.data.model.ModelGroup>();
        MotionClip.baseline().forEach((name,bind)->{var group=new mchorse.bbs_mod.cubic.data.model.ModelGroup(name);group.initial.translate.set(bind.origin());group.initial.rotate.set(bind.rotate());groups.put(name,group);});
        MotionClip.baseline().forEach((name,bind)->{if(bind.parent()==null)model.topGroups.add(groups.get(name));else groups.get(bind.parent()).children.add(groups.get(name));});model.initialize();
        String modelId="kimodo-freeze-probe";
        var instance=new mchorse.bbs_mod.cubic.ModelInstance(modelId,model,null,null);instance.config.procedural.set(false);
        mchorse.bbs_mod.BBSModClient.getModels().models.put(modelId,instance);
        var film=new Film();film.setId("freeze-probe");var replay=film.replays.addReplay();var access=(KimodoReplayAccess)replay;
        var form=new ModelForm();form.model.set(modelId);form.boneTracks.set(true);replay.form.set(form);
        for(String bone:MotionClip.BONES)replay.properties.put(TrackId.bone("",bone),LocalProtectionChecks.curve(0));
        var menu=new UIDashboard();menu.orbitUI.setControl(false);var panel=new UIFilmPanel(menu);
        var data=UIDataDashboardPanel.class.getDeclaredField("data");data.setAccessible(true);data.set(panel,film);
        panel.replayEditor.setFilm(film);panel.replayEditor.setReplay(replay);menu.main.add(panel);var controls=new KimodoControls(panel,()->replay);
        var motion=MotionClip.read(java.nio.file.Path.of(System.getProperty("kimodo.test.clip")));
        var strip=new KimodoTimelineModel.PromptStrip(0,40,"turn").withMotion(KimodoStoredMotion.encode(motion),"saved");
        var freeze=LimbFreeze.empty(40).selection(5.25,34.75,2,40).captureReference(replay,strip,film.getId(),true);
        freeze=freeze.selection(2.5,12.1,2,40).capture(replay,strip,film.getId(),List.of(LimbFreeze.Group.LEFT_ARM),false).selection(5.25,34.75,2,40);
        freeze.verify(replay,strip,film.getId());check(true,"actual mixed adopted/BBS source capture verifies");
        var view = new KimodoConstraints.View(List.of(strip.withFreeze(freeze)),true,true);
        check(view.frozen(5.25).contains("head") && view.frozen(34.75).contains("head"),"reference boundaries protected");
        check(view.frozen(12.1F).contains("left_arm") && !view.frozen(12.1F).contains("head")
            && view.frozen(13).isEmpty(),"fractional limb freeze endpoints match playback");
        var timeline=new KimodoTimelineModel();timeline.add(strip.withFreeze(freeze));access.kimodo$timeline(timeline);
        var history=new UndoManager<mchorse.bbs_mod.settings.values.core.ValueGroup>();
        var original=replay.properties.toData().copy();var prepared=new FormProperties("new");
        var partial=LimbFreeze.empty(40).selection(10,20,2,40).captureReference(replay,strip,film.getId(),true)
            .capture(replay,strip,film.getId(),EnumSet.complementOf(EnumSet.of(LimbFreeze.Group.ALL)),true);
        check(partial.allFrozen(),"legacy selection plus same interval locks reproduces the bug");
        var normal=partial.wholeStrip(40);
        check(!normal.allFrozen(),"normal generation has unlocked regions on both sides");
        for(String bone:MotionClip.BONES){var windows=normal.editable(bone);check(windows.size()==2&&windows.get(0)[0]==0&&windows.get(0)[1]==10&&windows.get(1)[0]==20&&windows.get(1)[1]==40,"two unlocked windows "+bone);}
        check(normal.protectedAt("left_arm",15)&&!normal.protectedAt("left_arm",5)&&!normal.protectedAt("left_arm",30),"ordinary generation only protects explicit interval");
        // The stress fixture above has non-root translation; canonical Star inference is rotation-only.
        for(String bone:MotionClip.BONES)if(!bone.equals("Move_X")){
            mchorse.bbs_mod.utils.keyframes.KeyframeChannel<PoseTransform> channel=replay.properties.get(TrackId.bone("",bone));
            for(var key:channel.getKeyframes())key.getValue().translate.zero();
        }
        var inferenceFreeze=LimbFreeze.empty(40).selection(10,20,2,40).captureReference(replay,strip,film.getId(),true)
            .capture(replay,strip,film.getId(),EnumSet.complementOf(EnumSet.of(LimbFreeze.Group.ALL)),true).wholeStrip(40);
        var nativeRequest=NativeGenerationConditions.capture(replay,0,40,MotionRange.hash(replay,0,40),false,false);
        nativeRequest.add("local_protection",inferenceFreeze.request(replay,strip));
        var identity=new com.google.gson.JsonObject();identity.addProperty("film_id",film.getId());identity.addProperty("actor_id",replay.getId());
        var ids=new com.google.gson.JsonArray();ids.add(strip.id());identity.add("strip_ids",ids);identity.addProperty("root_sha256",CandidateBatch.rootHash(access.kimodo$root().toData()));nativeRequest.add("identity",identity);
        var payload=com.google.gson.JsonParser.parseString("{\"prompt\":\"A person steps sideways and raises their arms.\",\"duration\":2,\"seed\":42,\"steps\":10,\"generation_options\":{\"num_samples\":1,\"cfg\":true,\"text_weight\":2,\"constraint_weight\":2,\"transition_frames\":5,\"postprocess\":false,\"root_margin\":0.04}}").getAsJsonObject();payload.add("native_conditions",nativeRequest);
        payload.add("generation_options",new GenerationOptions(1,true,2,2,5,false,.04,42,10).json());
        java.nio.file.Files.writeString(java.nio.file.Path.of("workflow-073-freeze.request.json"),payload.toString());
        replay.properties.fromData(original.copy());
        var selectedRange=normal.selection(22,32,2,40);
        check(selectedRange.protectedAt("left_arm",5)&&!selectedRange.protectedAt("left_arm",26)&&selectedRange.protectedAt("left_arm",36),"explicit regeneration still protects outside selection");
        // Literal character input must save before another key, blur, or right-click.
        var refreshPrompt=KimodoControls.class.getDeclaredMethod("syncNativeTimeline");refreshPrompt.setAccessible(true);refreshPrompt.invoke(controls);
        KimodoControls.selectNativeStrip(replay,0,false);
        var promptField=KimodoControls.class.getDeclaredField("nativeStripPrompt");promptField.setAccessible(true);
        var prompt=(mchorse.bbs_mod.ui.framework.elements.input.text.UITextarea<?>)promptField.get(controls);
        var uiContext=panel.getContext();prompt.focus(uiContext);prompt.selectAll();uiContext.setKeyTyped('跑');
        check(prompt.subTextInput(uiContext),"literal text input handled");
        check(access.kimodo$timeline().strips().get(0).prompt().equals("跑"),"panel saves immediately without delayed key callback");
        KimodoControls.editNativePrompt(replay,0,"walk forward");
        check(prompt.getText().equals("walk forward"),"context menu refreshes panel text");
        var sessionField=KimodoControls.class.getDeclaredField("session");sessionField.setAccessible(true);var session=sessionField.get(controls);
        var timelineField=session.getClass().getDeclaredField("nativeTimeline");timelineField.setAccessible(true);
        check(((KimodoTimelineModel)timelineField.get(session)).selected().equals(Set.of(0)),"prompt editing retains timeline selection");
        prompt.unfocus(uiContext);
        var indicesField = session.getClass().getDeclaredField("nativeGenerationIndices");
        var startingField = session.getClass().getDeclaredField("bridgeStarting");
        var taskField = session.getClass().getDeclaredField("task");
        var stateField = GenerationTask.class.getDeclaredField("state");
        var update = KimodoControls.class.getDeclaredMethod("handleNativeGenerationTask");
        for (var field : List.of(indicesField,startingField,taskField,stateField)) field.setAccessible(true);
        update.setAccessible(true);
        var indices = (List<Integer>)indicesField.get(session);
        var task = taskField.get(session);
        var previousState = stateField.get(task);
        try {
            indices.add(0);
            stateField.set(task,"failed");
            startingField.setBoolean(session,true);
            update.invoke(controls);
            check(indices.equals(List.of(0)),"previous failure does not discard retry during Bridge startup");
        } finally {
            indices.clear();
            stateField.set(task,previousState);
            startingField.setBoolean(session,false);
        }
        mchorse.bbs_mod.data.types.BaseType[] before={null};replay.preCallback((v,f)->before[0]=replay.toData().copy());
        replay.postCallback((v,f)->history.pushUndo(new ValueChangeUndo(replay.getPath(),before[0],replay.toData().copy()).noMerging()));
        for(String bone:MotionClip.BONES)prepared.put(TrackId.bone("",bone),LocalProtectionChecks.curve(1));
        freeze.protect(prepared,strip);KimodoNativeResult.commit(replay,replay.properties,access.kimodo$timelineData(),prepared,timeline);
        check(history.getTotalUndos()==1,"protected write is one native undo");
        freeze.verify(replay,strip,film.getId());check(true,"explicit source differing from reference verifies after write");
        check(history.undo(film)&&original.equals(replay.properties.toData()),"native undo restores original curves");
        check(history.redo(film),"native redo restores protected write");freeze.verify(replay,strip,film.getId());
        mchorse.bbs_mod.utils.keyframes.KeyframeChannel<PoseTransform> torso=replay.properties.get(TrackId.bone("","torso"));
        MotionWriter.importedKey(torso,17.25F,new PoseTransform(),false);freeze.verify(replay,strip,film.getId());check(true,"editing unprotected local curve preserves freeze");
        var bytes=new java.io.ByteArrayOutputStream();mchorse.bbs_mod.data.storage.DataStorage.writeToStream(bytes,film.toData());
        var loaded=new Film();loaded.fromData(mchorse.bbs_mod.data.storage.DataStorage.readFromStream(new java.io.ByteArrayInputStream(bytes.toByteArray())).asMap());
        var saved=loaded.replays.getList().get(0);var savedFreeze=((KimodoReplayAccess)saved).kimodo$timeline().strips().get(0).freeze();
        check(freeze.equals(savedFreeze),"actual film binary restores full freeze snapshot");
        for(float tick:new float[]{0,2.5F,4.75F,7.33F,12.1F,34.75F,38.2F,40})
            same(freeze.frozen("left_arm",tick),(PoseTransform)saved.properties.get(TrackId.bone("","left_arm")).interpolate(tick),"saved frozen arm "+tick);
        var entity=new StubEntity();entity.setForm(form);var controller=new FilmEditorController(film,panel.getController());controller.getEntities().put(replay.getId(),entity);
        var context=FilmControllerContext.instance;var previous=context.entities;var prevReplay=context.replay;
        try {
            KimodoMainPreview.register();KimodoMainPreview.syncStored(controller,t->7.33F);context.entities=controller.getEntities();context.replay=replay;
            model.resetPose();FormPoseEvents.MODEL_POSE.invoker().apply(form,entity,instance,0,new org.joml.Matrix4f(),FormPoseEvents.Pass.RENDER);
            var expected=freeze.frozen("left_arm",7.33);
            check(Math.abs(model.getGroup("left_arm").current.createRotation().normalize().dot(model.getGroup("left_arm").initial.createRotation().normalize().mul(expected.createRotation().normalize())))>1-1e-5,"MODEL_POSE uses exact target local snapshot");
        } finally {FilmEvents.SHUTDOWN.invoker().onFilmShutdown(controller);context.entities=previous;context.replay=prevReplay;replay.resetCallbacks();}
        KimodoRootNodes.insert(replay,7);
        try {freeze.verify(replay,strip,film.getId());throw new AssertionError("new independent root accepted");}catch(IllegalArgumentException expected){checks++;}
        var full=LimbFreeze.empty(40).captureReference(replay,strip,film.getId(),true)
            .capture(replay,strip,film.getId(),EnumSet.complementOf(EnumSet.of(LimbFreeze.Group.ALL)),true);
        check(full.allFrozen(),"whole body local freeze has no editable channels");
        var fullStrip=new KimodoTimelineModel.PromptStrip(0,40,"walk");
        var blank = new KimodoTimelineModel.PromptStrip(10,50,"walk");
        var editor = new KimodoFreezePanel(replay,blank,film.getId(),v -> {},() -> {});
        var partsField = KimodoFreezePanel.class.getDeclaredField("parts");
        partsField.setAccessible(true);
        var parts = (java.util.Map<LimbFreeze.Group,UIToggle>)partsField.get(editor);
        for (int[] size : List.of(new int[]{240,180},new int[]{520,330})) {
            editor.xy(0,0).w(size[0]).h(size[1]);
            editor.resize();
            var children = editor.content.getChildren();
            var fields = ((UIElement)children.get(0)).area;
            var statusArea = ((UIElement)children.get(1)).area;
            var actions = ((UIElement)children.get(2)).area;
            check(fields.h>0 && fields.y+fields.h<=statusArea.y && statusArea.y+statusArea.h<=actions.y
                && actions.h>0 && actions.y+actions.h<=editor.area.h,"freeze footer stays visible");
            for (var part : parts.values())
                check(part.area.w>0 && part.area.x>=fields.x && part.area.x+part.area.w<=fields.x+fields.w,
                    "limb toggles stay within scroll view");
        }
        var beginField = KimodoFreezePanel.class.getDeclaredField("begin");
        beginField.setAccessible(true);
        ((mchorse.bbs_mod.ui.framework.elements.input.UITrackpad)beginField.get(editor)).setValue(20);
        var arm = parts.get(LimbFreeze.Group.LEFT_ARM);
        arm.setValue(true);
        arm.callback.accept(arm);
        var edited = editor.selection(false);
        check(edited.locks().get(0).source().equals("bbs-tracks"),"empty strip defaults to BBS tracks");
        check(edited.locks().get(0).start()==10 && edited.locks().get(0).end()==40,
            "absolute timeline range stored relative to strip");
        var lockedEditor = new KimodoFreezePanel(replay,blank.withFreeze(edited),film.getId(),v -> {},() -> {});
        check(lockedEditor.selection(false).equals(edited),"untouched partial lock survives save");
        arm = ((java.util.Map<LimbFreeze.Group,UIToggle>)partsField.get(lockedEditor)).get(LimbFreeze.Group.LEFT_ARM);
        check(arm.getValue() && arm.label.get().contains("*"),"partial freeze is visible and can be unticked");
        arm.setValue(false);
        arm.callback.accept(arm);
        check(lockedEditor.selection(false)==null,"last unlock releases reference and strip restrictions");
        check(editor.selection(true).editStart()==10,"regenerate retains the selected range");
        full=LimbFreeze.empty(40).captureReference(replay,fullStrip,film.getId(),true)
            .capture(replay,fullStrip,film.getId(),EnumSet.complementOf(EnumSet.of(LimbFreeze.Group.ALL)),true);
        timeline.replaceStrips(List.of(fullStrip.withFreeze(full)));access.kimodo$timeline(timeline);
        var refresh=KimodoControls.class.getDeclaredMethod("syncNativeTimeline");refresh.setAccessible(true);refresh.invoke(controls);
        var tracksBefore=replay.properties.toData().copy();KimodoControls.generateNativeStrip(replay,0);
        var status=KimodoControls.class.getDeclaredField("status");status.setAccessible(true);check(status.get(controls).toString().contains("全部冻结"),"full freeze takes no-inference branch: "+status.get(controls));
        check(access.kimodo$timeline().strips().get(0).previewEnabled(),"full freeze enables persisted local preview without inference");
        check(tracksBefore.equals(replay.properties.toData()),"full freeze leaves source keys unchanged");
        check(full.snapshot(40).frames().size()>=2,"full freeze can reconstruct a standalone preview");
        System.out.println("BBS_KIMODO_FREEZE_PRODUCTION_OK "+checks);
    }
}

package com.waitye.bbskimodo;

import mchorse.bbs_mod.film.Film;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.film.replays.tracks.TrackKind;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.ui.dashboard.UIDashboard;
import mchorse.bbs_mod.ui.dashboard.panels.UIDataDashboardPanel;
import mchorse.bbs_mod.ui.film.UIFilmPanel;
import mchorse.bbs_mod.ui.film.replays.UIReplaysEditor;
import mchorse.bbs_mod.utils.pose.PoseTransform;

/** Checks actual replay/editor mixins in a disposable Fabric client. */
final class NativeTimelineProductionChecks {
    private static int checks;
    private static void check(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static java.lang.reflect.Field field(Class<?> owner, String name) throws Exception {
        var field = owner.getDeclaredField(name); field.setAccessible(true); return field;
    }
    static void run() throws Exception {
        var film = new Film();
        var first = film.replays.addReplay(); var second = film.replays.addReplay();
        var groups = com.google.gson.JsonParser.parseString(java.nio.file.Files.readString(
            java.nio.file.Path.of(System.getProperty("kimodo.test.model"))))
            .getAsJsonObject().getAsJsonObject("model").getAsJsonObject("groups");
        var skeleton = new mchorse.bbs_mod.cubic.data.model.Model(null);
        var bones = new java.util.LinkedHashMap<String, mchorse.bbs_mod.cubic.data.model.ModelGroup>();
        groups.entrySet().forEach(entry -> bones.put(entry.getKey(), new mchorse.bbs_mod.cubic.data.model.ModelGroup(entry.getKey())));
        groups.entrySet().forEach(entry -> {
            var json = entry.getValue().getAsJsonObject();
            String parent = json.has("parent") ? json.get("parent").getAsString() : "";
            if (parent.isEmpty()) skeleton.topGroups.add(bones.get(entry.getKey()));
            else bones.get(parent).children.add(bones.get(entry.getKey()));
        });
        MotionClip.baseline().forEach((name,bind)->{bones.get(name).initial.translate.set(bind.origin());bones.get(name).initial.rotate.set(bind.rotate());});
        bones.get("Move_X").children.add(new mchorse.bbs_mod.cubic.data.model.ModelGroup("unmapped"));
        skeleton.initialize();
        String modelId = "kimodo_native_timeline_probe";
        mchorse.bbs_mod.BBSModClient.getModels().models.put(modelId,
            new mchorse.bbs_mod.cubic.ModelInstance(modelId, skeleton, null, null));
        var form = new ModelForm(); form.model.set(modelId); form.boneTracks.set(true);
        first.form.set(form); second.form.set(new ModelForm());
        check(first instanceof KimodoReplayAccess && second instanceof KimodoReplayAccess, "replay metadata mixin applied");
        var model = new KimodoTimelineModel();
        model.add(new KimodoTimelineModel.PromptStrip(100,160,"walk"));
        ((KimodoReplayAccess)first).kimodo$timeline(model);
        check(((KimodoReplayAccess)second).kimodo$timeline().strips().isEmpty(), "independent role metadata");
        var copied = new Replay("copy"); copied.fromData(first.toData().copy());
        check(((KimodoReplayAccess)copied).kimodo$timeline().strips().equals(model.strips()), "metadata survives film serialization");
        for (String bone : MotionClip.BONES) {
            var channel = first.properties.<PoseTransform>getOrCreate(TrackId.bone("",bone));
            channel.insert(100,new PoseTransform()); channel.insert(112.5F,new PoseTransform());
        }
        first.properties.<PoseTransform>getOrCreate(TrackId.bone("","unmapped")).insert(100,new PoseTransform());
        check(KimodoTimelineOverlay.mappedKeyTimes(first).equals(java.util.List.of(100D,112.5D)), "full body derives from all twelve mapped tracks");
        var sourceBefore = first.toData().copy();
        KimodoRootNodes.insert(first,100); KimodoRootNodes.insert(first,112.5F);
        sourceBefore=first.toData().copy();
        var conditionPayload = NativeGenerationConditions.capture(first,100,160,"a".repeat(64),true,true);
        var conditionSamples = conditionPayload.getAsJsonArray("samples");
        check(conditionSamples.size()==2 && conditionSamples.get(1).getAsJsonObject().get("frame_index").getAsInt()==19, "production captures fractional authored conditions on aligned grid");
        check(conditionSamples.get(1).getAsJsonObject().getAsJsonObject("bones").size()==12, "production samples all mapped bones");
        check(conditionSamples.get(0).getAsJsonObject().get("pose").getAsBoolean() && conditionSamples.get(1).getAsJsonObject().get("root").getAsBoolean(), "production condition flags include actual root keys");
        check(first.toData().equals(sourceBefore), "condition sampling never changes replay");
        var anchorOnly = NativeGenerationConditions.capture(first,100,160,"a".repeat(64),false,false).getAsJsonArray("samples");
        check(anchorOnly.size()==1 && !anchorOnly.get(0).getAsJsonObject().get("pose").getAsBoolean(), "disabled conditions preserve coordinates without locking source pose");
        var panel = new UIFilmPanel((UIDashboard)null);
        field(UIDataDashboardPanel.class,"data").set(panel,film);
        var editor = panel.replayEditor;
        field(UIReplaysEditor.class,"allMode").setBoolean(editor,true);
        editor.area.set(0,0,900,300);
        editor.setFilm(film); editor.setTimelineVisible(true); editor.resize();
        check(editor.keyframeEditor != null, "actual replay keyframe editor created");
        var rootSheet=editor.keyframeEditor.view.getDopeSheet().getSheets().stream().filter(s -> "kimodo_horizontal_root".equals(s.id)).toList();
        check(rootSheet.size()==1 && rootSheet.get(0).channel==((KimodoReplayAccess)first).kimodo$root(), "independent root uses actual native sheet and channel");
        var rootTool = new KimodoRootGizmoTool(panel.getController());
        editor.keyframeEditor.view.pickKeyframe(((KimodoReplayAccess)first).kimodo$root().get(1));
        check(Math.abs(panel.getCursor(0F)-112.5F)<.0001F, "native root selection seeks exact fractional key time");
        check(rootTool.target(null)!=null, "native row selection activates root viewport tool");
        editor.keyframeEditor.view.pickKeyframe(first.properties.<PoseTransform>get(TrackId.bone("","left_arm")).get(0));
        check(rootTool.target(null)==null, "limb selection releases horizontal root tool");
        check(editor.getChildren(KimodoTimelineHeader.class).size()==1, "one dedicated header created");
        var header = editor.getChildren(KimodoTimelineHeader.class).get(0);
        check(header.area.h==46 && header.area.ey()==editor.keyframeEditor.area.y, "lanes above, without covering keyframes");
        check(header.area.x==editor.keyframeEditor.area.x && header.area.w==editor.keyframeEditor.area.w, "lanes follow category bar width");
        check(header.isVisible(), "header visible in keyframe mode");
        check(panel.cameraEditor.getChildren(KimodoTimelineHeader.class).isEmpty(), "camera editor has no native lanes");
        for (int i=0;i<3;i++) editor.updateChannelsList();
        check(editor.getChildren(KimodoTimelineHeader.class).size()==1 && header.getParent()==null, "rebuild removes old header");
        header=editor.getChildren(KimodoTimelineHeader.class).get(0);
        editor.setActionsMode(true); check(!header.isVisible(), "action mode hides native lanes");
        editor.setActionsMode(false); check(header.isVisible(), "keyframe mode restores lanes");
        model.trackView(KimodoTimelineModel.TrackView.FOUR_LIMBS);
        ((KimodoReplayAccess)first).kimodo$timeline(model); editor.updateChannelsList();
        var sheets=editor.keyframeEditor.view.getDopeSheet().getSheets();
        var mapped=new java.util.HashSet<String>();
        boolean unrelated=false;
        for (var sheet:sheets) {
            if (!sheet.isBoneTrack || sheet.id==null) continue;
            var id=TrackId.parse(sheet.id,TrackKind.BONE);
            if (id==null || !id.formPath().isEmpty()) continue;
            if (MotionClip.BONES.contains(id.subject())) mapped.add(id.subject());
            if (id.subject().equals("unmapped")) unrelated=true;
            if (sheet.parent!=null) check(sheets.contains(sheet.parent) && sheet.parent.children.contains(sheet), "filtered row has an existing parent");
        }
        check(mapped.equals(java.util.Set.of("Move_X","left_arm","right_arm","left_leg","right_leg")), "four-limb view filters real rows: " + mapped);
        check(unrelated,"unmapped rows retained");
        model.trackView(KimodoTimelineModel.TrackView.TWELVE_BONES);
        ((KimodoReplayAccess)first).kimodo$timeline(model); editor.updateChannelsList();
        long count=editor.keyframeEditor.view.getDopeSheet().getSheets().stream().filter(s -> s.isBoneTrack && s.id!=null)
            .map(s->TrackId.parse(s.id,TrackKind.BONE)).filter(id->id!=null && id.formPath().isEmpty() && MotionClip.BONES.contains(id.subject())).count();
        check(count==12,"twelve-bone view restores actual rows");
        header=editor.getChildren(KimodoTimelineHeader.class).get(0);
        editor.setReplay(second); check(!header.isVisible() && header.getParent()==null,"switch actor detaches prior lanes");
        editor.setReplay(null); check(editor.getChildren(KimodoTimelineHeader.class).isEmpty(),"no actor leaves no header");
        previewChecks(panel,film,first,second,skeleton);
        System.out.println("BBS_KIMODO_NATIVE_TIMELINE_PRODUCTION_OK " + checks);
    }

    private static void previewChecks(UIFilmPanel panel, Film film, Replay first, Replay second,
                                       mchorse.bbs_mod.cubic.data.model.Model skeleton) throws Exception {
        var a = new java.util.LinkedHashMap<String,MotionClip.Value>();
        var b = new java.util.LinkedHashMap<String,MotionClip.Value>();
        for (String bone : MotionClip.BONES) {
            a.put(bone,new MotionClip.Value(new float[]{0,0,0,1},new float[]{0,0,0}));
            b.put(bone,new MotionClip.Value(new float[]{0,0,0,1},new float[]{bone.equals("Move_X")?20:0,0,0}));
        }
        var clip = new MotionClip(java.util.Map.of(),java.util.List.of(new MotionClip.Frame(0,a),new MotionClip.Frame(20,b)),"probe-native-sequence-v2");
        var formA = new ModelForm();var formB = new ModelForm();
        var entityA = new mchorse.bbs_mod.forms.entities.StubEntity();entityA.setForm(formA);
        var entityB = new mchorse.bbs_mod.forms.entities.StubEntity();entityB.setForm(formB);
        java.util.Map<String,mchorse.bbs_mod.forms.entities.IEntity> entities = new java.util.HashMap<>();
        entities.put(first.getId(),entityA);entities.put(second.getId(),entityB);
        var instance = new mchorse.bbs_mod.cubic.ModelInstance("probe",skeleton,null,null);
        var context = mchorse.bbs_mod.film.FilmControllerContext.instance;
        var oldEntities=context.entities;var oldReplay=context.replay;
        try {
            KimodoMainPreview.register();context.entities=entities;context.replay=first;
            Object tokenA=KimodoMainPreview.open(first,clip,0,entities,t->4+t,t->true);
            Object tokenB=KimodoMainPreview.open(second,clip,0,entities,t->12+t,t->true);
            var event=mchorse.bbs_mod.api.client.events.FormPoseEvents.MODEL_POSE.invoker();
            skeleton.resetPose();event.apply(formA,entityA,instance,.25F,new org.joml.Matrix4f(),mchorse.bbs_mod.api.client.events.FormPoseEvents.Pass.RENDER);
            check(Math.abs(skeleton.getGroup("Move_X").current.translate.x-4.25F)<.0001,"render uses sub-tick film clock");
            skeleton.resetPose();event.apply(formB,entityB,instance,.5F,new org.joml.Matrix4f(),mchorse.bbs_mod.api.client.events.FormPoseEvents.Pass.MATRICES);
            check(Math.abs(skeleton.getGroup("Move_X").current.translate.x-12.5F)<.0001,"nested actor B uses its own preview despite actor A global context");
            KimodoMainPreview.close(tokenB);skeleton.resetPose();
            event.apply(formB,entityB,instance,.5F,new org.joml.Matrix4f(),mchorse.bbs_mod.api.client.events.FormPoseEvents.Pass.RENDER);
            check(skeleton.getGroup("Move_X").current.translate.x==0,"A preview cannot change B sharing the same model instance");
            event.apply(formB,entityA,instance,.5F,new org.joml.Matrix4f(),mchorse.bbs_mod.api.client.events.FormPoseEvents.Pass.RENDER);
            check(skeleton.getGroup("Move_X").current.translate.x==0,"attachment form excluded");
            context.entities=new java.util.HashMap<>(entities);
            event.apply(formA,entityA,instance,.5F,new org.joml.Matrix4f(),mchorse.bbs_mod.api.client.events.FormPoseEvents.Pass.RENDER);
            check(skeleton.getGroup("Move_X").current.translate.x==0,"different film controller excluded");context.entities=entities;
            KimodoMainPreview.close(null);check(KimodoMainPreview.contains(tokenA),"null close preserves active actor");
            KimodoMainPreview.toggle(first);check(!KimodoMainPreview.isActive(tokenA),"preview can be disabled");
            KimodoMainPreview.toggle(first);check(KimodoMainPreview.isActive(tokenA),"preview can be re-enabled");
            KimodoMainPreview.close(tokenA);

            var controls=new KimodoControls(panel,()->first);
            field(KimodoControls.class,"actor").set(controls,first);
            var activate=KimodoControls.class.getDeclaredMethod("activateMainPreview",MotionClip.class);activate.setAccessible(true);activate.invoke(controls,clip);
            check(KimodoMainPreview.isActive(first),"controls activate main preview");
            var invalidate=KimodoControls.class.getDeclaredMethod("invalidateBake");invalidate.setAccessible(true);invalidate.invoke(controls);
            check(KimodoMainPreview.isActive(first),"changing bake settings preserves direct preview");
            KimodoMainPreview.discard(first);controls.restoreMainPreviews();
            check(KimodoMainPreview.isActive(first),"preview recovers after controller shutdown");
            var rebuilt=new KimodoControls(panel,()->first);KimodoMainPreview.discard(first);rebuilt.restoreMainPreviews();
            check(KimodoMainPreview.isActive(first),"rebuilt editor retains preview session");
            field(UIDataDashboardPanel.class,"data").set(panel,new Film());rebuilt.restoreMainPreviews();
            check(!KimodoMainPreview.isActive(first),"different film releases preview session");
            field(UIDataDashboardPanel.class,"data").set(panel,film);

            var timeline=new KimodoTimelineModel();timeline.add(new KimodoTimelineModel.PromptStrip(0,20,"walk"));
            ((KimodoReplayAccess)first).kimodo$timeline(timeline);
            KimodoControls.toggleNativePreview(first,0);
            check(!((KimodoReplayAccess)first).kimodo$timeline().strips().get(0).previewEnabled(),"context action disables strip preview");
            var copy=new Replay("preview_copy");copy.fromData(first.toData().copy());
            check(!((KimodoReplayAccess)copy).kimodo$timeline().strips().get(0).previewEnabled(),"strip preview choice survives serialization");
            KimodoControls.toggleNativePreview(first,0);
            check(((KimodoReplayAccess)first).kimodo$timeline().strips().get(0).previewEnabled(),"context action re-enables strip preview");
            timeline.replaceStrips(java.util.List.of(new KimodoTimelineModel.PromptStrip(100,120,"walk")));timeline.select(0,false);
            var binding=KimodoNativeResult.capture(timeline,first,"film",first.getId(),"a".repeat(64),java.util.List.of(112.5));
            var dense=new java.util.ArrayList<MotionClip.Frame>();
            for(int tick=0;tick<=20;tick++) dense.add(MotionClipSampler.sample(clip,tick));
            dense.add(MotionClipSampler.sample(clip,12.5F));dense.sort(java.util.Comparator.comparing(MotionClip.Frame::tick));
            var fixed=binding.bind(new MotionClip(clip.bind(),dense,clip.source(),null,null,null,java.util.List.of(12.5F)),"task");
            check(Math.abs(MotionClipSampler.sample(fixed,12.5F).bones().get("Move_X").t()[0]-12.5F)<.0001,"v2 binding retains generated constrained key without hard source replacement");
            check(Math.abs(MotionClipSampler.sample(fixed,20).bones().get("Move_X").t()[0]-20)<.0001,"native preview keeps generated endpoint");
            check(Math.abs(MotionClipSampler.sample(fixed,18).bones().get("Move_X").t()[0]-18)<.0001,"native preview has no implicit endpoint return");
            var generated = new KimodoTimelineModel.GeneratedKey("right_arm",110,java.util.List.of(0F,0F,0F,1F),java.util.List.of(0F,0F,0F));
            timeline.replaceStrips(java.util.List.of(timeline.strips().get(0).withGeneratedKeys(java.util.List.of(generated))));
            ((KimodoReplayAccess)first).kimodo$timeline(timeline);
            var channel=first.properties.<PoseTransform>getOrCreate(TrackId.bone("","right_arm"));channel.insert(110,new PoseTransform());
            check(!KimodoTimelineOverlay.mappedKeyTimes(first).contains(110D),"unmodified baked key excluded from next full-body conditions");
            ((PoseTransform)channel.find(110).a.getValue()).translate.x=1;
            check(KimodoTimelineOverlay.mappedKeyTimes(first).contains(110D),"user-edited baked key becomes authored condition");
        } finally {
            KimodoMainPreview.discard(first);KimodoMainPreview.discard(second);
            context.entities=oldEntities;context.replay=oldReplay;skeleton.resetPose();
        }
    }
}

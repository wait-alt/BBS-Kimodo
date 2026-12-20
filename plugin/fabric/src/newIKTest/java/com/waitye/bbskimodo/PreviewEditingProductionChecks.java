package com.waitye.bbskimodo;

import java.util.*;
import mchorse.bbs_mod.film.*;
import mchorse.bbs_mod.film.replays.*;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.forms.entities.IEntity;
import mchorse.bbs_mod.ui.film.replays.UIReplaysEditorUtils;
import mchorse.bbs_mod.ui.framework.elements.input.items.FoldState;
import mchorse.bbs_mod.ui.framework.elements.input.keyframes.*;
import mchorse.bbs_mod.utils.pose.*;
import org.joml.*;

/** Executed with real Fabric mixins and both BBS model backends. */
final class PreviewEditingProductionChecks {
    static int checks;
    static void check(boolean value,String why){checks++;if(!value)throw new AssertionError("Preview editing: "+why);}
    static void same(PoseTransform a,PoseTransform b,String why){check(a!=null && b!=null && a.translate.distance(b.translate)<.0001F && java.lang.Math.abs(a.createRotation().dot(b.createRotation()))>1-1e-5,why);}
    static void run() throws Exception {
        for(String backend:List.of("cubic","bobj")) exercise(backend);
        var a=new Vector4f(0,0,-2,1);var b=new Vector4f(1,0,0,1);
        check(KimodoSkeletonStroke.clipNear(a,b)&&a.z>=-a.w,"line clips at near plane");
        check(!KimodoSkeletonStroke.clipNear(new Vector4f(0,0,-3,1),new Vector4f(0,0,-2,1)),"behind camera discarded");
        visualFixture();
        System.out.println("BBS_KIMODO_PREVIEW_EDITING_OK "+checks);
    }
    static void visualFixture() throws Exception {
        var clip=KimodoStoredMotion.fit(MotionClip.read(java.nio.file.Path.of(System.getProperty("kimodo.test.real"))),120);
        var film=new Film();film.setId("Preview-075");var replay=film.replays.addReplay();var form=new ModelForm();form.model.set("star_kimodo_fk_corrected");form.boneTracks.set(true);replay.form.set(form);
        replay.keyframes.x.insert(0,0D);replay.keyframes.y.insert(0,64D);replay.keyframes.z.insert(0,0D);
        for(float tick:new float[]{20,60,100})for(String bone:clip.bones()) {
            var pose=MotionWriter.pose(MotionClipSampler.sample(clip,tick).bones().get(bone));
            if(tick==60 && bone.equals("left_arm"))pose.quat.rotateZ(.9F);
            replay.properties.getOrCreate(TrackId.bone("",bone)).insert(tick,pose);
        }
        var timeline=new KimodoTimelineModel();timeline.add(new KimodoTimelineModel.PromptStrip(0,120,"Preview editing fixture").withMotion(KimodoStoredMotion.encode(clip),"fixture"));((KimodoReplayAccess)replay).kimodo$timeline(timeline);
        var path=net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir().resolve("Preview-075.dat");
        try(var output=java.nio.file.Files.newOutputStream(path)){mchorse.bbs_mod.data.storage.DataStorage.writeToStream(output,film.toData());}
    }
    static void exercise(String backend) throws Exception {
        var fixture=RigProductionChecks.fixture(backend);var profile=fixture.profile();
        var canonical=MotionClip.read(java.nio.file.Path.of(System.getProperty("kimodo.test.clip")));
        var clip=KimodoStoredMotion.fit(RigProfiles.retarget(profile,canonical),40);
        var film=new Film();film.setId("preview-edit-"+backend);var replay=film.replays.addReplay();
        var form=new ModelForm();form.model.set(profile.model());form.boneTracks.set(true);replay.form.set(form);
        var timeline=new KimodoTimelineModel();timeline.add(new KimodoTimelineModel.PromptStrip(0,40,"test").withMotion(KimodoStoredMotion.encode(clip),"preview"));((KimodoReplayAccess)replay).kimodo$timeline(timeline);
        var entities=new HashMap<String,IEntity>();Object token=KimodoMainPreview.open(replay,clip,0,entities,t->12F,t->t>=0&&t<=40);
        try {
            String bone=profile.last("left_arm");var channel=replay.properties.getOrCreate(TrackId.bone("",bone));
            var sheet=new UIKeyframeSheet(0xffffff,channel,null);
            var wanted=MotionWriter.pose(MotionClipSampler.sample(clip,12).bones().get(bone));
            var key=sheet.<PoseTransform>ensureKeyframe(12);
            same(key.getValue(),wanted,backend+" auto-key captures generated pose");
            check(sheet.<PoseTransform>ensureKeyframe(12)==key,"existing auto-key retained");
            var history=new mchorse.bbs_mod.utils.undo.UndoManager<mchorse.bbs_mod.settings.values.core.ValueGroup>();
            var beforeEdit=replay.properties.toData().copy();
            var edit=(PoseTransform)key.getValue().copy();edit.quat.rotateX(.8F);key.setValue(edit);
            history.pushUndo(new mchorse.bbs_mod.ui.film.utils.undo.ValueChangeUndo(replay.properties.getPath(),beforeEdit,replay.properties.toData().copy()).noMerging());
            check(history.undo(film),"native undo executes");same(KimodoMainPreview.sample(replay,12).transforms.get(bone),wanted,"undo immediately restores preview pose");
            check(history.redo(film),"native redo executes");channel=replay.properties.get(TrackId.bone("",bone));
            var entity=new mchorse.bbs_mod.forms.entities.StubEntity();entity.setForm(form);entities.put(replay.getId(),entity);
            var context=FilmControllerContext.instance;var savedEntities=context.entities;var savedEntity=context.entity;var savedReplay=context.replay;
            try {
                context.entities=entities;context.entity=entity;context.replay=replay;
                var expectedPose=KimodoMainPreview.sample(replay,12);var values=new HashMap<String,MotionClip.Value>();
                expectedPose.transforms.forEach((n,t)->values.put(n,RigProductionChecks.value(RigProfiles.rotation(profile,n,t),t.translate)));
                var expected=RigProductionChecks.capture(fixture,values);var expectedPoint=expected.get(bone).matrix().getTranslation(new Vector3f());
                for(var pass:mchorse.bbs_mod.api.client.events.FormPoseEvents.Pass.values()) {
                    fixture.instance().model.resetPose();mchorse.bbs_mod.api.client.events.FormPoseEvents.MODEL_POSE.invoker().apply(form,entity,fixture.instance(),0,new Matrix4f(),pass);
                    var actual=new mchorse.bbs_mod.forms.renderers.utils.MatrixCache();fixture.instance().captureMatrices(actual);
                    check(actual.get(bone).matrix().getTranslation(new Vector3f()).distance(expectedPoint)<.0001F,"actual renderer edit / "+pass);
                    check(java.lang.Math.abs(actual.get(bone).matrix().getUnnormalizedRotation(new Quaternionf()).dot(expected.get(bone).matrix().getUnnormalizedRotation(new Quaternionf())))>1-1e-5,"actual renderer rotation / "+pass);
                }
            } finally {context.entities=savedEntities;context.entity=savedEntity;context.replay=savedReplay;}

            same(KimodoMainPreview.sample(replay,12).transforms.get(bone),edit,"edited rotation wins");
            same(KimodoMainPreview.sample(replay,30).transforms.get(bone),MotionWriter.pose(MotionClipSampler.sample(clip,30).bones().get(bone)),"distant generated motion intact");
            var near=KimodoMainPreview.sample(replay,12.001F).transforms.get(bone);same(near,edit,"correction continuous next to key");
            var changed=replay.properties.toData().copy();channel.remove(0);
            same(KimodoMainPreview.sample(replay,12).transforms.get(bone),wanted,"deletion immediately restores generated pose");
            replay.properties.fromData(changed);channel=replay.properties.get(TrackId.bone("",bone));
            same(KimodoMainPreview.sample(replay,12).transforms.get(bone),edit,"snapshot restore retains edit");
            // Actual native graph insertion preserves caller-supplied paste values.
            var graph=new UIKeyframes(null).getGraph();sheet=new UIKeyframeSheet(0xffffff,channel,null);graph.getSheets().add(sheet);
            var inserted=graph.addKeyframe(sheet,23,null);
            same((PoseTransform)inserted.getValue(),MotionWriter.pose(MotionClipSampler.sample(clip,23).bones().get(bone)),"timeline graph samples preview");
            var explicit=new PoseTransform();explicit.translate.y=.125F;
            same((PoseTransform)graph.addKeyframe(sheet,25,explicit).getValue(),explicit,"explicit insertion not replaced");
            channel.remove(channel.getKeyframes().size()-1);
            var before=replay.properties.toData().copy();
            var expanded=new FoldState<String>();expanded.set("pose",true);
            UIReplaysEditorUtils.insertPoseKeyframesAtTick(replay,32,expanded);
            same((PoseTransform)channel.interpolate(32),MotionWriter.pose(MotionClipSampler.sample(clip,32).bones().get(bone)),"pose shortcut samples preview");
            check(KimodoSkeletonTool.ghostTicks(replay).equals(List.of(12F,23F,32F)),"all authored markers produce ghosts");
            replay.keyframes.x.insert(0,0D);replay.keyframes.x.insert(40,8D);
            var ambient=FilmControllerContext.instance;var oldEntities=ambient.entities;var oldEntity=ambient.entity;var oldReplay=ambient.replay;
            var saved=replay.toData().copy();var p1=KimodoSkeletonTool.ghostPoints(film.replays,replay.getId(),12);var p2=KimodoSkeletonTool.ghostPoints(film.replays,replay.getId(),32);
            check(!p1.isEmpty()&&!p2.isEmpty(),"detached ghost joints sampled");
            check(p1.get(profile.root()).distance(p2.get(profile.root()))>1,"ghosts use timestamp placement");
            check(saved.equals(replay.toData()),"ghost sampling does not edit film");
            check(ambient.entities==oldEntities&&ambient.entity==oldEntity&&ambient.replay==oldReplay,"ghost context restored");
            var audit = KimodoConstraints.capture(replay,timeline.strips().get(0),true,false);
            check(audit.inputs().size()==3 && audit.report().contains("45.837°"),backend+" adopted motion angle");
            check(KimodoConstraints.capture(replay,timeline.strips().get(0),false,false).inputs().isEmpty(),
                "disabled constraints omit authored keys");
            var cache = new KimodoGhostCache();
            var window = cache.update(film.replays,replay,null,23,2,2,true,false,20,40);
            check(window.size()==2 && window.get(0).tick()==23 && cache.points(23)!=null && cache.points(12)==null,
                "constraint view starts at current authored pose and clips to range");
            var raw = cache.points(23);
            cache.update(film.replays,replay,null,23,2,2,true,true,20,40);
            check(raw!=cache.points(23),"independent root toggle invalidates authored window");
            check(saved.equals(replay.toData()),"reviewing constraints leaves film intact");
            checkGhostCache(film, replay, profile.root(), bone, backend);
            var other=film.replays.addReplay();other.form.set(mchorse.bbs_mod.forms.FormUtils.copy(form));
            var otherChannel=other.properties.getOrCreate(TrackId.bone("",bone));var original=new PoseTransform();
            check(KimodoPreviewEditing.seed(otherChannel,12,original)==original,"other actor not captured");
            KimodoMainPreview.toggle(replay);check(KimodoPreviewEditing.seed(channel,12,original)==original,"preview disabled leaves native seed");KimodoMainPreview.toggle(replay);
            var copy=new Film();copy.fromData(film.toData().copy());var restored=copy.replays.getList().get(0);
            Object restoredToken=KimodoMainPreview.open(restored,clip,0,new HashMap<>(),t->12F,t->true);
            try{same(KimodoMainPreview.sample(restored,12).transforms.get(bone),edit,"film reload retains editable pose");}finally{KimodoMainPreview.close(restoredToken);}
        } finally {KimodoMainPreview.close(token);}
    }

    private static void checkGhostCache(Film film, Replay replay, String root, String bone, String backend) {
        var cache = new KimodoGhostCache();
        var samples = cache.update(film.replays, replay, null, 19, 2, 2);
        check(samples.size() == 3 && cache.points(23) != null && cache.points(12) == null
            && cache.points(32) == null, "only the closest missing pose is evaluated per pass");
        cache.update(film.replays, replay, null, 19, 2, 2);
        cache.update(film.replays, replay, null, 19, 2, 2);
        var first = cache.points(12);
        var middle = cache.points(23);
        var last = cache.points(32);
        check(first != null && last != null && !middle.isEmpty(), "window fully sampled");
        long start = System.nanoTime();
        for (int i = 0; i < 1000; i++) {
            var visible = cache.update(film.replays, replay, null, 13 + i % 19, 2, 2);
            for (var sample : visible) cache.points(sample.tick());
        }
        long micros = (System.nanoTime() - start) / 1000;
        check(first == cache.points(12) && middle == cache.points(23) && last == cache.points(32),
            "scrubbing across markers reuses joints even when side and depth change");
        System.out.println("BBS_KIMODO_GHOST_CACHE " + backend + " scrub_updates=1000 elapsed_us=" + micros);
        var history = new mchorse.bbs_mod.utils.undo.UndoManager<mchorse.bbs_mod.settings.values.core.ValueGroup>();
        var channel = replay.keyframes.x;
        var saved = channel.toData().copy();
        channel.insert(23, 30D);
        cache.update(film.replays, replay, null, 19, 2, 2);
        check(cache.points(23).get(root).distance(middle.get(root)) > 1, "same-tick placement edit invalidates joints");
        history.pushUndo(new mchorse.bbs_mod.ui.film.utils.undo.ValueChangeUndo(channel.getPath(), saved, channel.toData().copy()));
        cache.update(film.replays, replay, history.getCurrentUndo(), 19, 2, 2);
        check(history.undo(film), "undo placement");
        cache.update(film.replays, replay, history.getCurrentUndo(), 19, 2, 2);
        check(cache.points(23).get(root).distance(middle.get(root)) < .0001F, "undo refreshes cached joints");
        var restored = cache.points(23);
        KimodoMainPreview.toggle(replay);
        try {
            cache.update(film.replays, replay, null, 19, 2, 2);
            check(cache.points(23) != restored, "preview toggle refreshes joints");
        } finally { KimodoMainPreview.toggle(replay); }
        var limb = replay.properties.get(TrackId.bone("", bone));
        limb.insert(39, new PoseTransform());
        check(cache.update(film.replays, replay, null, 38, 1, 1).get(0).tick() == 39, "inserted marker appears");
        limb.remove(limb.getKeyframes().size() - 1);
        check(cache.update(film.replays, replay, null, 38, 1, 1).get(0).tick() == 32, "deleted marker disappears");

        var parent = film.replays.addReplay();
        parent.form.set(mchorse.bbs_mod.forms.FormUtils.copy(replay.form.get()));
        var original = replay.form.get().anchor.get();
        var anchor = original.copy();
        anchor.replay = parent.getId();
        replay.form.get().anchor.set(anchor);
        try {
            cache.update(film.replays, replay, null, 19, 2, 2);
            var position = cache.points(23).get(root);
            parent.keyframes.x.insert(23, 10D);
            cache.update(film.replays, replay, null, 19, 2, 2);
            check(cache.points(23).get(root).distance(position) > 9, "anchor actor movement refreshes child joints");
            check(cache.update(film.replays, parent, null, 19, 2, 2).isEmpty() && cache.points(23) == null,
                "switching to an actor without markers clears the window");
        } finally {
            replay.form.get().anchor.set(original);
            film.replays.remove(parent);
        }
        cache.clear();
        check(cache.points(23) == null, "disable releases cached poses");
    }
}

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
            var saved=replay.toData().copy();var p1=KimodoSkeletonTool.ghostPoints(film,replay,12);var p2=KimodoSkeletonTool.ghostPoints(film,replay,32);
            check(!p1.isEmpty()&&!p2.isEmpty(),"detached ghost joints sampled");
            check(p1.get(profile.root()).distance(p2.get(profile.root()))>1,"ghosts use timestamp placement");
            check(saved.equals(replay.toData()),"ghost sampling does not edit film");
            check(ambient.entities==oldEntities&&ambient.entity==oldEntity&&ambient.replay==oldReplay,"ghost context restored");
            var other=film.replays.addReplay();other.form.set(mchorse.bbs_mod.forms.FormUtils.copy(form));
            var otherChannel=other.properties.getOrCreate(TrackId.bone("",bone));var original=new PoseTransform();
            check(KimodoPreviewEditing.seed(otherChannel,12,original)==original,"other actor not captured");
            KimodoMainPreview.toggle(replay);check(KimodoPreviewEditing.seed(channel,12,original)==original,"preview disabled leaves native seed");KimodoMainPreview.toggle(replay);
            var copy=new Film();copy.fromData(film.toData().copy());var restored=copy.replays.getList().get(0);
            Object restoredToken=KimodoMainPreview.open(restored,clip,0,new HashMap<>(),t->12F,t->true);
            try{same(KimodoMainPreview.sample(restored,12).transforms.get(bone),edit,"film reload retains editable pose");}finally{KimodoMainPreview.close(restoredToken);}
        } finally {KimodoMainPreview.close(token);}
    }
}

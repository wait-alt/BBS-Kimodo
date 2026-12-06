package com.waitye.bbskimodo;

import java.util.*;
import org.joml.*;
import com.waitye.bbsnewik.bake.*;
import com.waitye.bbsnewik.solve.*;
import mchorse.bbs_mod.cubic.ik.*;
import mchorse.bbs_mod.film.*;
import mchorse.bbs_mod.film.replays.*;
import mchorse.bbs_mod.film.replays.tracks.*;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.utils.pose.*;

/** Real New IK solve/write roundtrips, local TRS persistence and shader pixel math. */
final class PreviewTransformProductionChecks {
    static int checks;
    static void check(boolean ok,String why){checks++;if(!ok)throw new AssertionError("Preview transforms: "+why);}
    static void same(PoseTransform a,PoseTransform b,String why) {
        check(a.translate.distance(b.translate)<.0002F && a.scale.distance(b.scale)<.0002F
            && java.lang.Math.abs(a.createRotation().dot(b.createRotation()))>1-1e-5,why);
    }
    static void run() throws Exception {
        var canonical=KimodoStoredMotion.fit(MotionClip.read(java.nio.file.Path.of(System.getProperty("kimodo.test.real"))),40);
        for(String backend:List.of("cubic","bobj")) {
            var fixture=RigProductionChecks.fixture(backend);
            local(fixture,canonical);ik(fixture,canonical,false);ik(fixture,canonical,true);
        }
        star(canonical);nodes();
        System.out.println("BBS_KIMODO_PREVIEW_TRANSFORMS_OK "+checks);
    }
    static Replay actor(Film film,String model) {var r=film.replays.addReplay();var f=new ModelForm();f.model.set(model);f.boneTracks.set(true);r.form.set(f);return r;}
    static void ik(RigProductionChecks.Fixture fixture,MotionClip canonical,boolean pole) throws Exception {
        var p=fixture.profile();var instance=fixture.instance();var film=new Film();film.setId("newik-preview-"+p.backend());
        var replay=actor(film,p.model());var form=(ModelForm)replay.form.get();instance.form=form;
        var clip=RigProfiles.retarget(p,canonical);int tick=12;
        Object token=KimodoMainPreview.open(replay,clip,0,new HashMap<>(),unused->(float)tick,unused->true);
        var history=new mchorse.bbs_mod.utils.undo.UndoManager<mchorse.bbs_mod.settings.values.core.ValueGroup>();
        mchorse.bbs_mod.data.types.BaseType[] beforeWrite={null};
        replay.preCallback((v,flags)->{if(v==replay.properties)beforeWrite[0]=replay.properties.toData().copy();});
        replay.postCallback((v,flags)->{if(v==replay.properties)history.pushUndo(new mchorse.bbs_mod.ui.film.utils.undo.ValueChangeUndo(replay.properties.getPath(),beforeWrite[0],replay.properties.toData().copy()).noMerging());});
        try {
            var chain=new ModelIKConfig.Chain("rig.left_arm_end",p.last("head"),3,true,p.last("right_elbow"),0,0,1,true,false,false,false);
            var config=ModelIKIO.toData(new ModelIKConfig(List.of(chain),Map.of()));
            for(int drag=0;drag<2;drag++) {
                var base=KimodoMainPreview.sample(replay,tick);
                instance.model.resetPose();instance.model.applyPose(base);
                var delta=new PoseTransform();delta.translate.set(.35F,.21F,-.17F);
                var solved=NewIKSolverBridge.solve(instance,config,chain.tip(),pole,delta,tick);
                check(solved!=null,p.backend()+" unbaked anchor solves");
                var original=replay.properties.toData().copy();
                check(NewIKBaker.bake(form,new NewIKBakeTarget(form,replay.properties,tick,null),solved,null,null,true),"actual mixed-in New IK writer");
                var expected=KimodoMainPreview.sample(replay,tick);
                instance.model.resetPose();instance.model.applyPose(expected);
                for(String bone:solved.bones())if(clip.bones().contains(bone)) {
                    check(java.lang.Math.abs(instance.model.getBone(bone).evaluatedRotation().dot(solved.rotationsAfter().get(bone)))>1-2e-5,
                        p.backend()+" "+(pole?"pole":"target")+" drag "+drag+" committed "+bone);
                    same((PoseTransform)replay.properties.get(TrackId.bone("",bone)).interpolate(tick),expected.transforms.get(bone),"committed key equals visible pose");
                }
                check(history.undo(film) && original.equals(replay.properties.toData()),"New IK undo restores original tracks");
                same(KimodoMainPreview.sample(replay,tick).transforms.get(p.last("left_arm")),base.transforms.get(p.last("left_arm")),"undo restores generated preview");
                check(history.redo(film),"New IK redo");
                var stationary=NewIKSolverBridge.captureCurrentChain(instance,form,chain,tick);
                var keys=NewIKBaker.sample("",tick,stationary,replay.properties);
                for(var key:keys)if(clip.bones().contains(key.track().subject()))same(key.value(),expected.transforms.get(key.track().subject()),"stationary anchor keys current preview");
            }
            var other=actor(film,p.model());
            instance.model.resetPose();instance.model.applyPose(KimodoMainPreview.sample(replay,tick));
            var stationary=NewIKSolverBridge.captureCurrentChain(instance,form,chain,tick);
            var untouched=NewIKBaker.sample("",tick,stationary,other.properties);
            for(var key:untouched)check(key.value().translate.length()<.0001F,"other actor not seeded from preview");
            KimodoMainPreview.toggle(replay);
            var disabled=NewIKBaker.sample("",tick,stationary,replay.properties);
            check(disabled!=null,"disabled preview uses native New IK path");
        } finally {KimodoMainPreview.close(token);}
    }
    static void local(RigProductionChecks.Fixture fixture,MotionClip canonical) throws Exception {
        var p=fixture.profile();var film=new Film();film.setId("trs-"+p.backend());var replay=actor(film,p.model());var form=(ModelForm)replay.form.get();
        String bone=p.last("left_arm");var channel=replay.properties.getOrCreate(TrackId.bone("",bone));
        var a=new PoseTransform();a.translate.set(.15F,.2F,-.1F);a.scale.set(1.3F,.7F,1.1F);a.rotationMode=Transform.RotationMode.QUATERNION;a.quat.rotateX(.3F);
        var b=(PoseTransform)a.copy();b.translate.x=.4F;b.scale.y=1.2F;
        channel.insert(0,a);channel.insert(40,b);
        var saved=replay.toData().copy();
        var conditions=NativeGenerationConditions.capture(replay,0,40,MotionRange.hash(replay,0,40),true,true);
        check(conditions!=null && saved.equals(replay.toData()),"translated/scaled rig captures conditions without mutation");
        var clip=RigProfiles.targetSource(replay,canonical,0);
        var menu=new mchorse.bbs_mod.ui.dashboard.UIDashboard();menu.orbitUI.setControl(false);
        var panel=new mchorse.bbs_mod.ui.film.UIFilmPanel(menu);
        var data=mchorse.bbs_mod.ui.dashboard.panels.UIDataDashboardPanel.class.getDeclaredField("data");data.setAccessible(true);data.set(panel,film);
        panel.replayEditor.setFilm(film);panel.replayEditor.setReplay(replay);
        var controls=new KimodoControls(panel,()->replay);
        panel.add(controls);
        var strip=new KimodoTimelineModel.PromptStrip(0,40,"trs").withMotion(KimodoStoredMotion.encode(clip),"test");
        var freeze=LimbFreeze.empty(40).captureReference(replay,strip,film.getId(),true);
        var frozen=MotionWriter.pose(MotionClipSampler.sample(freeze.snapshot(40),12).bones().get(bone));
        check(frozen.scale.distance(((PoseTransform)channel.interpolate(12)).scale)<.0002F,"frozen snapshot retains scale");
        var value=MotionWriter.pose(MotionClipSampler.sample(clip,12).bones().get(bone));var wanted=(PoseTransform)channel.interpolate(12);
        check(value.translate.distance(wanted.translate)<.0001F && value.scale.distance(wanted.scale)<.0001F,"generation result retains local translation/scale");
        var loaded=MotionClip.parse(KimodoStoredMotion.encode(clip));same(MotionWriter.pose(MotionClipSampler.sample(loaded,12).bones().get(bone)),value,"stored motion TRS roundtrip");
        var sparse=new BakeSettings(2.5F,false).frames(loaded).get(3);
        same(MotionWriter.pose(sparse.bones().get(bone)),MotionWriter.pose(MotionClipSampler.sample(loaded,sparse.tick()).bones().get(bone)),"resampled bake retains scale");
        var actual=RigProductionChecks.capture(fixture,MotionClipSampler.sample(loaded,12).bones());
        var fk=RigKinematics.points(p,MotionClipSampler.sample(loaded,12).bones());
        for(String n:fk.keySet())check(fk.get(n).distance(actual.get(n).origin().getTranslation(new Vector3f()))<.0003F,"scaled detached FK matches BBS "+n);
        var prepared=MotionWriter.prepare(replay.properties,loaded,0,BakeSettings.ORIGINAL,new ImportSettings(true,0),form);
        var baked=(PoseTransform)prepared.get(TrackId.bone("",bone)).interpolate(12);
        check(baked.scale.distance(value.scale)<.0002F && baked.translate.distance(value.translate)<.0002F,"bake retains local TRS");
        channel.remove(1);channel.remove(0);
        Object token=KimodoMainPreview.open(replay,loaded,0,new HashMap<>(),t->12F,t->true);
        try {
            var edit=(PoseTransform)value.copy();edit.translate.add(.25F,0,0);edit.scale.add(.3F,-.2F,0);channel.insert(12,edit);
            same(KimodoMainPreview.sample(replay,12).transforms.get(bone),edit,"manual translation and scale exact key");
            same(KimodoMainPreview.sample(replay,12.001F).transforms.get(bone),edit,"manual TRS continuous beside key");
            var timeline=new KimodoTimelineModel();timeline.add(new KimodoTimelineModel.PromptStrip(0,40,"trs").withMotion(KimodoStoredMotion.encode(clip),"test")
                .withGeneratedKeys(List.of(new KimodoTimelineModel.GeneratedKey(bone,12,List.of(edit.quat.x,edit.quat.y,edit.quat.z,edit.quat.w),List.of(edit.translate.x,edit.translate.y,edit.translate.z),List.of(edit.scale.x,edit.scale.y,edit.scale.z),"baked_non_full_body"))));
            ((KimodoReplayAccess)replay).kimodo$timeline(KimodoTimelineModel.fromJson(timeline.toJson().toString()));
            check(KimodoTimelineOverlay.isUneditedGenerated(replay,bone,channel.get(0)),"scaled generated-key metadata reload");
            var scaled=(PoseTransform)edit.copy();scaled.scale.x+=.1F;channel.get(0).setValue(scaled);
            check(!KimodoTimelineOverlay.isUneditedGenerated(replay,bone,channel.get(0)),"scale-only edit is authored");
        } finally {KimodoMainPreview.close(token);}
    }
    static void star(MotionClip canonical) {
        var model=new mchorse.bbs_mod.cubic.data.model.Model(null);
        var groups=new HashMap<String,mchorse.bbs_mod.cubic.data.model.ModelGroup>();
        MotionClip.baseline().forEach((n,b)->{var g=new mchorse.bbs_mod.cubic.data.model.ModelGroup(n);g.initial.translate.set(b.origin());g.initial.rotate.set(b.rotate());groups.put(n,g);});
        MotionClip.baseline().forEach((n,b)->{if(b.parent()==null)model.topGroups.add(groups.get(n));else groups.get(b.parent()).children.add(groups.get(n));});model.initialize();
        String name="kimodo-star-trs-probe";mchorse.bbs_mod.BBSModClient.getModels().models.put(name,new mchorse.bbs_mod.cubic.ModelInstance(name,model,null,null));
        var film=new Film();var replay=actor(film,name);var form=(ModelForm)replay.form.get();
        var pose=new PoseTransform();pose.translate.set(2,-1,3);pose.scale.set(0,-.75F,1.3F);replay.properties.getOrCreate(TrackId.bone("","left_arm")).insert(0,pose);
        var data=MotionContinuation.sampleReplay(replay,new float[]{0,12});
        check(data.get(0).getAsJsonObject().getAsJsonObject("bones").getAsJsonObject("left_arm").getAsJsonArray("t").get(0).getAsFloat()==0,"Star inference uses representable conditions");
        var clip=RigProfiles.targetSource(form,replay.properties,canonical,0);var local=MotionWriter.pose(clip.frames().get(0).bones().get("left_arm"));
        check(local.translate.equals(pose.translate) && local.scale.equals(pose.scale),"Star retains translation, zero/negative scale");
        var parsed=MotionClip.parse(KimodoStoredMotion.encode(clip));check(parsed.frames().get(0).bones().get("left_arm").s()[1]==-.75F,"zero/negative scale roundtrip");
        replay.properties.get(TrackId.bone("","left_arm")).insert(13,new PoseTransform());
        var continuation=new MotionClip(canonical.bind(),canonical.frames(),canonical.source(),"",new MotionClip.Continuation("a".repeat(64),12,0,0));
        var appended=RigProfiles.targetSource(form,replay.properties,continuation,12);
        var tail=(PoseTransform)replay.properties.get(TrackId.bone("","left_arm")).interpolate(12);
        for(var f:appended.frames())check(MotionWriter.pose(f.bones().get("left_arm")).scale.distance(tail.scale)<.0001F,"continuation carries join scale past old reset");
    }
    static void nodes() throws Exception {
        check(KimodoSettings.skeletonNodesFixed.get(),"nodes fixed by default");
        for(float fov:new float[]{35,70,110})for(int height:new int[]{360,1080})for(float distance:new float[]{2,8,30}) {
            var projection=new Matrix4f().perspective((float)java.lang.Math.toRadians(fov),16F/9,.05F,100);
            var view=new Matrix4f().rotateZ(.3F).scale(1.7F,.8F,1.2F);
            var combined=new Matrix4f(projection).mul(view);var point=combined.transform(new Vector4f(.1F,.2F,-distance,1));
            // This test JAR is namespace-neutral; BufferBuilder's runtime name is remapped.
            var constructor=Arrays.stream(KimodoSkeletonStroke.class.getDeclaredConstructors()).filter(c->c.getParameterCount()==5).findFirst().orElseThrow();
            constructor.setAccessible(true);var stroke=(KimodoSkeletonStroke)constructor.newInstance(null,projection,view,height*16/9,height);
            float size=KimodoSkeletonStroke.nodePixels(5,true,point.w,projection.m11(),height);
            var offset=combined.transform(stroke.offset(point,size/2,size/2));
            check(java.lang.Math.abs((offset.y/offset.w-point.y/point.w)*height-size)<.001F,"fixed pixels under camera/viewport transforms");
            float near=KimodoSkeletonStroke.nodePixels(5,false,point.w,projection.m11(),height);
            float far=KimodoSkeletonStroke.nodePixels(5,false,point.w*2,projection.m11(),height);
            check(java.lang.Math.abs(near/far-2)<.0001F,"perspective nodes follow distance");
        }
    }
}

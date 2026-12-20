package com.waitye.bbskimodo;

import java.util.*;
import mchorse.bbs_mod.utils.keyframes.*;
import mchorse.bbs_mod.utils.keyframes.factories.KeyframeFactories;
import mchorse.bbs_mod.utils.pose.PoseTransform;
import mchorse.bbs_mod.utils.interps.Interpolations;
import mchorse.bbs_mod.film.replays.FormProperties;
import mchorse.bbs_mod.film.replays.tracks.TrackId;

/** Exact BBS evaluator checks; also invoked by the transformed production client. */
final class LocalProtectionChecks {
    static int checks;
    static void check(boolean ok,String why){checks++;if(!ok)throw new AssertionError("Local protection: "+why);}
    static void same(PoseTransform a,PoseTransform b,String why){check(a!=null&&b!=null&&a.translate.distance(b.translate)<1e-5&&Math.abs(a.createRotation().normalize().dot(b.createRotation().normalize()))>1-1e-6,why);}
    static RangeChannel<PoseTransform> curve(int mode) {
        var c=new RangeChannel<PoseTransform>("curve",KeyframeFactories.POSE_TRANSFORM);
        for(float t:new float[]{0,4,9,16,22,30,40}) {
            var p=new PoseTransform();p.translate.set(t/7,t/13,0);p.rotationMode=PoseTransform.RotationMode.QUATERNION;p.quat.rotationY(t/40);
            var k=MotionWriter.importedKey(c,t,p,false);k.getInterpolation().setInterp(mode==0?Interpolations.AUTO:mode==1?Interpolations.BEZIER:Interpolations.LINEAR);
            k.lx=2;k.ly=1;k.rx=2;k.ry=1;
        }
        if(mode==3)c.putLoop(new KeyframeLoop("cycle",0,9,60));
        return c;
    }
    static void run() {run(false);}
    static void run(boolean production) {
        for(int mode=0;mode<4;mode++) {
            var source=curve(mode);var target=curve(mode);
            target.keep(source,5.25F,12.1F);target.keep(source,20.2F,28.75F);
            String expected=LimbFreeze.guard(source,5.25,12.1);
            for(var k:target.getKeyframes())if(k.getTick()<5.25||k.getTick()>12.1 && k.getTick()<20.2||k.getTick()>28.75)k.getValue().translate.x+=30;
            for(float t=5.25F;t<=12.1;t+=.03125F)same(source.interpolate(t),target.interpolate(t),"spline exact mode="+mode);
            for(float t=20.2F;t<=28.75;t+=.03125F)same(source.interpolate(t),target.interpolate(t),"second interval mode="+mode);
            check(expected.equals(LimbFreeze.guard(target,5.25,12.1)),"unfrozen edits retain source guard");
            var loaded=new RangeChannel<PoseTransform>("copy",KeyframeFactories.POSE_TRANSFORM);loaded.fromData(target.toData().copy());
            var shifted=new RangeChannel<PoseTransform>("move",KeyframeFactories.POSE_TRANSFORM);shifted.copyKeyframes(loaded);shifted.moveX(100);
            for(float t:new float[]{5.25F,6.7F,9.3F,12.1F,20.2F,23.3F,28.75F}) {
                same(source.interpolate(t),loaded.interpolate(t),"save reopen");same(source.interpolate(t),shifted.interpolate(t+100),"copy move");
            }
            loaded.get(2).getValue().translate.x+=1;
            check(!expected.equals(LimbFreeze.guard(loaded,5.25,12.1)),"manual protected edit invalidates guard");
            check(loaded.interpolate(9).translate.x!=source.interpolate(9).translate.x,"manual protected edit remains effective");
            loaded.moveX(10);check(loaded.interpolate(19).translate.x!=source.interpolate(9).translate.x,"moving cannot reactivate overridden source");
            while(!target.isEmpty())target.remove(target.getKeyframes().size()-1);
            check(target.interpolate(9)==null,"delete all drops hidden motion");
        }
        var props=new FormProperties("generated");var captured=new TreeMap<String,String>();var guards=new TreeMap<String,String>();
        for(String b:MotionClip.BONES) {var c=curve(0);captured.put(b,LimbFreeze.pack(c.toData()));guards.put(b,LimbFreeze.guard(c,0,40));props.put(TrackId.bone("",b),curve(1));}
        var reference=new LimbFreeze.Lock("ref",LimbFreeze.Group.ALL,0,40,"film","actor","strip","model","a".repeat(64),"bbs-tracks",captured,guards,0,"");
        var arm=new LimbFreeze.Lock("left",LimbFreeze.Group.LEFT_ARM,12.1,20.2,"film","actor","strip","model","a".repeat(64),"bbs-tracks",
            Map.of("left_arm",captured.get("left_arm"),"left_elbow",captured.get("left_elbow")),Map.of("left_arm","guard","left_elbow","guard"),0,"");
        var freeze=new LimbFreeze(5.25,34.75,3,List.of(arm),reference);
        check(freeze.equals(LimbFreeze.parse(freeze.json())),"freeze film round trip");
        var windows=freeze.editable("left_arm");check(windows.size()==2&&windows.get(0)[1]==12.1&&windows.get(1)[0]==20.2,"disjoint editable intervals");
        check(freeze.selection(14.5,17.25,3,40).unlock(Set.of(LimbFreeze.Group.LEFT_ARM)).locks().size()==2,"fractional partial unlock retains both sides");
        var strip=new KimodoTimelineModel.PromptStrip(0,40,"walk").withFreeze(freeze);
        freeze.protect(props,strip);
        for(String b:MotionClip.BONES)for(float t=0;t<=40;t+=.125F)if(freeze.protectedAt(b,t))same(curve(0).interpolate(t),(PoseTransform)props.get(TrackId.bone("",b)).interpolate(t),"protected write "+b+" @"+t);
        var reopened=new FormProperties("reopened");reopened.fromData(props.toData().copy());
        if(production)for(String b:MotionClip.BONES)for(float t:new float[]{0,3.5F,5.25F,12.1F,16.3F,20.2F,34.75F,39.5F,40})if(freeze.protectedAt(b,t))
            same(curve(0).interpolate(t),(PoseTransform)reopened.get(TrackId.bone("",b)).interpolate(t),"actual BBS reopens evaluator "+b);
        var excluded=freeze.selection(14,18,3,40).verifiedRanges(reference,"left_arm",40);
        check(excluded.size()==2&&excluded.get(0)[1]<12.1&&excluded.get(1)[0]>20.2,"explicit snapshot wins across reference boundary");
        var invalid=freeze.json();invalid.addProperty("editStart","5.25");
        try{LimbFreeze.parse(invalid);throw new AssertionError("accepted numeric string");}catch(IllegalArgumentException expected){checks++;}
        var noKeys=new FormProperties("sparse");var sparse=new TreeMap<String,String>();
        for(String b:MotionClip.BONES) {
            var c=new RangeChannel<PoseTransform>(b,KeyframeFactories.POSE_TRANSFORM);
            MotionWriter.importedKey(c,-10,new PoseTransform(),false);MotionWriter.importedKey(c,50,new PoseTransform(),false);
            sparse.put(b,LimbFreeze.pack(c.toData()));noKeys.put(TrackId.bone("",b),curve(1));
        }
        var sparseRef=new LimbFreeze.Lock("sparse",LimbFreeze.Group.ALL,0,40,"film","actor","strip","model","a".repeat(64),"bbs-tracks",sparse,guards,0,"");
        var whole=new LimbFreeze.Lock("whole",LimbFreeze.Group.LEFT_ARM,0,40,"film","actor","strip","model","a".repeat(64),"bbs-tracks",
            Map.of("left_arm",sparse.get("left_arm"),"left_elbow",sparse.get("left_elbow")),arm.guards(),0,"");
        new LimbFreeze(0,40,3,List.of(whole),sparseRef).protect(noKeys,strip);
        check(!noKeys.get(TrackId.bone("","left_arm")).isEmpty(),"no authored in-range key still plays");
        same(new PoseTransform(),(PoseTransform)noKeys.get(TrackId.bone("","left_arm")).interpolate(17.25F),"no-key protected evaluator exact");
        check(freeze.frozen("left_arm",16)!=null&&freeze.frozen("right_arm",16)==null,"only selected limb locked inside selection");
        check(!freeze.allFrozen(),"some channels remain editable");
        System.out.println("BBS_KIMODO_LOCAL_PROTECTION_OK "+checks);
    }
}

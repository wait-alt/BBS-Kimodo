package com.waitye.bbskimodo;

import java.util.*;
import mchorse.bbs_mod.BBSMod;
import mchorse.bbs_mod.forms.FormArchitect;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.resources.Link;
import mchorse.bbs_mod.film.replays.*;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.data.types.BaseType;
import mchorse.bbs_mod.settings.values.core.ValueGroup;
import mchorse.bbs_mod.ui.film.utils.undo.ValueChangeUndo;
import mchorse.bbs_mod.utils.undo.UndoManager;
import mchorse.bbs_mod.utils.keyframes.KeyframeChannel;
import mchorse.bbs_mod.utils.keyframes.factories.KeyframeFactories;
import mchorse.bbs_mod.utils.pose.*;
import mchorse.bbs_mod.utils.interps.Interpolations;

final class MotionContinuationRegressionChecks {
    private static int checks;
    private static void check(boolean ok, String message) { checks++; if (!ok) throw new AssertionError(message); }
    private static void reject(Runnable action) { try { action.run(); throw new AssertionError("Unsafe continuation accepted"); } catch (IllegalArgumentException expected) { checks++; } }
    private static MotionClip continued(MotionClip clip, float join, String hash) {
        return new MotionClip(clip.bind(), clip.frames(), clip.source(), "", new MotionClip.Continuation(hash, join, 0, 0));
    }
    static void run(MotionClip clip) throws Exception {
        var source = new FormProperties("properties"); var form = new ModelForm();
        MotionWriter.commit(source, clip, 0);
        float join = clip.frames().get(clip.frames().size()-1).tick();
        KeyframeChannel<PoseTransform> arm = source.get(TrackId.bone("", "left_arm"));
        PoseTransform edit = new PoseTransform(); edit.rotate.set(23, 31, -17); edit.fix = 1;
        arm.get(arm.getKeyframes().size()-2).setValue(edit);
        BaseType original = source.toData().copy();
        String hash = "a".repeat(64);
        var next = continued(clip, join, hash);
        reject(() -> MotionWriter.commit(source, next, 0));

        var history = new UndoManager<ValueGroup>(); var values = new ValueGroup("film"); values.add(source);
        BaseType[] cached = {null};
        source.preCallback((v,f) -> cached[0]=source.toData().copy());
        source.postCallback((v,f) -> history.pushUndo(new ValueChangeUndo(source.getPath(), cached[0],source.toData()).noMerging()));
        var preview = new MotionPreview(source, next, join, BakeSettings.ORIGINAL, form);
        check(preview.begin()==-6 && preview.absoluteTick()==join-6, "preview includes edited history");
        check(original.equals(source.toData()), "preview detached");
        for(int repeat=0; repeat<3; repeat++) {
            KeyframeChannel<PoseTransform> tail = source.get(TrackId.bone("", "left_arm"));
            for(String bone : MotionClip.BONES) {
                KeyframeChannel<PoseTransform> cloned = SegmentLedger.copy(source).get(TrackId.bone("", bone));
                var last = cloned.get(cloned.getKeyframes().size()-1);
                // Clips without full-body markers end at their generated pose and have
                // no synthetic reset guard. If a guard exists, it must still be owned.
                check(last.getTick() <= join + .0001F ||
                    SegmentLedger.owns(source, join, TrackId.bone("", bone), last.toData()),
                    "reset ownership repeat="+repeat+" bone="+bone+" join="+join+" key="+last.toData()+" records="+SegmentLedger.records(source));
            }
            var before = SegmentLedger.copy(source);
            float boundary = join;
            var part = continued(clip, join, hash);
            MotionAppend.commit(source, part, join, BakeSettings.ORIGINAL, form);
            for(String bone : MotionClip.BONES) {
                KeyframeChannel<PoseTransform> old = before.get(TrackId.bone("",bone));
                KeyframeChannel<PoseTransform> after = source.get(TrackId.bone("",bone));
                for(var key : old.getKeyframes()) if(key.getTick()<=boundary) {
                    check(after.getKeyframes().stream().anyMatch(k -> k.toData().equals(key.toData())), "old key preserved verbatim");
                }
                for(float tick=0;tick<=boundary;tick+=.37F)
                    check(old.interpolate(tick).toData().equals(after.interpolate(tick).toData()), "old curve unchanged");
                check(after.getKeyframes().stream().anyMatch(k -> Math.abs(k.getTick()-(boundary+MotionContinuation.STEP))<.0001), "fractional first appended frame");
            }
            join = join + MotionContinuation.STEP + clip.frames().get(clip.frames().size()-1).tick();
            check(Math.abs(SegmentLedger.suggestedJoin(source,join+1)-join)<.0001, "exact next join persisted");
            var loaded = new FormProperties("loaded"); loaded.fromData(source.toData().copy());
            check(SegmentLedger.records(loaded).size()==repeat+2,"film saves segment ownership");
        }
        check(history.getTotalUndos()==3,"one undo per append");
        BaseType appended = source.toData().copy();
        for(int i=0;i<3;i++) check(history.undo(values), "undo append");
        check(original.equals(source.toData()),"undo restores all original keys and metadata");
        for(int i=0;i<3;i++) check(history.redo(values),"redo append");
        check(appended.equals(source.toData()),"redo restores complete append");

        float finalJoin=join; var finalPart=continued(clip,join,hash);
        var guarded = SegmentLedger.copy(source);
        KeyframeChannel<PoseTransform> channel=guarded.get(TrackId.bone("","left_arm"));
        if (channel.get(channel.getKeyframes().size()-1).getTick() > finalJoin + .0001F) {
            channel.get(channel.getKeyframes().size()-1).getValue().rotate.x=1;
            reject(() -> MotionAppend.prepare(guarded,finalPart,finalJoin,BakeSettings.ORIGINAL,form));
        }
        var legacy=new FormProperties("legacy"); MotionWriter.write(legacy,clip,0);
        reject(() -> MotionAppend.prepare(legacy,next,next.continuation().join(),BakeSettings.ORIGINAL,form));
        var future=SegmentLedger.copy(source);
        future.getOrCreate(TrackId.bone("","left_arm")).insertInheriting(join+10,new PoseTransform());
        reject(() -> MotionAppend.prepare(future,finalPart,finalJoin,BakeSettings.ORIGINAL,form));
        var cubic=SegmentLedger.copy(source);
        KeyframeChannel<PoseTransform> cubicArm=cubic.get(TrackId.bone("","left_arm"));
        cubicArm.get(cubicArm.getKeyframes().size()-2).getInterpolation().setInterp(Interpolations.CUBIC);
        reject(() -> MotionAppend.prepare(cubic,finalPart,finalJoin,BakeSettings.ORIGINAL,form));
        var empty=new FormProperties("empty");
        var filled=MotionAppend.prepare(empty,next,next.continuation().join(),new BakeSettings(2,false,false),form);
        KeyframeChannel<PoseTransform> emptyArm=filled.get(TrackId.bone("","left_arm"));
        var neutralPose = emptyArm.interpolate(0);
        check(neutralPose.translate.length()<.0001F && neutralPose.createRotation().angle()<.0001F && neutralPose.fix==0,"new channel does not clamp generated pose into past");
        check(emptyArm.get(emptyArm.getKeyframes().size()-1).getTick()==next.continuation().join()+MotionContinuation.STEP+clip.frames().get(clip.frames().size()-1).tick(),"bake density preserves exact end without reset");
        var ikForm = new ModelForm();
        ikForm.bones.getOrCreate("left_elbow").ikTarget.set("hand_target");
        ikForm.bones.getOrCreate("left_elbow").ik.getOriginalValue().weight=.37F;
        var ikSource=new FormProperties("ik");
        MotionWriter.commit(ikSource,clip,0,new BakeSettings(0,true),ikForm);
        float ikJoin=clip.frames().get(clip.frames().size()-1).tick();
        var initialControls=ikSource.toData().copy();
        for(int i=0;i<3;i++) {
            var part=continued(clip,ikJoin,hash);
            MotionAppend.commit(ikSource,part,ikJoin,new BakeSettings(0,true),ikForm);
            mchorse.bbs_mod.utils.keyframes.KeyframeChannel<mchorse.bbs_mod.cubic.ik.IKControls> ik=ikSource.get(TrackId.ikControls(""));
            for(float tick=0;tick<ikJoin+MotionContinuation.STEP;tick+=.13F)
                check(!ik.interpolate(tick).get("left_elbow").enabled,"IK stays disabled across seam");
            ikJoin=ikJoin+MotionContinuation.STEP+clip.frames().get(clip.frames().size()-1).tick();
            var restore=ik.get(ik.getKeyframes().size()-1);
            check(restore.getTick()==Math.ceil(ikJoin)+1,"IK recovery moved to new end");
            check(restore.getValue().get("left_elbow").enabled && restore.getValue().get("left_elbow").weight==.37F,"original IK settings restored");
        }
        System.out.println("BBS_KIMODO_CONTINUATION_OK "+checks);
    }
}

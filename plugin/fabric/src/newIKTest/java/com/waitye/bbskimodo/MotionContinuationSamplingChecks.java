package com.waitye.bbskimodo;

import java.nio.file.*;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.utils.keyframes.KeyframeChannel;
import mchorse.bbs_mod.utils.pose.*;

/** Runs inside initialized Fabric, exercising BBS and New IK form modifiers. */
final class MotionContinuationSamplingChecks {
    private static int checks;
    private static void check(boolean ok, String message) { checks++; if(!ok) throw new AssertionError(message); }
    private static void reject(Runnable action) { try { action.run(); throw new AssertionError("Unsafe snapshot accepted"); } catch(IllegalArgumentException expected) { checks++; } }
    static void run(Path walk) throws Exception {
        var clip=MotionClip.parse(Files.readString(walk));
        var actor=new Replay("continuation_fixture"); var form=new ModelForm(); actor.form.set(form);
        MotionWriter.commit(actor.properties,clip,0);
        float join=clip.frames().get(clip.frames().size()-1).tick();
        KeyframeChannel<PoseTransform> arm=actor.properties.get(TrackId.bone("","left_arm"));
        KeyframeChannel<PoseTransform> root=actor.properties.get(TrackId.bone("","Move_X"));
        for(int i=Math.max(0,arm.getKeyframes().size()-11);i<arm.getKeyframes().size()-1;i++) {
            var pose=new PoseTransform(); pose.rotate.set(25+(i%10),31,-17); pose.fix=1; arm.get(i).setValue(pose);
            root.get(i).getValue().quat.rotateY((float)Math.toRadians(24));
            root.get(i).getValue().translate.add(8,2,-3);
        }
        var before=actor.properties.toData().copy(); var captured=MotionContinuation.capture(actor,join);
        var edited=arm.get(arm.getKeyframes().size()-2);
        var q=edited.getValue().createRotation();
        int sampledIndex=0;
        float sampledDistance=Float.MAX_VALUE;
        var history=captured.request.getAsJsonArray("frames");
        for(int i=0;i<history.size();i++) {
            float tick=join-9*MotionContinuation.STEP+i*MotionContinuation.STEP;
            float distance=Math.abs(tick-edited.getTick());
            if(distance<sampledDistance) { sampledDistance=distance; sampledIndex=i; }
        }
        var bones=history.get(sampledIndex).getAsJsonObject().getAsJsonObject("bones");
        check(sampledDistance<.0001F && Math.abs(bones.getAsJsonObject("left_arm").getAsJsonArray("q").get(0).getAsFloat()-q.x)<.0001,"edited Euler curve sampled");
        check(before.equals(actor.properties.toData()),"sampling is detached");
        check(captured.hash.equals(MotionContinuation.capture(actor,join).hash),"stable source hash");
        captured.verify(actor,null);
        actor.relative.set(true); reject(() -> captured.verify(actor,null)); actor.relative.set(false);
        root.get(0).getValue().translate.x+=1; reject(() -> captured.verify(actor,null)); root.get(0).getValue().translate.x-=1;
        reject(() -> captured.verify(new Replay("other"),null));
        var request=new MotionServiceClient.Request("walk",2,42,50,false,2,null,null,captured.request);
        request.continuation().addProperty("join_tick",999);
        check(request.continuation().get("join_tick").getAsFloat()==join,"frozen request defensive accessor");
        // The preceding float add/subtract guard may change a last bit. Compare
        // settings against the same current actor state, not the earlier hash.
        var current = MotionContinuation.capture(actor, join);
        var custom = MotionContinuation.capture(actor, join, .8);
        check(custom.hash.equals(current.hash) && MotionContinuation.transitionSeconds(custom.request)==.8, "transition does not alter source snapshot");
        var matching = new MotionClip(clip.bind(), clip.frames(), clip.source(), "",
            new MotionClip.Continuation(custom.hash, join, 0, 0, 0, .8, 24));
        custom.verify(actor, matching);
        check(true, "custom transition accepts matching response");
        var stale = new MotionClip(clip.bind(), clip.frames(), clip.source(), "",
            new MotionClip.Continuation(custom.hash, join, 0, 0));
        reject(() -> custom.verify(actor, stale));
        var wrongWindow = new MotionClip(clip.bind(), clip.frames(), clip.source(), "",
            new MotionClip.Continuation(custom.hash, join, 0, 0, 0, .8, 10));
        reject(() -> custom.verify(actor, wrongWindow));
        var zero = MotionContinuation.capture(actor, join, 0);
        zero.verify(actor, new MotionClip(clip.bind(), clip.frames(), clip.source(), "",
            new MotionClip.Continuation(zero.hash, join, 0, 0, 0, 0, 0)));
        check(true, "disabled transition accepts unmodified response");
        var output=walk.getParent().getParent().getParent().resolve("runtime/continuation-edited-history.json");
        Files.writeString(output,new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(captured.request));
        var rangeBefore = actor.properties.toData().copy();
        float rangeStart = Math.max(0, join - 30 * MotionContinuation.STEP);
        var range = MotionEditorCapture.capture(actor, rangeStart, 1);
        check(range.getAsJsonArray("frames").size() == 31, "editor range includes both endpoints");
        check(actor.properties.toData().equals(rangeBefore), "editor range does not mutate BBS tracks");
        check(range.get("snapshot_sha256").equals(MotionEditorCapture.capture(actor, rangeStart, 1).get("snapshot_sha256")), "editor snapshot is stable");
        check(!range.get("snapshot_sha256").equals(MotionEditorCapture.capture(actor, rangeStart, .5).get("snapshot_sha256")), "range bounds affect snapshot");
        reject(() -> MotionEditorCapture.capture(actor, -1, 1));
        reject(() -> MotionEditorCapture.capture(actor, 0, 11));
        actor.relative.set(true);
        check(MotionEditorCapture.capture(actor, 0, 1).getAsJsonArray("frames").size() == 31, "editor excludes relative world placement");
        actor.relative.set(false);
        Files.writeString(output.resolveSibling("editor-bbs-edited-range.json"), new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(range));
        var sparse = new Replay("sparse_fixture"); var sparseForm = new ModelForm(); sparse.form.set(sparseForm);
        KeyframeChannel<PoseTransform> sparseArm = sparse.properties.getOrCreate(TrackId.bone("", "left_arm"));
        var left = new PoseTransform(); var right = new PoseTransform(); right.rotate.set(0, 60, 0); right.fix = 1;
        sparseArm.insert(0, left); sparseArm.insert(10, right);
        KeyframeChannel<PoseTransform> sparseRoot = sparse.properties.getOrCreate(TrackId.bone("", "Move_X"));
        var first = new PoseTransform(); first.translate.set(8, 2, -3);
        var last = new PoseTransform(); last.translate.set(20, 2, -3);
        sparseRoot.insert(4, first); sparseRoot.insert(18, last);
        var endpoint = new PoseTransform(); endpoint.translate.set(24, 2, -3);
        sparseRoot.insert(20, endpoint);
        var ignored = new PoseTransform(); ignored.scale.set(2, 3, 4); ignored.translate.set(99, 0, 0);
        sparse.properties.getOrCreate(TrackId.bone("", "hair")).insert(3, ignored);
        sparse.properties.getOrCreate(TrackId.bone("body_parts.0", "left_arm")).insert(7, ignored);
        sparse.keyframes.x.insert(0, 0D); sparse.keyframes.x.insert(10, 25D);
        sparseForm.pose.getOriginalValue().getOrCreate("head").rotate.set(0, 15, 0);
        var sparseBefore = sparse.toData().copy();
        var sparseRange = MotionEditorCapture.capture(sparse, 0, 1);
        check(sparseRange.getAsJsonArray("keyframe_indices").toString().equals("[0,6,15,27,30]"), "mapped union includes last range endpoint");
        check(sparseRange.getAsJsonArray("frames").get(30).getAsJsonObject().getAsJsonObject("bones").getAsJsonObject("Move_X").getAsJsonArray("t").get(0).getAsFloat()==24, "terminal key pose is sampled, not clamped to the penultimate pose");
        check(MotionEditorCapture.capture(sparse, 0, 10).getAsJsonArray("frames").size()==301, "maximum range includes endpoint");
        var fractional = MotionEditorCapture.capture(sparse, .5F, 1);
        check(fractional.getAsJsonArray("keyframe_indices").toString().contains("29"), "off-grid key quantizes to nearest native frame");
        var nearEnd = MotionEditorCapture.capture(sparse, 999800, 10);
        check(nearEnd.getAsJsonArray("frames").size()==301, "inclusive film maximum boundary accepted");
        reject(() -> MotionEditorCapture.capture(sparse,999801,10));
        var middle = sparseRange.getAsJsonArray("frames").get(9).getAsJsonObject().getAsJsonObject("bones");
        var interpolated = sparseArm.interpolate(9 * MotionContinuation.STEP).createRotation();
        check(Math.abs(middle.getAsJsonObject("left_arm").getAsJsonArray("q").get(1).getAsFloat() - interpolated.y) < .0001, "missing exact keys use actual BBS interpolation");
        check(middle.getAsJsonObject("left_leg").getAsJsonArray("q").toString().equals("[0.0,0.0,0.0,1.0]"), "missing entire mapped track uses neutral base pose");
        var head = sparseForm.pose.getOriginalValue().transforms.get("head").createRotation();
        check(Math.abs(middle.getAsJsonObject("head").getAsJsonArray("q").get(1).getAsFloat() - head.y) < .0001, "unkeyed mapped bone retains saved base pose");
        check(sparse.toData().equals(sparseBefore), "filtered sparse sampling leaves all actor data unchanged");
        reject(() -> MotionContinuation.capture(sparse, 10));
        Files.writeString(output.resolveSibling("editor-bbs-sparse-range.json"), new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(sparseRange));
        var nativePayload = NativeGenerationConditions.capture(sparse,0,40,MotionRange.hash(sparse,0,40),true,true);
        var nativeSamples = nativePayload.getAsJsonArray("samples");
        check(nativeSamples.size()==5 && nativeSamples.get(4).getAsJsonObject().get("frame_index").getAsInt()==30,
            "native sparse conditions use retimed grid rather than raw tick times");
        check(sparse.toData().equals(sparseBefore), "native pose/root sampling preserves unrelated tracks and actor placement");
        Files.writeString(output.resolveSibling("native-bbs-conditions-052.json"), new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(nativePayload));
        sparse.properties.remove(TrackId.bone("", "left_arm")); sparse.properties.remove(TrackId.bone("", "Move_X"));
        check(MotionEditorCapture.capture(sparse, 0, 1).getAsJsonArray("keyframe_indices").isEmpty(), "unmapped keys never create constraints in an empty mapped range");
        System.out.println("BBS_KIMODO_CONTINUATION_SAMPLING_OK "+checks);
    }
}

package com.waitye.bbskimodo;

import java.util.List;
import java.util.LinkedHashMap;
import mchorse.bbs_mod.film.replays.FormProperties;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.settings.values.core.ValueGroup;
import mchorse.bbs_mod.utils.keyframes.KeyframeChannel;
import mchorse.bbs_mod.utils.keyframes.KeyframeLoop;
import mchorse.bbs_mod.utils.keyframes.factories.KeyframeFactories;
import mchorse.bbs_mod.utils.pose.PoseTransform;
import mchorse.bbs_mod.utils.undo.UndoManager;
import mchorse.bbs_mod.ui.film.utils.undo.ValueChangeUndo;
import mchorse.bbs_mod.data.types.BaseType;

final class NativeEditingChecks {
    private static int checks;
    private static void check(boolean pass, String message) {
        checks++; if (!pass) throw new AssertionError(message);
    }
    static void run(MotionClip diagnostic) { run(diagnostic, false); }
    static void run(MotionClip diagnostic, boolean production) {
        var view = new KimodoConstraints.View(List.of(new KimodoTimelineModel.PromptStrip(100,160,"test")),true,false);
        check(view.collisions(List.of(99D,100D,112.5D,112.51D,160D,161D)).equals(java.util.Set.of(112.5F)),
            "only the closest source tick reaches each model frame");
        check(view.color(110,false,true)==KimodoConstraints.WARNING && view.color(110,true,false)==KimodoConstraints.OFF
            && view.color(99,false,false)==KimodoConstraints.OFF, "disabled and out-of-range keys stay grey");
        var shortest = new KimodoConstraints.View(List.of(new KimodoTimelineModel.PromptStrip(0,1,"test")),true,true);
        check(shortest.collisions(List.of(0D,.2D,.9D,1D)).equals(java.util.Set.of(.2F,.9F)), "one tick endpoint grid");
        check(KimodoConstraints.angle(new float[]{0,0,0,1},new float[]{0,0,0,-1})==0, "quaternion sign does not change pose");
        check(Math.abs(KimodoConstraints.angle(new float[]{0,0,0,1},new float[]{1,0,0,1})-90)<.0001,
            "local angle in degrees");
        var conditionTimes = NativeGenerationConditions.schedule(100, 160,
            List.of(99D,100D,112.5D,112.51D,160D,161D), List.of(130D,160D), true,true);
        check(conditionTimes.keySet().equals(new java.util.TreeSet<>(List.of(0,19,45,89))), "endpoint-aligned grid, merge dense markers, exclude out of range");
        check(conditionTimes.get(19)[0] && !conditionTimes.get(19)[1], "fractional full-body marker remains a pose condition");
        check(conditionTimes.get(89)[0] && conditionTimes.get(89)[1], "last pose/root use actual final generated frame");
        var rootOnly = NativeGenerationConditions.schedule(100,160,List.of(112.5D),List.of(130D),false,true);
        check(rootOnly.size()==2 && !rootOnly.get(0)[0] && !rootOnly.get(0)[1] && rootOnly.get(45)[1], "root-only mode has an unconstrained origin anchor");
        check(NativeGenerationConditions.schedule(100,160,List.of(112.5D),List.of(130D),false,false).size()==1, "both conditions disabled retain only coordinate anchor");
        var source = new FormProperties("properties");
        var root = new ValueGroup("film"); root.add(source);
        KeyframeChannel<PoseTransform> channel = source.getOrCreate(TrackId.bone("", "Move_X"));
        var pose = new PoseTransform(); pose.translate.set(1, 2, 3); pose.rotate.x = 25;
        var key = channel.get(channel.insert(12.5F, pose));
        key.setDuration(2); key.setMotionShift(.2F);
        channel.putLoop(new KeyframeLoop("root-loop", 0, 10, 30));
        source.register(TrackId.property("", "lighting"), KeyframeFactories.FLOAT).insert(0, .7F);
        var before = source.toData().copy();
        var originalKey = key.toData().copy();
        var history = new UndoManager<ValueGroup>();
        BaseType[] cached = {null};
        int[] events = {0};
        source.preCallback((v,f) -> { events[0]++; cached[0] = source.toData(); });
        source.postCallback((v,f) -> {
            events[0]++;
            history.pushUndo(new ValueChangeUndo(source.getPath(), cached[0], source.toData()).noMerging());
        });
        check(KimodoRootNodes.move(source, 12.5F, 8, -4), "move actual root node");
        check(events[0] == 2 && history.getTotalUndos() == 1, "one atomic undo entry");
        check(key.getValue().translate.x == 8 && key.getValue().translate.z == -4 && key.getValue().translate.y == 2, "horizontal axes only");
        var after = source.toData().copy();
        key.setValue(pose); // Restore only the value to compare the rest of the key's metadata.
        check(originalKey.equals(key.toData()), "style, rotation, interpolation, duration and shift survive");
        source.fromData(after.copy());
        check(history.undo(root) && source.toData().equals(before), "undo root edit exactly");
        check(history.redo(root) && source.toData().equals(after), "redo root edit exactly");
        int count = events[0];
        check(!KimodoRootNodes.move(source, 99, 1, 2), "do not create a phantom key");
        check(!KimodoRootNodes.move(source, 12.5F, Double.NaN, 2), "reject invalid coordinates");
        check(!KimodoRootNodes.move(source, 12.5F, 8, -4) && events[0] == count, "no-op emits no change");
        check(KimodoRootNodes.key(source, 12.5F) != null, "loop does not remap actual node time");

        // An analytic non-uniform clip makes interpolation independent of the bake implementation.
        var a = new LinkedHashMap<String, MotionClip.Value>();
        var b = new LinkedHashMap<String, MotionClip.Value>();
        var c = new LinkedHashMap<String, MotionClip.Value>();
        for (String bone : MotionClip.BONES) {
            a.put(bone, new MotionClip.Value(new float[]{0,0,0,1}, new float[]{0,0,0}));
            b.put(bone, new MotionClip.Value(new float[]{0,1,0,0}, new float[]{8,4,-2}));
            c.put(bone, new MotionClip.Value(new float[]{0,1,0,0}, new float[]{20,4,-2}));
        }
        var clip = new MotionClip(diagnostic.bind(), List.of(new MotionClip.Frame(0,a),
            new MotionClip.Frame(4,b), new MotionClip.Frame(10,c)), "direct-test");
        var middle = MotionClipSampler.sample(clip, 2).bones().get("head");
        check(Math.abs(middle.q()[1] - Math.sqrt(.5)) < .0001 && Math.abs(middle.q()[3] - Math.sqrt(.5)) < .0001, "quaternion spherical midpoint");
        check(middle.t()[0] == 4 && middle.t()[1] == 2 && middle.t()[2] == -1, "translation midpoint");
        check(MotionClipSampler.sample(clip, 7).bones().get("head").t()[0] == 14, "non-uniform timestamps");
        check(MotionClipSampler.sample(clip, -10) == clip.frames().get(0), "clamp first sample");
        check(MotionClipSampler.sample(clip, 10) == clip.frames().get(2), "exact last sample");
        check(MotionClipSampler.sample(clip, 100) == clip.frames().get(2), "clamp last sample");
        try { MotionClipSampler.sample(clip, Float.NaN); throw new AssertionError("NaN sample accepted"); }
        catch (IllegalArgumentException expected) { checks++; }
        var snapshot = source.toData().copy();
        var preview = new MotionPreview(source, clip, 10, new BakeSettings(20, false, false), null);
        preview.direct(true);
        check(!preview.resultPrepared(), "opening direct preview does not bake");
        var detached = new ModelForm();
        for (int i = 0; i < 5; i++) {
            preview.seek(2); preview.sample(detached, false);
            var sampled = detached.pose.get().transforms.get("head");
            check(Math.abs(sampled.translate.x - 4) < .0001, "direct sample ignores coarse bake and does not accumulate");
            check(Math.abs(detached.lighting.get() - .7F) < .0001, "unmapped context retained");
            preview.sample(detached, true);
            check(!detached.pose.get().transforms.containsKey("head"), "original/result switch clears generated overrides");
        }
        check(!preview.resultPrepared() && source.toData().equals(snapshot), "direct playback never prepares or mutates film tracks");
        preview.direct(false); preview.sample(detached, false);
        check(preview.resultPrepared(), "import comparison is prepared on demand");
        check(Math.abs(detached.pose.get().transforms.get("head").translate.y - 2) > .01, "coarse import comparison can differ from raw motion");
        preview.direct(true); preview.sample(detached, false);
        check(Math.abs(detached.pose.get().transforms.get("head").translate.x - 4) < .0001, "switch back to direct samples");
        check(source.toData().equals(snapshot), "sampling modes leave source intact");

        var model = new KimodoTimelineModel();
        model.add(new KimodoTimelineModel.PromptStrip(100,160,"walk"));
        model.add(new KimodoTimelineModel.PromptStrip(180,220,"turn"));
        model.selectAdjacent(0,false);
        var binding = KimodoNativeResult.capture(model,"film","actor","a".repeat(64),List.of(50D,100D,112.5D,159D,200D));
        check(binding.matches(model),"generation identity initially matches");
        var bound = binding.bind(clip,"task-1");
        check(bound.editRange().start()==100 && bound.editRange().end()==160,"result retains target range");
        check(bound.frames().get(bound.frames().size()-1).tick()==60,"last sample aligns to strip end");
        check(bound.fullBodyKeyTicks().equals(List.of(0F,12.5F,59F)),"only source full-body keys in actual range are mandatory");
        var baked = new BakeSettings(20,false,false).frames(bound);
        check(baked.stream().anyMatch(f->f.tick()==12.5F) && baked.stream().anyMatch(f->f.tick()==59F),"native full-body times bypass bake interval");
        model.replaceStrips(List.of(model.strips().get(0).withResult(KimodoTimelineModel.GenerationState.READY,"task-1"),model.strips().get(1).withPrompt("other")));
        check(binding.matches(model),"state changes and unrelated strip edits retain binding");
        var readyJson=model.toJson().toString();
        model.move(0,1);
        check(!binding.matches(model),"moved strip rejects old result");
        model=KimodoTimelineModel.fromJson(readyJson);
        model.replaceStrips(List.of(model.strips().get(0).withPrompt("jump"),model.strips().get(1)));
        check(!binding.matches(model),"changed prompt rejects old result");
        model.replaceStrips(List.of(model.strips().get(1)));
        check(!binding.matches(model),"deleted strip rejects old result");

        var film=new ValueGroup("film"); var actor=new ValueGroup("actor"); film.add(actor);
        var tracks=new FormProperties("properties"); actor.add(tracks);
        var metadata=new mchorse.bbs_mod.settings.values.core.ValueString("kimodo_timeline",readyJson); actor.add(metadata);
        tracks.fromData(source.toData().copy());
        // Complex curve deserialization requires the production FormProperties mixin.
        if (!production) {
            KeyframeChannel<PoseTransform> atomicRoot = tracks.get(TrackId.bone("", "Move_X"));
            for (var loop : new java.util.ArrayList<>(atomicRoot.getLoops())) atomicRoot.removeLoop(loop.id());
            for (var atomicKey : atomicRoot.getKeyframes()) { atomicKey.setDuration(0); atomicKey.setMotionShift(0); }
            // Extending a fractional final key also requires the protected production evaluator.
            atomicRoot.insert(20, (PoseTransform)atomicRoot.get(0).getValue().copy());
        }
        var form=new ModelForm();
        var oldActor=actor.toData().copy();
        var applied=KimodoTimelineModel.fromJson(readyJson);
        applied.replaceStrips(List.of(applied.strips().get(0).withResult(KimodoTimelineModel.GenerationState.APPLIED,"task-1"),applied.strips().get(1)));
        var prepared=MotionWriter.prepare(tracks,bound,100,new BakeSettings(20,false,false),new ImportSettings(true,0,true,true),form);
        var atomicHistory=new UndoManager<ValueGroup>();
        BaseType[] actorBefore={null}; int[] actorEvents={0};
        actor.preCallback((v,f)->{ actorEvents[0]++; actorBefore[0]=actor.toData().copy(); });
        actor.postCallback((v,f)->{
            actorEvents[0]++;
            atomicHistory.pushUndo(new ValueChangeUndo(actor.getPath(),actorBefore[0],actor.toData().copy()).noMerging());
        });
        KimodoNativeResult.commit(actor,tracks,metadata,prepared,applied);
        var newActor=actor.toData().copy();
        check(actorEvents[0]==2 && atomicHistory.getTotalUndos()==1,"motion and strip status create exactly one undo");
        check(KimodoTimelineModel.fromJson(metadata.get()).strips().get(0).state()==KimodoTimelineModel.GenerationState.APPLIED,"status applied atomically");
        check(atomicHistory.undo(film) && actor.toData().equals(oldActor),"one undo restores all tracks and READY status exactly");
        check(atomicHistory.redo(film) && actor.toData().equals(newActor),"one redo restores motion and APPLIED status exactly");
        System.out.println("BBS_KIMODO_NATIVE_EDITING_OK " + checks + " production=" + production);
    }
}

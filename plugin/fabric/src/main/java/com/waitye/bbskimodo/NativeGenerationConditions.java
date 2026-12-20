package com.waitye.bbskimodo;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.Collection;
import java.util.TreeMap;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.forms.forms.ModelForm;

/** Source curves are evaluated on the same endpoint-aligned grid used by native result binding. */
final class NativeGenerationConditions {
    static int frameIndex(double tick, double start, double end, int last) {
        return (int)Math.floor((tick-start)/(end-start)*last+.5);
    }

    static boolean closerToFrame(double tick, double previous, double start, double end, int frame, int last) {
        double center = start + (end - start) * frame / last;
        return Math.abs(tick - center) < Math.abs(previous - center);
    }

    static TreeMap<Integer, boolean[]> schedule(double start, double end,
            Collection<Double> poses, Collection<Double> roots, boolean usePoses, boolean useRoots) {
        double duration = (end - start) / 20D;
        if (!Double.isFinite(start) || !Double.isFinite(end) || start < 0 || end > 1000000
            || !EditorRangeTiming.isGenerationDuration(duration))
            throw new IllegalArgumentException("Native conditions require a whole BBS-tick range (1 tick = 0.05 s; range 0.05..3600 s)");
        int last = EditorRangeTiming.modelFrames(duration) - 1;
        var result = new TreeMap<Integer, boolean[]>();
        result.put(0, new boolean[2]); // coordinate anchor, not an implicit pose lock
        for (int kind = 0; kind < 2; kind++) {
            if (!(kind == 0 ? usePoses : useRoots)) continue;
            for (double tick : kind == 0 ? poses : roots) {
                if (!Double.isFinite(tick) || tick < start || tick > end) continue;
                int frame = frameIndex(tick,start,end,last);
                result.computeIfAbsent(frame, unused -> new boolean[2])[kind] = true;
            }
        }
        return result;
    }

    static JsonObject capture(Replay replay, double start, double end, String sourceHash,
                              boolean usePoses, boolean useRoots) {
        if (!(replay.form.get() instanceof ModelForm form)) throw new IllegalArgumentException("Root ModelForm required");
        if (!sourceHash.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Invalid source snapshot hash");
        var poses = KimodoTimelineOverlay.mappedKeyTimes(replay);
        var roots = KimodoTimelineOverlay.rootKeyTimes(replay);
        var schedule = schedule(start, end, poses, roots, usePoses, useRoots);
        int last = EditorRangeTiming.modelFrames((end - start) / 20D) - 1;
        /* Model constraints live on an integer frame grid.  Keep the nearest model
         * frame for inference, but preserve pose and root values at their own exact
         * BBS source times.  They can be different when a root node and limb keys
         * land in the same model-frame bucket. */
        var poseTicks = sourceTicks(schedule, poses, 0, usePoses, start, end, last);
        var rootTicks = sourceTicks(schedule, roots, 1, useRoots, start, end, last);
        var configured=RigProfiles.configured(form);
        var mappedSemantics=configured==null?new java.util.TreeSet<>(MotionClip.BONES):configured.mapping().keySet().stream()
            .filter(MotionClip.BONES::contains).collect(java.util.stream.Collectors.toCollection(java.util.TreeSet::new));
        var allTicks = new java.util.TreeSet<Float>();
        allTicks.add((float)start);
        allTicks.add((float)end);
        allTicks.addAll(poseTicks.values().stream().map(Double::floatValue).toList());
        allTicks.addAll(rootTicks.values().stream().map(Double::floatValue).toList());
        for (double tick : poses) if (usePoses && tick >= start && tick <= end) allTicks.add((float)tick);
        for (double tick : roots) if (useRoots && tick >= start && tick <= end) allTicks.add((float)tick);
        float[] ticks = new float[allTicks.size()];
        int i = 0;
        var tickIndices = new java.util.HashMap<Float, Integer>();
        for (float tick : allTicks) { ticks[i] = tick; tickIndices.put(tick, i++); }
        JsonArray evaluated = useRoots?MotionContinuation.sampleReplay(replay,ticks,true):MotionContinuation.sampleTimes(form,replay.properties,ticks,true);
        JsonArray samples = new JsonArray();
        for (var entry : schedule.entrySet()) {
            int frame = entry.getKey();
            Double poseTick = poseTicks.get(frame), rootTick = rootTicks.get(frame);
            double fallbackTick = poseTick != null ? poseTick : rootTick != null ? rootTick
                : start + (end - start) * frame / last;
            JsonObject sample = evaluated.get(tickIndices.get((float)fallbackTick)).getAsJsonObject().deepCopy();
            sample.addProperty("frame_index", frame);
            sample.addProperty("pose", entry.getValue()[0]);
            sample.addProperty("root", entry.getValue()[1]);
            sample.addProperty("source_tick", frame == 0 ? start : fallbackTick);
            if (frame == 0) sample.add("bones", evaluated.get(tickIndices.get((float)start)).getAsJsonObject().getAsJsonObject("bones").deepCopy());
            if (poseTick != null) {
                sample.addProperty("pose_source_tick", poseTick);
                var poseValue=evaluated.get(tickIndices.get(poseTick.floatValue())).getAsJsonObject();
                sample.add("pose_bones",poseValue.getAsJsonObject("bones").deepCopy());
                var semantics=new JsonArray();mappedSemantics.forEach(semantics::add);sample.add("pose_semantics",semantics);
                if(poseValue.has("soma"))sample.add("pose_soma",poseValue.getAsJsonObject("soma").deepCopy());
            }
            if (rootTick != null) {
                sample.addProperty("root_source_tick", rootTick);
                sample.add("root_bones", evaluated.get(tickIndices.get(rootTick.floatValue())).getAsJsonObject()
                    .getAsJsonObject("bones").deepCopy());
            }
            samples.add(sample);
        }
        JsonObject data = new JsonObject();
        data.addProperty("schema", "bbs-kimodo-native-conditions/1");
        data.addProperty("rig", "star-3.6-welded-thick");
        data.addProperty("snapshot_sha256", sourceHash);
        data.addProperty("start_tick", start); data.addProperty("end_tick", end);
        data.add("samples", samples);
        data.add("target_profile",RigProfiles.targetProfileContract(form));
        JsonArray exact = new JsonArray();
        for (float tick : ticks) {
            boolean pose = usePoses && poses.stream().anyMatch(t -> t.floatValue() == tick);
            boolean root = useRoots && roots.stream().anyMatch(t -> t.floatValue() == tick);
            if (!pose && !root) continue;
            JsonObject value = evaluated.get(tickIndices.get(tick)).getAsJsonObject().deepCopy();
            value.addProperty("frame_index", frameIndex(tick,start,end,last));
            value.addProperty("source_tick", tick);
            value.addProperty("pose",pose); value.addProperty("root",root);
            if(pose){var semantics=new JsonArray();mappedSemantics.forEach(semantics::add);value.add("pose_semantics",semantics);}
            exact.add(value);
        }
        data.add("exact_samples",exact);
        return data;
    }

    private static TreeMap<Integer, Double> sourceTicks(TreeMap<Integer, boolean[]> schedule,
            Collection<Double> values, int kind, boolean enabled, double start, double end, int last) {
        var result = new TreeMap<Integer, Double>();
        if (!enabled) return result;
        for (double tick : values) {
            if (!Double.isFinite(tick) || tick < start || tick > end) continue;
            int frame = frameIndex(tick,start,end,last);
            boolean[] flags = schedule.get(frame);
            if (flags == null || !flags[kind]) continue;
            result.merge(frame, tick, (oldValue, newValue) ->
                closerToFrame(newValue, oldValue, start, end, frame, last) ? newValue : oldValue);
        }
        return result;
    }
}

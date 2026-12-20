package com.waitye.bbskimodo;

import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;

/** Immutable request identity and fixed-duration adaptation for the native strip workflow. */
record KimodoNativeResult(List<Integer> indices, List<KimodoTimelineModel.PromptStrip> strips,
                          String film, String actor, int start, int end, String sourceHash,
                          List<Float> authoredTicks, List<MotionClip.Frame> authoredFrames) {
    KimodoNativeResult {
        indices = List.copyOf(indices); strips = List.copyOf(strips); authoredTicks = List.copyOf(authoredTicks);
        authoredFrames = authoredFrames == null ? List.of() : List.copyOf(authoredFrames);
    }

    static KimodoNativeResult capture(KimodoTimelineModel timeline, String film, String actor,
                                      String hash, List<? extends Number> keyTimes) {
        return capture(timeline, null, film, actor, hash, keyTimes);
    }

    /** Capture exact source poses for derived full-body markers as well as their times.
     *
     * The native model works on a 30 FPS grid, while BBS authored keys are commonly on
     * 20-tick boundaries (and can be fractional).  Keeping the source pose here lets the
     * result retain the exact BBS pose at those markers during detached preview and writeback;
     * the nearest model sample is still used only as a generation condition. */
    static KimodoNativeResult capture(KimodoTimelineModel timeline, mchorse.bbs_mod.film.replays.Replay source,
                                      String film, String actor, String hash, List<? extends Number> keyTimes) {
        var selected = timeline.selectedContiguous();
        if (selected.isEmpty()) throw new IllegalArgumentException("Select a prompt strip first");
        double left = selected.get(0).startTick(), right = selected.get(selected.size() - 1).endTick();
        // The existing source-bound writer uses integer endpoints. Never silently round a strip.
        if (left != Math.rint(left) || right != Math.rint(right) || right > 1000000)
            throw new IllegalArgumentException(KimodoText.text("native_integer_range"));
        List<Float> relative = keyTimes.stream().map(Number::floatValue)
            .filter(t -> Float.isFinite(t) && t >= left && t <= right)
            .map(t -> t - (float)left).distinct().sorted().toList();
        var sampleTicks = new TreeSet<Float>(relative);
        sampleTicks.add(0F); sampleTicks.add((float)(right-left));
        List<MotionClip.Frame> exact = source == null ? List.of() : sampleSource(source, left, List.copyOf(sampleTicks));
        return new KimodoNativeResult(timeline.selected().stream().sorted().toList(), selected,
            film, actor, (int)left, (int)right, hash, relative, exact);
    }

    private static List<MotionClip.Frame> sampleSource(mchorse.bbs_mod.film.replays.Replay replay,
                                                        double start, List<Float> relative) {
        if (!(replay.form.get() instanceof mchorse.bbs_mod.forms.forms.ModelForm form))
            throw new IllegalArgumentException("Root ModelForm required");
        if (relative.isEmpty()) return List.of();
        float[] ticks = new float[relative.size()];
        for (int i = 0; i < ticks.length; i++) ticks[i] = (float)start + relative.get(i);
        var sampled = MotionContinuation.sampleReplay(replay,ticks);
        var result = new java.util.ArrayList<MotionClip.Frame>(relative.size());
        for (int i = 0; i < relative.size(); i++) {
            var raw = sampled.get(i).getAsJsonObject().getAsJsonObject("bones");
            if (raw == null) throw new IllegalStateException("Sampled BBS pose is missing its bones object");
            var bones = new java.util.LinkedHashMap<String, MotionClip.Value>();
            for (String bone : MotionClip.BONES) {
                var value = raw.getAsJsonObject(bone);
                var q = value.getAsJsonArray("q"); var t = value.getAsJsonArray("t");
                bones.put(bone, new MotionClip.Value(
                    new float[]{q.get(0).getAsFloat(), q.get(1).getAsFloat(), q.get(2).getAsFloat(), q.get(3).getAsFloat()},
                    new float[]{t.get(0).getAsFloat(), t.get(1).getAsFloat(), t.get(2).getAsFloat()}));
            }
            result.add(new MotionClip.Frame(relative.get(i), java.util.Map.copyOf(bones)));
        }
        return List.copyOf(result);
    }

    boolean matches(KimodoTimelineModel model) {
        var current = model.strips();
        for (int i = 0; i < indices.size(); i++) {
            int index = indices.get(i);
            if (index < 0 || index >= current.size()) return false;
            var a = strips.get(i); var b = current.get(index);
            if (!a.id().equals(b.id()) || a.startTick() != b.startTick() || a.endTick() != b.endTick() || !a.prompt().equals(b.prompt())) return false;
            if (!java.util.Objects.equals(a.options(),b.options()) || !java.util.Objects.equals(a.freeze(),b.freeze()) || !a.motionJson().equals(b.motionJson())) return false;
        }
        return true;
    }

    MotionClip bind(MotionClip clip, String taskId) {
        if(clip.profile()!=null)throw new IllegalArgumentException("原生结果应先绑定标准推理动作，再转换到目标骨架");
        if (clip.continuation() != null || clip.frames().size() < 2)
            throw new IllegalArgumentException("Native strip requires an independent motion result");
        float last = clip.frames().get(clip.frames().size() - 1).tick();
        if (!(last > 0)) throw new IllegalArgumentException("Native result has no duration");
        float span = end - start;
        // A clip already on the strip grid must retain exact fractional lock boundaries.
        double scale = (double)span / last;
        var frames = new TreeMap<Float, MotionClip.Frame>();
        for (var frame : clip.frames()) {
            float tick = (float)(frame.tick() * scale);
            frames.put(tick, new MotionClip.Frame(tick, frame.bones(), frame.soma()));
        }
        if (clip.source().endsWith("-native-sequence-v2")) {
            return new MotionClip(clip.bind(), List.copyOf(frames.values()), clip.source(), clip.sourceHash(), null,
                new MotionClip.EditRange(taskId, film, actor, start, end, sourceHash, "native-bbs", 2),
                clip.fullBodyKeyTicks().stream().map(t -> (float)(t * scale)).toList());
        }
        var retimed = new MotionClip(clip.bind(), List.copyOf(frames.values()), clip.source());
        var keys = new TreeSet<Float>(authoredTicks);
        for (float tick : clip.fullBodyKeyTicks()) keys.add((float)(tick * scale));
        // The old BBS full-body marker times also survive a coarse bake exactly.  When the
        // source snapshot is available, replace the interpolated model pose with the exact
        // authored BBS pose; otherwise retain the legacy generated sample for old sessions.
        var exactByTick = new java.util.HashMap<Float, MotionClip.Frame>();
        for (var authored : authoredFrames) exactByTick.put(authored.tick(), authored);
        for (float tick : keys) {
            var authored = exactByTick.get(tick);
            frames.put(tick, authored == null ? MotionClipSampler.sample(retimed, tick)
                : new MotionClip.Frame(tick, authored.bones(), MotionClipSampler.sample(retimed,tick).soma()));
        }
        return new MotionClip(clip.bind(), List.copyOf(frames.values()), clip.source(), clip.sourceHash(), null,
            new MotionClip.EditRange(taskId, film, actor, start, end, sourceHash, "native-bbs", 1), List.copyOf(keys));
    }

    static void commit(mchorse.bbs_mod.settings.values.base.BaseValue owner,
                       mchorse.bbs_mod.film.replays.FormProperties destination,
                       mchorse.bbs_mod.settings.values.core.ValueString metadata,
                       mchorse.bbs_mod.film.replays.FormProperties prepared, KimodoTimelineModel applied) {
        var serialized = new mchorse.bbs_mod.data.types.StringType(applied.toJson().toString());
        // Notify the common owner once. Nested setters would split motion and strip status undo.
        mchorse.bbs_mod.settings.values.base.BaseValue.edit(owner,
            mchorse.bbs_mod.settings.values.IValueListener.FLAG_UNMERGEABLE, ignored -> {
                prepared.tracks.forEach(destination::put);
                metadata.fromData(serialized);
            });
    }
}

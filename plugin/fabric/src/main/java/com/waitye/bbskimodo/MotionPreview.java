package com.waitye.bbskimodo;

import mchorse.bbs_mod.film.replays.FormProperties;
import mchorse.bbs_mod.forms.forms.Form;
import mchorse.bbs_mod.film.replays.tracks.TrackBehaviours;

/** Detached timelines: preview never holds a replay or a film controller. */
public final class MotionPreview {
    private final FormProperties before = new FormProperties("kimodo_before");
    private final FormProperties result = new FormProperties("kimodo_preview");
    private final FormProperties context = new FormProperties("kimodo_context");
    private MotionClip rawClip;
    private java.util.function.Supplier<FormProperties> prepareResult;
    private boolean resultPrepared;
    private boolean direct;
    private final float start;
    private final float begin;
    private final float end;
    private float tick;
    private boolean playing;

    public MotionPreview(FormProperties source, MotionClip clip, int start) {
        this(source, clip, start, BakeSettings.ORIGINAL, null);
    }
    public MotionPreview(FormProperties source, MotionClip clip, int start, BakeSettings settings,
                         mchorse.bbs_mod.forms.forms.ModelForm form) {
        this(source, clip, start, settings, ImportSettings.EMPTY, form);
    }
    public MotionPreview(FormProperties source, MotionClip clip, int start, BakeSettings settings,
                         ImportSettings imports, mchorse.bbs_mod.forms.forms.ModelForm form) {
        this.start = start;
        this.begin = clip.editRange()!=null ? -Math.min(5,start) : imports.replace() ? imports.left(start) - start : 0;
        this.end = clip.editRange()!=null ? clip.editRange().end()-start+5 : imports.replace() ? imports.right(start, clip) - start : clip.frames().get(clip.frames().size() - 1).tick();
        this.tick = begin;
        before.fromData(source.toData().copy());
        context.fromData(before.toData().copy());
        for (String bone : clip.bones()) context.remove(mchorse.bbs_mod.film.replays.tracks.TrackId.bone("", bone));
        rawClip = clip;
        prepareResult = () -> {
            FormProperties prepared = MotionWriter.prepare(before, clip, start, settings, imports, form);
            FormProperties full = new FormProperties("kimodo_result");
            full.fromData(before.toData().copy());
            prepared.tracks.forEach(full::put);
            return full;
        };
    }

    public float tick() { return tick; }
    public MotionPreview(FormProperties source, MotionClip clip, float join, BakeSettings settings,
                         mchorse.bbs_mod.forms.forms.ModelForm form) {
        this.start = join;
        this.begin = -9 * MotionContinuation.STEP;
        this.end = MotionContinuation.STEP + clip.frames().get(clip.frames().size() - 1).tick();
        this.tick = begin;
        before.fromData(source.toData().copy());
        result.fromData(MotionAppend.prepare(source, clip, join, settings, form).toData().copy());
        resultPrepared = true;
    }
    public float begin() { return begin; }
    public float absoluteTick() { return start + tick; }
    public float end() { return end; }
    public boolean playing() { return playing; }
    public boolean supportsDirect() { return rawClip != null; }
    public boolean direct() { return direct; }
    public boolean resultPrepared() { return resultPrepared; }
    public void direct(boolean enabled) { direct = enabled && supportsDirect(); }
    public void toggle() {
        if (!playing && tick >= end) tick = begin;
        playing = !playing;
    }
    public void seek(float tick) {
        if (!Float.isFinite(tick)) throw new IllegalArgumentException("Invalid preview tick");
        this.tick = Math.max(begin, Math.min(end, tick));
        playing = false;
    }
    public void advance(double seconds) {
        if (!Double.isFinite(seconds) || seconds < 0) throw new IllegalArgumentException("Invalid elapsed time");
        if (!playing) return;
        tick = (float) Math.min(end, tick + seconds * 20);
        if (tick >= end) playing = false;
    }
    public void sample(Form detached, boolean original) {
        if(detached instanceof mchorse.bbs_mod.forms.forms.ModelForm model)DetachedPose.clear(model);
        TrackBehaviours.clearOverrides(detached);
        // Bone-only overrides must not accumulate when the context has no root bone channels.
        if (detached instanceof mchorse.bbs_mod.forms.forms.IPosedForm posed) posed.getPose().setRuntimeValue(null);
        if (!original && direct && tick >= 0 && tick <= rawClip.frames().get(rawClip.frames().size() - 1).tick()
            && detached instanceof mchorse.bbs_mod.forms.forms.IPosedForm posed) {
            context.apply(mchorse.bbs_mod.film.replays.tracks.TrackContext.frame(detached, 0, null), start + tick, 1);
            if (posed.getPose().getRuntimeValue() == null)
                posed.getPose().setRuntimeValue(posed.getPose().getOriginalValue().copy());
            var absolute=new mchorse.bbs_mod.utils.pose.Pose();
            for (var entry : MotionClipSampler.sample(rawClip, tick).bones().entrySet()) {
                var transform=MotionWriter.pose(entry.getValue());
                posed.getPose().get().transforms.put(entry.getKey(),transform);
                absolute.transforms.put(entry.getKey(),transform);
            }
            if(detached instanceof mchorse.bbs_mod.forms.forms.ModelForm model)DetachedPose.set(model,absolute);
        } else {
            // Outside the generated interval, direct mode shows the original context.
            FormProperties properties = before;
            if (!original && !direct) {
                if (!resultPrepared) {
                    result.fromData(prepareResult.get().toData().copy());
                    resultPrepared = true;
                    prepareResult = null;
                }
                properties = result;
            }
            properties.apply(mchorse.bbs_mod.film.replays.tracks.TrackContext.frame(detached, 0, null), start + tick, 1);
        }
        detached.bumpPoseVersion();
    }
}

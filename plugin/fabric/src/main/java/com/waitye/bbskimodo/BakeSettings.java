package com.waitye.bbskimodo;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.joml.Quaternionf;

/** Key density belongs to import, independently of the AI model's sampling rate. */
public record BakeSettings(float interval, boolean disableIK, boolean keepEndReset) {
    public static final BakeSettings ORIGINAL = new BakeSettings(0, false);

    /** Preserve the historical recovery key for existing callers. */
    public BakeSettings(float interval, boolean disableIK) {
        this(interval, disableIK, true);
    }

    public BakeSettings {
        if (!Float.isFinite(interval) || interval < 0 || interval > 20 || (interval > 0 && interval < .25F))
            throw new IllegalArgumentException("Bake interval must be 0 or 0.25..20 ticks");
    }

    public List<MotionClip.Frame> frames(MotionClip clip) {
        if (interval == 0) return clip.frames();
        var frames = new ArrayList<MotionClip.Frame>();
        float end = clip.frames().get(clip.frames().size() - 1).tick();
        int index = 0;
        for (int n = 0; n * (double) interval < end; n++) {
            float tick = n * interval;
            while (index + 1 < clip.frames().size() - 1 && clip.frames().get(index + 1).tick() <= tick) index++;
            var a = clip.frames().get(index);
            var b = clip.frames().get(index + 1);
            float alpha = (tick - a.tick()) / (b.tick() - a.tick());
            var values = new LinkedHashMap<String, MotionClip.Value>();
            for (String bone : clip.bones()) {
                var av = a.bones().get(bone);
                var bv = b.bones().get(bone);
                Quaternionf q = new Quaternionf(av.q()[0], av.q()[1], av.q()[2], av.q()[3])
                    .slerp(new Quaternionf(bv.q()[0], bv.q()[1], bv.q()[2], bv.q()[3]), alpha).normalize();
                float[] translation = new float[3];
                for (int axis = 0; axis < 3; axis++) translation[axis] = av.t()[axis] + (bv.t()[axis] - av.t()[axis]) * alpha;
                float[] scale=new float[3];
                for(int axis=0;axis<3;axis++)scale[axis]=av.s()[axis]+(bv.s()[axis]-av.s()[axis])*alpha;
                values.put(bone, new MotionClip.Value(new float[]{q.x, q.y, q.z, q.w}, translation, scale));
            }
            frames.add(new MotionClip.Frame(tick, values));
        }
        // Always preserve the exact last frame, including a fractional endpoint.
        frames.add(clip.frames().get(clip.frames().size() - 1));
        // Authored full-body keys are mandatory, independently of bake density
        // and the BBS style toggle. Use their exact generated sample values.
        var ordered = new java.util.TreeMap<Float,MotionClip.Frame>();
        for(var frame:frames) ordered.put(frame.tick(),frame);
        for(float tick:clip.fullBodyKeyTicks()) {
            var authored=clip.frames().stream().filter(f->Math.abs(f.tick()-tick)<.0001F).findFirst().orElseThrow();
            ordered.put(authored.tick(),authored);
        }
        return List.copyOf(ordered.values());
    }
}

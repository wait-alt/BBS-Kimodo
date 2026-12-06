package com.waitye.bbskimodo;

import java.util.LinkedHashMap;
import org.joml.Quaternionf;

/** Samples generated motion directly; no BBS keyframes or resampled timeline are constructed. */
final class MotionClipSampler {
    private MotionClipSampler() {}

    static MotionClip.Frame sample(MotionClip clip, float tick) {
        if (!Float.isFinite(tick)) throw new IllegalArgumentException("Invalid sample tick");
        var frames = clip.frames();
        if (tick <= frames.get(0).tick()) return frames.get(0);
        if (tick >= frames.get(frames.size() - 1).tick()) return frames.get(frames.size() - 1);
        int low = 0, high = frames.size() - 1;
        while (high - low > 1) {
            int middle = (low + high) >>> 1;
            if (frames.get(middle).tick() <= tick) low = middle;
            else high = middle;
        }
        var a = frames.get(low);
        if (tick == a.tick()) return a;
        var b = frames.get(high);
        float alpha = (tick - a.tick()) / (b.tick() - a.tick());
        var bones = new LinkedHashMap<String, MotionClip.Value>();
        for (String bone : clip.bones()) {
            var av = a.bones().get(bone);
            var bv = b.bones().get(bone);
            var q = new Quaternionf(av.q()[0], av.q()[1], av.q()[2], av.q()[3]);
            q.slerp(new Quaternionf(bv.q()[0], bv.q()[1], bv.q()[2], bv.q()[3]), alpha).normalize();
            var t = new float[3];
            for (int axis = 0; axis < 3; axis++) t[axis] = av.t()[axis] + (bv.t()[axis] - av.t()[axis]) * alpha;
            var scale=new float[3];
            for(int axis=0;axis<3;axis++)scale[axis]=av.s()[axis]+(bv.s()[axis]-av.s()[axis])*alpha;
            bones.put(bone, new MotionClip.Value(new float[]{q.x, q.y, q.z, q.w}, t, scale));
        }
        var soma=new LinkedHashMap<String,MotionClip.Value>();
        for(String joint:a.soma().keySet())if(b.soma().containsKey(joint)) {
            var av=a.soma().get(joint);var bv=b.soma().get(joint);
            var q=new Quaternionf(av.q()[0],av.q()[1],av.q()[2],av.q()[3]).slerp(new Quaternionf(bv.q()[0],bv.q()[1],bv.q()[2],bv.q()[3]),alpha).normalize();
            var t=new float[3];for(int i=0;i<3;i++)t[i]=av.t()[i]+(bv.t()[i]-av.t()[i])*alpha;
            soma.put(joint,new MotionClip.Value(new float[]{q.x,q.y,q.z,q.w},t));
        }
        return new MotionClip.Frame(tick, bones,soma);
    }
}

package com.waitye.bbskimodo;

import mchorse.bbs_mod.film.replays.FormProperties;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.utils.interps.Interpolations;
import mchorse.bbs_mod.utils.keyframes.KeyframeChannel;
import mchorse.bbs_mod.utils.keyframes.factories.KeyframeFactories;
import mchorse.bbs_mod.utils.pose.PoseTransform;
import mchorse.bbs_mod.utils.pose.Transform;

/** Splice only curves whose exterior interpolation can be retained, without touching source. */
final class MotionInterval {
    private MotionInterval() {}

    static void validate(FormProperties source, int left, int right) {
        validate(source,left,right,false);
    }
    static void validate(FormProperties source, int left, int right,boolean scoped) { validate(source,left,right,scoped,MotionClip.BONES); }
    static void validate(FormProperties source,int left,int right,boolean scoped,java.util.Set<String> bones) {
        for (String bone : bones) {
            KeyframeChannel<PoseTransform> channel = source.get(TrackId.bone("", bone));
            if (channel == null) continue;
            if (channel.getFactory() != KeyframeFactories.POSE_TRANSFORM)
                throw new IllegalArgumentException("Invalid bone track type: " + bone);
            if (!channel.getLoops().isEmpty())
                throw new IllegalArgumentException("Replacement cannot preserve bone loops: " + bone);
            for (var key : channel.getKeyframes()) {
                int index=channel.getKeyframes().indexOf(key);
                if (scoped && (key.getTick()>=right || index+1<channel.getKeyframes().size() && channel.get(index+1).getTick()<=left)) continue;
                if ((!key.getInterpolation().has(Interpolations.LINEAR) && !key.getInterpolation().has(Interpolations.CONST))
                    || key.getDuration() != 0 || key.getMotionShift() != 0)
                    throw new IllegalArgumentException("Replacement requires linear/constant keys without duration or motion shift: " + bone);
            }
            if (channel.isEmpty()) continue;
            float last = channel.get(channel.getKeyframes().size() - 1).getTick();
            if (last < left && last != Math.floor(last))
                throw new IllegalArgumentException("Replacement cannot extend a fractional final bone key: " + bone);
            boundary(channel, bone, left);
            boundary(channel, bone, right);
        }
    }

    private static void boundary(KeyframeChannel<PoseTransform> channel, String bone, int tick) {
        var segment = channel.find(tick);
        if (segment == null || segment.isSame() || segment.a.getTick() == tick || segment.b.getTick() == tick
            || segment.a.getInterpolation().has(Interpolations.CONST)) return;
        var a = segment.a.getValue();
        var b = segment.b.getValue();
        if (a.rotationMode == Transform.RotationMode.QUATERNION || b.rotationMode == Transform.RotationMode.QUATERNION) {
            var qa = a.createRotation().normalize();
            var qb = b.createRotation().normalize();
            if (Math.abs(qa.dot(qb)) < .9999999F)
                throw new IllegalArgumentException("Quaternion boundary needs an existing key: " + bone + " @ " + tick);
        }
        // Sampling into serialized keys quantizes colors. Do not change an exterior color ramp.
        if (!a.color.equals(b.color) || !a.overlay.equals(b.overlay))
            throw new IllegalArgumentException("Color boundary needs an existing key: " + bone + " @ " + tick);
    }

    static int removedKeys(FormProperties source, int left, int right) {
        return removedKeys(source,left,right,MotionClip.BONES);
    }
    static int removedKeys(FormProperties source,int left,int right,java.util.Set<String> bones) {
        int count = 0;
        for (String bone : bones) {
            KeyframeChannel<?> channel = source.get(TrackId.bone("", bone));
            if (channel != null) for (var key : channel.getKeyframes())
                if (key.getTick() >= left && key.getTick() <= right) count++;
        }
        return count;
    }

    static void write(FormProperties destination, FormProperties source, MotionClip clip, int start,
                      BakeSettings bake, ImportSettings settings) {
        write(destination, source, clip, start, bake, settings, null);
    }

    static void write(FormProperties destination, FormProperties source, MotionClip clip, int start,
                      BakeSettings bake, ImportSettings settings,
                      mchorse.bbs_mod.forms.forms.ModelForm form) {
        int left = settings.left(start), right = settings.right(start, clip);
        validate(source, left, right,false,clip.bones());
        var frames = bake.frames(clip);
        for (String bone : clip.bones()) {
            TrackId id = TrackId.bone("", bone);
            KeyframeChannel<PoseTransform> original = new KeyframeChannel<>(id.toKey(), KeyframeFactories.POSE_TRANSFORM);
            KeyframeChannel<PoseTransform> sourceChannel = source.get(id);
            if (sourceChannel != null) original.fromData(sourceChannel.toData().copy());
            PoseTransform before = at(original, left);
            PoseTransform after = at(original, right);
            var outgoing = original.find(right);
            var interpolation = outgoing == null ? Interpolations.CONST : outgoing.a.getInterpolation().getInterp();
            KeyframeChannel<PoseTransform> channel = new KeyframeChannel<>(id.toKey(), KeyframeFactories.POSE_TRANSFORM);
            channel.fromData(original.toData().copy());
            for (int i = channel.getKeyframes().size() - 1; i >= 0; i--) {
                float tick = channel.get(i).getTick();
                if (tick >= left && tick <= right) channel.remove(i);
            }
            // BBS clamps before its first key. Keep that original fallback when its first key was removed.
            if (left > 0 && (channel.isEmpty() || channel.get(0).getTick() >= left))
                channel.get(channel.insert(0, at(original, 0))).getInterpolation().setInterp(Interpolations.CONST);
            var entry = channel.get(channel.insert(left, before));
            entry.setStyle(KimodoSettings.style());
            entry.getInterpolation().setInterp(Interpolations.LINEAR);
            for (var frame : frames) {
                boolean authored = clip.fullBodyKeyTicks().stream()
                    .anyMatch(value -> Math.abs(value - frame.tick()) < .0001F);
                PoseTransform value = authored
                    ? MotionWriter.authoredPose(source, form, bone, start + frame.tick(), frame.bones().get(bone))
                    : MotionWriter.pose(frame.bones().get(bone));
                MotionWriter.importedKey(channel, start + frame.tick(), value, false);
            }
            var exit = channel.get(channel.insert(right, after));
            exit.setStyle(KimodoSettings.style());
            exit.getInterpolation().setInterp(interpolation);
            // If the boundary was already a stored key, retain its full metadata (only entry's outgoing curve changes).
            for (var key : original.getKeyframes()) {
                if (key.getTick() == right) exit.copy(key);
                if (left < start && key.getTick() == left) {
                    entry.copy(key);
                    entry.getInterpolation().setInterp(Interpolations.LINEAR);
                }
            }
            destination.put(id, channel);
        }
    }

    private static PoseTransform at(KeyframeChannel<PoseTransform> channel, float tick) {
        return channel.isEmpty() ? new PoseTransform() : channel.interpolate(tick);
    }
}

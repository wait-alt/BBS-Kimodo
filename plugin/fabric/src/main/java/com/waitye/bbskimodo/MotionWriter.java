package com.waitye.bbskimodo;

import mchorse.bbs_mod.film.replays.FormProperties;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.settings.values.base.BaseValue;
import mchorse.bbs_mod.settings.values.IValueListener;
import mchorse.bbs_mod.utils.interps.Interpolations;
import mchorse.bbs_mod.utils.keyframes.KeyframeChannel;
import mchorse.bbs_mod.utils.pose.PoseTransform;
import mchorse.bbs_mod.utils.pose.Transform;

public final class MotionWriter {
    private MotionWriter() {}
    public static void ensureCompatibleTracks(FormProperties properties) {
        ensureCompatibleTracks(properties, false);
    }
    public static void ensureCompatibleTracks(FormProperties properties, boolean disableIK) {
        // Other tracks are retained, including pose, anchor and procedural controls.
        // Only validate IK controls when explicitly asked to edit them.
        if (disableIK) IKInterval.validate(properties);
    }
    public static void ensureEmpty(FormProperties properties) {
        for (String bone : MotionClip.BONES) {
            KeyframeChannel<?> channel = properties.get(TrackId.bone("", bone));
            if (channel != null && (!channel.getKeyframes().isEmpty() || !channel.getLoops().isEmpty()))
                throw new IllegalArgumentException("Existing motion track: " + bone + ". Use a fresh actor copy.");
        }
    }
    public static void commit(FormProperties properties, MotionClip clip, int start) {
        commit(properties, clip, start, BakeSettings.ORIGINAL, null);
    }
    public static void commit(FormProperties properties, MotionClip clip, int start, BakeSettings settings,
                              mchorse.bbs_mod.forms.forms.ModelForm form) {
        commit(properties, clip, start, settings, ImportSettings.EMPTY, form);
    }
    public static void commit(FormProperties properties, MotionClip clip, int start, BakeSettings settings,
                              ImportSettings imports, mchorse.bbs_mod.forms.forms.ModelForm form) {
        FormProperties prepared = prepare(properties, clip, start, settings, imports, form);
        if (clip.editRange()!=null) {
            BaseValue.edit(properties,IValueListener.FLAG_UNMERGEABLE,destination->prepared.tracks.forEach(destination::put));
            return;
        }
        if (!imports.replace()) {
            FormProperties full = SegmentLedger.copy(properties);
            prepared.tracks.forEach(full::put);
            SegmentLedger.record(full, properties, clip, start, "");
            BaseValue.edit(properties, IValueListener.FLAG_UNMERGEABLE, destination -> SegmentLedger.assign(destination, full));
            return;
        }
        BaseValue.edit(properties, IValueListener.FLAG_UNMERGEABLE,
            destination -> {
                prepared.tracks.forEach(destination::put);
            });
    }
    static void ensureWritable(FormProperties source, MotionClip clip, int start, ImportSettings imports) {
        if (start < 0 || start > 1000000) throw new IllegalArgumentException("Invalid start tick");
        if (clip.editRange()!=null) {
            if (start!=clip.editRange().start()) throw new IllegalArgumentException("Bound range start changed");
            for (String bone:clip.bones()) {
                var channel=source.get(TrackId.bone("",bone));
                if (channel!=null && channel.getFactory()!=mchorse.bbs_mod.utils.keyframes.factories.KeyframeFactories.POSE_TRANSFORM)
                    throw new IllegalArgumentException("Invalid bone track type: "+bone);
            }
            return;
        }
        if (imports.replace()) MotionInterval.validate(source, imports.left(start), imports.right(start, clip),false,clip.bones());
        else for (String bone : clip.bones()) {
            var channel = source.get(TrackId.bone("", bone));
            if (channel != null && channel.getFactory() != mchorse.bbs_mod.utils.keyframes.factories.KeyframeFactories.POSE_TRANSFORM)
                throw new IllegalArgumentException("Invalid bone track type: " + bone);
        }
    }
    static FormProperties prepare(FormProperties properties, MotionClip clip, int start, BakeSettings settings,
                                  ImportSettings imports, mchorse.bbs_mod.forms.forms.ModelForm form) {
        if (clip.continuation() != null) throw new IllegalArgumentException("Use continuation append for this result");
        if (start < 0 || start > 1000000) throw new IllegalArgumentException("Invalid start tick");
        ensureCompatibleTracks(properties, settings.disableIK());
        ensureWritable(properties, clip, start, imports);
        // Keyframe insertion emits notifications. Prepare detached channels before one actor edit.
        FormProperties prepared = new FormProperties("kimodo_prepared");
        if (clip.editRange()!=null) {
            if (settings.disableIK()) throw new IllegalArgumentException("Range edit preserves other tracks; bake/disable IK before sending the source");
            MotionRange.write(prepared,properties,clip,start,settings,form);
            fullBodyStyles(prepared,properties,clip,start,imports);
            return prepared;
        }
        if (imports.replace()) MotionInterval.write(prepared, properties, clip, start, settings, imports, form);
        else merge(prepared, properties, clip, start, settings, imports.clearMappedKeys(), form);
        fullBodyStyles(prepared,properties,clip,start,imports);
        if (settings.disableIK()) IKInterval.write(prepared, properties, form,
            imports.replace() ? imports.left(start) : start,
            imports.replace() ? imports.right(start, clip) : IKInterval.recovery(start, clip));
        return prepared;
    }
    /** Retain only presentation at authored full-body times, never old motion values. */
    private static void fullBodyStyles(FormProperties destination, FormProperties source, MotionClip clip,
                                       int start, ImportSettings imports) {
        for (String bone:clip.bones()) {
            KeyframeChannel<PoseTransform> channel=destination.get(TrackId.bone("",bone));
            KeyframeChannel<PoseTransform> original=source.get(TrackId.bone("",bone));
            for (float relative:clip.fullBodyKeyTicks()) {
                float tick=start+relative;
                var key=channel.getKeyframes().stream().filter(k->Math.abs(k.getTick()-tick)<.0001F).findFirst().orElse(null);
                if(key==null) {
                    // Keep authored keys even when a coarse import bake skips their time.
                    var frame=clip.frames().stream().filter(f->Math.abs(f.tick()-relative)<.0001F).findFirst().orElseThrow();
                    var value=(PoseTransform)channel.interpolate(tick).copy();
                    var generated=pose(frame.bones().get(bone));
                    value.rotationMode=generated.rotationMode;value.quat.set(generated.quat);value.translate.set(generated.translate);value.scale.set(generated.scale);value.fix=generated.fix;
                    key=importedKey(channel,tick,value,false);
                }
                /* A retimed 30 FPS result can carry a float representation that differs by a
                 * few ulps from the original BBS tick. Match by the same tolerance used by
                 * bake/full-body preservation so a real authored style is never lost. */
                var old=original==null ? null : original.getKeyframes().stream()
                    .filter(k->Math.abs(k.getTick()-tick)<.0001F).findFirst().orElse(null);
                key.setStyle(!imports.preserveFullBodyStyle() ? KimodoSettings.style() :
                    old==null ? (imports.fillMissingFullBodyKeys() ? KimodoSettings.style() : new mchorse.bbs_mod.utils.keyframes.KeyframeStyle())
                              : old.getStyle().copy());
            }
        }
    }
    static PoseTransform pose(MotionClip.Value value) {
        PoseTransform pose = new PoseTransform();
        pose.rotationMode = Transform.RotationMode.QUATERNION;
        pose.quat.set(value.q()[0], value.q()[1], value.q()[2], value.q()[3]);
        pose.translate.set(value.t()[0], value.t()[1], value.t()[2]);
        pose.scale.set(value.s()[0], value.s()[1], value.s()[2]);
        pose.fix = 1;
        return pose;
    }

    /**
     * Resolve an authored full-body marker from the source BBS curve.  Kimodo's
     * full-body markers are constraints, so the generated sample is only a
     * guide at these times; the value written back to BBS must be the exact
     * source pose (including the source curve's interpolation).
     */
    static PoseTransform authoredPose(FormProperties source,
                                      mchorse.bbs_mod.forms.forms.ModelForm form,
                                      String bone, float absoluteTick,
                                      MotionClip.Value generated) {
        KeyframeChannel<PoseTransform> original = source == null ? null : source.get(TrackId.bone("", bone));
        if (original != null && !original.isEmpty()) return (PoseTransform) original.interpolate(absoluteTick).copy();
        if (form != null) {
            PoseTransform base = form.pose.getOriginalValue().transforms.get(bone);
            if (base != null) return (PoseTransform) base.copy();
        }
        return generated == null ? new PoseTransform() : pose(generated);
    }
    static void write(FormProperties destination, MotionClip clip, int start) {
        write(destination, clip, start, BakeSettings.ORIGINAL);
    }
    static void write(FormProperties destination, MotionClip clip, int start, BakeSettings settings) {
        merge(destination, new FormProperties("empty"), clip, start, settings, false, null);
    }
    static mchorse.bbs_mod.utils.keyframes.Keyframe<PoseTransform> importedKey(
            KeyframeChannel<PoseTransform> channel, float tick, PoseTransform pose, boolean last) {
        // insert() remaps ticks through loops; a bake must write at the actual film tick.
        var key = channel.getKeyframes().stream().filter(k -> k.getTick() == tick).findFirst().orElse(null);
        if (key == null) {
            key = new mchorse.bbs_mod.utils.keyframes.Keyframe<>("", channel.getFactory(), tick, pose);
            channel.add(key);
            channel.sort();
        } else key.setValue(pose);
        key.setDuration(0);
        key.setMotionShift(0);
        key.setStyle(KimodoSettings.style());
        key.getInterpolation().setInterp(last ? Interpolations.CONST : Interpolations.LINEAR);
        return key;
    }
    private static void merge(FormProperties destination, FormProperties source, MotionClip clip, int start,
                              BakeSettings settings, boolean clear,
                              mchorse.bbs_mod.forms.forms.ModelForm form) {
        var frames = settings.frames(clip);
        float end = start + clip.frames().get(clip.frames().size() - 1).tick();
        for (String bone : clip.bones()) {
            TrackId id = TrackId.bone("", bone);
            KeyframeChannel<PoseTransform> channel = destination.getOrCreate(id);
            KeyframeChannel<PoseTransform> original = source.get(id);
            if (original != null) channel.fromData(original.toData().copy());
            boolean fresh = channel.isEmpty() && channel.getLoops().isEmpty();
            if (clear) for (int i = channel.getKeyframes().size() - 1; i >= 0; i--) {
                float tick = channel.get(i).getTick();
                if (tick >= start && tick <= end) channel.remove(i);
            }
            // Existing exterior keys and their metadata remain untouched.
            if (fresh && start > 0) importedKey(channel, start - 1, new PoseTransform(), true);
            for (int i = 0; i < frames.size(); i++) {
                var frame = frames.get(i);
                boolean authored = clip.fullBodyKeyTicks().stream()
                    .anyMatch(value -> Math.abs(value - frame.tick()) < .0001F);
                PoseTransform value = authored && !clip.source().endsWith("-native-sequence-v2")
                    ? authoredPose(source, form, bone, start + frame.tick(), frame.bones().get(bone))
                    : pose(frame.bones().get(bone));
                importedKey(channel, start + frame.tick(), value, i == frames.size() - 1);
            }
            // Never replace an existing exterior reset or later animation with a guard.
            if (settings.keepEndReset() && !clip.fullBodyKeyTicks().isEmpty()
                && channel.getKeyframes().stream().noneMatch(k -> k.getTick() > end))
                importedKey(channel, end + 1, new PoseTransform(), true);
        }
    }
}

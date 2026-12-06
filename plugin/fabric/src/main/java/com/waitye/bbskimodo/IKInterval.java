package com.waitye.bbskimodo;

import java.util.LinkedHashSet;
import mchorse.bbs_mod.cubic.ik.IKControls;
import mchorse.bbs_mod.film.replays.FormProperties;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.forms.forms.utils.FormBone;
import mchorse.bbs_mod.utils.interps.Interpolations;
import mchorse.bbs_mod.utils.keyframes.KeyframeChannel;
import mchorse.bbs_mod.utils.keyframes.factories.KeyframeFactories;

/** Preserve the original step timeline outside [start, recovery), including its static fallback. */
final class IKInterval {
    private IKInterval() {}

    static float recovery(int start, MotionClip clip) {
        // BBS boolean step keys switch reliably at integer ticks (including fractional source ends).
        return start + (float) Math.ceil(clip.frames().get(clip.frames().size() - 1).tick()) + 1;
    }

    static void validate(FormProperties properties) {
        KeyframeChannel<?> channel = properties.get(TrackId.ikControls(""));
        if (channel == null) return;
        if (channel.getFactory() != KeyframeFactories.IK)
            throw new IllegalArgumentException("Invalid IK control track type");
        if (!channel.getLoops().isEmpty()) throw new IllegalArgumentException("IK control loops are not supported yet");
        for (var key : channel.getKeyframes()) {
            if (!key.getInterpolation().has(Interpolations.CONST))
                throw new IllegalArgumentException("IK controls require constant interpolation for interval restore");
        }
    }

    static void write(FormProperties destination, FormProperties source, ModelForm form, float start, float recovery) {
        if (form == null) throw new IllegalArgumentException("ModelForm required for IK interval");
        validate(source);
        var tips = new LinkedHashSet<String>();
        for (var value : form.bones.getAll()) {
            if (value instanceof FormBone bone && bone.hasChain()) tips.add(bone.getId());
        }
        if (tips.isEmpty()) return;
        KeyframeChannel<IKControls> sourceChannel = source.get(TrackId.ikControls(""));
        KeyframeChannel<IKControls> original = null;
        if (sourceChannel != null) {
            // BBS interpolation can populate default entries on neighboring values.
            // Sample a detached copy so preview/validation cannot edit source keys.
            original = new KeyframeChannel<>(TrackId.ikControls("").toKey(), KeyframeFactories.IK);
            original.fromData(sourceChannel.toData().copy());
        }
        // Extending a fractional final step key changes BBS's exact-boundary clamping.
        // Refuse that case rather than alter a frame preceding this import.
        if (original != null && !original.isEmpty()) {
            float last = original.get(original.getKeyframes().size() - 1).getTick();
            if (last < start && last != Math.floor(last))
                throw new IllegalArgumentException("Fractional final IK key before import cannot be preserved");
        }
        KeyframeChannel<IKControls> channel = new KeyframeChannel<>(TrackId.ikControls("").toKey(), KeyframeFactories.IK);
        if (original != null) channel.fromData(original.toData().copy());
        IKControls atStart = at(original, start, form, tips);
        IKControls after = at(original, recovery, form, tips);
        // Before the first key BBS clamps to that key. A guard must retain the old first value.
        if (start > 0 && (channel.isEmpty() || channel.get(0).getTick() >= start))
            channel.insertInheriting(0, at(original, 0, form, tips)).getInterpolation().setInterp(Interpolations.CONST);
        for (var key : channel.getKeyframes()) {
            if (key.getTick() >= start && key.getTick() < recovery) {
                var disabled = key.getValue().copy();
                tips.forEach(tip -> disabled.get(tip).enabled = false);
                key.setValue(disabled);
            }
        }
        tips.forEach(tip -> atStart.get(tip).enabled = false);
        channel.insertInheriting(start, atStart).getInterpolation().setInterp(Interpolations.CONST);
        channel.insertInheriting(recovery, after).getInterpolation().setInterp(Interpolations.CONST);
        destination.put(TrackId.ikControls(""), channel);
    }

    private static IKControls at(KeyframeChannel<IKControls> channel, float tick, ModelForm form,
                                 java.util.Set<String> tips) {
        IKControls controls = channel == null || channel.isEmpty() ? new IKControls() : channel.interpolate(tick).copy();
        for (String tip : tips) {
            if (!controls.controls.containsKey(tip)) controls.controls.put(tip, form.bones.getOrCreate(tip).ik.getOriginalValue().copy());
        }
        return controls;
    }
}

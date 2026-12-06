package com.waitye.bbskimodo;

import mchorse.bbs_mod.film.replays.FormProperties;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.utils.interps.Interpolations;
import mchorse.bbs_mod.utils.keyframes.KeyframeChannel;
import mchorse.bbs_mod.utils.keyframes.factories.KeyframeFactories;
import mchorse.bbs_mod.utils.pose.PoseTransform;
import mchorse.bbs_mod.settings.values.base.BaseValue;
import mchorse.bbs_mod.settings.values.IValueListener;

/** Append only new frames. Unknown future keys are never inferred to be resets. */
final class MotionAppend {
    static FormProperties prepare(FormProperties source, MotionClip clip, float join, BakeSettings settings, ModelForm form) {
        if (clip.continuation() == null || Math.abs(clip.continuation().join() - join) > .0001F)
            throw new IllegalArgumentException("Continuation result does not match frozen actor");
        boolean recordedJoin = false;
        for (var record : SegmentLedger.records(source)) {
            if (Math.abs(record.asMap().getFloat("end") - join) <= .0001F) {
                recordedJoin = true;
                break;
            }
        }
        boolean hasMotion = false;
        for (String bone : clip.bones()) {
            var channel = source.get(TrackId.bone("", bone));
            if (channel != null && (!channel.getKeyframes().isEmpty() || !channel.getLoops().isEmpty())) {
                hasMotion = true;
                break;
            }
        }
        // An empty target can be initialized by a continuation. Existing motion,
        // however, must carry a segment ledger entry so a stale/legacy film cannot
        // be mistaken for the frozen strip that produced the result.
        if (hasMotion && !recordedJoin)
            throw new IllegalArgumentException("Continuation requires a recorded Kimodo segment at the join");
        MotionWriter.ensureCompatibleTracks(source, settings.disableIK());
        FormProperties prepared = SegmentLedger.copy(source);
        // Keep an owned recovery value, so extending the disabled interval restores the same static controls.
        mchorse.bbs_mod.cubic.ik.IKControls restore = null;
        KeyframeChannel<mchorse.bbs_mod.cubic.ik.IKControls> controls = null;
        if (settings.disableIK()) {
            controls = prepared.get(TrackId.ikControls(""));
            if (controls != null) {
                IKInterval.validate(prepared);
                for (int i = controls.getKeyframes().size() - 1; i >= 0; i--) {
                    var key = controls.get(i);
                    if (key.getTick() <= join + .0001F) continue;
                    if (!SegmentLedger.owns(source, join, TrackId.ikControls(""), key.toData())) throw new IllegalArgumentException("Future continuation keys must be removed: IK controls");
                    restore = key.getValue().copy(); controls.remove(i);
                }
            }
        }
        for (String bone : clip.bones()) {
            TrackId id = TrackId.bone("", bone);
            KeyframeChannel<PoseTransform> channel = prepared.getOrCreate(id);
            if (channel.getFactory() != KeyframeFactories.POSE_TRANSFORM || !channel.getLoops().isEmpty()) throw new IllegalArgumentException("Continuation requires ordinary bone tracks without loops: " + bone);
            for (int i = channel.getKeyframes().size() - 1; i >= 0; i--) {
                var key = channel.get(i);
                if (key.getTick() <= join + .0001F) continue;
                if (!SegmentLedger.owns(source, join, id, key.toData())) throw new IllegalArgumentException("Future continuation keys must be removed: " + bone);
                channel.remove(i);
            }
            // A new post-neighbor changes cubic/automatic tangents in the previous segment.
            int size = channel.getKeyframes().size();
            if (size == 0) channel.insertInheriting(0, new PoseTransform()).getInterpolation().setInterp(Interpolations.CONST);
            for (int i = Math.max(0, size - 2); i < size; i++) {
                var interpolation = channel.get(i).getInterpolation();
                if (!interpolation.has(Interpolations.LINEAR) && !interpolation.has(Interpolations.CONST))
                    throw new IllegalArgumentException("Continuation tail requires linear or constant interpolation: " + bone);
            }
            if (size > 0 && channel.get(size - 1).getTick() < join - .0001F && !channel.get(size - 1).getInterpolation().has(Interpolations.CONST))
                throw new IllegalArgumentException("Place continuation join at the last motion key: " + bone);
            for (var frame : settings.frames(clip))
                MotionWriter.importedKey(channel, join + MotionContinuation.STEP + frame.tick(), MotionWriter.pose(frame.bones().get(bone)), false);
            channel.get(channel.getKeyframes().size() - 1).getInterpolation().setInterp(Interpolations.CONST);
            float end = join + MotionContinuation.STEP + clip.frames().get(clip.frames().size() - 1).tick();
            if (settings.keepEndReset() && !clip.fullBodyKeyTicks().isEmpty())
                MotionWriter.importedKey(channel, end + 1, new PoseTransform(), true);
        }
        float end = join + MotionContinuation.STEP + clip.frames().get(clip.frames().size() - 1).tick();
        float recovery = (float)Math.ceil(end) + 1;
        if (restore != null) controls.insertInheriting(recovery, restore).getInterpolation().setInterp(Interpolations.CONST);
        if (settings.disableIK() && restore == null) IKInterval.write(prepared, prepared, form, join + MotionContinuation.STEP, recovery);
        return prepared;
    }
    static void commit(FormProperties source, MotionClip clip, float join, BakeSettings settings, ModelForm form) {
        FormProperties prepared = prepare(source, clip, join, settings, form);
        SegmentLedger.record(prepared, source, clip, join + MotionContinuation.STEP, clip.continuation().snapshotHash());
        BaseValue.edit(source, IValueListener.FLAG_UNMERGEABLE, destination -> SegmentLedger.assign(destination, prepared));
    }
}

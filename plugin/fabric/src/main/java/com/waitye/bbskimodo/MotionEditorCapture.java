package com.waitye.bbskimodo;

import com.google.gson.JsonObject;
import com.google.gson.JsonArray;
import mchorse.bbs_mod.utils.keyframes.Keyframe;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.data.types.MapType;
import mchorse.bbs_mod.data.storage.DataStorage;
import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Main-thread, detached sampling of BBS edits. World actor placement is excluded. */
final class MotionEditorCapture {
    static JsonObject capture(Replay actor, float start, double duration) {
        if (!Float.isFinite(start) || start < 0 || start > 1000000 || !Double.isFinite(duration)
            || duration < .5 || duration > 10) throw new IllegalArgumentException("Editor range must be 0.5..10 seconds after tick zero");
        // A film range includes both endpoints: one second is indices 0..30.
        // Quantize duration to the native frame grid, never discard the last pose.
        int count = (int)Math.floor(duration * 30 + .5) + 1;
        if (start + (count - 1) * MotionContinuation.STEP > 1000000)
            throw new IllegalArgumentException("Editor range exceeds film bounds");
        // Freeze the whole actor, but evaluate only root-form mapped bone tracks.
        MotionContinuation frozen = MotionContinuation.captureSnapshot(actor, Math.max(start, 9 * MotionContinuation.STEP), false, true);
        MapType snapshot = new MapType();
        snapshot.putString("target_profile",frozen.profileHash); snapshot.put("form", frozen.formData); snapshot.put("properties", frozen.propertiesData);
        snapshot.put("placement", frozen.placementData); snapshot.putFloat("start", start); snapshot.putInt("frames", count);
        String hash;
        try {
            var bytes = new ByteArrayOutputStream(); DataStorage.writeToStream(bytes, snapshot);
            hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        } catch (Exception e) { throw new IllegalArgumentException("Cannot freeze editor snapshot", e); }
        JsonObject data = new JsonObject();
        data.addProperty("schema", "bbs-kimodo-editor-import/1"); data.addProperty("rig", "star-3.6-welded-thick");
        data.addProperty("snapshot_sha256", hash); data.addProperty("start_tick", start); data.addProperty("fps", 30);
        data.add("frames", MotionContinuation.sampleRange((ModelForm)actor.form.get(), actor.properties, start, count, true));
        var indices = new java.util.TreeSet<Integer>();
        double end = start + (count - 1) * (20D / 30D);
        for (var entry : actor.properties.tracks.entrySet()) {
            if (!MotionContinuation.isMappedTrack(entry.getKey(),(ModelForm)actor.form.get())) continue;
            for (Object value : entry.getValue().getKeyframes()) {
                float tick = ((Keyframe<?>)value).getTick();
                if (!Float.isFinite(tick)) throw new IllegalArgumentException("Invalid mapped keyframe time");
                if (tick < start - .0001 || tick > end + .0001) continue;
                indices.add(Math.min(count - 1, Math.max(0, (int)Math.floor((tick - start) * 1.5D + .5))));
            }
        }
        JsonArray keys = new JsonArray(); for (int index : indices) keys.add(index);
        data.add("keyframe_indices", keys);
        frozen.verify(actor, null);
        return data;
    }
}

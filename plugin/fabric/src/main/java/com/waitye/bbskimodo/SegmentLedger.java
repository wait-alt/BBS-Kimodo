package com.waitye.bbskimodo;

import mchorse.bbs_mod.data.types.*;
import mchorse.bbs_mod.film.replays.FormProperties;
import mchorse.bbs_mod.film.replays.tracks.TrackId;

/** BBS preserves unknown track kinds verbatim, including in undo and film storage.
 * These records are metadata, not animated properties. Never infer ownership from a neutral pose. */
final class SegmentLedger {
    static FormProperties copy(FormProperties source) {
        FormProperties result = new FormProperties("kimodo_copy");
        result.fromData(source.toData().copy());
        for (TrackId id : new java.util.ArrayList<>(result.tracks.keySet())) result.remove(id);
        source.tracks.forEach((id, channel) -> {
            var cloned = new mchorse.bbs_mod.utils.keyframes.KeyframeChannel(channel.getId(), channel.getFactory());
            cloned.fromData(channel.toData().copy());
            result.put(id, cloned);
        });
        return result;
    }
    static void assign(FormProperties destination, FormProperties prepared) {
        destination.fromData(prepared.toData().copy());
        // BBS resolves legacy property aliases on load. Preserve exact in-memory
        // track addresses during an edit, including empty registered channels.
        for (TrackId id : new java.util.ArrayList<>(destination.tracks.keySet())) destination.remove(id);
        prepared.tracks.forEach(destination::put);
    }
    static final String KIND = "bbs_kimodo_segment_v1";
    static ListType records(FormProperties properties) {
        ListType records = new ListType();
        for (BaseType value : properties.toData().asMap().getList("tracks"))
            if (value.isMap() && KIND.equals(value.asMap().getString("kind"))) records.add(value.copy());
        return records;
    }
    static float suggestedJoin(FormProperties properties, float cursor) {
        float best = -1;
        for (BaseType value : records(properties)) {
            float end = value.asMap().getFloat("end");
            if (Math.abs(cursor - end) <= 1.5F && end > best) best = end;
        }
        return best < 0 ? cursor : best;
    }
    static boolean owns(FormProperties properties, float join, TrackId track, BaseType key) {
        for (BaseType value : records(properties)) {
            MapType record = value.asMap();
            if (Math.abs(record.getFloat("end") - join) > .0001F) continue;
            for (BaseType guard : record.getList("guards")) {
                MapType entry = guard.asMap();
                if (entry.getString("track").equals(track.toKey()) && entry.get("key").equals(key)) return true;
            }
        }
        return false;
    }
    static void record(FormProperties destination, FormProperties original, MotionClip clip, float start, String snapshot) {
        float end = start + clip.frames().get(clip.frames().size() - 1).tick();
        MapType marker = new MapType();
        marker.putString("kind", KIND);
        marker.putFloat("start", start); marker.putFloat("end", end);
        marker.putString("source", clip.source()); marker.putString("npz_sha256", clip.sourceHash());
        marker.putString("snapshot_sha256", snapshot);
        marker.putInt("frames", clip.frames().size());
        ListType guards = new ListType();
        for (var entry : destination.tracks.entrySet()) {
            var id = entry.getKey();
            if (!(clip.bones().contains(id.subject()) && id.formPath().isEmpty() && id.kind() == mchorse.bbs_mod.film.replays.tracks.TrackKind.BONE)
                && !id.equals(TrackId.ikControls(""))) continue;
            for (Object item : entry.getValue().getKeyframes()) {
                var key = (mchorse.bbs_mod.utils.keyframes.Keyframe<?>) item;
                if (key.getTick() > end && key.getTick() <= Math.ceil(end) + 1.01F) {
                    mchorse.bbs_mod.utils.keyframes.KeyframeChannel<?> old = original.get(id);
                    if (old != null && old.getKeyframes().stream().anyMatch(k -> k.toData().equals(key.toData()))) continue;
                    MapType guard = new MapType(); guard.putString("track", id.toKey()); guard.put("key", key.toData().copy()); guards.add(guard);
                }
            }
        }
        marker.put("guards", guards);
        MapType data = destination.toData().asMap();
        data.getList("tracks").add(marker);
        var known = new java.util.LinkedHashMap<>(destination.tracks);
        destination.fromData(data);
        for (TrackId id : new java.util.ArrayList<>(destination.tracks.keySet())) destination.remove(id);
        known.forEach(destination::put);
    }
}

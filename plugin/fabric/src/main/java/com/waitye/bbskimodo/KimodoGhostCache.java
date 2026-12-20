package com.waitye.bbskimodo;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.TreeSet;
import java.util.WeakHashMap;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.film.replays.Replays;
import org.joml.Vector3f;

/** Render-thread cache. Only world-space joints survive a sample, never actors or renderers. */
final class KimodoGhostCache {
    // BBS has no individual callback removal. Share one counter per film across tool lifetimes.
    private static final Map<Replays, Changes> CHANGES = new WeakHashMap<>();

    private static final class Changes {
        long revision;

        Changes(Replays replays) {
            replays.postCallback((value, flag) -> revision++);
        }
    }

    private final NavigableSet<Float> ticks = new TreeSet<>();
    // Keep two full windows (up to ten on each side) for scrubbing back and forth.
    private final Map<Float, Map<String, Vector3f>> poses = new LinkedHashMap<>(48, .75F, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Float, Map<String, Vector3f>> eldest) {
            return size() > 40;
        }
    };
    private List<KimodoGhostLayout.Sample> samples = List.of();
    private Replay actor;
    private Changes changes;
    private long revision;
    private long previewRevision;
    private Object undo;
    private float cursor;
    private int before, after;

    void clear() {
        actor = null;
        changes = null;
        undo = null;
        ticks.clear();
        poses.clear();
        samples = List.of();
    }

    List<KimodoGhostLayout.Sample> update(Replays replays, Replay replay, Object currentUndo,
                                          float playhead, int beforeCount, int afterCount) {
        Changes source = CHANGES.computeIfAbsent(replays, Changes::new);
        // Undo/redo can restore a snapshot via fromData without posting any change events.
        boolean changed = actor != replay || changes != source || revision != source.revision
            || undo != currentUndo || previewRevision != KimodoMainPreview.revision();
        if (changed) {
            clear();
            for (float tick : KimodoSkeletonTool.ghostTicks(replay)) {
                if (Float.isFinite(tick)) ticks.add(tick);
            }
            actor = replay;
            changes = source;
            revision = source.revision;
            previewRevision = KimodoMainPreview.revision();
            undo = currentUndo;
        }
        if (changed || cursor != playhead || before != beforeCount || after != afterCount) {
            samples = KimodoGhostLayout.nearby(ticks, playhead, beforeCount, afterCount);
            cursor = playhead;
            before = beforeCount;
            after = afterCount;
        }
        // Always start with the closest missing pose. A moving playhead may reorder the window.
        for (var sample : samples) {
            if (poses.containsKey(sample.tick())) continue;
            poses.put(sample.tick(), KimodoSkeletonTool.ghostPoints(replays, replay.getId(), sample.tick()));
            break;
        }
        return samples;
    }

    Map<String, Vector3f> points(float tick) {
        return poses.get(tick);
    }
}

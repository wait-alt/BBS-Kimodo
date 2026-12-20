package com.waitye.bbskimodo;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.NavigableSet;
import java.util.TreeSet;

/** Selects the nearest authored poses around the playhead and their onion-skin order. */
final class KimodoGhostLayout {
    enum Side { BEFORE, AFTER }

    record Sample(float tick, Side side, int depth) {}

    private KimodoGhostLayout() {}

    static List<Sample> nearby(List<Float> keyTicks, float cursor, int beforeCount, int afterCount) {
        if (!Float.isFinite(cursor)) return List.of();

        TreeSet<Float> sortedTicks = new TreeSet<>();
        for (Float tick : keyTicks) {
            if (tick != null && Float.isFinite(tick)) sortedTicks.add(tick);
        }

        return nearby(sortedTicks, cursor, beforeCount, afterCount);
    }

    static List<Sample> nearby(NavigableSet<Float> sortedTicks, float cursor, int beforeCount, int afterCount) {
        if (!Float.isFinite(cursor)) return List.of();
        List<Sample> samples = new ArrayList<>();
        int beforeDepth = 0;
        int afterDepth = 0;
        float epsilon = 0.001F;
        for (float tick : sortedTicks.headSet(cursor - epsilon, false).descendingSet()) {
            if (beforeDepth >= Math.max(0, beforeCount)) break;
            samples.add(new Sample(tick, Side.BEFORE, beforeDepth++));
        }
        for (float tick : sortedTicks.tailSet(cursor + epsilon, false)) {
            if (afterDepth >= Math.max(0, afterCount)) break;
            samples.add(new Sample(tick, Side.AFTER, afterDepth++));
        }

        samples.sort(Comparator
            .comparingDouble((Sample sample) -> Math.abs(sample.tick() - cursor))
            .thenComparing(sample -> sample.side() == Side.BEFORE ? 0 : 1));
        return List.copyOf(samples);
    }

    /** BBS onion skin squares the alpha for each additional frame away from the playhead. */
    static float opacity(int color, int depth) {
        float alpha = ((color >>> 24) & 0xff) / 255F;
        for (int index = 0; index < depth; index++) alpha *= alpha;
        return alpha;
    }
}

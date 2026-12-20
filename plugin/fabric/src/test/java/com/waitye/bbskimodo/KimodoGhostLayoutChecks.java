package com.waitye.bbskimodo;

import java.util.Arrays;
import java.util.List;

/** Pure layout checks for the playhead-relative skeleton onion skin. */
final class KimodoGhostLayoutChecks {
    private static int checks;

    private static void check(boolean condition) {
        checks++;
        if (!condition) throw new AssertionError("Kimodo ghost layout check " + checks + " failed");
    }

    static void run() {
        var samples = KimodoGhostLayout.nearby(Arrays.asList(
            Float.NaN, Float.POSITIVE_INFINITY, 5F, 8F, 10F, 10.0005F, 12F, 15F, 8F), 10F, 2, 2);
        check(samples.equals(List.of(
            new KimodoGhostLayout.Sample(8F, KimodoGhostLayout.Side.BEFORE, 0),
            new KimodoGhostLayout.Sample(12F, KimodoGhostLayout.Side.AFTER, 0),
            new KimodoGhostLayout.Sample(5F, KimodoGhostLayout.Side.BEFORE, 1),
            new KimodoGhostLayout.Sample(15F, KimodoGhostLayout.Side.AFTER, 1))));
        check(KimodoGhostLayout.nearby(List.of(8F, 10F, 12F), 10F, 0, 0).isEmpty());
        check(KimodoGhostLayout.nearby(List.of(8F, 10F, 12F), 10F, 1, 0).equals(List.of(
            new KimodoGhostLayout.Sample(8F, KimodoGhostLayout.Side.BEFORE, 0))));
        check(KimodoGhostLayout.nearby(List.of(8F, 10F, 12F), Float.NaN, 2, 2).isEmpty());
        check(KimodoGhostLayout.nearby(List.of(), 0F, 2, 2).isEmpty());

        int color = 0x804080c0;
        float initial = 128F / 255F;
        check(Math.abs(KimodoGhostLayout.opacity(color, 0) - initial) < .00001F);
        check(Math.abs(KimodoGhostLayout.opacity(color, 1) - initial * initial) < .00001F);
        check(Math.abs(KimodoGhostLayout.opacity(color, 2) - initial * initial * initial * initial) < .00001F);
        check(KimodoGhostLayout.opacity(0x004080c0, 0) == 0F);
        System.out.println("Kimodo ghost layout checks: " + checks);
    }
}

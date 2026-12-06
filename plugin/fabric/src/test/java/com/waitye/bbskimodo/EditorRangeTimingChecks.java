package com.waitye.bbskimodo;

final class EditorRangeTimingChecks {
    static void run() {
        if (Math.abs(EditorRangeTiming.seconds(40) - 2) > 1e-9) throw new AssertionError("40 ticks must be 2 seconds");
        if (Math.abs(EditorRangeTiming.durationToCursor(100, 140) - 40) > 1e-9) throw new AssertionError("cursor duration is tick difference");
        for (double ticks : new double[] {0, 9, 201}) {
            try { EditorRangeTiming.seconds(ticks); throw new AssertionError("invalid tick duration accepted"); }
            catch (IllegalArgumentException expected) { }
        }
    }
}

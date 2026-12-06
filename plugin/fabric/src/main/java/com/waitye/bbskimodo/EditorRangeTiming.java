package com.waitye.bbskimodo;

/** BBS stores ticks; the native inference request still uses seconds.
 * User-facing durations are quantized to BBS ticks (20/s), never to the
 * model's 30 FPS sample grid. The model is retimed to the exact tick endpoint. */
final class EditorRangeTiming {
    static final double TICKS_PER_SECOND = 20D;
    static final double MODEL_FPS = 30D;
    static final int MIN_GENERATION_TICKS = 1;
    static final int MAX_GENERATION_TICKS = 3600 * (int) TICKS_PER_SECOND;
    static final int MAX_MODEL_FRAMES = (int) (MAX_GENERATION_TICKS * MODEL_FPS / TICKS_PER_SECOND);

    static boolean isGenerationDuration(double duration) {
        if (!Double.isFinite(duration) || duration < MIN_GENERATION_TICKS / TICKS_PER_SECOND
            || duration > MAX_GENERATION_TICKS / TICKS_PER_SECOND) return false;
        double ticks = duration * TICKS_PER_SECOND;
        return Math.abs(ticks - Math.rint(ticks)) <= 1e-7;
    }

    static int modelFrames(double duration) {
        if (!isGenerationDuration(duration)) throw new IllegalArgumentException("Duration must use whole BBS ticks (1 tick = 0.05 s; range 0.05..3600 s)");
        int frames = Math.max(2, (int)Math.rint(duration * MODEL_FPS));
        if (frames > MAX_MODEL_FRAMES) throw new IllegalArgumentException("Motion duration exceeds the 3600 second limit");
        return frames;
    }

    static double seconds(double ticks) {
        if (!Double.isFinite(ticks) || ticks < 10 || ticks > 200)
            throw new IllegalArgumentException("Return duration must be 10..200 ticks");
        return ticks / 20D;
    }
    static double durationToCursor(double start, double cursor) {
        double ticks = cursor - start;
        seconds(ticks);
        return ticks;
    }
}

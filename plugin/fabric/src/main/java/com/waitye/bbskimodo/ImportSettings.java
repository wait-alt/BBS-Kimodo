package com.waitye.bbskimodo;

/** Replacement is opt-in; transitions occupy time before and after the AI clip. */
public record ImportSettings(boolean replace, int transition, boolean clearMappedKeys,
                             boolean preserveFullBodyStyle, boolean fillMissingFullBodyKeys) {
    public static final ImportSettings EMPTY = new ImportSettings(false, 1, false, true, false);

    public ImportSettings(boolean replace, int transition, boolean clearMappedKeys, boolean preserveFullBodyStyle) {
        this(replace, transition, clearMappedKeys, preserveFullBodyStyle, false);
    }
    public ImportSettings(boolean replace, int transition, boolean clearMappedKeys) { this(replace, transition, clearMappedKeys, true, false); }
    public ImportSettings(boolean replace, int transition) { this(replace, transition, false, true, false); }

    public ImportSettings {
        if (transition < 0 || transition > 100)
            throw new IllegalArgumentException("Transition must be 0..100 ticks");
    }
    public int left(int start) { return Math.max(0, start - transition); }
    public int right(int start, MotionClip clip) {
        return start + (int) Math.ceil(clip.frames().get(clip.frames().size() - 1).tick()) + transition;
    }
}

package com.waitye.bbskimodo;

/** Display-only time units for the native Kimodo timeline. Stored positions remain BBS ticks. */
public enum KimodoTimeUnit {
    TICK,
    SECOND,
    FRAME_30;

    public double fromTicks(double ticks) {
        return switch (this) {
            case TICK -> ticks;
            case SECOND -> ticks / 20D;
            case FRAME_30 -> ticks * 30D / 20D;
        };
    }

    public double toTicks(double value) {
        return switch (this) {
            case TICK -> value;
            case SECOND -> value * 20D;
            case FRAME_30 -> value * 20D / 30D;
        };
    }

    public String format(double ticks) {
        return switch (this) {
            case TICK -> Long.toString(Math.round(ticks));
            case SECOND -> String.format(java.util.Locale.ROOT, "%.2f s", fromTicks(ticks));
            case FRAME_30 -> String.format(java.util.Locale.ROOT, "%.2f f", fromTicks(ticks));
        };
    }
}

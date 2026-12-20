package com.waitye.bbskimodo;

/** Each replay sheet owns its mapping marker, even when multiple editors are open. */
public interface KimodoTrackHighlight {
    void kimodo$setMapped(boolean mapped);
    boolean kimodo$isMapped();
}

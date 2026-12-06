package com.waitye.bbskimodo;

import mchorse.bbs_mod.settings.values.core.ValueString;

/** Mixin contract exposing the role-local Kimodo metadata persisted on a BBS replay. */
public interface KimodoReplayAccess {
    ValueString kimodo$timelineData();
    mchorse.bbs_mod.utils.keyframes.KeyframeChannel<mchorse.bbs_mod.utils.pose.PoseTransform> kimodo$root();

    default KimodoTimelineModel kimodo$timeline() {
        return KimodoTimelineModel.fromJson(kimodo$timelineData().get());
    }

    default void kimodo$timeline(KimodoTimelineModel model) {
        kimodo$timelineData().set(model == null ? "" : model.toJson().toString());
    }
}

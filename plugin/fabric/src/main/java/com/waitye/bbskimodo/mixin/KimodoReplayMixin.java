package com.waitye.bbskimodo.mixin;

import com.waitye.bbskimodo.KimodoReplayAccess;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.settings.values.core.ValueString;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Adds one namespaced, role-local JSON field to replay persistence without creating a bone track. */
@Mixin(value = Replay.class, remap = false)
public class KimodoReplayMixin implements KimodoReplayAccess {
    @Unique private ValueString kimodo$timelineData;
    @Unique private final mchorse.bbs_mod.utils.keyframes.KeyframeChannel<mchorse.bbs_mod.utils.pose.PoseTransform> kimodo$root =
        new mchorse.bbs_mod.utils.keyframes.KeyframeChannel<>("kimodo_horizontal_root", mchorse.bbs_mod.utils.keyframes.factories.KeyframeFactories.POSE_TRANSFORM);
    @Unique private String kimodo$cachedData;
    @Unique private com.waitye.bbskimodo.KimodoTimelineModel kimodo$cachedTimeline;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void kimodo$init(String id, CallbackInfo info) {
        kimodo$timelineData = new com.waitye.bbskimodo.KimodoTimelineValue("kimodo_timeline");
        ((Replay) (Object) this).add(kimodo$timelineData);
        ((Replay) (Object) this).add(kimodo$root);
    }

    @Override public ValueString kimodo$timelineData() { return kimodo$timelineData; }
    @Override public mchorse.bbs_mod.utils.keyframes.KeyframeChannel<mchorse.bbs_mod.utils.pose.PoseTransform> kimodo$root() { return kimodo$root; }
    @Override public com.waitye.bbskimodo.KimodoTimelineModel kimodo$timeline() {
        String data=kimodo$timelineData.get();
        if (kimodo$cachedTimeline==null || !data.equals(kimodo$cachedData)) {
            kimodo$cachedTimeline=com.waitye.bbskimodo.KimodoTimelineModel.fromJson(data); kimodo$cachedData=data;
        }
        return kimodo$cachedTimeline;
    }
}

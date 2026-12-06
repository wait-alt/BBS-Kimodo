package com.waitye.bbskimodo.mixin;
import com.waitye.bbskimodo.KimodoPreviewEditing;
import mchorse.bbs_mod.utils.keyframes.*;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
@Mixin(value=mchorse.bbs_mod.ui.film.replays.UIReplaysEditorUtils.class,remap=false)
public class KimodoPreviewPoseMixin {
    @Redirect(method={"insertPoseTransformKeyframe","insertWholePoseKeyframe"},at=@At(value="INVOKE",target="Lmchorse/bbs_mod/utils/keyframes/KeyframeChannel;insertInheriting(FLjava/lang/Object;)Lmchorse/bbs_mod/utils/keyframes/Keyframe;"),remap=false)
    private static Keyframe kimodo$capture(KeyframeChannel channel,float tick,Object value) {
        return channel.insertInheriting(tick,KimodoPreviewEditing.seed(channel,tick,value));
    }
}

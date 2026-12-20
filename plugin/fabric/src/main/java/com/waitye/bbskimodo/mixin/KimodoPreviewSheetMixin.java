package com.waitye.bbskimodo.mixin;
import com.waitye.bbskimodo.KimodoPreviewEditing;
import com.waitye.bbskimodo.KimodoTrackHighlight;
import mchorse.bbs_mod.utils.keyframes.*;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.*;
@Mixin(value=mchorse.bbs_mod.ui.framework.elements.input.keyframes.UIKeyframeSheet.class,remap=false)
public class KimodoPreviewSheetMixin implements KimodoTrackHighlight {
    @Unique private boolean kimodo$mapped;

    @Override public void kimodo$setMapped(boolean mapped) {
        this.kimodo$mapped = mapped;
    }

    @Override public boolean kimodo$isMapped() {
        return this.kimodo$mapped;
    }

    @Redirect(method="ensureKeyframe",at=@At(value="INVOKE",target="Lmchorse/bbs_mod/utils/keyframes/KeyframeChannel;insert(FLjava/lang/Object;)I"),remap=false)
    private int kimodo$capture(KeyframeChannel channel,float tick,Object value) {
        return channel.insert(tick,KimodoPreviewEditing.seed(channel,tick,value));
    }
}

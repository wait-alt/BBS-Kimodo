package com.waitye.bbskimodo.mixin;
import com.waitye.bbskimodo.KimodoPreviewEditing;
import mchorse.bbs_mod.utils.keyframes.*;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
@Mixin(value=mchorse.bbs_mod.ui.framework.elements.input.keyframes.graphs.IUIKeyframeGraph.class,remap=false)
public interface KimodoPreviewGraphMixin {
    @ModifyVariable(method="addKeyframe(Lmchorse/bbs_mod/ui/framework/elements/input/keyframes/UIKeyframeSheet;FLjava/lang/Object;)Lmchorse/bbs_mod/utils/keyframes/Keyframe;",at=@At("HEAD"),argsOnly=true,ordinal=0,remap=false)
    private Object kimodo$capture(Object value,mchorse.bbs_mod.ui.framework.elements.input.keyframes.UIKeyframeSheet sheet,float tick,Object original) {
        return value==null?KimodoPreviewEditing.seed(sheet.channel,tick,null):value;
    }
}

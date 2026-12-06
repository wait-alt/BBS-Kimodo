package com.waitye.bbskimodo.mixin;

import com.waitye.bbskimodo.KimodoRootGizmoTool;
import mchorse.bbs_mod.ui.film.replays.UIReplaysEditorUtils;
import mchorse.bbs_mod.ui.film.UIFilmPanel;
import mchorse.bbs_mod.ui.framework.elements.input.UIPropTransform;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Makes BBS's drawn gizmo use the independent Kimodo root target as well. */
@Mixin(value = UIReplaysEditorUtils.class, remap = false)
public class KimodoRootGizmoMixin {
    @Inject(method = "getFilmGizmoTransform", at = @At("HEAD"), cancellable = true, remap = false)
    private static void kimodo$horizontalRoot(UIFilmPanel panel, float transition, CallbackInfoReturnable<UIPropTransform> cir) {
        if (panel != null && KimodoRootGizmoTool.ownsRoot(panel.getController())) {
            UIPropTransform transform = KimodoRootGizmoTool.transformFor(panel.getController());
            ((KimodoRootGizmoTool.HorizontalRootSync) transform).kimodo$sync();
            cir.setReturnValue(transform);
        }
    }
}

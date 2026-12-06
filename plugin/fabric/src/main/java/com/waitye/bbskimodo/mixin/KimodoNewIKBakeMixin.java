package com.waitye.bbskimodo.mixin;

import com.waitye.bbskimodo.NewIKPreviewBridge;
import mchorse.bbs_mod.film.replays.FormProperties;
import java.util.List;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Optional integration; the New IK classes are not a runtime dependency. */
@Pseudo
@Mixin(targets="com.waitye.bbsnewik.bake.NewIKBaker",remap=false)
public class KimodoNewIKBakeMixin {
    @Inject(method="sample",at=@At("RETURN"),cancellable=true,require=0,remap=false)
    private static void kimodo$visibleBase(String path,int tick,@Coerce Object snapshot,FormProperties source,CallbackInfoReturnable<List<?>> cir) {
        cir.setReturnValue(NewIKPreviewBridge.rebase(snapshot,source,cir.getReturnValue()));
    }
}

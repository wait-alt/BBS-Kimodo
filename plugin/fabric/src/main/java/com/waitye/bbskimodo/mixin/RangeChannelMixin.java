package com.waitye.bbskimodo.mixin;

import com.waitye.bbskimodo.RangeChannel;
import mchorse.bbs_mod.film.replays.FormProperties;
import mchorse.bbs_mod.utils.keyframes.KeyframeChannel;
import mchorse.bbs_mod.utils.keyframes.factories.IKeyframeFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Preserve the native factory and UI while restoring serialized range evaluators. */
@Mixin(value=FormProperties.class, remap=false)
public class RangeChannelMixin {
    @Redirect(method={"register", "readTracks", "readLegacy"},
        at=@At(value="NEW", target="mchorse/bbs_mod/utils/keyframes/KeyframeChannel"), remap=false)
    private KeyframeChannel<?> kimodo$channel(String id, IKeyframeFactory<?> factory) {
        return new RangeChannel<>(id,factory);
    }
}

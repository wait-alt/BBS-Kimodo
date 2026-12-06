package com.waitye.bbskimodo.mixin;

import com.waitye.bbskimodo.KimodoReplayAccess;
import com.waitye.bbskimodo.KimodoRootGizmoTool;
import mchorse.bbs_mod.ui.film.utils.keyframes.UIFilmKeyframes;
import mchorse.bbs_mod.ui.film.UIFilmPanel;
import mchorse.bbs_mod.ui.film.UIClipsPanel;
import mchorse.bbs_mod.ui.framework.elements.input.keyframes.UIKeyframes;
import mchorse.bbs_mod.utils.keyframes.Keyframe;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Native row clicks and keyboard navigation select the same root tool as the header markers. */
@Mixin(value = UIKeyframes.class, remap = false)
public class KimodoRootSelectionMixin {
    @Inject(method = "pickKeyframe", at = @At("TAIL"), remap = false)
    private void kimodo$selectRoot(Keyframe keyframe, CallbackInfo ci) {
        if (!((Object) this instanceof UIFilmKeyframes view) || view.editor == null) return;
        // Dock panels may be reparented; the film delegate remains stable.
        if (!(view.editor instanceof UIClipsPanel clips)) return;
        UIFilmPanel panel = clips.filmPanel;
        if (panel == null || panel.replayEditor.keyframeEditor == null
            || panel.replayEditor.keyframeEditor.view != view) return;
        var replay = panel.replayEditor.getReplay();
        var controller = panel.getController();
        if (replay instanceof KimodoReplayAccess access && keyframe != null
            && keyframe.getParent() == access.kimodo$root()) {
            panel.setCursor(keyframe.getTick());
            KimodoRootGizmoTool.select(controller, replay);
        } else {
            KimodoRootGizmoTool.clear(controller);
        }
    }
}

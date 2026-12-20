package com.waitye.bbskimodo.mixin;

import com.waitye.bbskimodo.KimodoTrackHighlight;
import mchorse.bbs_mod.ui.framework.UIContext;
import mchorse.bbs_mod.ui.framework.elements.input.keyframes.UIKeyframeSheet;
import mchorse.bbs_mod.ui.framework.elements.input.keyframes.graphs.UIKeyframeDopeSheet;
import mchorse.bbs_mod.ui.utils.Area;
import mchorse.bbs_mod.ui.framework.elements.utils.FontRenderer;
import mchorse.bbs_mod.ui.utils.icons.Icon;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Adds a restrained outline to mapped limb rows in the replay track-name column. */
@Mixin(value = UIKeyframeDopeSheet.class, remap = false)
public abstract class KimodoBoneTrackRowMixin {
    @org.spongepowered.asm.mixin.Shadow
    protected abstract int getTrackHeight(UIKeyframeSheet sheet);

    @org.spongepowered.asm.mixin.Shadow
    protected abstract int getSheetIndent(UIKeyframeSheet sheet);

    @Inject(method = "renderSheetLabel", at = @At("HEAD"), remap = false)
    private void kimodo$outlineMappedLimb(UIContext context, Area area, UIKeyframeSheet sheet, int y, int width, CallbackInfo ci) {
        if (width <= 60 || !((KimodoTrackHighlight) sheet).kimodo$isMapped()) return;
        int height = this.getTrackHeight(sheet);
        if (y + height < area.y || y > area.ey()) return;

        FontRenderer font = context.batcher.getFont();
        int textX = area.x + 5 + this.getSheetIndent(sheet);
        int textRight = area.x + width - 2;
        Icon icon = sheet.getIcon();
        if (icon != null && height >= 12) textRight -= 19;
        if (!sheet.children.isEmpty()) textRight -= 10;
        String label = font.limitToWidth(sheet.title.get(), Math.max(0, textRight - textX));
        if (label.isEmpty()) return;
        int textWidth = font.getWidth(label);
        int pad = Math.max(2, Math.min(4, Math.round(height * .15F)));
        // Match renderSheetLabel's integer rounding. BBS's height excludes descenders and the shadow.
        int textY = y + height / 2 - font.getHeight() / 2;
        int inkBottom = textY + font.getHeight() + 3;
        int top = Math.max(y, textY - 2);
        int bottom = Math.min(y + height, Math.max(inkBottom + 2, textY + font.getLineHeight()));
        int left = textX - pad;
        int right = Math.min(textRight + 1, textX + textWidth + pad);
        if (right <= left || bottom <= top) return;
        int color = mchorse.bbs_mod.utils.colors.Colors.setA(0xff5ad2bd, 0.62F);
        // At very small track heights keep the side marks instead of crossing the glyphs.
        if (top < textY && bottom > inkBottom) {
            context.batcher.box(left, top, right, top + 1, color);
            context.batcher.box(left, bottom - 1, right, bottom, color);
        }
        context.batcher.box(left, top, left + 1, bottom, color);
        context.batcher.box(right - 1, top, right, bottom, color);
    }
}

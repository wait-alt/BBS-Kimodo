package com.waitye.bbskimodo.mixin;

import com.waitye.bbskimodo.KimodoControls;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.l10n.keys.IKey;
import mchorse.bbs_mod.ui.film.UIFilmPanel;
import mchorse.bbs_mod.ui.film.replays.UIReplayPropertiesPanel;
import mchorse.bbs_mod.ui.framework.elements.UIElement;
import mchorse.bbs_mod.ui.framework.elements.UIScrollView;
import mchorse.bbs_mod.ui.framework.elements.buttons.UIIcon;
import mchorse.bbs_mod.ui.utils.UI;
import mchorse.bbs_mod.ui.utils.UIConstants;
import mchorse.bbs_mod.utils.Direction;
import mchorse.bbs_mod.ui.utils.icons.Icons;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = UIReplayPropertiesPanel.class, remap = false)
public abstract class KimodoReplayPropertiesMixin extends UIElement {
    @Shadow public UIElement properties;
    @Shadow private Replay replay;

    @Unique private UIElement kimodo$tabs;
    @Unique private UIScrollView kimodo$page;
    @Unique private KimodoControls kimodo$controls;
    @Unique private boolean kimodo$selected;
    @Unique private UIIcon kimodo$propertiesButton;
    @Unique private UIIcon kimodo$pageButton;

    @Inject(method = "<init>", at = @At("TAIL"), remap = false)
    private void kimodo$initialize(UIFilmPanel filmPanel, CallbackInfo callback) {
        UIReplayPropertiesPanel panel = (UIReplayPropertiesPanel) (Object) this;
        this.properties.relative(panel).x(0).y(25).w(1F).h(1F, -25);

        this.kimodo$tabs = new UIElement();
        this.kimodo$tabs.relative(panel).x(0).y(0).w(1F).h(24);
        this.kimodo$propertiesButton = new UIIcon(Icons.SCENE, button -> this.kimodo$show(false));
        this.kimodo$propertiesButton.tooltip(IKey.raw("回放属性"), Direction.TOP);
        this.kimodo$propertiesButton.highlight(() -> !this.kimodo$selected, Direction.BOTTOM);
        this.kimodo$propertiesButton.relative(this.kimodo$tabs).x(1).y(1).w(22).h(22);

        this.kimodo$pageButton = new UIIcon(Icons.PLAY, button -> this.kimodo$show(true));
        this.kimodo$pageButton.tooltip(IKey.raw("Kimodo"), Direction.TOP);
        this.kimodo$pageButton.highlight(() -> this.kimodo$selected, Direction.BOTTOM);
        this.kimodo$pageButton.relative(this.kimodo$tabs).x(24).y(1).w(22).h(22);
        this.kimodo$tabs.add(this.kimodo$propertiesButton, this.kimodo$pageButton);

        this.kimodo$controls = new KimodoControls(filmPanel, () -> this.replay);
        this.kimodo$page = UI.scrollView(UIConstants.MARGIN, UIConstants.SCROLL_PADDING, this.kimodo$controls);
        this.kimodo$page.relative(panel).x(0).y(25).w(1F).h(1F, -25);
        this.add(this.kimodo$tabs, this.kimodo$page);
        this.kimodo$syncVisibility();
    }

    @Inject(method = "setReplay", at = @At("TAIL"), remap = false)
    private void kimodo$replayChanged(Replay replay, CallbackInfo callback) {
        this.kimodo$syncVisibility();
    }

    @Unique
    private void kimodo$show(boolean showKimodo) {
        this.kimodo$selected = showKimodo;
        this.kimodo$syncVisibility();
    }

    @Unique
    private void kimodo$syncVisibility() {
        if (this.kimodo$tabs == null) return;
        boolean hasReplay = this.replay != null;
        this.kimodo$tabs.setVisible(hasReplay);
        this.properties.setVisible(hasReplay && !this.kimodo$selected);
        this.kimodo$page.setVisible(hasReplay && this.kimodo$selected);
    }
}

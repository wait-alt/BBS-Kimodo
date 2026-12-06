package com.waitye.bbskimodo;

import java.util.List;
import mchorse.bbs_mod.l10n.keys.IKey;
import mchorse.bbs_mod.settings.values.core.ValueString;
import mchorse.bbs_mod.ui.framework.elements.UIElement;
import mchorse.bbs_mod.ui.framework.elements.buttons.UIButton;
import mchorse.bbs_mod.ui.framework.elements.utils.UIText;
import mchorse.bbs_mod.ui.utils.UI;
import mchorse.bbs_mod.ui.utils.UIUtils;
import net.minecraft.client.MinecraftClient;

/** A read-only settings card. Visiting the homepage always requires a user click. */
final class KimodoSupport {
    static final String URL = "https://ifdian.net/a/1090782419qq";

    /** A distinct type keeps the native string-setting widgets unchanged. */
    static final class Homepage extends ValueString {
        Homepage() { super("homepage", URL); }
    }

    static List<UIElement> widgets() {
        var message = new UIText(KimodoText.key("support_message")).updates().padding(0, 4);
        var address = new UIText(IKey.constant(URL)).color(0xaaaaaa, false);
        var open = new UIButton(KimodoText.key("support_open"), b -> UIUtils.openWebLink(URL));
        open.tooltip(IKey.constant(URL));
        var copy = new UIButton(KimodoText.key("support_copy"), b -> MinecraftClient.getInstance().keyboard.setClipboard(URL));
        return List.of(message, address, UI.row(4, 0, 20, open, copy));
    }
}

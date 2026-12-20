package com.waitye.bbskimodo;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import mchorse.bbs_mod.l10n.keys.IKey;
import mchorse.bbs_mod.settings.values.core.ValueString;
import mchorse.bbs_mod.ui.framework.UIContext;
import mchorse.bbs_mod.ui.framework.elements.UIElement;
import mchorse.bbs_mod.ui.framework.elements.buttons.UIButton;
import mchorse.bbs_mod.ui.framework.elements.utils.UIText;
import mchorse.bbs_mod.ui.utils.UI;
import mchorse.bbs_mod.ui.utils.UIUtils;
import net.minecraft.client.MinecraftClient;

/** A read-only settings card. Visiting the homepage always requires a user click. */
final class KimodoSupport {
    static final String URL = "https://ifdian.net/a/waitYE";
    private static final String SPONSOR_PAGE = URL + "?tab=sponsor";
    private static final long REFRESH_INTERVAL = TimeUnit.SECONDS.toNanos(30);
    private static CompletableFuture<String> request;
    private static long lastAttempt;
    private static String names;
    private static boolean failed;

    /** Only the visible card drives refresh. All widget and cache updates run on the render thread. */
    private static void refresh() {
        if (request != null) {
            if (!request.isDone()) return;
            failed = request.isCompletedExceptionally();
            if (!failed) names = request.join();
            request = null;
        }
        long now = System.nanoTime();
        if (lastAttempt != 0 && now - lastAttempt < REFRESH_INTERVAL) return;
        lastAttempt = now;
        request = CompletableFuture.supplyAsync(() -> {
            try {
                return KimodoSponsors.load();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new CompletionException(interrupted);
            } catch (java.io.IOException error) {
                throw new CompletionException(error);
            }
        });
    }

    private static String supporterText() {
        if (failed) {
            if (names == null || names.isEmpty()) return KimodoText.key("support_unavailable").get();
            return names + "\n" + KimodoText.key("support_cached").get();
        }
        if (names == null) return KimodoText.key("support_loading").get();
        return names.isEmpty() ? KimodoText.key("support_empty").get() : names;
    }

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
        var heading = new UIText(KimodoText.key("support_thanks")).updates().padding(0, 5).color(0x5ad2bd, true);
        var supporters = new UIText(supporterText()) {
            @Override public void render(UIContext context) {
                KimodoSupport.refresh();
                String current = supporterText();
                if (!current.equals(getText().get())) text(current);
                super.render(context);
            }
        }.lineHeight(15).padding(0, 3);
        var latest = new UIButton(KimodoText.key("support_latest"), b -> UIUtils.openWebLink(SPONSOR_PAGE));
        latest.tooltip(IKey.constant(SPONSOR_PAGE));
        return List.of(message, address, UI.row(4, 0, 20, open, copy), heading, supporters, latest);
    }
}

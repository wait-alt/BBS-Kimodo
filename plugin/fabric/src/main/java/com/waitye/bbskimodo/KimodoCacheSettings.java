package com.waitye.bbskimodo;

import com.google.gson.JsonObject;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import mchorse.bbs_mod.l10n.keys.IKey;
import mchorse.bbs_mod.settings.values.core.ValueString;
import mchorse.bbs_mod.ui.framework.elements.UIElement;
import mchorse.bbs_mod.ui.framework.elements.buttons.UIButton;
import mchorse.bbs_mod.ui.framework.elements.utils.UIText;
import mchorse.bbs_mod.ui.utils.UI;
import net.minecraft.client.MinecraftClient;

final class KimodoCacheSettings {
    static final class Mode extends ValueString {
        Mode(String id) { super(id, "smart"); }
    }

    private static final List<String> MODES = List.of("smart", "resident", "economy");
    private static String message = "";
    private static boolean checking;

    static List<UIElement> widgets(Mode mode) {
        IKey label = () -> KimodoText.text("cache.mode") + " · " + KimodoText.text("cache." + mode.get());
        var cycle = new UIButton(label, button -> {
            mode.set(MODES.get((MODES.indexOf(mode.get()) + 1) % MODES.size()));
            message = KimodoText.text("cache.next");
        });
        var inspect = new UIButton(KimodoText.key("cache.inspect"), b -> inspect(false));
        var release = new UIButton(KimodoText.key("cache.release"), b -> inspect(true));
        var warm = new UIButton(KimodoText.key("cache.warm"), b -> preload());
        var text = new UIText((IKey)() -> message.isEmpty() ? KimodoText.text("cache.hint") : message).updates().padding(0,3);
        return List.of(cycle, UI.row(4,0,20,inspect,release), warm, text);
    }

    static JsonObject options() {
        var value = new JsonObject();
        String mode = KimodoSettings.cacheMode.get();
        value.addProperty("mode",MODES.contains(mode) ? mode : "smart");
        value.addProperty("minutes",KimodoSettings.cacheMinutes.get());
        value.addProperty("prompts",KimodoSettings.cachePrompts.get());
        return value;
    }

    static CompletableFuture<KimodoServiceLauncher.Result> start(String endpoint, boolean warm) {
        var options = options();
        options.addProperty("preload",warm);
        return KimodoServiceLauncher.start(false,endpoint).thenCompose(result -> {
            var client = new MotionServiceClient(result.endpoint());
            return client.health().thenCompose(health -> {
                if (!health.has("cache")) {
                    if (warm) throw new IllegalStateException("当前 Bridge 未提供模型缓存，请更新本地 Bridge");
                    return CompletableFuture.completedFuture(result);
                }
                var cache = health.getAsJsonObject("cache");
                if (!warm && cache.has("preloading") && cache.get("preloading").getAsBoolean())
                    return CompletableFuture.completedFuture(result);
                return client.cache(options).thenApply(ignored -> result);
            });
        });
    }

    static void preload() {
        if (checking) return;
        if ("economy".equals(KimodoSettings.cacheMode.get())) {
            message = KimodoText.text("cache.disabled");
            return;
        }
        checking = true;
        message = KimodoText.text("cache.busy");
        start(KimodoSettings.bridgeEndpoint.get(),true).whenComplete((result,error) ->
            MinecraftClient.getInstance().execute(() -> {
                checking = false;
                if (error != null) message = MotionServiceClient.errorMessage(error);
                else inspect(false);
            }));
    }

    private static void inspect(boolean release) {
        if (checking) return;
        try {
            var client = new MotionServiceClient(KimodoSettings.bridgeEndpoint.get());
            var request = new JsonObject();
            request.addProperty("release",true);
            checking = true;
            var future = release ? client.cache(request) : client.health().thenApply(data -> data.getAsJsonObject("cache"));
            future.whenComplete((value,error) -> MinecraftClient.getInstance().execute(() -> {
                checking = false;
                if (error != null) message = KimodoText.text("cache.offline") + " " + MotionServiceClient.errorMessage(error);
                else if (value == null) message = KimodoText.text("cache.missing");
                else if (value.has("preloading") && value.get("preloading").getAsBoolean()) {
                    message = KimodoText.text("cache.busy");
                    CompletableFuture.delayedExecutor(2,java.util.concurrent.TimeUnit.SECONDS).execute(
                        () -> MinecraftClient.getInstance().execute(() -> inspect(false)));
                } else if (!MotionServiceClient.string(value,"preload_error").isEmpty())
                    message = MotionServiceClient.string(value,"preload_error");
                else if (value.get("busy").getAsBoolean()) message = KimodoText.text("cache.busy");
                else if (value.get("degraded").getAsBoolean()) message = KimodoText.text("cache.low");
                else if (value.has("loaded") && value.get("loaded").getAsBoolean())
                    message = KimodoText.text("cache.loaded") + " · " + value.get("allocated_mib").getAsInt()
                        + " MiB · " + KimodoText.text("cache.vectors") + " " + value.get("cached_prompts").getAsInt();
                else message = KimodoText.text("cache.empty");
            }));
        } catch (RuntimeException e) {
            checking = false;
            message = MotionServiceClient.errorMessage(e);
        }
    }
}

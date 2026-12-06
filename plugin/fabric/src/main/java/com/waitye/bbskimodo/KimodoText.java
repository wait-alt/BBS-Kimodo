package com.waitye.bbskimodo;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import com.google.gson.JsonParser;
import mchorse.bbs_mod.BBSModClient;
import mchorse.bbs_mod.BBSSettings;
import mchorse.bbs_mod.l10n.L10n;
import mchorse.bbs_mod.l10n.keys.IKey;
import mchorse.bbs_mod.resources.Link;

/** Uses BBS language selection and live LangKeys, with English fallback on every reload. */
final class KimodoText {
    private KimodoText() {}
    static IKey key(String name) { return L10n.lang("kimodo." + name); }
    static String text(String name, Object... args) { return key(name).format(args).get(); }

    static void reload(L10n l10n) {
        load(l10n, "en_us");
        // The first BBS reload happens before Minecraft creates GameOptions.
        String language = BBSSettings.language == null ? "" : BBSSettings.language.get();
        var client = net.minecraft.client.MinecraftClient.getInstance();
        if (language.isEmpty()) language = client == null || client.options == null ? "en_us" : client.options.language;
        if (language.equals("zh_cn")) load(l10n, language);
    }

    private static void load(L10n l10n, String language) {
        try (var stream = KimodoText.class.getResourceAsStream("/assets/bbs-kimodo/lang/" + language + ".json")) {
            if (stream == null) throw new IOException("Missing Kimodo language: " + language);
            l10n.load(new Link("bbs-kimodo", "lang/" + language + ".json"), stream);
        } catch (IOException error) { throw new IllegalStateException("Cannot load Kimodo translations", error); }
    }

    static String error(String message) {
        if (message == null) return text("error.unknown");
        // External service/filesystem messages remain intact after our localized context.
        for (var entry : errors().entrySet()) {
            if (message.startsWith(entry.getKey())) {
                String suffix = message.substring(entry.getKey().length());
                suffix = suffix.replace(". Clear it on an actor copy.", text("error.clear_copy"))
                    .replace(". Use a fresh actor copy.", text("error.fresh_copy"));
                return text(entry.getValue()) + suffix;
            }
        }
        return message;
    }

    static String state(String name) {
        var key = key("state." + name);
        String value = key.get();
        return value.equals("kimodo.state." + name) ? name : value;
    }

    static Map<String, String> errors() {
        return ErrorMap.VALUES;
    }
    private static final class ErrorMap {
        static final Map<String, String> VALUES;
        static {
            try (var stream = KimodoText.class.getResourceAsStream("/assets/bbs-kimodo/lang/errors.json")) {
                if (stream == null) throw new IOException("Missing error translations");
                var data = JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonObject();
                var values = new java.util.LinkedHashMap<String, String>();
                data.entrySet().forEach(entry -> values.put(entry.getKey(), entry.getValue().getAsString()));
                VALUES = java.util.Collections.unmodifiableMap(values);
            } catch (IOException error) { throw new IllegalStateException(error); }
        }
    }
}

package com.waitye.bbskimodo;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/** The public "All supporters" feed for waitYE, in the same order as the profile page. */
final class KimodoSponsors {
    private static final String FEED = "https://ifdian.net/api/creator/get-sponsors"
        + "?user_id=cd0f49f2752411f185f552540025c377&type=new&page=";

    private KimodoSponsors() {}

    private static class Connection {
        static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    static String load() throws IOException, InterruptedException {
        var names = new LinkedHashMap<String, String>();
        long started = System.nanoTime();
        for (int page = 1; ; page++) {
            if (System.nanoTime() - started > Duration.ofSeconds(20).toNanos()) {
                throw new IOException("Afdian pagination timed out");
            }
            var request = HttpRequest.newBuilder(URI.create(FEED + page))
                .timeout(Duration.ofSeconds(8)).header("Accept", "application/json").build();
            var response = Connection.HTTP.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) throw new IOException("Afdian HTTP " + response.statusCode());
            if (!appendPage(response.body(), names)) return String.join("   ·   ", names.values());
        }
    }

    static boolean appendPage(String body, Map<String, String> names) throws IOException {
        JsonObject result = JsonParser.parseString(body).getAsJsonObject();
        if (result.get("ec").getAsInt() != 200) throw new IOException("Afdian list unavailable");
        var data = result.getAsJsonObject("data");
        int before = names.size();
        for (var entry : data.getAsJsonArray("list")) {
            var user = entry.getAsJsonObject();
            String id = user.get("user_id").getAsString();
            String name = user.get("name").getAsString().replaceAll("§.|[\\p{Cc}\\p{Zl}\\p{Zp}]", "").strip();
            if (!id.isBlank() && !name.isBlank()) names.putIfAbsent(id, name);
        }
        int more = data.get("has_more").getAsInt();
        if (more == 0) return false;
        if (more != 1 || names.size() == before) throw new IOException("Invalid Afdian pagination");
        return true;
    }
}

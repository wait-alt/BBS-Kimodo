package com.waitye.bbskimodo;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Metadata-only client; generated motion continues through the strict file importer. */
public final class MotionServiceClient {
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final URI endpoint;

    public record Request(String prompt, double duration, int seed, int steps, boolean rootCorrection, double maxRootOffset, ScenePath.Request path, PromptTimeline.Request segments, JsonObject continuation, JsonObject nativeConditions, GenerationOptions options) {
        public Request(String prompt, double duration, int seed, int steps, boolean rootCorrection, double maxRootOffset, ScenePath.Request path, PromptTimeline.Request segments, JsonObject continuation, JsonObject nativeConditions) { this(prompt,duration,seed,steps,rootCorrection,maxRootOffset,path,segments,continuation,nativeConditions,null); }
        @Override public JsonObject nativeConditions() { return nativeConditions == null ? null : nativeConditions.deepCopy(); }
        public Request(String prompt, double duration, int seed, int steps, boolean rootCorrection, double maxRootOffset, ScenePath.Request path, PromptTimeline.Request segments, JsonObject continuation) { this(prompt, duration, seed, steps, rootCorrection, maxRootOffset, path, segments, continuation, null); }
        @Override public JsonObject continuation() { return continuation == null ? null : continuation.deepCopy(); }
        public Request(String prompt, double duration, int seed, int steps, boolean rootCorrection, double maxRootOffset, ScenePath.Request path, PromptTimeline.Request segments) { this(prompt, duration, seed, steps, rootCorrection, maxRootOffset, path, segments, null); }
        public Request(String prompt, double duration, int seed, int steps, boolean rootCorrection, double maxRootOffset, ScenePath.Request path) { this(prompt, duration, seed, steps, rootCorrection, maxRootOffset, path, null); }
        public Request(String prompt, double duration, int seed, int steps, boolean rootCorrection, double maxRootOffset) { this(prompt, duration, seed, steps, rootCorrection, maxRootOffset, null); }
        public Request(String prompt, double duration, int seed, int steps) { this(prompt, duration, seed, steps, false, 2.); }
        public Request {
            if (prompt == null || prompt.isBlank() || prompt.length() > 2000)
                throw new IllegalArgumentException("Prompt must contain 1..2000 characters");
            if (!EditorRangeTiming.isGenerationDuration(duration))
                throw new IllegalArgumentException("Duration must use whole BBS ticks (1 tick = 0.05 s; range 0.05..3600 s)");
            if (seed < 0 || steps < 10 || steps > 200)
                throw new IllegalArgumentException("Invalid seed or steps");
            if(options!=null && (options.seed()!=seed || options.steps()!=steps)) throw new IllegalArgumentException("Strip seed/steps differ from request");
            if (!Double.isFinite(maxRootOffset) || maxRootOffset < .1 || maxRootOffset > 8)
                throw new IllegalArgumentException("Root correction offset must be 0.1..8 model pixels");
            prompt = prompt.strip();
            if (nativeConditions != null) {
                if (rootCorrection || path != null || continuation != null)
                    throw new IllegalArgumentException("Native conditions cannot combine with legacy path/correction/continuation");
                nativeConditions = nativeConditions.deepCopy();
            }
            if (continuation != null) {
                if (rootCorrection || path != null || segments != null) throw new IllegalArgumentException("Continuation requires one prompt without path or root correction");
                MotionContinuation.transitionSeconds(continuation);
                continuation = continuation.deepCopy();
            }
            if (segments != null) segments.json(duration);
            if (path != null) {
                path.json(duration);
                if (rootCorrection) throw new IllegalArgumentException("Path control and root correction cannot be combined yet");
            }
        }
    }
    public record Job(String id, String status, String phase, String error, String motionPath, int frames,
                      String correctionStatus, String originalPath, double pathErrorMeters, double progress, String manifestPath,
                      GenerationProgressDetail detail) {
        public Job(String id,String status,String phase,String error,String motionPath,int frames,String correctionStatus,String originalPath,double pathErrorMeters,double progress,String manifestPath) {
            this(id,status,phase,error,motionPath,frames,correctionStatus,originalPath,pathErrorMeters,progress,manifestPath,null);
        }
        public Job(String id,String status,String phase,String error,String motionPath,int frames,String correctionStatus,String originalPath,double pathErrorMeters,double progress) {
            this(id,status,phase,error,motionPath,frames,correctionStatus,originalPath,pathErrorMeters,progress,"");
        }
        public Job(String id, String status, String phase, String error, String motionPath, int frames, String correctionStatus, String originalPath) {
            this(id, status, phase, error, motionPath, frames, correctionStatus, originalPath, -1, phaseProgress(status, phase));
        }
        public Job(String id, String status, String phase, String error, String motionPath, int frames,
                   String correctionStatus, String originalPath, double pathErrorMeters) {
            this(id, status, phase, error, motionPath, frames, correctionStatus, originalPath, pathErrorMeters, phaseProgress(status, phase));
        }
        public Job(String id, String status, String phase, String error, String motionPath, int frames) {
            this(id, status, phase, error, motionPath, frames, "", "", -1, phaseProgress(status, phase));
        }
        public boolean active() { return status.equals("queued") || status.equals("running") || status.equals("cancelling"); }
        public static Job parse(JsonObject data, String expectedId) {
            String id = string(data, "id"), status = string(data, "status");
            if (!id.equals(expectedId) || !id.matches("[0-9a-f]{32}"))
                throw new IllegalArgumentException("Unexpected job ID");
            if (!java.util.Set.of("queued", "running", "cancelling", "cancelled", "complete", "failed").contains(status))
                throw new IllegalArgumentException("Unexpected job status");
            String path = string(data, "motion_path");
            if (status.equals("complete") && path.isBlank()) throw new IllegalArgumentException("Missing motion path");
            String phase = string(data, "phase");
            var detail=GenerationProgressDetail.parse(data);
            // Old Bridge percentages were fixed phase weights, not measured completion.
            double progress=status.equals("complete")?1:status.equals("running") && detail!=null?detail.fraction(phase):-1;
            return new Job(id, status, phase, string(data, "error"), path,
                data.has("frames") ? data.get("frames").getAsInt() : 0,
                status.equals("complete") ? string(data, "root_correction_status") : "",
                status.equals("complete") ? string(data, "original_motion_path") : "",
                status.equals("complete") && "guided".equals(string(data, "path_status")) && data.has("path_max_error_m")
                    && Double.isFinite(data.get("path_max_error_m").getAsDouble()) && data.get("path_max_error_m").getAsDouble() >= 0
                    ? data.get("path_max_error_m").getAsDouble() : -1, progress, string(data,"manifest_path"), detail);
        }
        private static double phaseProgress(String status, String phase) {
            if (status.equals("complete")) return 1;
            return -1;
        }
    }
    public static final class ServiceException extends RuntimeException {
        public final int code;
        ServiceException(int code, String message) { super(message); this.code = code; }
    }

    public MotionServiceClient(String address) {
        URI parsed;
        try { parsed = URI.create(address.strip()); }
        catch (Exception error) { throw new IllegalArgumentException("Invalid service address", error); }
        if (!"http".equals(parsed.getScheme()) || !("127.0.0.1".equals(parsed.getHost()) || "localhost".equals(parsed.getHost()))
            || parsed.getPort() < 1 || parsed.getPort() > 65535 || parsed.getUserInfo() != null
            || parsed.getQuery() != null || parsed.getFragment() != null
            || !(parsed.getPath().isEmpty() || parsed.getPath().equals("/")))
            throw new IllegalArgumentException("Use http://127.0.0.1:<port>");
        endpoint = URI.create("http://127.0.0.1:" + parsed.getPort());
    }
    String endpoint() { return endpoint.toString(); }
    static String string(JsonObject data, String field) {
        return data.has(field) && !data.get(field).isJsonNull() ? data.get(field).getAsString() : "";
    }
    public static String errorMessage(Throwable error) {
        // Unwrap async transport wrappers, but keep actionable validation messages
        // (including the endpoint/log) instead of discarding them for a parser cause.
        while (error.getCause() != null && (error instanceof java.util.concurrent.CompletionException
            || error instanceof java.util.concurrent.ExecutionException || error.getMessage() == null)) error = error.getCause();
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }
    public CompletableFuture<JsonObject> health() {
        return readExchange("/health").thenApply(data -> {
            if (!"bbs-kimodo".equals(string(data, "service")) || !data.has("protocol") || data.get("protocol").getAsInt() != 1
                || !"star-3.6-welded-thick".equals(string(data, "rig")))
                throw new IllegalArgumentException("Incompatible bridge service");
            if (!data.has("capabilities") || !data.getAsJsonArray("capabilities").contains(new com.google.gson.JsonPrimitive("cancel"))
                || !data.getAsJsonArray("capabilities").contains(new com.google.gson.JsonPrimitive("request_id")))
                throw new ServiceException(400, "Update bridge/server.py to 0.2.0");
            return data;
        });
    }
    public CompletableFuture<JsonObject> nativeEditorHealth() {
        return readExchange("/health").thenApply(MotionServiceClient::validateNativeEditorHealth);
    }
    static JsonObject validateNativeEditorHealth(JsonObject data) {
        if (!"bbs-kimodo-native-editor".equals(string(data, "service"))
            || !nativeNumber(data, "protocol", 1, 1, true) || !"star-3.6-welded-thick".equals(string(data, "rig"))
            || !nativeNumber(data, "editor_port", 1, 65535, true))
            throw new IllegalArgumentException("Incompatible native editor service");
        return data;
    }
    public CompletableFuture<URI> nativeEditorUrl() {
        return nativeEditorHealth().thenApply(data -> URI.create("http://127.0.0.1:" + data.get("editor_port").getAsInt()));
    }
    public CompletableFuture<JsonObject> nativeEditorLatest() {
        return nativeEditorHealth().thenCompose(unused -> readExchange("/latest"))
            .thenApply(MotionServiceClient::validateNativeEditorExport);
    }
    public CompletableFuture<JsonObject> nativeEditorRange(String importId,String film,String actor) {
        String query="film_id="+java.net.URLEncoder.encode(film,StandardCharsets.UTF_8)
            +"&actor_id="+java.net.URLEncoder.encode(actor,StandardCharsets.UTF_8);
        if (importId!=null && !importId.isBlank()) {
            if (!importId.matches("[0-9a-f]{32}")) throw new IllegalArgumentException("Invalid import ID");
            query+="&import_id="+importId;
        }
        String path="/exports?"+query;
        return nativeEditorHealth().thenCompose(health->{
            if (!health.has("capabilities") || !health.getAsJsonArray("capabilities").contains(new com.google.gson.JsonPrimitive("edit_range")))
                throw new IllegalArgumentException("Update native editor to 0.4.0 for bound range edits");
            return readExchange(path);
        }).thenApply(MotionServiceClient::validateNativeEditorExport);
    }
    public CompletableFuture<JsonObject> nativeEditorImport(JsonObject request) {
        JsonObject frozen = request.deepCopy();
        return nativeEditorHealth().thenCompose(health -> {
            if (!health.has("capabilities") || !health.getAsJsonArray("capabilities").contains(new com.google.gson.JsonPrimitive("editor_import")))
                throw new IllegalArgumentException("Update native editor to 0.3.1 before sending BBS motion");
            return exchange("POST", "/imports", frozen);
        }).thenApply(data -> {
            if (!"bbs-kimodo-editor-import/1".equals(string(data, "schema")) || !string(data, "id").matches("[0-9a-f]{32}")
                || !string(frozen, "snapshot_sha256").equals(string(data, "snapshot_sha256"))
                || !nativeNumber(data, "frames", 15, 301, true)
                || data.get("frames").getAsInt() != frozen.getAsJsonArray("frames").size()
                || !nativeNumber(data, "fps", 30, 30, true)
                || !nativeNumber(data, "start_tick", 0, 1000000, false)
                || data.get("start_tick").getAsDouble() != frozen.get("start_tick").getAsDouble())
                throw new IllegalArgumentException("Invalid editor import acknowledgement");
            return data;
        });
    }
    static JsonObject validateNativeEditorExport(JsonObject data) {
        if (!"bbs-kimodo-editor-export/1".equals(string(data, "schema")) || !string(data, "id").matches("[0-9a-f]{32}")
            || string(data, "motion_path").isBlank() || !java.nio.file.Path.of(string(data, "motion_path")).isAbsolute()
            || !nativeNumber(data, "frames", 2, 1800, true) || !nativeNumber(data, "fps", .001, 1000, false)
            || !string(data, "motion_sha256").matches("[0-9a-f]{64}")
            || data.has("start_tick") && !nativeNumber(data, "start_tick", 0, 1000000, false))
            throw new IllegalArgumentException("Invalid native editor export");
        return data;
    }
    private static boolean nativeNumber(JsonObject data, String name, double min, double max, boolean integer) {
        var value = data.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) return false;
        double number = value.getAsDouble();
        return Double.isFinite(number) && number >= min && number <= max && (!integer || number == Math.rint(number));
    }
    public CompletableFuture<Job> submit(String id, Request request) {
        JsonObject data = new JsonObject();
        data.addProperty("request_id", id);
        data.addProperty("prompt", request.prompt());
        data.addProperty("duration", request.duration());
        data.addProperty("seed", request.seed());
        data.addProperty("steps", request.steps());
        data.addProperty("root_correction", request.rootCorrection());
        data.addProperty("max_root_offset", request.maxRootOffset());
        if (request.path() != null) data.add("path", request.path().json(request.duration()));
        if (request.segments() != null) data.add("segments", request.segments().json(request.duration()));
        if (request.continuation() != null) data.add("continuation", request.continuation().deepCopy());
        if (request.nativeConditions() != null) data.add("native_conditions", request.nativeConditions());
        if (request.options() != null) data.add("generation_options", request.options().json());
        return submitExchange(data).thenApply(value -> Job.parse(value, id));
    }
    public CompletableFuture<Job> poll(String id) {
        return readExchange("/jobs/" + jobId(id)).thenApply(value -> Job.parse(value, id));
    }
    public CompletableFuture<Job> cancel(String id) {
        return exchange("POST", "/jobs/" + jobId(id) + "/cancel", null).thenApply(value -> Job.parse(value, id));
    }
    public CompletableFuture<String> log(String id) {
        return readExchange("/jobs/" + jobId(id) + "/log").thenApply(value -> string(value, "log"));
    }
    public CompletableFuture<URI> contactReport(String id) {
        return readExchange("/jobs/" + jobId(id)).thenApply(value -> {
            Job job = Job.parse(value, id);
            if (!job.status().equals("complete") || !string(value, "diagnostics_status").equals("complete"))
                throw new IllegalArgumentException("Contact report unavailable; update the bridge or inspect the task log");
            // Build on this task's original, validated loopback service. Never
            // open a URL supplied by a job response or the edited endpoint box.
            return endpoint.resolve("/jobs/" + jobId(id) + "/contact-report");
        });
    }
    private static String jobId(String id) {
        if (id == null || !id.matches("[0-9a-f]{32}")) throw new IllegalArgumentException("Invalid job ID");
        return id;
    }
    private CompletableFuture<JsonObject> exchange(String method, String path, JsonObject body) {
        HttpRequest request = HttpRequest.newBuilder(endpoint.resolve(path)).timeout(Duration.ofSeconds(method.equals("POST") ? 30 : 10))
            .header("Content-Type", "application/json")
            .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body.toString()))
            .build();
        return HTTP.sendAsync(request, HttpResponse.BodyHandlers.ofString()).thenApply(response -> {
            if (response.body().length() > 65536) throw new IllegalArgumentException("Service response exceeds 64 KB");
            JsonObject value;
            try { value = JsonParser.parseString(response.body()).getAsJsonObject(); }
            catch (RuntimeException error) { throw new IllegalArgumentException("Service returned invalid JSON", error); }
            if (response.statusCode() < 200 || response.statusCode() >= 300)
                throw new ServiceException(response.statusCode(), "HTTP " + response.statusCode() + ": " + string(value, "error"));
            return value;
        });
    }
    /** GET endpoints are read-only, so a single retry after a stale keep-alive connection is safe. */
    private CompletableFuture<JsonObject> readExchange(String path) {
        return exchange("GET", path, null).handle((value, error) -> {
            if (error == null) return CompletableFuture.completedFuture(value);
            if (!closedChannel(error)) return CompletableFuture.<JsonObject>failedFuture(error);
            return CompletableFuture.supplyAsync(() -> null, CompletableFuture.delayedExecutor(150, TimeUnit.MILLISECONDS))
                .thenCompose(ignored -> exchange("GET", path, null)).handle((retry, retryError) -> {
                    if (retryError == null) return retry;
                    throw new ServiceException(0, "Bridge connection was interrupted at " + endpoint + path
                        + "; verify the Bridge is still running: " + errorMessage(retryError));
                });
        }).thenCompose(future -> future);
    }
    /** A submit has a request id, so retrying a connection that closed before its response is safe. */
    private CompletableFuture<JsonObject> submitExchange(JsonObject body) {
        return exchange("POST", "/jobs", body).handle((value, error) -> {
            if (error == null) return CompletableFuture.completedFuture(value);
            if (closedChannel(error)) return exchange("POST", "/jobs", body).handle((retry, retryError) -> {
                if (retryError == null) return retry;
                throw new ServiceException(0, "Bridge submission was interrupted at " + endpoint + "; verify the Bridge is still running: " + errorMessage(retryError));
            });
            return CompletableFuture.<JsonObject>failedFuture(error);
        }).thenCompose(future -> future);
    }
    private static boolean closedChannel(Throwable error) {
        while (error != null) {
            if (error instanceof java.nio.channels.ClosedChannelException
                || error instanceof java.io.EOFException
                || error instanceof java.net.SocketException) return true;
            error = error.getCause();
        }
        return false;
    }
}

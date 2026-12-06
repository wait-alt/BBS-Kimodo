package com.waitye.bbskimodo;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/** Real loopback HTTP, with a fixture backend and no model inference. */
public final class ServiceRegressionChecks {
    private static int checks;
    private static void check(boolean pass) {
        checks++;
        if (!pass) throw new AssertionError("Service check " + checks + " failed");
    }
    private static void rejects(Runnable operation) {
        try { operation.run(); throw new AssertionError("Invalid input accepted"); }
        catch (IllegalArgumentException expected) { checks++; }
    }
    private static void await(BooleanSupplier predicate) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!predicate.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(10);
        check(predicate.getAsBoolean());
    }
    private static final class Fixture implements AutoCloseable {
        final HttpServer server;
        final java.util.concurrent.ExecutorService executor = Executors.newCachedThreadPool();
        final AtomicInteger submits = new AtomicInteger(), cancels = new AtomicInteger(), polls = new AtomicInteger(), healthRequests = new AtomicInteger();
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        volatile boolean torch = true, cancelled, complete, delayHealth, closeHealthOnce, delaySubmit, incompatible, rejectSubmit, failPoll;
        volatile boolean dependencies = true, weights = true, diagnostics;
        volatile boolean rootCapability, pathCapability, timelineCapability, postprocess, continuationCapability, transitionCapability, nativeCapability;
        volatile String correctionStatus = "", originalPath = "";
        volatile String id = "", motionPath;
        volatile JsonObject submitted;
        Fixture(String motionPath) throws IOException {
            this.motionPath = motionPath;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(executor);
            server.createContext("/", exchange -> {
                try { handle(exchange); }
                catch (InterruptedException error) { Thread.currentThread().interrupt(); }
                finally { exchange.close(); }
            });
            server.start();
        }
        MotionServiceClient client() { return new MotionServiceClient("http://127.0.0.1:" + server.getAddress().getPort()); }
        private void handle(HttpExchange exchange) throws IOException, InterruptedException {
            String route = exchange.getRequestURI().getPath();
            if (route.equals("/health")) {
                healthRequests.incrementAndGet();
                if (closeHealthOnce) { closeHealthOnce = false; exchange.close(); return; }
                if (delayHealth) { entered.countDown(); release.await(5, TimeUnit.SECONDS); }
                JsonObject health = JsonParser.parseString("{\"service\":\"bbs-kimodo\",\"protocol\":1,\"rig\":\"star-3.6-welded-thick\",\"capabilities\":[\"cancel\",\"log\",\"request_id\"]}").getAsJsonObject();
                health.addProperty("torch_installed", torch);
                if (rootCapability) health.getAsJsonArray("capabilities").add("root_correction");
                if (pathCapability) health.getAsJsonArray("capabilities").add("path_constraints");
                if (timelineCapability) health.getAsJsonArray("capabilities").add("timed_prompts");
                if (nativeCapability) health.getAsJsonArray("capabilities").add("native_conditions");
                if (continuationCapability) health.getAsJsonArray("capabilities").add("motion_continuation");
                if (transitionCapability) health.getAsJsonArray("capabilities").add("continuation_transition");
                health.addProperty("postprocess_enabled", postprocess);
                health.addProperty("dependencies_ready", dependencies);
                if (!dependencies) health.addProperty("environment_error", "transformers import failed");
                health.addProperty("weights_ready", weights);
                if (!weights) health.addProperty("weights_error", "Run bridge/model_assets.py download");
                if (incompatible) health.addProperty("protocol", 2);
                reply(exchange, 200, health);
            } else if (route.equals("/jobs")) {
                submits.incrementAndGet();
                submitted = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
                id = submitted.get("request_id").getAsString();
                if (delaySubmit) { entered.countDown(); release.await(5, TimeUnit.SECONDS); }
                if (rejectSubmit) reply(exchange, 409, JsonParser.parseString("{\"error\":\"Already active\"}").getAsJsonObject());
                else reply(exchange, 202, job());
            } else if (route.equals("/jobs/" + id + "/cancel")) {
                cancels.incrementAndGet();
                cancelled = true;
                reply(exchange, 200, job());
            } else if (route.equals("/jobs/" + id + "/log")) {
                JsonObject log = new JsonObject();
                log.addProperty("log", "Fixture log\nNo AI inference");
                reply(exchange, 200, log);
            } else if (route.equals("/jobs/" + id)) {
                polls.incrementAndGet();
                if (failPoll) reply(exchange, 503, JsonParser.parseString("{\"error\":\"Temporarily unavailable\"}").getAsJsonObject());
                else reply(exchange, 200, job());
            } else reply(exchange, 404, JsonParser.parseString("{\"error\":\"Unknown job\"}").getAsJsonObject());
        }
        JsonObject job() {
            JsonObject job = new JsonObject();
            job.addProperty("id", id);
            job.addProperty("status", cancelled ? "cancelled" : complete ? "complete" : "queued");
            job.addProperty("phase", cancelled ? "cancelled" : complete ? "complete" : "inference");
            if (complete && !cancelled) {
                job.addProperty("motion_path", motionPath);
                job.addProperty("frames", 41);
                job.addProperty("root_correction_status", correctionStatus);
                job.addProperty("original_motion_path", originalPath);
                if (pathCapability) { job.addProperty("path_status", "guided"); job.addProperty("path_max_error_m", .156); }
                if (diagnostics) {
                    job.addProperty("diagnostics_status", "complete");
                    job.addProperty("contact_report_url", "https://example.com/untrusted");
                }
            }
            return job;
        }
        private void reply(HttpExchange exchange, int code, JsonObject data) throws IOException {
            byte[] body = data.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(code, body.length);
            exchange.getResponseBody().write(body);
        }
        @Override public void close() {
            release.countDown();
            server.stop(0);
            executor.shutdownNow();
        }
    }
    public static void run(String motionPath) throws Exception {
        var oldBridge=JsonParser.parseString("{\"service\":\"bbs-kimodo\",\"protocol\":1,\"bridge_path\":\"old-test1/bridge/server.py\",\"capabilities\":[\"native_conditions\"]}").getAsJsonObject();
        rejects(()->BridgeCompatibility.requireNative(oldBridge,"http://127.0.0.1:8765"));
        check(BridgeCompatibility.describe(oldBridge).contains("old-test1/bridge/server.py"));
        var currentBridge=oldBridge.deepCopy();currentBridge.addProperty("protocol_revision",4);currentBridge.addProperty("bridge_version","0.7.2");
        var capabilities=new com.google.gson.JsonArray();BridgeCompatibility.REQUIRED.forEach(capabilities::add);currentBridge.add("capabilities",capabilities);
        BridgeCompatibility.requireNative(currentBridge,"http://127.0.0.1:8777");checks++;
        currentBridge.addProperty("weights_ready",false);rejects(()->BridgeCompatibility.requireReady(currentBridge));
        var nativeHealth = JsonParser.parseString("{\"service\":\"bbs-kimodo-native-editor\",\"protocol\":1,\"rig\":\"star-3.6-welded-thick\",\"editor_port\":18080}").getAsJsonObject();
        check(MotionServiceClient.validateNativeEditorHealth(nativeHealth) == nativeHealth);
        for (String field : new String[]{"protocol", "editor_port"}) {
            for (String invalid : new String[]{"null", "true", "\"1\"", "1.5", "-1", "65536"}) {
                var bad = nativeHealth.deepCopy(); bad.add(field, JsonParser.parseString(invalid));
                rejects(() -> MotionServiceClient.validateNativeEditorHealth(bad));
            }
        }
        var nativeExport = new JsonObject(); nativeExport.addProperty("schema", "bbs-kimodo-editor-export/1");
        nativeExport.addProperty("id", "a".repeat(32)); nativeExport.addProperty("motion_path", Path.of(motionPath).toAbsolutePath().toString());
        nativeExport.addProperty("frames", 180); nativeExport.addProperty("fps", 30); nativeExport.addProperty("motion_sha256", "b".repeat(64));
        check(MotionServiceClient.validateNativeEditorExport(nativeExport) == nativeExport);
        for (String invalid : new String[]{"null", "true", "\"30\"", "0", "-1", "1e1000"}) {
            var bad = nativeExport.deepCopy(); bad.add("fps", JsonParser.parseString(invalid));
            rejects(() -> MotionServiceClient.validateNativeEditorExport(bad));
        }
        for (String invalid : new String[]{"1", "1801", "2.5", "\"180\""}) {
            var bad = nativeExport.deepCopy(); bad.add("frames", JsonParser.parseString(invalid));
            rejects(() -> MotionServiceClient.validateNativeEditorExport(bad));
        }
        for (String field : new String[]{"schema", "id", "motion_path", "motion_sha256"}) {
            var bad = nativeExport.deepCopy(); bad.addProperty(field, "invalid");
            rejects(() -> MotionServiceClient.validateNativeEditorExport(bad));
        }
        var progressJob = JsonParser.parseString("{\"id\":\"" + "c".repeat(32)
            + "\",\"status\":\"running\",\"phase\":\"inference\",\"progress\":0.42}").getAsJsonObject();
        check(MotionServiceClient.Job.parse(progressJob, "c".repeat(32)).progress() == -1);
        progressJob.remove("progress"); progressJob.addProperty("phase", "retargeting");
        check(MotionServiceClient.Job.parse(progressJob, "c".repeat(32)).progress() == -1);
        progressJob.addProperty("phase","sampling");
        progressJob.add("progress_detail",JsonParser.parseString("{\"schema\":\"bbs-kimodo-progress/1\",\"candidate\":2,\"candidates\":3,\"segment\":1,\"segments\":2,\"completed\":21,\"total\":50}"));
        var measured=MotionServiceClient.Job.parse(progressJob,"c".repeat(32));
        check(measured.progress()==.42 && measured.detail().candidate()==2 && measured.detail().segments()==2);
        progressJob.addProperty("phase","postprocessing");
        check(MotionServiceClient.Job.parse(progressJob,"c".repeat(32)).progress()==-1);
        progressJob.addProperty("phase","sampling");
        progressJob.getAsJsonObject("progress_detail").addProperty("completed",51);
        check(MotionServiceClient.Job.parse(progressJob,"c".repeat(32)).progress()==-1);
        progressJob.getAsJsonObject("progress_detail").addProperty("completed",0);
        check(MotionServiceClient.Job.parse(progressJob,"c".repeat(32)).progress()==0);
        progressJob.addProperty("status","cancelled");
        check(MotionServiceClient.Job.parse(progressJob,"c".repeat(32)).progress()==-1);
        JsonObject continuation = new JsonObject(); continuation.addProperty("transition_seconds", .8);
        var continued = new MotionServiceClient.Request("continue", 2, 42, 50, false, 2, null, null, continuation);
        continuation.addProperty("transition_seconds", 0);
        check(continued.continuation().get("transition_seconds").getAsDouble() == .8);
        continued.continuation().addProperty("transition_seconds", 2);
        check(continued.continuation().get("transition_seconds").getAsDouble() == .8);
        for (String invalid : new String[]{"true", "null", "\".8\"", "-0.1", "2.01", "1e1000"}) {
            var bad = JsonParser.parseString("{\"transition_seconds\":" + invalid + "}").getAsJsonObject();
            rejects(() -> new MotionServiceClient.Request("continue", 2, 42, 50, false, 2, null, null, bad));
        }
        try (Fixture service = new Fixture(motionPath)) {
            GenerationTask task = new GenerationTask();
            task.start(service.client(), continued); await(() -> !task.snapshot().inFlight());
            check(task.snapshot().state().equals("failed") && service.submits.get() == 0);
            service.continuationCapability = true;
            task.start(service.client(), continued); await(() -> !task.snapshot().inFlight());
            check(task.snapshot().state().equals("failed") && service.submits.get() == 0);
            check(task.snapshot().error().contains("adjust continuation transition"));
            service.transitionCapability = service.complete = true;
            task.start(service.client(), continued); await(() -> !task.snapshot().inFlight());
            check(task.snapshot().state().equals("complete"));
            check(service.submitted.getAsJsonObject("continuation").get("transition_seconds").getAsDouble() == .8);
            service.postprocess = true;
            task.start(service.client(), continued); await(() -> !task.snapshot().inFlight());
            check(task.snapshot().state().equals("failed") && service.submits.get() == 1);
        }
        // Strict response metadata: rounded/clamped durations, zero, and tampering.
        var motion = JsonParser.parseString(java.nio.file.Files.readString(Path.of(motionPath))).getAsJsonObject();
        int size = motion.getAsJsonArray("frames").size();
        for (int i=0; i<size; i++) motion.getAsJsonArray("frames").get(i).getAsJsonObject().addProperty("tick", i * 20D / 30D);
        JsonObject meta = new JsonObject(); meta.addProperty("snapshot_sha256", "a".repeat(64)); meta.addProperty("join_tick", 6);
        meta.addProperty("added_frames", size);
        JsonObject report = new JsonObject(); report.addProperty("join_root_distance_pixels", 0); report.addProperty("max_rotation_error_degrees", 0);
        meta.add("report", report); motion.add("continuation", meta);
        check(MotionClip.parse(motion.toString()).continuation().transitionSeconds() == 10D / 30D);
        for (double seconds : new double[]{0, .001, .8, 2}) {
            int count = seconds == 0 ? 0 : Math.min(size, Math.max(2, (int)Math.floor(seconds*30+.5)));
            meta.addProperty("transition_seconds", seconds);
            JsonObject transition = new JsonObject(); transition.addProperty("requested_seconds", seconds);
            transition.addProperty("frames", count); transition.addProperty("duration_seconds", count / 30D);
            report.add("transition", transition);
            var parsed = MotionClip.parse(motion.toString()).continuation();
            check(parsed.transitionSeconds() == seconds && parsed.transitionFrames() == count);
            transition.addProperty("duration_seconds", count/30D+.1); rejects(() -> MotionClip.parse(motion.toString()));
            transition.addProperty("duration_seconds", count/30D);
            transition.addProperty("requested_seconds", .7); rejects(() -> MotionClip.parse(motion.toString()));
            transition.addProperty("requested_seconds", seconds);
            transition.addProperty("frames", .5); rejects(() -> MotionClip.parse(motion.toString()));
        }

        var points = new java.util.ArrayList<>(java.util.List.of(new ScenePath.Point(0, 0, 0), new ScenePath.Point(4, 0, 1.4)));
        var path = new ScenePath.Request(points, false, null);
        var routed = new MotionServiceClient.Request("path fixture", 4, 42, 50, false, 2, path);
        rejects(() -> new MotionServiceClient.Request("walk", 4, 42, 50, true, 2, path));
        points.clear(); check(path.waypoints().size() == 2);
        try (Fixture service = new Fixture(motionPath)) {
            GenerationTask task = new GenerationTask();
            task.start(service.client(), routed);
            await(() -> !task.snapshot().inFlight());
            check(task.snapshot().state().equals("failed") && service.submits.get() == 0);
            check(task.snapshot().pathErrorMeters() == -1);
            service.pathCapability = service.complete = true;
            task.start(service.client(), routed);
            await(() -> !task.snapshot().inFlight());
            check(task.snapshot().state().equals("complete"));
            check(service.submitted.getAsJsonObject("path").equals(path.json(4)));
            check(!service.submitted.getAsJsonObject("path").has("initial_heading_degrees"));
            check(task.snapshot().pathErrorMeters() == .156);
            service.delaySubmit = true;
            task.start(service.client(), routed);
            check(task.snapshot().pathErrorMeters() == -1);
            check(service.entered.await(3, TimeUnit.SECONDS));
            task.cancel(); service.release.countDown();
            await(() -> !task.snapshot().inFlight());
            check(task.snapshot().state().equals("cancelled") && task.snapshot().pathErrorMeters() == -1);
        }
        check(!new MotionServiceClient.Request("walk", 4, 42, 50).rootCorrection());
        var nativeRequest = new MotionServiceClient.Request("native strip",4,42,50,false,.1,null,null,null,new JsonObject(),null);
        check(nativeRequest.nativeConditions() != null && !nativeRequest.rootCorrection());
        for (double offset : new double[]{Double.NaN, Double.POSITIVE_INFINITY, .09, 8.01})
            rejects(() -> new MotionServiceClient.Request("walk", 4, 42, 50, true, offset));
        try (Fixture service = new Fixture(motionPath)) {
            GenerationTask task = new GenerationTask();
            var corrected = new MotionServiceClient.Request("corrected fixture", 4, 42, 50, true, .5);
            task.start(service.client(), corrected);
            await(() -> !task.snapshot().inFlight());
            check(task.snapshot().state().equals("failed"));
            check(task.snapshot().error().contains("root correction"));
            check(service.submits.get() == 0);
            service.rootCapability = true; service.complete = true;
            service.correctionStatus = "applied"; service.originalPath = motionPath;
            task.start(service.client(), corrected);
            await(() -> !task.snapshot().inFlight());
            check(task.snapshot().state().equals("complete"));
            check(service.submitted.get("root_correction").getAsBoolean());
            check(service.submitted.get("max_root_offset").getAsDouble() == .5);
            check(task.snapshot().correctionStatus().equals("applied"));
            check(task.snapshot().originalPath().equals(motionPath));
            for (String state : new String[]{"missing_contact_labels", "no_eligible_ankle_contact", "no_joint_improvement", "unavailable"}) {
                service.correctionStatus = state;
                task.start(service.client(), corrected);
                await(() -> !task.snapshot().inFlight());
                check(task.snapshot().correctionStatus().equals(state));
            }
            service.delaySubmit = true;
            task.start(service.client(), corrected);
            check(task.snapshot().originalPath().isEmpty());
            check(task.snapshot().correctionStatus().isEmpty());
            check(service.entered.await(3, TimeUnit.SECONDS));
            task.cancel(); service.release.countDown();
            await(() -> !task.snapshot().inFlight());
            check(task.snapshot().state().equals("cancelled"));
            check(task.snapshot().originalPath().isEmpty() && task.snapshot().correctionStatus().isEmpty());
        }
        try (Fixture service = new Fixture(motionPath)) {
            GenerationTask task = new GenerationTask();
            check(task.contactReport().isCompletedExceptionally());
            service.complete = true;
            task.start(service.client(), new MotionServiceClient.Request("report fixture", 4, 42, 50));
            await(() -> !task.snapshot().inFlight());
            check(task.snapshot().state().equals("complete"));
            try { task.contactReport().get(5, TimeUnit.SECONDS); throw new AssertionError("Old bridge report accepted"); }
            catch (java.util.concurrent.ExecutionException expected) {
                check(MotionServiceClient.errorMessage(expected).contains("Contact report unavailable"));
            }
            service.diagnostics = true;
            var uri = task.contactReport().get(5, TimeUnit.SECONDS);
            check(uri.getHost().equals("127.0.0.1"));
            check(uri.getPort() == service.server.getAddress().getPort());
            check(uri.getPath().equals("/jobs/" + task.snapshot().id() + "/contact-report"));
            service.cancelled = true;
            try { task.contactReport().get(5, TimeUnit.SECONDS); throw new AssertionError("Cancelled task report accepted"); }
            catch (java.util.concurrent.ExecutionException expected) { checks++; }
        }
        try (Fixture service = new Fixture(motionPath)) {
            service.weights = false;
            GenerationTask task = new GenerationTask();
            task.start(service.client(), new MotionServiceClient.Request("walk", 4, 42, 50));
            await(() -> !task.snapshot().inFlight());
            check(task.snapshot().state().equals("failed"));
            check(task.snapshot().error().contains("model_assets.py"));
            check(service.submits.get() == 0);
        }
        for (String address : new String[] {"https://127.0.0.1:8765", "http://example.com:8765", "http://127.0.0.1",
            "http://127.0.0.1:8765/jobs", "http://user@127.0.0.1:8765", "http://127.0.0.1:8765?x=1"})
            rejects(() -> new MotionServiceClient(address));
        rejects(() -> new MotionServiceClient.Request(" ", 4, 42, 50));
        rejects(() -> new MotionServiceClient.Request("walk", Double.NaN, 42, 50));
        // User-facing durations are whole BBS ticks (20 Hz), not whole 30 FPS model frames.
        check(new MotionServiceClient.Request("walk", 1D / 20D, 42, 50).duration() == 1D / 20D);
        check(new MotionServiceClient.Request("walk", 3600, 42, 50).duration() == 3600D);
        rejects(() -> new MotionServiceClient.Request("walk", 1D / 30D, 42, 50));
        rejects(() -> new MotionServiceClient.Request("walk", 3601, 42, 50));
        rejects(() -> new MotionServiceClient.Request("walk", 4, -1, 50));
        rejects(() -> new MotionServiceClient.Request("walk", 4, 42, 201));
        MotionServiceClient.Request request = new MotionServiceClient.Request("  fixture, not AI  ", 4, 42, 50);
        check(request.prompt().equals("fixture, not AI"));
        rejects(() -> MotionServiceClient.Job.parse(JsonParser.parseString("{\"id\":\"bad\",\"status\":\"complete\"}").getAsJsonObject(), "a".repeat(32)));
        rejects(() -> MotionServiceClient.Job.parse(JsonParser.parseString("{\"id\":\"" + "a".repeat(32) + "\",\"status\":\"complete\"}").getAsJsonObject(), "a".repeat(32)));
        try (Fixture service = new Fixture(motionPath)) {
            check(service.client().health().get(5, TimeUnit.SECONDS).get("torch_installed").getAsBoolean());
            GenerationTask task = new GenerationTask();
            task.start(service.client(), request);
            await(() -> !task.snapshot().inFlight());
            check(task.snapshot().active());
            check(service.submits.get() == 1);
            check(service.submitted.get("duration").getAsInt() == 4 && service.submitted.get("seed").getAsInt() == 42);
            check(!service.submitted.get("root_correction").getAsBoolean());
            check(service.submitted.get("max_root_offset").getAsDouble() == 2.);
            try { task.start(service.client(), request); throw new AssertionError("Duplicate task accepted"); }
            catch (IllegalStateException expected) { checks++; }
            check(task.log().get(5, TimeUnit.SECONDS).contains("No AI inference"));
            service.complete = true;
            await(() -> { task.tick(); return task.snapshot().state().equals("complete"); });
            check(!task.snapshot().active() && task.snapshot().frames() == 41);
            check(MotionClip.read(Path.of(task.snapshot().path())).frames().size() == 41);
            check(service.polls.get() >= 1);
            // A completed task can be replaced; imported actor state is still separate.
            service.complete = false;
            task.start(service.client(), request);
            await(() -> !task.snapshot().inFlight());
            task.cancel();
            await(() -> { task.tick(); return !task.snapshot().active(); });
            check(task.snapshot().state().equals("cancelled") && task.snapshot().path().isEmpty());
            check(service.cancels.get() == 1);
        }
        try (Fixture service = new Fixture(motionPath)) {
            service.torch = false;
            GenerationTask task = new GenerationTask();
            task.start(service.client(), request);
            await(() -> !task.snapshot().inFlight());
            check(task.snapshot().state().equals("failed") && task.snapshot().error().contains("PyTorch"));
            check(service.submits.get() == 0);
            service.torch = true;
            service.dependencies = false;
            task.start(service.client(), request);
            await(() -> !task.snapshot().inFlight());
            check(task.snapshot().state().equals("failed") && task.snapshot().error().contains("transformers"));
            check(service.submits.get() == 0);
            service.dependencies = true;
            service.incompatible = true;
            task.start(service.client(), request);
            await(() -> !task.snapshot().inFlight());
            check(task.snapshot().state().equals("failed"));
            check(service.submits.get() == 0);
        }
        try (Fixture service = new Fixture(motionPath)) {
            service.closeHealthOnce = true;
            GenerationTask task = new GenerationTask();
            task.start(service.client(), request);
            await(() -> !task.snapshot().inFlight());
            check(task.snapshot().active());
            check(service.healthRequests.get() == 2 && service.submits.get() == 1);
            task.cancel();
            await(() -> { task.tick(); return !task.snapshot().active(); });
        }
        try (Fixture service = new Fixture(motionPath)) {
            service.delayHealth = true;
            GenerationTask task = new GenerationTask();
            task.start(service.client(), request);
            check(service.entered.await(3, TimeUnit.SECONDS));
            task.cancel();
            service.release.countDown();
            await(() -> !task.snapshot().inFlight());
            check(task.snapshot().state().equals("cancelled"));
            check(service.submits.get() == 0);
        }
        try (Fixture service = new Fixture(motionPath)) {
            service.delaySubmit = true;
            service.complete = true;
            GenerationTask task = new GenerationTask();
            task.start(service.client(), request);
            check(service.entered.await(3, TimeUnit.SECONDS));
            task.cancel();
            service.release.countDown();
            await(() -> !task.snapshot().inFlight());
            check(task.snapshot().state().equals("cancelled") && task.snapshot().path().isEmpty());
            check(service.submits.get() == 1);
        }
        try (Fixture service = new Fixture(motionPath)) {
            service.rejectSubmit = true;
            GenerationTask task = new GenerationTask();
            task.start(service.client(), request);
            await(() -> !task.snapshot().inFlight());
            check(task.snapshot().state().equals("failed") && task.snapshot().error().contains("409"));
            service.rejectSubmit = false;
            task.start(service.client(), request);
            await(() -> !task.snapshot().inFlight());
            service.failPoll = true;
            await(() -> { task.tick(); return task.snapshot().error().contains("503"); });
            check(task.snapshot().active() && !task.snapshot().id().isEmpty());
            service.failPoll = false;
            task.cancel();
            await(() -> { task.tick(); return !task.snapshot().active(); });
            check(task.snapshot().state().equals("cancelled"));
        }
        var timeline = new PromptTimeline.Request(java.util.List.of(new PromptTimeline.Segment(2, "Walk."), new PromptTimeline.Segment(4, "Stand.")));
        var timed = new MotionServiceClient.Request("Walk.", 4, 42, 50, false, 2., null, timeline);
        try (Fixture service = new Fixture(motionPath)) {
            GenerationTask task = new GenerationTask(); task.start(service.client(), timed);
            await(() -> !task.snapshot().inFlight());
            check(task.snapshot().state().equals("failed") && service.submits.get() == 0);
            check(task.snapshot().error().contains("timed prompts"));
            service.timelineCapability = true; service.postprocess = true; task.start(service.client(), timed);
            await(() -> !task.snapshot().inFlight());
            check(task.snapshot().state().equals("failed") && service.submits.get() == 0);
            check(task.snapshot().error().contains("--no-postprocess"));
            service.postprocess = false; task.start(service.client(), timed);
            await(() -> !task.snapshot().inFlight());
            check(service.submits.get() == 1 && service.submitted.getAsJsonArray("segments").equals(timeline.json(4)));
            task.cancel(); await(() -> { task.tick(); return !task.snapshot().active(); });
            check(task.snapshot().state().equals("cancelled"));
        }
        var nativePayload = new JsonObject(); nativePayload.addProperty("fixture", "immutable native conditions");
        var conditioned = new MotionServiceClient.Request("condition fixture",2,42,50,false,2,null,null,null,nativePayload);
        nativePayload.addProperty("fixture", "changed after capture");
        check(conditioned.nativeConditions().get("fixture").getAsString().equals("immutable native conditions"));
        conditioned.nativeConditions().addProperty("fixture", "accessor mutation");
        check(conditioned.nativeConditions().get("fixture").getAsString().equals("immutable native conditions"));
        try (Fixture service = new Fixture(motionPath)) {
            GenerationTask task = new GenerationTask(); task.start(service.client(), conditioned);
            await(() -> !task.snapshot().inFlight());
            check(task.snapshot().state().equals("failed") && service.submits.get()==0 && task.snapshot().error().contains("0.5.2"));
            service.nativeCapability=true; service.postprocess=true; task.start(service.client(), conditioned);
            await(() -> !task.snapshot().inFlight());
            check(task.snapshot().state().equals("failed") && service.submits.get()==0 && task.snapshot().error().contains("--no-postprocess"));
            service.postprocess=false; task.start(service.client(), conditioned);
            await(() -> !task.snapshot().inFlight());
            check(service.submitted.getAsJsonObject("native_conditions").equals(conditioned.nativeConditions()));
            task.cancel(); await(() -> { task.tick(); return !task.snapshot().active(); });
        }
        System.out.println("BBS_KIMODO_SERVICE_REGRESSION_OK " + checks);
    }
}

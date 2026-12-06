package com.waitye.bbskimodo;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Retains the service task across editor section rebuilds. Never edits an actor. */
public final class GenerationTask {
    public record Snapshot(String id, String state, String phase, String error, String path, int frames,
                           boolean active, boolean inFlight, long elapsedSeconds, String correctionStatus, String originalPath,
                           double pathErrorMeters, double progress, String manifestPath,GenerationProgressDetail detail) {}
    private MotionServiceClient client;
    private String id = "", state = "idle", phase = "", error = "", path = "";
    private String correctionStatus = "", originalPath = "";
    private String manifestPath = "";
    private boolean candidateRequest;
    private int frames;
    private double progress=-1;
    private GenerationProgressDetail detail;
    private double pathErrorMeters = -1;
    private boolean inFlight, cancelRequested, submissionAttempted;
    private long started, finished, nextPoll;

    public synchronized Snapshot snapshot() {
        return new Snapshot(id, state, phase, error, path, frames, active(), inFlight,
            started == 0 ? 0 : Math.max(0, ((finished == 0 ? System.nanoTime() : finished) - started) / 1_000_000_000),
            correctionStatus, originalPath, pathErrorMeters, progress,manifestPath,detail);
    }
    private boolean active() {
        return java.util.Set.of("submitting", "unknown", "queued", "running", "cancelling").contains(state);
    }
    public synchronized void start(MotionServiceClient service, MotionServiceClient.Request request) {
        if (active() || inFlight) throw new IllegalStateException("A generation task is already active");
        client = service;
        id = UUID.randomUUID().toString().replace("-", "");
        state = "submitting";
        phase = "submitting";
        error = path = "";
        correctionStatus = originalPath = "";
        manifestPath=""; candidateRequest=request.options()!=null;
        frames = 0;
        progress = -1;detail=null;
        pathErrorMeters = -1;
        cancelRequested = false;
        submissionAttempted = false;
        finished = 0;
        started = System.nanoTime();
        receive(service.health().thenCompose(data -> {
            synchronized (this) {
                if (cancelRequested) return CompletableFuture.completedFuture(
                    new MotionServiceClient.Job(id, "cancelled", "cancelled", "", "", 0));
            }
            if(request.options()!=null || request.nativeConditions()!=null && request.nativeConditions().has("target_profile"))
                BridgeCompatibility.requireNative(data,service.endpoint());
            if(request.options()!=null) request.options().requireCapabilities(data);
            if (!data.has("torch_installed") || !data.get("torch_installed").getAsBoolean())
                throw new MotionServiceClient.ServiceException(400, "Bridge Python has no PyTorch; select an inference environment");
            if (data.has("dependencies_ready") && !data.get("dependencies_ready").getAsBoolean())
                throw new MotionServiceClient.ServiceException(400,
                    "Bridge dependencies unavailable: " + MotionServiceClient.string(data, "environment_error"));
            if (data.has("weights_ready") && !data.get("weights_ready").getAsBoolean())
                throw new MotionServiceClient.ServiceException(400,
                    "Bridge model weights unavailable: " + MotionServiceClient.string(data, "weights_error"));
            if (request.rootCorrection() && (!data.has("capabilities") || !data.getAsJsonArray("capabilities")
                .contains(new com.google.gson.JsonPrimitive("root_correction"))))
                throw new MotionServiceClient.ServiceException(400, "Update the bridge to use root correction");
            if (request.path() != null && (!data.has("capabilities") || !data.getAsJsonArray("capabilities")
                .contains(new com.google.gson.JsonPrimitive("path_constraints"))))
                throw new MotionServiceClient.ServiceException(400, "Update the bridge to use path control");
            if (request.segments() != null && (!data.has("capabilities") || !data.getAsJsonArray("capabilities")
                .contains(new com.google.gson.JsonPrimitive("timed_prompts"))))
                throw new MotionServiceClient.ServiceException(400, "Update the bridge to use timed prompts");
            if (request.options()==null && request.segments() != null && data.has("postprocess_enabled") && data.get("postprocess_enabled").getAsBoolean())
                throw new MotionServiceClient.ServiceException(400, "Timed prompts require --no-postprocess; native segment postprocessing changes frame count");
            if (request.continuation() != null) {
                if (!data.has("capabilities") || !data.getAsJsonArray("capabilities").contains(new com.google.gson.JsonPrimitive("motion_continuation")))
                    throw new MotionServiceClient.ServiceException(400, "Update bridge to use continuation");
                if (request.continuation().has("transition_seconds") && (!data.has("capabilities") || !data.getAsJsonArray("capabilities").contains(new com.google.gson.JsonPrimitive("continuation_transition"))))
                    throw new MotionServiceClient.ServiceException(400, "Update bridge to adjust continuation transition");
                if (request.options()==null && data.has("postprocess_enabled") && data.get("postprocess_enabled").getAsBoolean())
                    throw new MotionServiceClient.ServiceException(400, "Continuation requires --no-postprocess");
            }
            if (request.nativeConditions() != null) {
                if(request.nativeConditions().has("target_profile") && (!data.has("capabilities") || !data.getAsJsonArray("capabilities").contains(new com.google.gson.JsonPrimitive("target_profile_contract_v1"))))
                    throw new MotionServiceClient.ServiceException(400,"Bridge 缺少目标骨架 profile 契约能力 target_profile_contract_v1，请更新 Bridge 后重试");
                if(request.nativeConditions().has("local_protection") && (!data.has("capabilities") || !data.getAsJsonArray("capabilities").contains(new com.google.gson.JsonPrimitive("local_channel_protection"))))
                    throw new MotionServiceClient.ServiceException(400,"Bridge 缺少肢体冻结能力 local_channel_protection，请更新 Bridge 后重试");
                if (!data.has("capabilities") || !data.getAsJsonArray("capabilities").contains(new com.google.gson.JsonPrimitive("native_conditions")))
                    throw new MotionServiceClient.ServiceException(400, "Update bridge/server.py to 0.5.2 for native pose/root conditions");
                if (request.options()==null && data.has("postprocess_enabled") && data.get("postprocess_enabled").getAsBoolean())
                    throw new MotionServiceClient.ServiceException(400, "Native conditions require --no-postprocess");
            }
            synchronized (this) { submissionAttempted = true; }
            return service.submit(id, request);
        }), true);
    }
    public synchronized void tick() {
        if (!active() || inFlight || System.nanoTime() < nextPoll) return;
        receive(cancelRequested ? client.cancel(id) : client.poll(id), false);
    }
    public synchronized void cancel() {
        if (!active()) return;
        cancelRequested = true;
        state = "cancelling";
        phase = "stopping";progress=-1;detail=null;
        nextPoll = 0;
        tick();
    }
    public synchronized CompletableFuture<String> log() {
        if (client == null || id.isEmpty()) return CompletableFuture.completedFuture("No generation task");
        return client.log(id);
    }
    public synchronized CompletableFuture<java.net.URI> contactReport() {
        if (client == null || !state.equals("complete"))
            return CompletableFuture.failedFuture(new IllegalStateException("Contact report unavailable; update the bridge or inspect the task log"));
        return client.contactReport(id);
    }
    private void receive(CompletableFuture<MotionServiceClient.Job> request, boolean submission) {
        inFlight = true;
        request.whenComplete((job, failure) -> {
            synchronized (this) {
                inFlight = false;
                nextPoll = System.nanoTime() + (failure == null ? 1 : 5) * 1_000_000_000L;
                if (failure != null) {
                    progress=-1;detail=null;
                    error = MotionServiceClient.errorMessage(failure);
                    Throwable cause = failure;
                    while (cause.getCause() != null) cause = cause.getCause();
                    if (submission && (!submissionAttempted || cause instanceof MotionServiceClient.ServiceException))
                        state = cancelRequested ? "cancelled" : "failed";
                    else if (submission) state = "unknown";
                    else if (cause instanceof MotionServiceClient.ServiceException service && service.code == 404) state = "failed";
                    phase=active()?"reconnecting":state;
                    if (!active()) finished = System.nanoTime();
                    return;
                }
                error = job.error();
                state = job.status();
                phase = job.phase();
                manifestPath=job.manifestPath();
                if (cancelRequested && state.equals("complete") && !candidateRequest) {
                    state = "cancelled";
                    path = "";
                    correctionStatus = originalPath = "";
                    pathErrorMeters = -1;
                } else {
                    path = job.motionPath();
                    frames = job.frames();
                    correctionStatus = job.correctionStatus();
                    originalPath = job.originalPath();
                    pathErrorMeters = job.pathErrorMeters();
                }
                progress=Double.isFinite(job.progress())?job.progress():-1;
                detail=job.detail();
                if(state.equals("cancelled") || state.equals("failed")) {phase=state;progress=-1;detail=null;}
                if(cancelRequested && job.active()) {state="cancelling";phase="stopping";progress=-1;detail=null;}
                if (cancelRequested && job.active() && !state.equals("cancelling")) nextPoll = 0;
                if (!active()) finished = System.nanoTime();
            }
        });
    }
}

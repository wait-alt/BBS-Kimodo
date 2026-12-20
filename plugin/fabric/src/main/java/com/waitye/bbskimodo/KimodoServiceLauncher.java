package com.waitye.bbskimodo;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.*;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Direct offline Python launch. Only child processes launched by this class are owned. */
final class KimodoServiceLauncher {
    private static final long MAX_LAUNCHER_CONFIG_BYTES = 64 * 1024;
    private static final Map<String, Process> CHILDREN = new HashMap<>();
    private static final Map<String, CompletableFuture<Result>> STARTS = new HashMap<>();
    private static volatile boolean shuttingDown;
    record Result(String endpoint, URI page, String message) {}
    // Snapshot on the UI thread: settings edited during startup must not change the command/log.
    record Config(Path root, String python, int webPort) {}
    record ProjectRootCheck(Path root, List<String> missing) {
        boolean valid() { return root != null && missing.isEmpty(); }
    }
    static Path root() { return Path.of(KimodoSettings.projectRoot.get().strip()).toAbsolutePath().normalize(); }
    static Path log(boolean editor) { return log(root(), editor); }
    private static Path log(Path root, boolean editor) { return root.resolve("runtime/launcher-" + (editor ? "editor" : "bridge") + ".log"); }

    static Optional<Path> existingProjectDirectory(String input) {
        if (input == null || input.isBlank()) return Optional.empty();
        try {
            Path root = Path.of(input.strip()).toAbsolutePath().normalize();
            return Files.isDirectory(root) ? Optional.of(root) : Optional.empty();
        } catch (InvalidPathException error) {
            return Optional.empty();
        }
    }

    static ProjectRootCheck inspectProjectRoot(String input) {
        if (input == null || input.isBlank()) return new ProjectRootCheck(null, List.of());
        Path root;
        try { root = Path.of(input.strip()).toAbsolutePath().normalize(); }
        catch (InvalidPathException error) { return new ProjectRootCheck(null, List.of()); }
        if (!Files.isDirectory(root)) return new ProjectRootCheck(root, List.of("目录不存在：" + root));

        List<String> missing = new ArrayList<>();
        for (String relative : List.of("bridge/server.py", "bridge/studio_server.py",
            "kimodo-main/kimodo/scripts/generate.py", "studio/dist/index.html")) {
            if (!Files.isRegularFile(root.resolve(relative))) missing.add(relative);
        }
        try {
            Path models = modelsDirectory(root);
            if (!Files.isDirectory(models)) missing.add("模型目录不存在：" + models);
        } catch (Exception error) {
            missing.add("无法读取 config/launcher.json：" + error.getMessage());
        }
        return new ProjectRootCheck(root, List.copyOf(missing));
    }

    static Optional<Path> detectPython(Path root) {
        for (Path candidate : List.of(
            root.resolve("runtime/python/python.exe"),
            root.resolve(".venv-kimodo/Scripts/python.exe"))) {
            if (Files.isRegularFile(candidate)) return Optional.of(candidate.toAbsolutePath().normalize());
        }
        return Optional.empty();
    }

    private static Path resolvePython(Path root, String configured) {
        if (configured != null && !configured.isBlank()) {
            Path path = Path.of(configured.strip());
            return path.isAbsolute() ? path.normalize() : root.resolve(path).normalize();
        }
        return detectPython(root).orElse(root.resolve("runtime/python/python.exe"));
    }

    private static Path modelsDirectory(Path root) throws Exception {
        Path models = root.resolve("runtime/models");
        Path launcher = root.resolve("config/launcher.json");
        if (Files.isRegularFile(launcher)) {
            if (Files.size(launcher) > MAX_LAUNCHER_CONFIG_BYTES)
                throw new IllegalArgumentException("config/launcher.json 超过 64 KiB");
            JsonObject settings = JsonParser.parseString(Files.readString(launcher).replace("\uFEFF", "")).getAsJsonObject();
            if (settings.has("models_dir")) models = root.resolve(settings.get("models_dir").getAsString());
        }
        return models.normalize();
    }

    static URI launchEndpoint(boolean editor, String address) {
        URI uri = URI.create(new MotionServiceClient(address).endpoint());
        // Migrate the original editor default; preserve custom Studio control ports.
        return editor && uri.getPort() == 8766 ? URI.create("http://127.0.0.1:8768") : uri;
    }
    static CompletableFuture<Result> start(boolean editor, String address) {
        if (shuttingDown) return CompletableFuture.failedFuture(new IllegalStateException("Kimodo is shutting down"));
        try {
            return start(editor, address, new Config(root(), KimodoSettings.pythonPath.get().strip(), KimodoSettings.editorWebPort.get()));
        } catch (Exception error) { return CompletableFuture.failedFuture(error); }
    }
    static CompletableFuture<Result> start(boolean editor, String address, Config config) {
        try {
            if (shuttingDown) throw new IllegalStateException("Kimodo is shutting down");
            URI uri = launchEndpoint(editor, address);
            Config launchConfig = editor && config.webPort() == 18080
                ? new Config(config.root(), config.python(), 18090) : config;
            String key = editor + "@" + uri;
            synchronized (STARTS) {
                var pending = STARTS.get(key);
                if (pending != null) return pending;
                var future = CompletableFuture.supplyAsync(() -> launch(editor, uri, launchConfig));
                STARTS.put(key, future);
                future.whenComplete((result, error) -> {
                    synchronized (STARTS) { STARTS.remove(key, future); }
                });
                return future;
            }
        } catch (Exception error) { return CompletableFuture.failedFuture(error); }
    }

    static void registerOwnedProcess(String endpoint, Process process) {
        synchronized (CHILDREN) {
            if (shuttingDown) {
                process.destroyForcibly();
                throw new IllegalStateException("Kimodo is shutting down");
            }
            CHILDREN.put(endpoint, process);
        }
    }

    static void stopOwnedServices() {
        shuttingDown = true;
        List<Process> children;
        synchronized (CHILDREN) {
            children = List.copyOf(CHILDREN.values());
            CHILDREN.clear();
        }
        for (Process child : children) {
            List<ProcessHandle> descendants = child.toHandle().descendants().toList();
            for (int index = descendants.size() - 1; index >= 0; index--) descendants.get(index).destroy();
            child.destroy();
        }
        for (Process child : children) {
            try {
                if (!child.waitFor(2, TimeUnit.SECONDS)) child.destroyForcibly();
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                child.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
                child.destroyForcibly();
                break;
            }
        }
    }
    private static Result launch(boolean editor, URI uri, Config config) {
        Path log = log(config.root(), editor);
        try {
            var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(2)).build();
            JsonObject existing;
            try { existing = probe(client, uri, editor); }
            catch (HttpTimeoutException initializing) {
                synchronized (CHILDREN) {
                    var child = CHILDREN.get(uri.toString());
                    if (child == null || !child.isAlive())
                        throw new IllegalArgumentException("服务端口已连接但未响应，可能正在初始化；请稍后重试：" + uri, initializing);
                }
                existing = null;
            }
            if (existing != null) return ready(client, uri, editor, existing, "复用现有服务");
            Process process;
            synchronized (CHILDREN) {
                if (shuttingDown) throw new IllegalStateException("Kimodo is shutting down");
                process = CHILDREN.get(uri.toString());
                if (process == null || !process.isAlive()) {
                    if (editor) {
                        if (config.webPort() < 1024 || config.webPort() > 65535 || config.webPort() == uri.getPort())
                            throw new IllegalArgumentException("网页端口须为 1024–65535，且不能与控制端口相同");
                        try (var socket = new Socket()) {
                            socket.connect(new InetSocketAddress("127.0.0.1", config.webPort()), 500);
                            throw new IllegalArgumentException("网页端口已被占用：" + config.webPort() + "；请使用该网页对应的控制地址，或修改网页端口");
                        } catch (ConnectException free) { /* No listener. */ }
                    }
                    List<String> args = command(editor, uri, config);
                    Files.createDirectories(log.getParent());
                    var builder = new ProcessBuilder(args).directory(config.root().toFile()).redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
                    var env = builder.environment();
                    env.put("TEXT_ENCODER_DEVICE", "cpu"); env.put("TEXT_ENCODER_MODE", "local");
                    env.put("HF_HUB_OFFLINE", "1"); env.put("TRANSFORMERS_OFFLINE", "1");
                    env.remove("PYTHONHOME"); env.put("PYTHONNOUSERSITE", "1"); env.put("PYTHONUTF8", "1");
                    env.put("PYTHONPATH", config.root().resolve("kimodo-main") + java.io.File.pathSeparator + config.root().resolve("bridge"));
                    process = builder.start();
                    registerOwnedProcess(uri.toString(), process);
                }
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
            while (System.nanoTime() < deadline) {
                if (!process.isAlive()) throw new IllegalArgumentException("服务退出（退出码 " + process.exitValue() + "），日志：" + log);
                JsonObject health;
                // Python binds the control socket before loading the local models.
                // A bound socket does not mean /health can respond yet.
                try { health = probe(client, uri, editor); }
                catch (HttpTimeoutException initializing) { health = null; }
                if (health != null) return ready(client, uri, editor, health, "服务已启动；日志：" + log);
                Thread.sleep(1000);
            }
            throw new IllegalArgumentException("服务仍在初始化，尚未确认就绪；稍后再次点击可继续检查，不会重复启动。日志：" + log);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt(); throw new CompletionException(error);
        } catch (Exception error) { throw new CompletionException(error); }
    }
    static List<String> command(boolean editor, URI uri, Config config) throws Exception {
        Path root = config.root();
        Path python = resolvePython(root, config.python());
        Path script = root.resolve(editor ? "bridge/studio_server.py" : "bridge/server.py");
        if (!Files.isRegularFile(python) || !Files.isRegularFile(script))
            throw new IllegalArgumentException("请设置包含 bridge 的 Kimodo 工程目录和 Python 可执行文件路径：" + root);
        if (editor && !Files.isRegularFile(root.resolve("studio/dist/index.html")))
            throw new IllegalArgumentException("缺少 Studio 网页构建文件：" + root.resolve("studio/dist/index.html") + "；请补齐配套 Studio 网页文件");
        Path models = modelsDirectory(root);
        if (!Files.isDirectory(models)) throw new IllegalArgumentException("本地模型目录不存在：" + models);
        List<String> args = new ArrayList<>(List.of(python.toString(), "-B", script.toString(), "--kimodo-root",
            root.resolve("kimodo-main").toString(), "--models-dir", models.normalize().toString()));
        if (editor) args.addAll(List.of("--data-dir", root.resolve("runtime/studio").toString(),
            "--port", "" + config.webPort(), "--bbs-port", "" + uri.getPort()));
        else args.addAll(List.of("--port", "" + uri.getPort(), "--device", "auto", "--model", "kimodo-soma-rp-v1", "--retarget-mode", "rotations", "--no-postprocess"));
        return args;
    }
    private static Result ready(HttpClient client, URI uri, boolean editor, JsonObject health, String message) throws Exception {
        URI page = null;
        if (editor) {
            page = URI.create("http://127.0.0.1:" + health.get("editor_port").getAsInt() + "/");
            // JDK 17 HttpClient emits Content-Length: 0 even on GET. Viser's
            // WebSocket HTTP parser rejects any Content-Length request header.
            // HttpURLConnection's bodyless GET is compatible with that parser.
            var connection = (HttpURLConnection) page.toURL().openConnection(Proxy.NO_PROXY);
            connection.setConnectTimeout(2000); connection.setReadTimeout(10000);
            connection.setInstanceFollowRedirects(false);
            try {
                int code = connection.getResponseCode();
                if (code != 200) throw new IllegalArgumentException("控制服务在线，但网页不可用：" + page + "（HTTP " + code + "）");
                try (var body = connection.getInputStream()) { body.read(); }
            } finally { connection.disconnect(); }
        }
        return new Result(uri.toString(), page, message + "：" + uri);
    }
    private static JsonObject probe(HttpClient client, URI uri, boolean editor) throws Exception {
        try {
            var response = client.send(HttpRequest.newBuilder(uri.resolve("/health")).timeout(Duration.ofSeconds(3)).GET().build(), HttpResponse.BodyHandlers.ofString());
            var json = JsonParser.parseString(response.body()).getAsJsonObject();
            String expected = editor ? "bbs-kimodo-native-editor" : "bbs-kimodo";
            if (response.statusCode() != 200 || !expected.equals(MotionServiceClient.string(json, "service")))
                throw new IllegalArgumentException("端口已有其他服务，请检查地址：" + uri);
            if (editor) {
                MotionServiceClient.validateNativeEditorHealth(json);
                if (!"kimodo-studio".equals(MotionServiceClient.string(json, "editor")))
                    throw new IllegalArgumentException("该控制地址不是 Studio 新网页。请使用 Studio 控制端口（默认 8768）或其他空闲端口；打开旧网页可使用“打开已连接网页”。");
            } else { BridgeCompatibility.requireNative(json, uri.toString()); BridgeCompatibility.requireReady(json); }
            return json;
        } catch (ConnectException error) { return null; }
        catch (com.google.gson.JsonParseException | IllegalStateException error) {
            throw new IllegalArgumentException("端口响应不是 Kimodo 服务：" + uri, error);
        }
    }
}

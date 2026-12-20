package com.waitye.bbskimodo;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;

/** Loopback tests exercise the real launcher without Minecraft or inference. */
public final class LauncherRegressionChecks {
    private static int checks;
    private static void check(boolean pass) { if (!pass) throw new AssertionError("Launcher check " + checks); checks++; }
    private static void reject(CompletableFuture<?> future, String fragment) throws Exception {
        try { future.get(12, TimeUnit.SECONDS); throw new AssertionError("Launch accepted invalid service"); }
        catch (ExecutionException expected) { check(MotionServiceClient.errorMessage(expected).contains(fragment)); }
    }
    public static void run() throws Exception {
        check(KimodoServiceLauncher.launchEndpoint(true,"http://localhost:8766/").getPort()==8768);
        check(KimodoServiceLauncher.launchEndpoint(true,"http://localhost:8768/").getPort()==8768);
        check(KimodoServiceLauncher.launchEndpoint(false,"http://localhost:8766/").getPort()==8766);
        check(KimodoServiceLauncher.launchEndpoint(false,"http://localhost:8768").getPort()==8768);
        check(KimodoServiceLauncher.launchEndpoint(true,"http://localhost:9876").getPort()==9876);
        var root=Files.createTempDirectory("kimodo launcher test ");
        check(KimodoServiceLauncher.existingProjectDirectory(" ").isEmpty());
        check(KimodoServiceLauncher.existingProjectDirectory(root.resolve("missing").toString()).isEmpty());
        check(KimodoServiceLauncher.existingProjectDirectory(root.toString()).orElseThrow().equals(root.toAbsolutePath().normalize()));
        check(!KimodoServiceLauncher.inspectProjectRoot(root.toString()).valid());

        Files.createDirectories(root.resolve("bridge"));
        Files.createFile(root.resolve("bridge/server.py"));
        Files.createFile(root.resolve("bridge/studio_server.py"));
        Files.createDirectories(root.resolve("kimodo-main/kimodo/scripts"));
        Files.createFile(root.resolve("kimodo-main/kimodo/scripts/generate.py"));
        Files.createDirectories(root.resolve("studio/dist"));
        Files.createFile(root.resolve("studio/dist/index.html"));
        Files.createDirectories(root.resolve("runtime/models"));
        Files.createDirectories(root.resolve("runtime/python"));
        Files.createFile(root.resolve("runtime/python/python.exe"));
        Files.createDirectories(root.resolve(".venv-kimodo/Scripts"));
        Files.createFile(root.resolve(".venv-kimodo/Scripts/python.exe"));
        check(KimodoServiceLauncher.inspectProjectRoot(root.toString()).valid());
        check(KimodoServiceLauncher.detectPython(root).orElseThrow().equals(root.resolve("runtime/python/python.exe")));
        Files.delete(root.resolve("runtime/python/python.exe"));
        check(KimodoServiceLauncher.detectPython(root).orElseThrow().equals(root.resolve(".venv-kimodo/Scripts/python.exe")));
        var config=new KimodoServiceLauncher.Config(root,"",18090);
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var entered=new CountDownLatch(1); var release=new CountDownLatch(1);
        var health=new java.util.concurrent.atomic.AtomicReference<String>();
        var status=new java.util.concurrent.atomic.AtomicInteger(200);
        var delay=new java.util.concurrent.atomic.AtomicBoolean(false);
        server.createContext("/", exchange -> {
            try {
                boolean isHealth=exchange.getRequestURI().getPath().equals("/health");
                // Same restriction as the deployed Viser/websockets HTTP parser.
                if (!isHealth && exchange.getRequestHeaders().containsKey("Content-Length")) return;
                if(isHealth && delay.get()) {entered.countDown();release.await(5,TimeUnit.SECONDS);}
                byte[] bytes=(isHealth?health.get():"<html>editor</html>").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(isHealth?200:status.get(),bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch(InterruptedException error) {Thread.currentThread().interrupt();}
            finally {exchange.close();}
        });
        server.start();
        String address="http://127.0.0.1:"+server.getAddress().getPort();
        String valid="{\"service\":\"bbs-kimodo-native-editor\",\"editor\":\"kimodo-studio\",\"protocol\":1,\"rig\":\"star-3.6-welded-thick\",\"editor_port\":"+server.getAddress().getPort()+"}";
        try {
            health.set(valid);delay.set(true);
            var first=KimodoServiceLauncher.start(true,address,config);
            check(entered.await(5,TimeUnit.SECONDS));
            var second=KimodoServiceLauncher.start(true,address,config);
            check(first==second);release.countDown();delay.set(false);
            var result=first.get(10,TimeUnit.SECONDS);
            check(result.endpoint().equals(address)); check(result.page().equals(URI.create(address+"/")));
            // Existing health wins over stale configured web ports or missing Python/model directories.
            check(KimodoServiceLauncher.start(true,address,new KimodoServiceLauncher.Config(root,"missing.exe",1)).get().page().equals(result.page()));
            health.set(valid.replace(",\"editor\":\"kimodo-studio\"", ""));
            reject(KimodoServiceLauncher.start(true,address,config),"Studio");
            health.set("<html>not health</html>");reject(KimodoServiceLauncher.start(true,address,config),"不是 Kimodo");
            health.set(valid.replace("native-editor","wrong"));reject(KimodoServiceLauncher.start(true,address,config),"其他服务");
            health.set(valid); status.set(503);reject(KimodoServiceLauncher.start(true,address,config),"网页不可用");status.set(200);
            check(KimodoServiceLauncher.start(true,address,config).get().page()!=null); // failures release the launch guard
            Files.createFile(root.resolve("runtime/python/python.exe"));
            var command=KimodoServiceLauncher.command(true,URI.create("http://127.0.0.1:8768"),config);
            check(command.get(0).equals(root.resolve("runtime/python/python.exe").toString()));
            check(command.contains(root.resolve("bridge/studio_server.py").toString()));
            check(command.get(command.indexOf("--data-dir")+1).equals(root.resolve("runtime/studio").toString()));
            check(command.get(command.indexOf("--bbs-port")+1).equals("8768"));
            check(command.get(command.indexOf("--port")+1).equals("18090"));
            check(!command.contains("--control-port") && !command.contains("--exports-dir"));
            Files.createDirectories(root.resolve("config"));Files.createDirectories(root.resolve("custom models"));
            Files.writeString(root.resolve("config/launcher.json"),"\uFEFF{\"models_dir\":\"custom models\"}");
            command=KimodoServiceLauncher.command(true,URI.create(address),config);
            check(command.get(command.indexOf("--models-dir")+1).equals(root.resolve("custom models").toString()));
        } finally {
            release.countDown();server.stop(0);
            try(var files=Files.walk(root)) {for(var file:files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(file);}
        }
        System.out.println("Launcher regression checks: "+checks);
    }
    public static void main(String[] args) throws Exception {
        run();
        if(args.length>0) {
            var config=new KimodoServiceLauncher.Config(Path.of(args[0]),"",18080);
            var result=KimodoServiceLauncher.start(true,"http://127.0.0.1:8766",config).get(150,TimeUnit.SECONDS);
            check(result.endpoint().endsWith(":8768"));check(result.page().getPort()==18090);
            System.out.println("LIVE REUSE: "+result);
            if(args.length>1 && args[1].equals("cold")) {
                config=new KimodoServiceLauncher.Config(Path.of(args[0]),"",18082);
                result=KimodoServiceLauncher.start(true,"http://127.0.0.1:8767",config).get(150,TimeUnit.SECONDS);
                check(result.page().getPort()==18082);System.out.println("LIVE COLD START: "+result);
            }
        }
    }
}

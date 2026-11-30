package com.huawei.ascend.sit.cases.integration.deepagent_deepresearch;

import com.huawei.ascend.sit.config.TestConfig;
import com.huawei.ascend.sit.lifecycle.*;
import com.huawei.ascend.sit.transport.HttpClients;
import java.nio.file.*;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Loads only the test extension into an unchanged Demo JAR through Spring Boot's launcher. */
final class MoaAcceptanceLauncher implements SutLauncher {
    private final TestConfig config;
    MoaAcceptanceLauncher(TestConfig config) { this.config = config; }

    static String defaultMavenRepository() {
        String repo = System.getenv("SUT_M2_REPO");
        if (repo == null || repo.isBlank()) {
            repo = System.getProperty("maven.repo.local");
        }
        return repo == null || repo.isBlank()
                ? Path.of(System.getProperty("user.home"), ".m2", "repository").toString()
                : Path.of(repo).toAbsolutePath().normalize().toString();
    }

    static void appendApplicationCommand(List<String> command, Path jar) {
        Path extension = Path.of("target/feat129-130-host/moa-acceptance-extension.jar").toAbsolutePath();
        if (!Files.isRegularFile(extension)) throw new IllegalStateException("Build test host first: " + extension);
        command.add("-Dloader.path=" + extension);
        command.add("-cp");
        command.add(jar.toAbsolutePath().toString());
        command.add("org.springframework.boot.loader.launch.PropertiesLauncher");
    }

    @Override public SutInstance start(SutAgent agent, AgentConfig options) {
        if (agent.artifact().artifactId().equals("moa-feat129-130-business-mock")) {
            return new ProcessLauncher(config).start(agent, options);
        }
        Process process = null;
        Path log = Path.of(config.getString("sut.logging.dir", "target/sit-logs"), agent.name(), "stdout.log");
        try {
            Files.createDirectories(log.getParent());
            if (options.port() == 0) try (var socket = new ServerSocket(0)) { options.port(socket.getLocalPort()); }
            var command = new ArrayList<String>();
            command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
            var properties = new LinkedHashMap<>(config.getStringMap("sut.java.system-properties"));
            properties.putAll(options.jvmSystemProperties());
            properties.putIfAbsent("LOG_HOME", log.getParent().toAbsolutePath().toString());
            properties.forEach((k,v) -> command.add("-D" + k + "=" + v));
            appendApplicationCommand(command, agent.artifact().jarPath(config.getString("sut.m2.repo", defaultMavenRepository())));
            command.addAll(options.toProgramArgs());
            var builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile());
            builder.environment().putAll(options.environment());
            if (options.workingDirectory() != null) builder.directory(options.workingDirectory().toFile());
            process = builder.start();
            var http = HttpClients.newHttp1Client();
            String url = "http://127.0.0.1:" + options.port();
            long deadline = System.nanoTime() + Duration.ofSeconds(config.getInt("sut.timeout.startup-seconds",180)).toNanos();
            while (System.nanoTime() < deadline) {
                if (!process.isAlive()) throw new IllegalStateException("Application exited " + process.exitValue() + "; see " + log);
                try {
                    if (http.send(HttpRequest.newBuilder(URI.create(url + "/actuator/health/readiness"))
                            .timeout(Duration.ofSeconds(2)).GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode() == 200) {
                        return new ManagedSutInstance(agent.name(),process.pid(),options.port(),url,process,log);
                    }
                } catch (java.io.IOException transientStartup) { /* bounded readiness polling */ }
                Thread.sleep(100);
            }
            throw new IllegalStateException("Readiness timed out; see " + log);
        } catch (Exception failure) {
            if (process != null) {
                process.destroy();
                try { if (!process.waitFor(10, TimeUnit.SECONDS)) { process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS); } }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); failure.addSuppressed(interrupted); }
            }
            throw new IllegalStateException("MOA test extension startup failed; see " + log, failure);
        }
    }
}

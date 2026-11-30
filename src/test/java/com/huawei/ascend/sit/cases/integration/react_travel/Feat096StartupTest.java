package com.huawei.ascend.sit.cases.integration.react_travel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.qameta.allure.Allure;
import io.qameta.allure.Feature;
import io.qameta.allure.Story;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Startup rejection has its own process lifecycle: a ready shared stack cannot test this gate. */
@Tag("integration") @Tag("openjiuwen") @Tag("feat-096") @Tag("fixture-e2e")
@Feature("FEAT-096: Event-Bus异步协同支持一对多（智能体组）调用")
class Feat096StartupTest {
    @Test @DisplayName("Feat-096 Redis无AOF/RDB部署不合格")
    @Tag("story-feat-096-store-redisVolatile")
    @Story("FEAT-096.store.redisVolatile: Redis无AOF/RDB部署不合格")
    void storeRedisVolatile() throws Exception {
        Path output = Path.of("target/feat096-results", "redis-deployment-" + UUID.randomUUID() + ".json")
                .toAbsolutePath();
        Files.createDirectories(output.getParent());
        Path script = Path.of("src/test/resources/testdata/integration/feat096/redis_deployment.py").toAbsolutePath();
        Process process = new ProcessBuilder("python3", script.toString(), output.toString())
                .redirectErrorStream(true).redirectOutput(output.resolveSibling(output.getFileName() + ".log").toFile()).start();
        boolean finished;
        try {
            finished = process.waitFor(180, TimeUnit.SECONDS);
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
        String evidence = Files.exists(output) ? Files.readString(output) : null;
        if (evidence != null) Allure.addAttachment("redis-deployment", "application/json", evidence, ".json");
        if (!finished || process.exitValue() != 0 || evidence == null) {
            throw new IllegalStateException("Redis deployment fixture error; verify owned container cleanup: " + output);
        }
        JsonNode result = new ObjectMapper().readTree(evidence);
        assertThat(result.path("passed").asBoolean()).as("Redis deployment qualification: %s", evidence).isTrue();
        assertThat(result.path("cleanup").path("success").asBoolean()).isTrue();
    }

    @Test @DisplayName("Feat-096 生产memory启动拒绝")
    @Tag("story-feat-096-store-productionMemory")
    @Story("FEAT-096.store.productionMemory: 生产memory启动拒绝")
    void storeProductionMemory() throws Exception {
        Path output = Path.of("target/feat096-results", "startup-" + UUID.randomUUID() + ".json").toAbsolutePath();
        Files.createDirectories(output.getParent());
        Path script = Path.of("src/test/resources/testdata/integration/feat096/startup.py").toAbsolutePath();
        Path demo = Feat096CallBatchDemoTest.demoDirectory();
        Process process = new ProcessBuilder("python3", script.toString(), demo.toString(), output.toString())
                .redirectErrorStream(true).redirectOutput(output.resolveSibling(output.getFileName() + ".log").toFile()).start();
        boolean finished;
        try {
            finished = process.waitFor(720, TimeUnit.SECONDS);
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
        String evidence = Files.exists(output) ? Files.readString(output) : null;
        if (evidence != null) Allure.addAttachment("production-memory", "application/json", evidence, ".json");
        if (!finished || process.exitValue() != 0 || evidence == null) {
            throw new IllegalStateException("Startup fixture/precondition error; inspect " + output);
        }
        JsonNode result = new ObjectMapper().readTree(evidence);
        assertThat(result.path("passed").asBoolean()).as("production memory startup evidence: %s", evidence).isTrue();
    }
}

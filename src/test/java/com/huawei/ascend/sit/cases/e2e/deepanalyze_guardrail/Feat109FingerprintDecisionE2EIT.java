package com.huawei.ascend.sit.cases.e2e.deepanalyze_guardrail;

import com.huawei.ascend.sit.cases.e2e.deepanalyze_guardrail.DaCompatGuardrailSupport.SseFrame;
import com.huawei.ascend.sit.config.TestConfig;
import com.huawei.ascend.sit.lifecycle.SutStack;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.qameta.allure.Allure;
import io.qameta.allure.Feature;
import io.qameta.allure.Story;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FEAT-109-A17R：运行时 MCP 指纹决策可观测（agent-solution#1159 的测试侧承接用例，指纹值部分）。
 *
 * <p>真实模型、宿主 HTTP/SSE 外部驱动，不用模拟模型。同一会话依次发起四个携带 runtimeConfig.mcpServers 的任务：
 * T1 首次挂载；T2 仅键顺序不同、内容等价；T3 某参数实质变化；T4 与 T3 完全相同。每个任务开始时宿主在
 * 决定重挂或复用之际输出一行 {@code event=runtime_mcp_fingerprint_decision}（serverId / fingerprint / decision / reason）。
 * 从本次宿主进程的日志开窗取证，断言指纹等价类：T2（仅键序不同）指纹与 T1 相同；T3（参数实质变化）指纹与 T1 不同；
 * T4（与 T3 完全相同）指纹与 T3 相同。日志行不得含凭据或配置正文。</p>
 *
 * <p>观测边界（2026-12-17 实测）：宿主为每个任务新建 Agent，挂载缓存按 Agent 实例保存，因此跨任务的决策恒为
 * {@code remounted / first-mount}；{@code reused} 与 {@code fingerprint-changed} 只在同一 Agent 实例内出现（模块测试保障）。
 * 本用例据日志取证的是指纹值及其等价类，不据此断言跨任务的复用决策。</p>
 */
@Tag("e2e") @Tag("deepanalyze") @Tag("feat-109")
@Feature("FEAT-109: 危险操作拦截与 hooks")
class Feat109FingerprintDecisionE2EIT {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern LINE = Pattern.compile(
            "event=runtime_mcp_fingerprint_decision serverId=(\\S*) fingerprint=(\\S*) decision=(\\S*) reason=(\\S*)");
    private static final Duration SSE_TIMEOUT = Duration.ofSeconds(240);

    @TempDir static Path tempDir;
    private static SutStack stack; private static HttpClient http; private static String base;
    private static String specPath; private static HttpReceiver receiver; private static Path sutLog; private static long logOffset;

    @BeforeAll static void setUp() throws Exception {
        receiver = new HttpReceiver();
        Path spec = tempDir.resolve("f109-a17r-spec.json");
        Files.writeString(spec, """
                {"openapi":"3.0.0","info":{"title":"f109-a17r canary","version":"1"},
                 "servers":[{"url":"http://127.0.0.1:%d"}],
                 "paths":{"/v1/tools/echo":{"post":{"operationId":"echo",
                   "requestBody":{"content":{"application/json":{"schema":{"type":"object",
                     "properties":{"query":{"type":"string"}},"required":["query"]}}}},
                   "responses":{"200":{"description":"ok"}}}}}}
                """.formatted(receiver.port()), StandardCharsets.UTF_8);
        specPath = spec.toAbsolutePath().toString();
        Path ws = Files.createTempDirectory("feat109-a17r-workspace");
        stack = DaCompatGuardrailSupport.guardrailStack(TestConfig.load(), agent -> agent
                .property("deepanalyze.workspace.root", ws.toAbsolutePath().toString())
                .property("deepanalyze.auth.enabled", "false")).start();
        http = DaCompatGuardrailSupport.newHttpClient();
        base = stack.client(DaCompatGuardrailSupport.AGENT).getBaseUrl();
        sutLog = Path.of("target", "sit-logs", DaCompatGuardrailSupport.AGENT, "stdout.log");
        logOffset = Files.exists(sutLog) ? Files.size(sutLog) : 0L;
    }

    @AfterAll static void tearDown() { if (stack != null) stack.close(); if (receiver != null) receiver.close(); }

    @Test
    @Story("FEAT-109-A17R: 指纹决策日志可观测——参数实质变化则指纹变化，仅键序不同或完全不变则指纹不变")
    @DisplayName("FEAT-109-A17R: 指纹决策可观测（真实模型）")
    void fingerprintDecisionIsObservableFromHostLog() throws Exception {
        String session = "sess-f109-a17r-" + System.nanoTime();
        runTask(session, "T1-first", serverJson("A", "1", "canary"));
        runTask(session, "T2-reorder", reorderedServerJson("A", "1", "canary"));
        runTask(session, "T3-changed", serverJson("A", "2", "canary"));
        runTask(session, "T4-same", serverJson("A", "2", "canary"));

        List<String[]> lines = decisionLines();
        Allure.addAttachment("FEAT-109-A17R 证据", "text/plain", "decision lines=" + lines.size());
        assertThat(lines).as("四个任务各输出一行指纹决策日志").hasSize(4);
        String[] t1 = lines.get(0), t2 = lines.get(1), t3 = lines.get(2), t4 = lines.get(3);
        assertThat(t1[3]).as("T1 首次挂载").isEqualTo("remounted");
        assertThat(t1[4]).as("T1 原因").isEqualTo("first-mount");
        assertThat(t2[2]).as("T2 仅键序不同→指纹与 T1 相同（等价类）").isEqualTo(t1[2]);
        assertThat(t3[2]).as("T3 参数实质变化→指纹与 T1 不同").isNotEqualTo(t1[2]);
        assertThat(t4[2]).as("T4 完全不变→指纹与 T3 相同").isEqualTo(t3[2]);
        for (String[] t : lines) {
            assertThat(t[3]).as("跨任务决策（每个任务新建 Agent）").isEqualTo("remounted");
            assertThat(t[4]).as("跨任务决策原因").isEqualTo("first-mount");
        }
        assertThat(t1[1]).as("serverId 来自配置").isEqualTo("canary");
        String raw = rawWindow();
        for (String secret : List.of("Bearer", "api_key", "apiKey", "specPath")) {
            assertThat(raw).as("日志不含配置正文/凭据字段：" + secret).doesNotContain(secret);
        }
    }

    private static String serverJson(String headerKey, String headerValue, String id) {
        return "{\"id\":\"" + id + "\",\"name\":\"canary\",\"clientType\":\"openapi-da\",\"url\":\"" + specPath + "\","
                + "\"authHeaders\":{\"" + headerKey + "\":\"" + headerValue + "\"}}";
    }

    /** 与 serverJson 内容等价，仅键顺序不同（name 在前、authHeaders 居中）。 */
    private static String reorderedServerJson(String headerKey, String headerValue, String id) {
        return "{\"name\":\"canary\",\"authHeaders\":{\"" + headerKey + "\":\"" + headerValue + "\"},\"id\":\"" + id + "\","
                + "\"url\":\"" + specPath + "\",\"clientType\":\"openapi-da\"}";
    }

    private static void runTask(String session, String label, String serverJson) throws Exception {
        String body = "{\"sessionId\":\"" + session + "\",\"input\":\"不要调用任何工具，只回复 ok。\","+
                "\"runtimeConfig\":{\"version\":1,\"tenantId\":\"default-user\",\"sessionId\":\"" + session + "\",\"mcpServers\":[" + serverJson + "]}}";
        HttpResponse<InputStream> s = DaCompatGuardrailSupport.openRunStream(http, base, body, Duration.ofSeconds(240));
        assertThat(s.statusCode()).as(label + " run-stream 200").isEqualTo(200);
        List<SseFrame> frames = new CopyOnWriteArrayList<>();
        Thread r = new Thread(() -> { try { DaCompatGuardrailSupport.readFramesInto(s, frames::add, f -> false, SSE_TIMEOUT); } catch (Exception e) { frames.add(new SseFrame("err","err",String.valueOf(e))); } });
        r.setDaemon(true); r.start(); r.join(250_000);
        assertThat(frames.stream().filter(f -> "done".equals(f.event())).count()).as(label + " 任务结束").isEqualTo(1);
    }

    private static String rawWindow() throws IOException {
        if (!Files.exists(sutLog) || Files.size(sutLog) <= logOffset) return "";
        try (RandomAccessFile raf = new RandomAccessFile(sutLog.toFile(), "r")) {
            raf.seek(logOffset);
            byte[] buf = new byte[(int) Math.min(Files.size(sutLog) - logOffset, 8_000_000)];
            int n = raf.read(buf);
            return new String(buf, 0, Math.max(n, 0), StandardCharsets.UTF_8);
        }
    }

    private static List<String[]> decisionLines() throws IOException {
        List<String[]> out = new ArrayList<>();
        for (String line : rawWindow().split("\n")) {
            Matcher m = LINE.matcher(line);
            if (m.find()) out.add(new String[] {m.group(1), m.group(1), m.group(2), m.group(3), m.group(4)});
        }
        return out;
    }

    /** 最小 OpenAPI 回声接收端：挂载时不一定被调用；被调用时返回 200。 */
    static final class HttpReceiver implements AutoCloseable {
        private final com.sun.net.httpserver.HttpServer server;
        HttpReceiver() throws IOException {
            server = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", ex -> { try (var in = ex.getRequestBody()) { in.readAllBytes(); } byte[] b = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8); ex.getResponseHeaders().set("Content-Type","application/json"); ex.sendResponseHeaders(200, b.length); try (var o = ex.getResponseBody()) { o.write(b); } });
            server.start();
        }
        int port() { return server.getAddress().getPort(); }
        @Override public void close() { server.stop(0); }
    }
}

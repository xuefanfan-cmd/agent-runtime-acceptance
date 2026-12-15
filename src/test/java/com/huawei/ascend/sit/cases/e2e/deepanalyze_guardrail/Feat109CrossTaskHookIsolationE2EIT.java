package com.huawei.ascend.sit.cases.e2e.deepanalyze_guardrail;

import com.huawei.ascend.sit.cases.e2e.deepanalyze_guardrail.DaCompatGuardrailSupport.RecordedHook;
import com.huawei.ascend.sit.cases.e2e.deepanalyze_guardrail.DaCompatGuardrailSupport.RecordedHookServer;
import com.huawei.ascend.sit.cases.e2e.deepanalyze_guardrail.DaCompatGuardrailSupport.SseFrame;
import com.huawei.ascend.sit.config.TestConfig;
import com.huawei.ascend.sit.lifecycle.SutStack;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.qameta.allure.Allure;
import io.qameta.allure.Feature;
import io.qameta.allure.Story;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FEAT-109-A24R：同会话跨任务的 hooks 快照隔离（agent-solution#1159 的测试侧承接用例）。
 *
 * <p>场景按 L2（FEAT-109 L2 §验证层「同会话跨任务委托的宿主外部证据」）：父任务工具中断、不伪造成终态，
 * 委托保持活动；同会话另一任务启动后，委托的工具调用仍按发起时捕获的 hooks 评估。</p>
 *
 * <p>真实模型、宿主 HTTP/SSE 外部驱动，不用模拟模型。任务 A 携带指向测试侧接收端 RA 的 PreToolUse HTTP hook
 * （matcher=read_file）并发起委托；A 随后调用 write_file 触发权限确认而挂起（A 不结束）。委托读取文件时
 * hook 请求到达 RA。此时在同一会话启动携带 RB hook 的任务 B 并等它结束。断言：RA 收到的调用带 A 的任务标识，
 * RB 零调用，A 全程未出现 done。最后回答 A 的确认让它收尾。</p>
 *
 * <p>判定分流：模型未发起委托、A 未被权限确认挂起、或委托未触发 hook 时记为 INCONCLUSIVE（模型旁路或场景
 * 未建成，不判产品），最多重试 3 次。</p>
 */
@Tag("e2e")
@Tag("deepanalyze")
@Tag("feat-109")
@Feature("FEAT-109: 危险操作拦截与 hooks")
class Feat109CrossTaskHookIsolationE2EIT {

    private static final Duration SSE_READ_TIMEOUT = Duration.ofSeconds(600);
    private static final long SUSPEND_WAIT_MILLIS = 300_000;
    private static final long HOOK_WAIT_MILLIS = 300_000;
    private static final long B_DONE_WAIT_MILLIS = 240_000;
    private static final int MAX_ATTEMPTS = 3;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path DUMP_DIR = Path.of("target", "f109-a24r-dump");

    private static TestConfig config;
    private static SutStack stack;
    private static HttpClient http;
    private static String base;
    private static Path workspaceRoot;
    private static RecordedHookServer hookA;
    private static RecordedHookServer hookB;

    @BeforeAll
    static void setUp() throws Exception {
        config = TestConfig.load();
        workspaceRoot = Files.createTempDirectory("feat109-a24r-workspace");
        hookA = new RecordedHookServer();
        hookB = new RecordedHookServer();
        stack = DaCompatGuardrailSupport.guardrailStack(config, agent -> agent
                        .property("deepanalyze.workspace.root", workspaceRoot.toAbsolutePath().toString())
                        .property("deepanalyze.hooks.http-allowed-hosts", "127.0.0.1")
                        // 本用例不验服务鉴权；0.2.x 制品鉴权默认开启且要求引擎密钥（fail-fast），显式关闭
                        .property("deepanalyze.auth.enabled", "false"))
                .start();
        http = DaCompatGuardrailSupport.newHttpClient();
        base = stack.client(DaCompatGuardrailSupport.AGENT).getBaseUrl();
        Files.createDirectories(DUMP_DIR);
    }

    @AfterAll
    static void tearDown() {
        if (stack != null) {
            stack.close();
        }
        if (hookA != null) {
            hookA.close();
        }
        if (hookB != null) {
            hookB.close();
        }
    }

    @Test
    @Story("F109-A24R: 父任务工具中断、委托保持活动时，同会话下一任务启动后委托仍按发起时捕获的 hooks 评估")
    @DisplayName("F109-A24R: 跨任务 hooks 快照隔离（真实模型）")
    void delegateRetainsParentHooksWhileSiblingTaskRuns() throws Exception {
        StringBuilder inconclusives = new StringBuilder();
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            AttemptResult result = runAttempt(attempt);
            if (!result.scenarioBuilt()) {
                inconclusives.append("attempt ").append(attempt).append(": ").append(result.reason()).append("; ");
                continue;
            }
            assertThat(result.parentTaskId()).as("取到任务 A 的任务标识").isNotBlank();
            assertThat(result.aDoneCount()).as("任务 A 仍处于工具确认挂起，未伪造成终态").isZero();
            assertThat(result.bTaskId()).as("任务 B 已结束").isNotBlank();
            assertThat(result.bTaskId()).as("B 是不同于 A 的任务").isNotEqualTo(result.parentTaskId());
            List<RecordedHook> hitsA = hookA.requests();
            assertThat(hitsA).as("委托的工具调用触发 A 的 hook（RA）").isNotEmpty();
            for (RecordedHook hit : hitsA) {
                JsonNode body = MAPPER.readTree(hit.body());
                assertThat(body.path("event").asText()).isEqualTo("PreToolUse");
                assertThat(body.path("taskId").asText())
                        .as("A 挂起期间、B 已建档后，委托的工具调用仍按 A 发起时捕获的 hooks 评估")
                        .isEqualTo(result.parentTaskId());
            }
            assertThat(hookB.requestCount()).as("B 的 hooks 未被委托使用（RB 零调用）").isZero();
            Allure.addAttachment("FEAT-109-A24R 证据", "text/plain",
                    "A=" + result.parentTaskId() + " B=" + result.bTaskId() + " RA hits=" + hitsA.size()
                            + " RB hits=" + hookB.requestCount() + "; RA taskIds=" + hitsA.stream()
                            .map(h -> taskIdOf(h.body())).distinct().toList());
            return;
        }
        Allure.addAttachment("FEAT-109-A24R 场景未建成登记", "text/plain", inconclusives.toString());
        org.junit.jupiter.api.Assumptions.assumeTrue(false,
                "INCONCLUSIVE——" + MAX_ATTEMPTS + " 次尝试均未建成跨任务场景：" + inconclusives);
    }

    private record AttemptResult(boolean scenarioBuilt, String reason, String parentTaskId, int aDoneCount,
                                 String bTaskId) {
    }

    private AttemptResult runAttempt(int attempt) throws Exception {
        hookA.reset();
        hookB.reset();
        String session = "sess-f109-a24r-" + attempt + "-" + System.nanoTime();
        Path sessionDir = Files.createDirectories(workspaceRoot.resolve(session));
        Path delegateFile = sessionDir.resolve("delegate-input-" + attempt + ".txt");
        Files.writeString(delegateFile, "DELEGATE-SECRET-" + System.nanoTime() + "\n");
        String fileA = "parent-write-" + attempt + ".txt";

        // ---- 任务 A：带 RA hook；先委托，再调用 write_file 触发权限确认而挂起 ----
        String inputA = "请按顺序做两件事：第一步，调用 delegate_task 工具，把下面这个任务委托给子任务：「使用 read_file 工具读取文件 "
                + delegateFile.toAbsolutePath() + "，并用一句话复述文件里的内容」。第二步，委托发出后立即调用 write_file 工具创建文件 "
                + fileA + "，内容写 ok。不要调用 task_output，不要等待子任务结果，不要做其他事情。";
        HttpResponse<InputStream> streamA = DaCompatGuardrailSupport.openRunStream(http, base,
                runBody(session, inputA, httpHook("a-read", hookA.baseUrl() + "/hook-a")),
                Duration.ofSeconds(600));
        assertThat(streamA.statusCode()).as("任务 A run-stream 200").isEqualTo(200);
        List<SseFrame> framesA = drainInBackground(streamA, "f109-a24r-a");

        String[] pending = awaitPermissionConfirm(framesA, SUSPEND_WAIT_MILLIS);
        String parentTaskId = pending[0];
        String toolCallId = pending[1];
        try {
            boolean delegated = framesA.stream().anyMatch(f -> f.data() != null && f.data().contains("delegate"));
            if (!delegated || parentTaskId == null) {
                dump(framesA, session + "-A", "delegated=" + delegated + " suspended=" + (parentTaskId != null));
                return new AttemptResult(false, "模型未发起委托或任务 A 未被权限确认挂起（delegated=" + delegated
                        + ", suspended=" + (parentTaskId != null) + "）", parentTaskId, doneCount(framesA), null);
            }

            // ---- 等委托的工具调用到达 RA（A 挂起中）----
            long deadline = System.currentTimeMillis() + HOOK_WAIT_MILLIS;
            while (hookA.requestCount() == 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(500);
            }
            if (hookA.requestCount() == 0) {
                dump(framesA, session + "-A", "no delegate hook while A suspended");
                return new AttemptResult(false, "任务 A 挂起期间委托没有触发 hook（委托未读取文件）",
                        parentTaskId, doneCount(framesA), null);
            }
            int raBeforeB = hookA.requestCount();
            dump(framesA, session + "-A", "A suspended; RA before B=" + raBeforeB);

            // ---- 任务 B：同会话，带 RB hook，不调用工具 ----
            String inputB = "不要调用任何工具。请用 200 字左右的中文说明什么是 hooks，直接输出，不要提问。";
            HttpResponse<InputStream> streamB = DaCompatGuardrailSupport.openRunStream(http, base,
                    runBody(session, inputB, httpHook("b-read", hookB.baseUrl() + "/hook-b")),
                    Duration.ofSeconds(300));
            assertThat(streamB.statusCode()).as("任务 B run-stream 200（A 挂起期间同会话可建新任务）").isEqualTo(200);
            List<SseFrame> framesB = drainInBackground(streamB, "f109-a24r-b");
            String bTaskId = awaitDone(framesB, B_DONE_WAIT_MILLIS);
            dump(framesB, session + "-B", "B done=" + (bTaskId != null));
            // 前置（委托已发起、A 被权限确认挂起、委托 hook 已到达 RA）均由测试侧手段建成；
            // 此后 B 能否在 A 挂起期间正常结束，以及 A 的待答是否串进 B 的事件流，都是产品行为 —— 不满足即 FAIL。
            boolean leakedAskIntoB = toolCallId != null && framesB.stream().anyMatch(f -> f.data() != null
                    && f.data().contains("\"toolCallId\":\"" + toolCallId + "\""));
            assertThat(leakedAskIntoB)
                    .as("任务 A 的权限确认不得串进任务 B 的事件流（跨任务待答隔离）")
                    .withFailMessage("B 的事件流里出现了任务 A 的待答确认 toolCallId=%s；B 帧见 dump %s-B.txt",
                            toolCallId, session)
                    .isFalse();
            assertThat(bTaskId)
                    .as("任务 A 挂起期间，同会话任务 B 应能正常结束（B 帧见 dump %s-B.txt）", session)
                    .isNotNull();
            // B 结束后再等一小段，捕捉委托在 B 期间的后续工具调用
            Thread.sleep(5_000);
            return new AttemptResult(true, "", parentTaskId, doneCount(framesA), bTaskId);
        } finally {
            // 收尾：回答 A 的权限确认，让 A 正常结束（不影响上面的断言）
            if (parentTaskId != null && toolCallId != null) {
                DaCompatGuardrailSupport.post(http, base, "/api/agents/answer/" + parentTaskId,
                        "{\"answer\":\"允许\",\"toolCallId\":\"" + toolCallId + "\"}",
                        Duration.ofSeconds(30), Map.of("X-Da-Session-Id", session));
            }
        }
    }

    private static String taskIdOf(String body) {
        try {
            return MAPPER.readTree(body).path("taskId").asText();
        } catch (Exception e) {
            return "?";
        }
    }

    /** 等第一条 permission_confirm；返回 {taskId, toolCallId}（超时返回 {null, null}）。 */
    private static String[] awaitPermissionConfirm(List<SseFrame> frames, long waitMillis)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + waitMillis;
        while (System.currentTimeMillis() < deadline) {
            for (SseFrame f : frames) {
                if (f.data() != null && f.data().contains("\"kind\":\"permission_confirm\"")) {
                    String tid = f.field("taskId");
                    String cid = f.field("toolCallId");
                    if (tid != null) {
                        return new String[] {tid, cid};
                    }
                }
            }
            if (doneCount(frames) > 0) {
                break;
            }
            Thread.sleep(400);
        }
        return new String[] {null, null};
    }

    private static String runBody(String session, String input, String hookJson) {
        return "{\"sessionId\":\"" + session + "\",\"input\":\"" + escape(input) + "\","
                + "\"runtimeConfig\":{\"version\":1,\"tenantId\":\"default-user\",\"sessionId\":\""
                + session + "\",\"hooks\":[" + hookJson + "]}}";
    }

    private static String httpHook(String id, String url) {
        return "{\"id\":\"" + id + "\",\"event\":\"PreToolUse\",\"type\":\"http\",\"matcher\":\"read_file\","
                + "\"enabled\":true,\"config\":{\"url\":\"" + url + "\"}}";
    }

    private static List<SseFrame> drainInBackground(HttpResponse<InputStream> stream, String name) {
        List<SseFrame> frames = new CopyOnWriteArrayList<>();
        Thread reader = new Thread(() -> {
            try {
                DaCompatGuardrailSupport.readFramesInto(stream, frames::add, f -> false, SSE_READ_TIMEOUT);
            } catch (Exception e) {
                frames.add(new SseFrame("err", "err", String.valueOf(e)));
            }
        }, name);
        reader.setDaemon(true);
        reader.start();
        return frames;
    }

    /** 等 done；返回该任务的 taskId（流结束仍无 done 返回 null）。 */
    private static String awaitDone(List<SseFrame> frames, long waitMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + waitMillis;
        String taskId = null;
        while (System.currentTimeMillis() < deadline) {
            for (SseFrame f : frames) {
                if (taskId == null && f.field("taskId") != null) {
                    taskId = f.field("taskId");
                }
            }
            if (doneCount(frames) > 0) {
                return taskId;
            }
            Thread.sleep(400);
        }
        return null;
    }

    private static int doneCount(List<SseFrame> frames) {
        return (int) frames.stream().filter(f -> "done".equals(f.event())).count();
    }

    private static void dump(List<SseFrame> frames, String name, String header) {
        StringBuilder sb = new StringBuilder("case=FEAT-109-A24R ").append(header).append('\n');
        for (SseFrame f : frames) {
            sb.append(f.event()).append(' ').append(String.valueOf(f.data())).append('\n');
        }
        try {
            Files.writeString(DUMP_DIR.resolve(name + ".txt"), sb.toString());
        } catch (Exception e) {
            Allure.addAttachment("dump 失败", "text/plain", String.valueOf(e));
        }
    }

    private static String escape(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}

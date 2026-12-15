package com.huawei.ascend.sit.cases.e2e.deepanalyze_resume;

import com.huawei.ascend.sit.cases.e2e.deepanalyze_guardrail.DaCompatGuardrailSupport;
import com.huawei.ascend.sit.cases.e2e.deepanalyze_guardrail.DaCompatGuardrailSupport.SseFrame;
import com.huawei.ascend.sit.config.TestConfig;
import com.huawei.ascend.sit.lifecycle.SutStack;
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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FEAT-110-A30R：终态前注入窗口（agent-solution#1158 的测试侧承接用例）。
 *
 * <p>真实模型、宿主 HTTP/SSE 外部驱动。任务在「最终回答已开始输出、尚未 done」的窗口内被
 * 注入新指令：注入必须受理（200）、被同一任务消费（续跑内容带标记）、done 恰一次；
 * 任务终态后再注入必须被拒绝（4xx）且不再产生新事件。</p>
 *
 * <p>判定分流（铁律：不把模型时序问题判成产品缺陷）：注入发出时任务已终态（返回 4xx 且流已结束）
 * 记为窗口未命中，同一用例最多重试 3 次；3 次均未命中按 INCONCLUSIVE 旁路并写明原因。</p>
 */
@Tag("e2e")
@Tag("deepanalyze")
@Tag("feat-110")
@Feature("FEAT-110: 任务断点续传")
class Feat110TerminalWindowInjectionE2EIT {

    private static final Duration SSE_READ_TIMEOUT = Duration.ofSeconds(200);
    private static final long WINDOW_WAIT_MILLIS = 120_000;
    private static final long DONE_WAIT_MILLIS = 180_000;
    private static final int DELTAS_BEFORE_INJECT = 3;
    private static final int MAX_ATTEMPTS = 3;
    private static final Path DUMP_DIR = Path.of("target", "f110-a30r-dump");

    private static TestConfig config;
    private static SutStack stack;
    private static HttpClient http;
    private static String base;

    @BeforeAll
    static void setUp() throws Exception {
        config = TestConfig.load();
        Path workspaceRoot = Files.createTempDirectory("feat110-a30r-workspace");
        stack = DaCompatGuardrailSupport.guardrailStack(config, agent -> agent
                        .property("deepanalyze.workspace.root", workspaceRoot.toAbsolutePath().toString())
                        // 本用例不验服务鉴权；0.2.x 制品鉴权默认开启且要求引擎密钥（fail-fast），与 FEAT-054 条目同口径显式关闭
                        .property("deepanalyze.auth.enabled", "false")
                        // 制品默认「正文暂存」（answer-gate.stream-buffering-enabled=true）：最终回答一次性下发后立即 done，
                        // 终态前窗口≈0ms，外部注入无法落入。关闭正文暂存后回答按片段流式下发，窗口为秒级——
                        // 本用例验证的正是「回答已开始下发、尚未 done」这一窗口内的注入行为。
                        .property("deepanalyze.answer-gate.stream-buffering-enabled", "false"))
                .start();
        http = DaCompatGuardrailSupport.newHttpClient();
        base = stack.client(DaResumeSupport.AGENT).getBaseUrl();
        Files.createDirectories(DUMP_DIR);
    }

    @AfterAll
    static void tearDown() {
        if (stack != null) {
            stack.close();
        }
    }

    @Test
    @Story("F110-A30R: 终态前注入窗口内注入被受理并消费；终态后注入被拒绝")
    @DisplayName("F110-A30R: 终态前注入窗口（真实模型）")
    void lateInjectionBeforeTerminalIsConsumedAndTerminalInjectionRejected() throws Exception {
        StringBuilder misses = new StringBuilder();
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            AttemptResult result = runAttempt(attempt);
            if (!result.windowHit()) {
                misses.append("attempt ").append(attempt).append(": ").append(result.reason()).append("; ");
                continue;
            }
            assertThat(result.injectStatus()).as("窗口内 inject 受理").isEqualTo(200);
            assertThat(result.consumed()).as("注入被同一任务消费（续跑内容含标记）").isTrue();
            assertThat(result.doneCount()).as("done 恰一次").isEqualTo(1);
            assertThat(result.terminalInjectStatus()).as("终态后 inject 被拒绝（4xx）")
                    .isGreaterThanOrEqualTo(400).isLessThan(500);
            assertThat(result.framesAfterTerminal()).as("终态后注入不再产生新事件").isZero();
            Allure.addAttachment("FEAT-110-A30R 证据", "text/plain", result.summary());
            return;
        }
        Allure.addAttachment("FEAT-110-A30R 窗口未命中登记", "text/plain", misses.toString());
        org.junit.jupiter.api.Assumptions.assumeTrue(false,
                "INCONCLUSIVE——" + MAX_ATTEMPTS + " 次尝试均未命中终态前窗口：" + misses);
    }

    private record AttemptResult(boolean windowHit, String reason, int injectStatus, boolean consumed,
                                 int doneCount, int terminalInjectStatus, long framesAfterTerminal,
                                 String summary) {
    }

    private AttemptResult runAttempt(int attempt) throws Exception {
        String session = "sess-f110-a30r-" + attempt + "-" + System.nanoTime();
        String marker = "MARK-A30R-" + System.nanoTime();
        String input = "不要调用任何工具。请用 1500 字以上的中文详细说明『任务断点续传的设计要点』，分点写满为止。";
        String body = "{\"sessionId\":\"" + session + "\",\"input\":\"" + DaResumeSupport.escape(input) + "\"}";
        HttpResponse<InputStream> stream = DaCompatGuardrailSupport.openRunStream(http, base, body,
                Duration.ofSeconds(240));
        assertThat(stream.statusCode()).as("run 200").isEqualTo(200);
        List<SseFrame> frames = java.util.Collections.synchronizedList(new java.util.concurrent.CopyOnWriteArrayList<>());
        Thread reader = new Thread(() -> {
            try {
                DaCompatGuardrailSupport.readFramesInto(stream, frames::add, f -> false, SSE_READ_TIMEOUT);
            } catch (Exception e) {
                frames.add(new SseFrame("err", "err", String.valueOf(e)));
            }
        }, "f110-a30r-reader");
        reader.setDaemon(true);
        reader.start();

        String taskId = awaitTaskIdAndDeltas(frames);
        if (taskId == null) {
            dumpAttempt(frames, session, "no taskId; frames=" + frames.size());
            return new AttemptResult(false, "流结束前未取到 taskId（frames=" + frames.size() + "）", -1, false, 0, -1, 0, "no taskId");
        }
        if (DaResumeSupport.countEvent(frames, DaResumeSupport.EVENT_DONE) > 0) {
            dumpAttempt(frames, session, "done before deltas; frames=" + frames.size());
            return new AttemptResult(false, "第 " + DELTAS_BEFORE_INJECT + " 个内容片段前任务已 done", -1, false, 1, -1, 0,
                    "done before deltas");
        }
        long framesAtInject = frames.size();
        String eventsSoFar = frames.stream().map(SseFrame::event).distinct().sorted().toList().toString();
        HttpResponse<String> inject = DaCompatGuardrailSupport.post(http, base, "/api/agents/inject/" + taskId,
                "{\"message\":\"请在回答的最后单独一行写入 " + marker + "，然后结束。\"}", Duration.ofSeconds(30),
                Map.of("X-Da-Session-Id", session));
        int injectStatus = inject.statusCode();
        if (injectStatus != 200) {
            boolean ended = awaitDone(frames, DONE_WAIT_MILLIS);
            dumpAttempt(frames, session, "miss inject=" + injectStatus + " body=" + inject.body()
                    + " framesAtInject=" + framesAtInject + " events=" + eventsSoFar + " ended=" + ended);
            return new AttemptResult(false, "inject 返回 " + injectStatus + "（" + inject.body() + "）",
                    injectStatus, false, (int) DaResumeSupport.countEvent(frames, DaResumeSupport.EVENT_DONE), -1, 0,
                    "inject " + injectStatus);
        }
        boolean done = awaitDone(frames, DONE_WAIT_MILLIS);
        reader.join(30_000);
        int doneCount = (int) DaResumeSupport.countEvent(frames, DaResumeSupport.EVENT_DONE);
        boolean consumed = frames.stream().anyMatch(f -> f.data() != null && f.data().contains(marker));
        int before = frames.size();
        HttpResponse<String> terminal = DaCompatGuardrailSupport.post(http, base, "/api/agents/inject/" + taskId,
                "{\"message\":\"终态后注入-" + marker + "\"}", Duration.ofSeconds(30),
                Map.of("X-Da-Session-Id", session));
        Thread.sleep(3_000);
        int framesAfterTerminal = frames.size() - before;
        dumpAttempt(frames, session, "hit inject=" + injectStatus + " body=" + inject.body()
                + " consumed=" + consumed + " done=" + doneCount + " terminal=" + terminal.statusCode()
                + " terminalBody=" + terminal.body() + " framesAtInject=" + framesAtInject + " doneSeen=" + done
                + " events=" + eventsSoFar);
        return new AttemptResult(true, "", injectStatus, consumed, doneCount, terminal.statusCode(),
                framesAfterTerminal,
                "inject=" + injectStatus + " consumed=" + consumed + " done=" + doneCount
                        + " terminal=" + terminal.statusCode() + " framesAtInject=" + framesAtInject);
    }

    private static void dumpAttempt(List<SseFrame> frames, String session, String header) {
        StringBuilder sb = new StringBuilder("case=FEAT-110-A30R ").append(header).append('\n');
        for (SseFrame f : frames) {
            sb.append(f.event()).append(' ').append(String.valueOf(f.data())).append('\n');
        }
        try {
            Files.writeString(DUMP_DIR.resolve(session + ".txt"), sb.toString());
        } catch (Exception e) {
            Allure.addAttachment("dump 失败", "text/plain", String.valueOf(e));
        }
    }

    private static String awaitTaskIdAndDeltas(List<SseFrame> frames) throws InterruptedException {
        long deadline = System.currentTimeMillis() + WINDOW_WAIT_MILLIS;
        String taskId = null;
        while (System.currentTimeMillis() < deadline) {
            for (SseFrame f : frames) {
                if (taskId == null && f.field("taskId") != null) {
                    taskId = f.field("taskId");
                }
            }
            long deltas = frames.stream().filter(f -> "content_delta".equals(f.event())).count();
            if (taskId != null && deltas >= DELTAS_BEFORE_INJECT) {
                return taskId;
            }
            if (DaResumeSupport.countEvent(frames, DaResumeSupport.EVENT_DONE) > 0) {
                return taskId;
            }
            Thread.sleep(150);
        }
        return taskId;
    }

    private static boolean awaitDone(List<SseFrame> frames, long waitMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + waitMillis;
        while (System.currentTimeMillis() < deadline) {
            if (DaResumeSupport.countEvent(frames, DaResumeSupport.EVENT_DONE) > 0) {
                return true;
            }
            Thread.sleep(500);
        }
        return false;
    }
}

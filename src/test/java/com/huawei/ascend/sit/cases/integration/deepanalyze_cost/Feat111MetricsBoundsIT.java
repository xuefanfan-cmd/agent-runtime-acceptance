package com.huawei.ascend.sit.cases.integration.deepanalyze_cost;

import com.huawei.ascend.sit.cases.e2e.deepanalyze_guardrail.DaCompatGuardrailSupport;
import com.huawei.ascend.sit.cases.e2e.deepanalyze_reflection.DaReflectionCostSupport;
import com.huawei.ascend.sit.cases.e2e.deepanalyze_reflection.DaReflectionCostSupport.MemoryReceiverServer;
import com.huawei.ascend.sit.cases.e2e.deepanalyze_reflection.DaReflectionCostSupport.ModelStubServer;
import com.huawei.ascend.sit.cases.e2e.deepanalyze_reflection.DaReflectionCostSupport.OtlpReceiverServer;
import com.huawei.ascend.sit.config.TestConfig;
import com.huawei.ascend.sit.lifecycle.SutStack;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.qameta.allure.Allure;
import io.qameta.allure.Feature;
import io.qameta.allure.Story;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FEAT-111 指标有界与故障隔离（FEAT-111-A15、FEAT-111-A16、FEAT-111-A18，integration，确定性执行体轨道）。
 *
 * <p><b>判据（实现前已读源码固化）：</b></p>
 * <ul>
 *   <li>有界预聚合（{@code MicrometerCostMetricsWriter}）：maxSessionSeries 满时新
 *       会话调用整笔丢弃并计 openjiuwen.llm.usage.overflow（仅服务级标签，永不携带
 *       taskId/sessionId——DV-111-05：实例级归因半句不承接，计数值本身可断言）；
 *       idle 过期退役后重开＝注册表重开新序列＋SUT 日志 WARN。</li>
 *   <li>故障隔离（FEAT-111-A15）：trace 采样关闭（OTel 规范 env OTEL_TRACES_SAMPLER=always_off）
 *       不影响成本指标完整性；OTLP 接收端不可达（连接拒绝）不拖垮任务终态
 *       （OTLP 推送失败由 OtlpHttpMetricsSender 吞掉——库内建行为）。</li>
 *   <li>留档面（FEAT-111-A18，non-gating，!514 复审三子面最小断言）：①计价输入不含
 *       currency 字段；②无 reconcile_diff 记录生成；③指标 unit 属性缺省——三子面各以
 *       OTLP 接收端 dump 字段在场性断言，违规按 WARN+should_violation 记账；
 *       currency 仅配置字段不参与计算（DV-111-08）、reconcile_diff 不在 engine 侧对账
 *       （DV-111-09）、unit 不设（DV-111-10）。</li>
 * </ul>
 */
@Tag("integration")
@Tag("deepanalyze")
@Tag("feat-111")
@Feature("FEAT-111: 轨迹反思与成本追踪")
class Feat111MetricsBoundsIT {

    private static final Duration OTLP_WAIT = Duration.ofSeconds(45);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static TestConfig config;

    private static HttpClient http;

    @BeforeAll
    static void setUp() {
        config = TestConfig.load();
        http = DaCompatGuardrailSupport.newHttpClient();
    }

    /** 每用例独立环境。 */
    private record Env(SutStack stack, ModelStubServer stub, MemoryReceiverServer memory,
            OtlpReceiverServer otlp, String base) implements AutoCloseable {

        @Override
        public void close() {
            stack.close();
            stub.close();
            memory.close();
            otlp.close();
        }
    }

    /** 起一套环境（props 注入容量/币种等；stubSetup 注入 usage 形态）。 */
    private static Env startEnv(Consumer<SutStack.AgentBuilder> props,
            Consumer<ModelStubServer> stubSetup) throws Exception {
        ModelStubServer stub = new ModelStubServer();
        stubSetup.accept(stub);
        MemoryReceiverServer memory = new MemoryReceiverServer();
        OtlpReceiverServer otlp = new OtlpReceiverServer();
        SutStack stack = DaReflectionCostSupport.baseStack(config, agent -> {
            DaReflectionCostSupport.bindStubModel(agent, stub);
            DaReflectionCostSupport.wireObservability(agent, otlp, memory);
            agent.property("deepanalyze.task-loop.planning-enabled", "false");
            props.accept(agent);
        }).start();
        return new Env(stack, stub, memory, otlp,
                stack.client(DaReflectionCostSupport.AGENT).getBaseUrl());
    }

    private static void runTask(Env env, String session) throws Exception {
        HttpResponse<String> response = DaCompatGuardrailSupport.post(http, env.base(), "/api/agents/run",
                "{\"sessionId\":\"" + session + "\",\"input\":\"直接回答即可\"}", Duration.ofSeconds(240));
        assertThat(response.statusCode()).as("/run 受理 200: " + response.body()).isEqualTo(200);
        assertThat(MAPPER.readTree(response.body()).path("status").asText(""))
                .as("任务成功终态").isEqualTo("completed");
    }

    private static java.util.function.Predicate<Map<String, String>> mainTags() {
        return tags -> "main".equals(tags.get(DaReflectionCostSupport.TAG_PURPOSE));
    }

    /** 会话内完成任务快照（busy 幽灵不计入——同 Pricing completedTasksOf）。 */
    private static List<Map<String, Object>> completedTasksOf(Env env, String session) throws Exception {
        HttpResponse<String> response = DaCompatGuardrailSupport.get(http, env.base(),
                "/api/agents/tasks/" + session, Duration.ofSeconds(30),
                Map.of("X-Da-Session-Id", session));
        JsonNode node = MAPPER.readTree(response.body());
        List<Map<String, Object>> completed = new java.util.ArrayList<>();
        node.forEach(t -> {
            Map<String, Object> task = MAPPER.convertValue(t, Map.class);
            if ("completed".equals(String.valueOf(task.get("status")))) {
                completed.add(task);
            }
        });
        return completed;
    }

    private static boolean awaitSeries(Env env, String metric, Duration timeout,
            java.util.function.Predicate<Map<String, String>> tags) {
        return DaReflectionCostSupport.await(timeout, Duration.ofMillis(500),
                () -> env.otlp().hasSeries(metric, tags));
    }

    /* ==================== FEAT-111-A16 指标基数有界 ==================== */

    /* ==================== FEAT-111-A16 指标基数有界 ==================== */

    @Tag("FEAT-111-A16")
    @Test
    @Story("FEAT-111-A16: 满容量丢弃计 overflow（服务级）、退役重开 WARN、新序列从零重开")
    @DisplayName("FEAT-111-A16: 容量满丢弃与退役重开")
    void capacityOverflowAndRetirement() throws Exception {
        try (Env env = startEnv(agent -> {
            DaReflectionCostSupport.priceLine(agent, 0, DaReflectionCostSupport.STUB_PROVIDER,
                    DaReflectionCostSupport.STUB_MODEL, "1", "0.25", "2");
            agent.property("deepanalyze.cost.metric-max-session-series", "2");
            agent.property("deepanalyze.cost.metric-series-idle-expiry", "PT2S");
            agent.property("deepanalyze.cost.metric-export-interval", "PT1S");
        }, stub -> { })) {
            // 4 个独立会话 × 1 调用：容量 2 → 2 收纳 / 2 溢出
            List<String> sessions = new java.util.ArrayList<>();
            for (int i = 0; i < 4; i++) {
                String session = "sess-f111-16-s" + i + "-" + System.nanoTime();
                sessions.add(session);
                runTask(env, session);
            }
            boolean overflowSeen = DaReflectionCostSupport.await(OTLP_WAIT, Duration.ofMillis(500),
                    () -> env.otlp().maxSum(DaReflectionCostSupport.M_USAGE_OVERFLOW, tags -> true) >= 2);
            assertThat(overflowSeen).as("至少 2 笔溢出计数（服务级，无任务/会话标签）").isTrue();
            // 退役判据（可确定性观测形态）：idle 2s 过期后，老序列从最新推送中消失
            Thread.sleep(3_500);
            String revisit = sessions.get(0);
            String oldTaskId = String.valueOf(completedTasksOf(env, revisit).get(0).get("id"));
            runTask(env, revisit);
            java.util.function.Predicate<Map<String, String>> retiredSeries =
                    mainTags().and(tags -> revisit.equals(tags.get(DaReflectionCostSupport.TAG_SESSION))
                            && oldTaskId.equals(tags.get(DaReflectionCostSupport.TAG_TASK)));
            boolean retireSeen = DaReflectionCostSupport.await(Duration.ofSeconds(15), Duration.ofMillis(300),
                    () -> !env.otlp().latestPushHas(DaReflectionCostSupport.M_TOKEN_USAGE, retiredSeries));
            assertThat(retireSeen).as("idle 过期后老序列从推送中消失（退役生效）").isTrue();
            // 重开从零：revisit 新任务（新键）累计＝单调用 1000（取最新推送——退役前并存的
            // 瞬间会被 maxSum 记成历史峰值，run-20 实测）
            double[] seen = {-1};
            int pushesAtStart = env.otlp().pushCount();
            java.util.function.Predicate<Map<String, String>> revisitInput =
                    mainTags().and(tags -> revisit.equals(tags.get(DaReflectionCostSupport.TAG_SESSION)))
                            .and(tags -> "input".equals(tags.get(DaReflectionCostSupport.TAG_TOKEN_TYPE)));
            DaReflectionCostSupport.await(OTLP_WAIT, Duration.ofMillis(500), () -> {
                seen[0] = env.otlp().latestPushSum(DaReflectionCostSupport.M_TOKEN_USAGE, revisitInput);
                return seen[0] == 1000;
            });
            StringBuilder dump = new StringBuilder("pushesAtStart=").append(pushesAtStart)
                    .append(" pushesAtEnd=").append(env.otlp().pushCount()).append('\n');
            for (DaReflectionCostSupport.OtlpPush push : env.otlp().pushes()) {
                for (DaReflectionCostSupport.OtlpSeries s : push.series()) {
                    String sessionTag = s.tags().get(DaReflectionCostSupport.TAG_SESSION);
                    if (sessionTag != null && (sessionTag.equals(revisit)
                            || sessionTag.contains("sess-f111-16-s1-"))) {
                        dump.append("push#").append(env.otlp().pushes().indexOf(push))
                                .append(' ').append(s.name()).append(" task=")
                                .append(s.tags().get(DaReflectionCostSupport.TAG_TASK))
                                .append(" type=").append(s.tags().get(DaReflectionCostSupport.TAG_TOKEN_TYPE))
                                .append('=').append(s.value()).append('\n');
                    }
                }
            }
            assertThat(seen[0]).as("重开序列累计从零（新键静默新开）；revisit+s1 会话全推送轨迹：\n" + dump)
                    .isEqualTo(1000);
            // 「同键迟到重开 WARN」半程：同键＝同 taskId（SeriesKey 含 taskId，writer 源码口径），
            // 单调用任务构不成同键迟到增量——需 ask/answer＋双模型调用（间隔>idle 窗口）构造，
            // 登记为可构造未排期（stub 扩展 tool-call-then-answer 形态）。
            Allure.addAttachment("FEAT-111-A16 证据", "text/plain",
                    "sessions=" + sessions.size()
                            + " overflow=" + env.otlp().maxSum(DaReflectionCostSupport.M_USAGE_OVERFLOW,
                                    tags -> true)
                            + " oldTask=" + oldTaskId + " retired=true reopenFromZero=true");
        }
    }

    /* ==================== FEAT-111-A15 采样与故障隔离 ==================== */

    @Tag("FEAT-111-A15")
    @Test
    @Story("FEAT-111-A15: trace 采样关闭（OTel 规范 env）不影响成本指标完整性")
    @DisplayName("FEAT-111-A15: 采样关闭指标完整")
    void traceSamplerOffKeepsMetrics() throws Exception {
        try (Env env = startEnv(agent -> {
            DaReflectionCostSupport.priceLine(agent, 0, DaReflectionCostSupport.STUB_PROVIDER,
                    DaReflectionCostSupport.STUB_MODEL, "1", "0.25", "2");
            agent.env("OTEL_TRACES_SAMPLER", "always_off");
            agent.property("deepanalyze.cost.currency", "EUR");
            // 2026-12-01 换前提（0.2.0 回归轮 R1，批次记录 §35）：EXACT 全式 0.00185 由 CostPricingIT 10b 守，
            // 本用例＝缓存无关算术，换 NO_CACHE_REPORT 保 0.002（先例＝CostPricingIT 同款换法）。
        }, stub -> stub.usageMode(DaReflectionCostSupport.UsageMode.NO_CACHE_REPORT))) {
            String session = "sess-f111-15a-" + System.nanoTime();
            runTask(env, session);
            java.util.function.Predicate<Map<String, String>> priced =
                    mainTags().and(tags -> session.equals(tags.get(DaReflectionCostSupport.TAG_SESSION)));
            assertThat(awaitSeries(env, DaReflectionCostSupport.M_COST_USD, OTLP_WAIT, priced))
                    .as("采样关闭+currency=EUR 下成本指标仍完整").isTrue();
            assertThat(env.otlp().maxSum(DaReflectionCostSupport.M_COST_USD, priced))
                    .as("按价目正常计价（currency 不参与计算 DV-111-08；NO_CACHE_REPORT 构造＝"
                            + "缓存无关算术 0.002，EXACT 全式 0.00185 见 CostPricingIT 10b 转正格）")
                    .isCloseTo(0.002D, org.assertj.core.data.Offset.offset(1e-9));
            Allure.addAttachment("FEAT-111-A15 证据", "text/plain",
                    "session=" + session + " cost=" + env.otlp().maxSum(
                            DaReflectionCostSupport.M_COST_USD, priced));
        }
    }

    @Tag("FEAT-111-A17")
    @Test
    @Story("FEAT-111-A17: OTLP 接收端不可达不拖垮任务终态")
    @DisplayName("FEAT-111-A17: Collector 关闭不拖垮任务")
    void collectorDownNotDragDownTask() throws Exception {
        try (Env env = startEnv(agent -> {
            DaReflectionCostSupport.priceLine(agent, 0, DaReflectionCostSupport.STUB_PROVIDER,
                    DaReflectionCostSupport.STUB_MODEL, "1", "0.25", "2");
            // OTLP 端点指向无监听端口（连接拒绝）——wireObservability 已注入的端点被后写覆盖
            agent.env("OTEL_EXPORTER_OTLP_METRICS_ENDPOINT",
                    "http://127.0.0.1:1/v1/metrics");
        }, stub -> { })) {
            String session = "sess-f111-15b-" + System.nanoTime();
            runTask(env, session);
            assertThat(MAPPER.readTree(DaCompatGuardrailSupport.get(http, env.base(),
                    "/api/agents/tasks/" + session, Duration.ofSeconds(30),
                    Map.of("X-Da-Session-Id", session)).body())
                    .path(0).path("status").asText(""))
                    .as("任务终态不受 Collector 不可达拖垮").isEqualTo("completed");
            Allure.addAttachment("FEAT-111-A17 证据", "text/plain", "session=" + session);
        }
    }

    /* ==================== FEAT-111-A18 留档面（non-gating） ==================== */

    @Tag("FEAT-111-A18")
    @Test
    @Story("FEAT-111-A18: 留档三子面最小断言（!514 复审）——①计价输入不含 currency 字段 ②无 reconcile_diff 记录生成 ③指标 unit 属性缺省（OTLP 接收端 dump 字段在场性）")
    @DisplayName("FEAT-111-A18: 留档三子面 dump 在场性")
    void reconcileDiffArchivedFace() throws Exception {
        try (Env env = startEnv(agent -> { }, stub -> { })) {
            runTask(env, "sess-f111-18-" + System.nanoTime());
            // 在场性正向对照：dump 必须真的收到了成本/用量序列——否则三子面的"缺席"断言全是空转
            boolean usageSeen = DaReflectionCostSupport.await(OTLP_WAIT, Duration.ofMillis(500),
                    () -> env.otlp().hasSeries(DaReflectionCostSupport.M_TOKEN_USAGE, tags -> true));
            assertThat(usageSeen).as("正向对照：OTLP dump 收到 token.usage 序列（在场性前提）").isTrue();

            List<DaReflectionCostSupport.OtlpSeries> all = env.otlp().pushes().stream()
                    .flatMap(p -> p.series().stream()).toList();
            assertThat(all).as("dump 序列非空（在场性前提）").isNotEmpty();

            // ② 无 reconcile_diff 记录生成（DV-111-09：reconcile 不在 engine 侧对账）
            assertThat(all.stream().map(DaReflectionCostSupport.OtlpSeries::name)
                    .anyMatch(n -> n.toLowerCase().contains("reconcile")))
                    .as("② dump 中无 reconcile_diff 记录生成").isFalse();
            // ① 计价输入不含 currency 字段（DV-111-08：currency 仅配置字段不参与计算）
            assertThat(all.stream().flatMap(s -> s.tags().keySet().stream())
                    .anyMatch(k -> k.toLowerCase().contains("currency")))
                    .as("① 任意序列属性键不含 currency 字段").isFalse();
            // ③ 指标 unit 属性缺省（DV-111-10：unit 不设）
            assertThat(all.stream().filter(s -> s.unit() != null && !s.unit().isEmpty())
                    .map(s -> s.name() + " unit=" + s.unit()).toList())
                    .as("③ 全部序列的 OTLP Metric.unit 缺省（field 5 不出现）").isEmpty();
        }
        // 书面说明留档行（启动日志明示 reconcile_diff 不在 engine 侧对账——既证面保留）
        assertThat(DaReflectionCostSupport.sutLogContains("reconcile_diff is not reconciled here"))
                .as("DaCostTracker 启动日志留档行存在").isTrue();
    }

    /**
     * <b>FEAT-111-A16 meter 最终增量硬断言子面（2026-11-17 PR !514 裁决，blocked 登记）：</b>
     * L1 不降级——正常 Collector 可用时，序列回收前最后一笔有效增量不得静默丢失；
     * 本地 flush 到 registry 不等于 OTLP 已发布。实现须提供可验证的最终发布/drain 确认，
     * 确认失败须形成明确的不完整/失败信号。该子面需产品提供可验证的发布确认机制 +
     * 受控 OTLP 接收端构造「回收前最后一次增量」，实现与设计未具备前标 blocked
     * （不写成 runnable 且「不在本期断言」；不采用延迟 flush 启发式修复）。
     * 恢复条件＝产品交付最终发布/drain 确认机制（或设计侧明确降级 L1 并经用户裁决）。
     */
    @Tag("FEAT-111-A16")
    @Test
    @Story("FEAT-111-A16: meter 最终增量送达确认（!514 裁决硬断言子面——blocked·开发缺口）")
    @DisplayName("FEAT-111-A16: meter 送达硬断言（blocked·待开发）")
    void meterFinalIncrementDeliveryAssertion() {
        org.junit.jupiter.api.Assumptions.abort("FEAT-111-A16 meter 最终增量硬断言子面 blocked（PR !514 裁决）："
                + "L1 不降级——回收前最后一笔有效增量不得静默丢失；实现未提供可验证的最终发布/drain 确认机制，"
                + "受控 OTLP 接收端构造面未具备。恢复条件＝产品交付最终发布确认机制或设计侧经用户裁决降级 L1。");
    }
}
/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.ascend.sit.cases.integration.edpa2_feat128;

import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.Feat128SutHelper;
import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.IntentMockProxy;
import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.OtlpSpanCollector;
import com.huawei.ascend.sit.cases.integration.edpa2_session_persistence.fixture.Edpa2AgentHttpClient;
import com.huawei.ascend.sit.cases.integration.edpa2_session_persistence.fixture.Edpa2DemoLauncher;
import io.qameta.allure.Feature;
import io.qameta.allure.Story;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FEAT-128 P0 §6.2 路由决策观测（RoutingDecision）——双通道断言：A2A 业务终态 + OTLP Span。
 *
 * <p>覆盖：S05 唯一目标与仲裁选择（策略/实际双通道） / S06 多候选用户选择等待 /
 * S07 策略动作与实际路径背离。属性字典（M2 冒烟首跑实测）：
 * {@code moa.policy.action|reason|candidates.count|ids}（策略通道，决策即写）、
 * {@code moa.routing.actual.path|reason / target.determined|id / result}（实际通道，
 * resolveCandidates 定径后 observation.complete 收口——路由在后续能力发现前结束）。</p>
 *
 * <p>S05b/S06 依赖真 LLM 仲裁（qwen3.8-max）；S07 用原生识别 + testdata 自定义目录
 * {@code candidates-l1-unsupported.json} 构造 SKILL 候选指向未部署 skill agent
 * （missing-test-skill-xyz），触发 {@code ExecutionEngine.supports=false}。</p>
 */
@Feature("FEAT-128: MoA 意图召回与路由决策可观测")
@Tag("integration")
@Tag("feat-128")
@DisplayName("FEAT-128.decision 路由决策观测")
final class RoutingDecisionAcceptanceTest {

    private static final String ROUTING = "moa.routing.decision";
    private static final String RECALL_CALLER = "moa.intent.recall.call";
    private static final String CARD_CALLER = "moa.task.cardinality";
    private static final String CAPACITY = "cap.resource.capacity.query";
    private static final String RESERVATION = "cap.resource.reservation";
    private static final String CATALOG = "cap.resource.catalog";

    /** S05a 唯一目标：单候选 SINGLE 不经仲裁，未仲裁有原因说明（actual.reason=SINGLE）。 */
    @Story("decision: 唯一目标快路径未仲裁")
    @DisplayName("FEAT-128.decision.s05a: 唯一目标直接 FAST 且未仲裁有原因")
    @Test
    void feat128S05UniqueTargetFastWithoutArbitration() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Edpa2AgentHttpClient client = new Edpa2AgentHttpClient(l1.baseUrl());
            String query = Feat128SutHelper.uniqueQuery("s05a");

            Edpa2AgentHttpClient.A2aResponse resp =
                    client.sendStreamingMessage(query, Feat128SutHelper.newContextId(),
                            Feat128SutHelper.INVOKE_TIMEOUT);

            assertThat(resp.statusCode()).as("业务通道有终态（S05a 双通道门禁-业务侧）").isEqualTo(200);
            assertThat(resp.finalTaskState()).as("业务终态非空").isNotBlank();

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING, s -> true,
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S05a routing attrs=%s%n", routing.attributes());

            assertThat(routing.attr("moa.routing.source")).as("正常路由来源")
                    .isEqualTo("normal_routing");
            // 策略通道：单候选 SINGLE → FAST
            assertThat(routing.attr("moa.policy.reason")).as("策略原因=SINGLE")
                    .isEqualTo("SINGLE");
            assertThat(routing.attr("moa.policy.action")).as("策略动作=FAST")
                    .isEqualTo("FAST");
            assertThat(routing.attr("moa.policy.candidates.count")).as("策略候选数=1")
                    .isEqualTo("1");
            assertThat(routing.attr("moa.policy.candidates.ids")).as("策略候选含容量卡")
                    .contains(CAPACITY);
            // 实际通道：FAST 落地，目标确定；未仲裁有原因说明
            assertThat(routing.attr("moa.routing.actual.path")).as("实际路径=FAST")
                    .isEqualTo("FAST");
            assertThat(routing.attr("moa.routing.actual.reason")).as("未仲裁原因说明=SINGLE")
                    .isEqualTo("SINGLE");
            assertThat(routing.attr("moa.routing.target.determined")).as("目标已确定")
                    .isEqualTo("true");
            assertThat(routing.attr("moa.routing.target.id")).as("目标=容量卡")
                    .isEqualTo(CAPACITY);
            assertThat(routing.attr("moa.arbitration.executed")).as("单候选不触发仲裁")
                    .isEqualTo("false");
            assertThat(routing.attr("moa.routing.result")).as("路由结果=success")
                    .isEqualTo("success");
        }
    }

    /**
     * S05b 仲裁选择：召回 A、B 两候选，仲裁选中 A——保留仲裁输入（2 候选）与
     * 选择结果（A）；策略/实际均 FAST，目标为 A。
     */
    @Story("decision: 仲裁选择目标")
    @DisplayName("FEAT-128.decision.s05b: 双候选仲裁选中单目标策略实际均 FAST")
    @Test
    void feat128S05ArbitrationSelectsSingleTarget() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Edpa2AgentHttpClient client = new Edpa2AgentHttpClient(l1.baseUrl());
            // "容量"命中召回 A、"预留"命中召回 B；语句明确只办 A 以驱动仲裁单选
            String query = "只查询可用容量，先不要预留（工单 " + Feat128SutHelper.uniqueToken("s05b")
                    + UUID.randomUUID().toString().substring(0, 8) + "）";

            Edpa2AgentHttpClient.A2aResponse resp =
                    client.sendStreamingMessage(query, Feat128SutHelper.newContextId(),
                            Feat128SutHelper.INVOKE_TIMEOUT);

            assertThat(resp.statusCode()).as("业务通道有终态（S05b 双通道门禁-业务侧）").isEqualTo(200);
            assertThat(resp.finalTaskState()).as("业务终态非空").isNotBlank();

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING, s -> true,
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S05b routing attrs=%s%n", routing.attributes());

            // 仲裁输入保留（2 候选）与选择结果（选中 A）
            assertThat(routing.attr("moa.arbitration.executed")).as("双候选 SINGLE 触发仲裁")
                    .isEqualTo("true");
            assertThat(routing.attr("moa.arbitration.input.candidates.count"))
                    .as("仲裁输入保留 2 候选").isEqualTo("2");
            assertThat(routing.attr("moa.arbitration.input.candidates.ids"))
                    .as("仲裁输入含 A、B").contains(CAPACITY).contains(RESERVATION);
            assertThat(routing.attr("moa.arbitration.result")).as("仲裁已裁决")
                    .isEqualTo("resolved");
            assertThat(routing.attr("moa.arbitration.selected.count"))
                    .as("仲裁选中 1 个").isEqualTo("1");
            assertThat(routing.attr("moa.arbitration.selected.ids")).as("仲裁选中 A")
                    .contains(CAPACITY);
            // 策略/实际均 FAST，目标为 A
            assertThat(routing.attr("moa.policy.reason")).as("策略原因=arbitrated_single")
                    .isEqualTo("arbitrated_single");
            assertThat(routing.attr("moa.policy.action")).as("策略动作=FAST")
                    .isEqualTo("FAST");
            assertThat(routing.attr("moa.routing.actual.path")).as("实际路径=FAST")
                    .isEqualTo("FAST");
            assertThat(routing.attr("moa.routing.actual.reason"))
                    .as("实际原因=arbitrated_single").isEqualTo("arbitrated_single");
            assertThat(routing.attr("moa.routing.target.determined")).as("目标已确定")
                    .isEqualTo("true");
            assertThat(routing.attr("moa.routing.target.id")).as("目标=A（容量卡）")
                    .isEqualTo(CAPACITY);
            assertThat(routing.attr("moa.routing.result")).as("路由结果=success")
                    .isEqualTo("success");
        }
    }

    /**
     * S06 多候选用户选择等待：仲裁保留 2 个可执行候选需用户选择——提交查询后
     * 用户暂不答复（等待 ≥60s），实际路径 FAST_SELECT、目标未定，路由记录已结束
     * （60 秒用户等待不进入路由耗时）。
     */
    @Story("decision: 多候选用户选择等待")
    @DisplayName("FEAT-128.decision.s06: 双候选等待用户选择路由已结束")
    @Test
    void feat128S06MultiCandidateSelectionWaitsForUser() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Edpa2AgentHttpClient client = new Edpa2AgentHttpClient(l1.baseUrl());
            // "容量"与"预留"两关键词召回 A、B；两件事都办驱动仲裁保留双候选
            String query = "查询可用容量和预留资源，两件事都帮我办理（工单 "
                    + Feat128SutHelper.uniqueToken("s06")
                    + UUID.randomUUID().toString().substring(0, 8) + "）";

            Edpa2AgentHttpClient.A2aResponse resp =
                    client.sendStreamingMessage(query, Feat128SutHelper.newContextId(),
                            Feat128SutHelper.INVOKE_TIMEOUT);

            assertThat(resp.statusCode()).as("业务通道有终态（S06 双通道门禁-业务侧）")
                    .isEqualTo(200);
            assertThat(resp.finalTaskState()).as("多候选选择等待业务终态=INPUT_REQUIRED")
                    .contains("INPUT_REQUIRED");

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING, s -> true,
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S06 routing attrs=%s%n", routing.attributes());

            // 策略保留 2 个可执行候选需用户选择：SELECT + arbitrated_multiple
            assertThat(routing.attr("moa.policy.action")).as("策略动作=SELECT")
                    .isEqualTo("SELECT");
            assertThat(routing.attr("moa.policy.reason")).as("策略原因=arbitrated_multiple")
                    .isEqualTo("arbitrated_multiple");
            assertThat(routing.attr("moa.policy.candidates.count")).as("策略保留 2 候选")
                    .isEqualTo("2");
            assertThat(routing.attr("moa.arbitration.executed")).as("多候选触发仲裁")
                    .isEqualTo("true");
            assertThat(routing.attr("moa.arbitration.selected.count"))
                    .as("仲裁保留 2 可执行候选").isEqualTo("2");
            // 实际路径 FAST_SELECT、目标未定；路由记录已结束
            assertThat(routing.attr("moa.routing.actual.path")).as("实际路径=FAST_SELECT")
                    .isEqualTo("FAST_SELECT");
            assertThat(routing.attr("moa.routing.target.determined")).as("目标未定")
                    .isEqualTo("false");
            assertThat(routing.attr("moa.routing.result")).as("路由结果=success")
                    .isEqualTo("success");
            long durationBeforeWait = durationMs(routing);
            assertThat(durationBeforeWait).as("路由在交出选择请求前结束（时长 %sms < 60s）",
                    durationBeforeWait).isLessThan(60_000L);

            // 用户暂不答复（等待 ≥60s）：路由时长不增长（用户等待不进入路由耗时）
            Thread.sleep(60_000L);
            OtlpSpanCollector.SpanData afterWait = collector.spansByName(ROUTING).stream()
                    .filter(sd -> sd.traceId().equals(routing.traceId()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("60s 等待后路由 Span 仍应保留"));
            long durationAfterWait = durationMs(afterWait);
            System.out.printf("[feat128] S06 routing duration beforeWait=%sms afterWait=%sms%n",
                    durationBeforeWait, durationAfterWait);
            assertThat(durationAfterWait).as("60s 用户等待后路由时长不增长")
                    .isEqualTo(durationBeforeWait);
            assertThat(durationAfterWait).as("用户等待不进入路由耗时").isLessThan(60_000L);
        }
    }

    /**
     * S07 策略动作与实际路径背离：策略选快路径但执行器不支持目标候选（SKILL 卡
     * 指向未部署 skill agent）——策略 FAST、实际 SLOW 分别可查，
     * {@code moa.routing.actual.reason} 记录回退原因 executor_unsupported（与策略原因
     * 分开），路由在后续能力发现前结束（能力发现/规划时间不进入路由耗时）。
     */
    @Story("decision: 策略动作与实际路径背离")
    @DisplayName("FEAT-128.decision.s07: 策略FAST实际SLOW背离原因分开可查")
    @Test
    void feat128S07PolicyFastActualSlowDivergence() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector.baseUrl(),
                     Feat128SutHelper.POSTURE_DEV, null,
                     Feat128SutHelper.candidatePackResource("candidates-l1-unsupported.json"),
                     Map.of()).start()) {
            Edpa2AgentHttpClient client = new Edpa2AgentHttpClient(l1.baseUrl());
            // 原生识别按关键词命中"引擎不支持测试卡"（唯一命中，SINGLE）
            String query = "引擎不支持测试（工单 " + Feat128SutHelper.uniqueToken("s07")
                    + UUID.randomUUID().toString().substring(0, 8) + "）";

            Edpa2AgentHttpClient.A2aResponse resp =
                    client.sendStreamingMessage(query, Feat128SutHelper.newContextId(),
                            Feat128SutHelper.INVOKE_TIMEOUT);

            assertThat(resp.statusCode()).as("业务通道有终态（S07 双通道门禁-业务侧）").isEqualTo(200);
            assertThat(resp.finalTaskState()).as("业务终态非空").isNotBlank();

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING, s -> true,
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S07 routing attrs=%s%n", routing.attributes());

            // 策略通道：单候选 SINGLE → FAST（策略不知晓执行器能力）
            assertThat(routing.attr("moa.policy.reason")).as("策略原因=SINGLE")
                    .isEqualTo("SINGLE");
            assertThat(routing.attr("moa.policy.action")).as("策略动作=FAST")
                    .isEqualTo("FAST");
            assertThat(routing.attr("moa.policy.candidates.ids")).as("策略候选=不支持测试卡")
                    .contains("cap.test.unsupported");
            // 实际通道：SLOW 回退，executor_unsupported 与策略原因分开可查
            assertThat(routing.attr("moa.routing.actual.path")).as("实际路径=SLOW（背离）")
                    .isEqualTo("SLOW");
            assertThat(routing.attr("moa.routing.actual.reason"))
                    .as("实际原因=executor_unsupported（与策略原因分开）")
                    .isEqualTo("executor_unsupported");
            assertThat(routing.attr("moa.routing.target.determined")).as("回退后目标未定")
                    .isEqualTo("false");
            assertThat(routing.attr("moa.routing.result")).as("背离非路由失败")
                    .isEqualTo("success");
            // 路由在后续能力发现前结束：路由时长不含能力发现/规划
            long duration = durationMs(routing);
            System.out.printf("[feat128] S07 routing duration=%sms%n", duration);
            assertThat(duration).as("路由在能力发现前结束（时长 %sms < 30s）", duration)
                    .isLessThan(30_000L);
        }
    }

    /**
     * S13a 任务数分析 MULTIPLE：分析已执行并取得结果（cardinality.obtained=true、
     * result=MULTIPLE），多任务分类不经仲裁走慢路径（策略/实际均 SLOW），目标不因
     * 多任务而误定，路由记录可区分"SINGLE 未仲裁"与"MULTIPLE 分类直落 SLOW"。
     */
    @Story("decision: 多任务分类直落慢路径")
    @DisplayName("FEAT-128.decision.s13a: MULTIPLE 分类已取得策略实际均 SLOW")
    @Test
    void feat128S13aMultipleCardinalityRoutesSlowWithoutTarget() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Edpa2AgentHttpClient client = new Edpa2AgentHttpClient(l1.baseUrl());
            // "容量"与"compute 目录"两关键词命中召回；"再"驱动任务数分类 MULTIPLE
            String query = "查询可用容量再查询compute目录（工单 "
                    + Feat128SutHelper.uniqueToken("s13a")
                    + UUID.randomUUID().toString().substring(0, 8) + "）";

            Edpa2AgentHttpClient.A2aResponse resp =
                    client.sendStreamingMessage(query, Feat128SutHelper.newContextId(),
                            Feat128SutHelper.INVOKE_TIMEOUT);

            assertThat(resp.statusCode()).as("业务通道有终态（S13a 双通道门禁-业务侧）").isEqualTo(200);
            assertThat(resp.finalTaskState()).as("业务终态非空").isNotBlank();

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING, s -> true,
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S13a routing attrs=%s%n", routing.attributes());

            // 分析已执行并取得结果：MULTIPLE 如实记录，不冒充 SINGLE
            assertThat(routing.attr("moa.cardinality.obtained"))
                    .as("任务数分析已取得结果").isEqualTo("true");
            assertThat(routing.attr("moa.cardinality.result")).as("分类=MULTIPLE")
                    .isEqualTo("MULTIPLE");
            assertThat(routing.attr("moa.recall.obtained")).as("召回已取得").isEqualTo("true");
            // 多任务不经仲裁直落慢路径
            assertThat(routing.attr("moa.arbitration.executed"))
                    .as("MULTIPLE 分类不触发仲裁").isEqualTo("false");
            assertThat(routing.attr("moa.policy.action")).as("策略动作=SLOW").isEqualTo("SLOW");
            assertThat(routing.attr("moa.routing.actual.path")).as("实际路径=SLOW")
                    .isEqualTo("SLOW");
            // 目标不因多任务误定
            assertThat(routing.attr("moa.routing.target.determined")).as("目标未定")
                    .isEqualTo("false");
            assertThat(routing.attr("moa.routing.target.id")).as("目标不因多任务误定").isNull();
            assertThat(routing.attr("moa.routing.result")).as("路由结果=success")
                    .isEqualTo("success");
        }
    }

    /**
     * S13b 任务数分析 UNKNOWN：经 {@link IntentMockProxy#rewritePath} 把 /cardinality
     * 响应改写为 UNKNOWN（mock 判定表永不返回该取值）——路由如实记录"已取得结果但
     * 取值未知"，不冒充 SINGLE 选快路径、也不当作分析失败，直落 SLOW 且目标未定。
     */
    @Story("decision: 未知分类直落慢路径")
    @DisplayName("FEAT-128.decision.s13b: UNKNOWN 分类已取得不冒充 SINGLE 走 SLOW")
    @Test
    void feat128S13bUnknownCardinalityRoutesSlowWithoutTarget() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             IntentMockProxy proxy = IntentMockProxy.start(mock.baseUrl());
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, proxy.baseUrl()).start()) {
            proxy.rewritePath("/cardinality", "{\"cardinality\":\"UNKNOWN\"}");
            Edpa2AgentHttpClient client = new Edpa2AgentHttpClient(l1.baseUrl());
            String query = Feat128SutHelper.uniqueQuery("s13b");

            Edpa2AgentHttpClient.A2aResponse resp =
                    client.sendStreamingMessage(query, Feat128SutHelper.newContextId(),
                            Feat128SutHelper.INVOKE_TIMEOUT);

            assertThat(resp.statusCode()).as("业务通道有终态（S13b 双通道门禁-业务侧）").isEqualTo(200);
            assertThat(resp.finalTaskState()).as("业务终态非空").isNotBlank();

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING, s -> true,
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S13b routing attrs=%s%n", routing.attributes());

            // 分析已执行并取得结果，但取值 UNKNOWN：不冒充失败也不冒充 SINGLE
            assertThat(routing.attr("moa.cardinality.obtained"))
                    .as("任务数分析已取得结果（取值未知非未取得）").isEqualTo("true");
            assertThat(routing.attr("moa.cardinality.result")).as("分类=UNKNOWN")
                    .isEqualTo("UNKNOWN");
            assertThat(routing.attr("moa.arbitration.executed"))
                    .as("UNKNOWN 分类不触发仲裁").isEqualTo("false");
            assertThat(routing.attr("moa.policy.action")).as("策略动作=SLOW").isEqualTo("SLOW");
            assertThat(routing.attr("moa.routing.actual.path")).as("实际路径=SLOW")
                    .isEqualTo("SLOW");
            assertThat(routing.attr("moa.routing.target.determined")).as("目标未定")
                    .isEqualTo("false");
            assertThat(routing.attr("moa.routing.target.id")).as("未知分类不误定目标").isNull();
            assertThat(routing.attr("moa.routing.result")).as("未知分类非路由失败")
                    .isEqualTo("success");
        }
    }

    /**
     * S19 仲裁选择上限边界：召回 3 候选、任务数 SINGLE，仲裁保留全部 3 个可执行候选
     * 交用户选择（普通路由用户选择候选数上限 3，区别于入口交接的 32 上限）——
     * FAST_SELECT 下仲裁输入/选择结果均如实保留 3，目标未定、路由在交出选择前结束。
     */
    @Story("decision: 仲裁选择候选数上限")
    @DisplayName("FEAT-128.decision.s19: 三候选仲裁保留三个交用户选择")
    @Test
    void feat128S19ArbitrationKeepsThreeCandidatesForUserSelection() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Edpa2AgentHttpClient client = new Edpa2AgentHttpClient(l1.baseUrl());
            // 三关键词命中召回 3 候选；"三件事都办"驱动仲裁保留全部（任务数 SINGLE）
            String query = "查询可用容量、预留资源以及compute目录，三件事都帮我办理（工单 "
                    + Feat128SutHelper.uniqueToken("s19")
                    + UUID.randomUUID().toString().substring(0, 8) + "）";

            Edpa2AgentHttpClient.A2aResponse resp =
                    client.sendStreamingMessage(query, Feat128SutHelper.newContextId(),
                            Feat128SutHelper.INVOKE_TIMEOUT);

            assertThat(resp.statusCode()).as("业务通道有终态（S19 双通道门禁-业务侧）").isEqualTo(200);
            assertThat(resp.finalTaskState()).as("多候选选择等待业务终态=INPUT_REQUIRED")
                    .contains("INPUT_REQUIRED");

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING, s -> true,
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S19 routing attrs=%s%n", routing.attributes());

            // 仲裁输入与选择结果均如实保留 3（普通路由用户选择上限）
            assertThat(routing.attr("moa.arbitration.executed")).as("多候选触发仲裁")
                    .isEqualTo("true");
            assertThat(routing.attr("moa.arbitration.input.candidates.count"))
                    .as("仲裁输入 3 候选").isEqualTo("3");
            assertThat(routing.attr("moa.arbitration.input.candidates.ids"))
                    .as("仲裁输入含容量/预留/目录三卡").contains(CAPACITY, RESERVATION, CATALOG);
            assertThat(routing.attr("moa.arbitration.selected.count"))
                    .as("仲裁保留 3 个可执行候选").isEqualTo("3");
            assertThat(routing.attr("moa.policy.action")).as("策略动作=SELECT")
                    .isEqualTo("SELECT");
            assertThat(routing.attr("moa.routing.actual.path")).as("实际路径=FAST_SELECT")
                    .isEqualTo("FAST_SELECT");
            assertThat(routing.attr("moa.routing.target.determined")).as("目标未定")
                    .isEqualTo("false");
            assertThat(routing.attr("moa.routing.result")).as("路由结果=success")
                    .isEqualTo("success");
            long duration = durationMs(routing);
            assertThat(duration).as("路由在交出选择请求前结束（时长 %sms < 60s）", duration)
                    .isLessThan(60_000L);
        }
    }

    /**
     * S20 模型记录复用真调用（含 G5 差距证据，known-gap）：双候选仲裁选中单目标
     * （S05b 范式），仲裁真实调用模型（resolved）。判定表期望"仲裁记录关联已有
     * 模型 Span（不复制节点、不采 Token）"——实测 demo 栈模型链路（ModelCalls
     * 基座调用）无 OTel 模型 Span（同 trace 仅有 A2A 侧 http.request，无
     * gen_ai 埋点），正向"关联复用"证据不可得，登记差距 G5：模型侧 span 缺失。
     * 如实登记侧（SUT 已满足）断言置绿：仲裁记录如实裁决、不冒充模型节点、
     * 不采集模型 Token/思维过程；正向断言按期望写、实跑红即差距证据。</p>
     */
    @Story("decision: 仲裁记录复用真模型调用")
    @DisplayName("FEAT-128.decision.s20: 仲裁真调用模型记录如实登记模型span差距")
    @Test
    @Tag("known-gap")
    @Timeout(240)
    void feat128S20ArbitrationSpanCorrelatesRealLlmHttpCall() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Edpa2AgentHttpClient client = new Edpa2AgentHttpClient(l1.baseUrl());
            // "容量"召回 A、"预留"召回 B；语句明确只办 A 以驱动仲裁单选（触发一次 LLM 仲裁）
            String query = "只查询可用容量，先不要预留（工单 " + Feat128SutHelper.uniqueToken("s20")
                    + UUID.randomUUID().toString().substring(0, 8) + "）";

            Edpa2AgentHttpClient.A2aResponse resp =
                    client.sendStreamingMessage(query, Feat128SutHelper.newContextId(),
                            Feat128SutHelper.INVOKE_TIMEOUT);

            assertThat(resp.statusCode()).as("业务通道有终态（S20 双通道门禁-业务侧）").isEqualTo(200);

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING,
                    s -> "true".equals(s.get("moa.arbitration.executed")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S20 routing attrs=%s%n", routing.attributes());

            // 如实登记（绿）：仲裁真实调用模型并如实裁决
            assertThat(routing.attr("moa.arbitration.result")).as("仲裁已裁决")
                    .isEqualTo("resolved");
            assertThat(routing.attr("moa.arbitration.selected.count")).as("仲裁选中 1 个")
                    .isEqualTo("1");
            assertThat(routing.attr("moa.arbitration.selected.ids")).as("仲裁选中 A")
                    .contains(CAPACITY);

            // 同 trace 全 Span（证据输出：模型 span 是否在当前上下文可关联）
            List<OtlpSpanCollector.SpanData> traceSpans = collector.allSpans().stream()
                    .filter(sd -> sd.traceId().equals(routing.traceId())).toList();
            traceSpans.forEach(sd -> System.out.printf(
                    "[feat128] S20 trace span name=%s attrs=%s%n", sd.name(), sd.attributes()));

            OtlpSpanCollector.SpanData arbitration = traceSpans.stream()
                    .filter(sd -> "moa.intent.arbitration".equals(sd.name())).findFirst()
                    .orElseThrow(() -> new AssertionError("同 trace 缺少仲裁 span"));

            // 如实登记（绿）：仲裁/路由 span 不冒充模型节点、不采集模型 Token 或思维过程
            for (OtlpSpanCollector.SpanData span : List.of(arbitration, routing)) {
                assertThat(span.attributes().keySet().stream()
                        .filter(key -> key.startsWith("gen_ai.")).toList())
                        .as("%s 不带 gen_ai 模型节点属性（不冒充、不采 Token）", span.name())
                        .isEmpty();
                assertThat(span.attr("exception.type")).as("%s 无异常", span.name()).isNull();
            }

            // 差距断言（G5，预期 FAIL=差距证据）：期望同 trace 存在指向 LLM endpoint 的
            // 模型调用 Span（一次裁决一次调用）；实测 demo 栈模型链路无 gen_ai 埋点、
            // 无指向 maas 的模型 http span，"关联已有模型记录"不可演示。
            List<OtlpSpanCollector.SpanData> llmHttp = traceSpans.stream()
                    .filter(sd -> sd.attributes().values().stream()
                            .map(String::valueOf)
                            .anyMatch(v -> v.contains("maas.aliyuncs.com")
                                    || v.contains("gen_ai.operation.name")))
                    .toList();
            assertThat(llmHttp).as("G5 差距：仲裁真实模型调用应在同 trace 关联已有模型 Span"
                    + "（testplan §5.20 期望-复用列；实测模型链路无 OTel 埋点）").isNotEmpty();
            assertThat(llmHttp).as("G5 差距：模型调用唯一（一次裁决一次调用，不复制模型节点）")
                    .hasSize(1);
        }
    }

    /**
     * S24 策略阻断/选择不映射技术错误：正常判定（用户选择 SELECT、多任务分类 SLOW）
     * 的路由 Span 不携带技术错误属性——无 {@code moa.routing.failure.stage/category}、
     * 无 {@code exception.type}、result=success。入口校验/业务阻断（BLOCKED 无技术分类）
     * 由 Entry 类 S09e/S15b/S15a 覆盖，本场景补"选择/慢路径正常判定"两侧。
     */
    @Story("decision: 正常判定不带技术错误属性")
    @DisplayName("FEAT-128.decision.s24: 选择与慢路径正常判定无技术错误")
    @Test
    void feat128S24NormalDecisionsCarryNoTechnicalError() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Edpa2AgentHttpClient client = new Edpa2AgentHttpClient(l1.baseUrl());

            // 正常用户选择（SELECT）：双候选仲裁保留交用户
            String selectToken = Feat128SutHelper.uniqueToken("s24sel");
            String selectQuery = "查询可用容量和预留资源，两件事都帮我办理（工单 "
                    + selectToken + UUID.randomUUID().toString().substring(0, 8) + "）";
            client.sendStreamingMessage(selectQuery, Feat128SutHelper.newContextId(),
                    Feat128SutHelper.INVOKE_TIMEOUT);
            OtlpSpanCollector.SpanData select = collector.awaitSpan(ROUTING,
                    s -> String.valueOf(s.get("moa.request.query")).contains(selectToken),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S24 SELECT routing attrs=%s%n", select.attributes());

            assertThat(select.attr("moa.policy.action")).as("策略动作=SELECT").isEqualTo("SELECT");
            assertThat(select.attr("moa.routing.actual.path")).as("实际路径=FAST_SELECT")
                    .isEqualTo("FAST_SELECT");
            assertThat(select.attr("moa.routing.failure.stage"))
                    .as("正常选择不记失败阶段").isNull();
            assertThat(select.attr("moa.routing.failure.category"))
                    .as("正常选择不记技术错误分类").isNull();
            assertThat(select.attr("exception.type")).as("正常选择无异常类型").isNull();
            assertThat(select.attr("moa.routing.result")).as("正常选择路由成功")
                    .isEqualTo("success");

            // 正常慢路径（SLOW）：MULTIPLE 分类直落
            String slowToken = Feat128SutHelper.uniqueToken("s24slow");
            String slowQuery = "查询可用容量再查询compute目录（工单 "
                    + slowToken + UUID.randomUUID().toString().substring(0, 8) + "）";
            client.sendStreamingMessage(slowQuery, Feat128SutHelper.newContextId(),
                    Feat128SutHelper.INVOKE_TIMEOUT);
            OtlpSpanCollector.SpanData slow = collector.awaitSpan(ROUTING,
                    s -> String.valueOf(s.get("moa.request.query")).contains(slowToken),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S24 SLOW routing attrs=%s%n", slow.attributes());

            assertThat(slow.attr("moa.policy.action")).as("策略动作=SLOW").isEqualTo("SLOW");
            assertThat(slow.attr("moa.routing.actual.path")).as("实际路径=SLOW")
                    .isEqualTo("SLOW");
            assertThat(slow.attr("moa.routing.failure.stage"))
                    .as("正常慢路径不记失败阶段").isNull();
            assertThat(slow.attr("moa.routing.failure.category"))
                    .as("正常慢路径不记技术错误分类").isNull();
            assertThat(slow.attr("exception.type")).as("正常慢路径无异常类型").isNull();
            assertThat(slow.attr("moa.routing.result")).as("正常慢路径路由成功")
                    .isEqualTo("success");
        }
    }

    /**
     * S25 三个耗时关系（并行）：召回与任务数分析两 SPI 并行注入延迟（80ms/120ms），
     * 路由总耗时不按串行相加（≈并行 max 而非 sum）。单候选 SINGLE 不触发仲裁 LLM，
     * 隔离出"召回 ∥ 任务数分析"这一层并行证据。耗时断言用 SpanData 起止时刻
     * （caller 时长、两者重叠、路由收口不早于最晚 caller）。
     */
    @Story("decision: 召回与任务数分析并行")
    @DisplayName("FEAT-128.decision.s25: 两分析并行路由耗时不串行相加")
    @Test
    void feat128S25RecallAndCardinalityRunInParallel() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             IntentMockProxy proxy = IntentMockProxy.start(mock.baseUrl());
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, proxy.baseUrl()).start()) {
            proxy.delayPath("/intent", 80);
            proxy.delayPath("/cardinality", 120);
            Edpa2AgentHttpClient client = new Edpa2AgentHttpClient(l1.baseUrl());
            String query = Feat128SutHelper.uniqueQuery("s25");

            Edpa2AgentHttpClient.A2aResponse resp =
                    client.sendStreamingMessage(query, Feat128SutHelper.newContextId(),
                            Feat128SutHelper.INVOKE_TIMEOUT);

            assertThat(resp.statusCode()).as("业务通道有终态（S25 双通道门禁-业务侧）").isEqualTo(200);

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING, s -> true,
                    Feat128SutHelper.SPAN_TIMEOUT);
            OtlpSpanCollector.SpanData recallCaller = collector.awaitSpan(RECALL_CALLER, s -> true,
                    Feat128SutHelper.SPAN_TIMEOUT);
            OtlpSpanCollector.SpanData cardCaller = collector.awaitSpan(CARD_CALLER, s -> true,
                    Feat128SutHelper.SPAN_TIMEOUT);
            long routingMs = durationMs(routing);
            long recallMs = durationMs(recallCaller);
            long cardMs = durationMs(cardCaller);
            System.out.printf("[feat128] S25 routing=%sms recall=%sms cardinality=%sms%n",
                    routingMs, recallMs, cardMs);

            // 两 caller 各自承载注入延迟（外接链路透明转发）
            assertThat(recallMs).as("召回 caller 时长 %dms ≥ 70ms（注入 80ms）", recallMs)
                    .isGreaterThanOrEqualTo(70L);
            assertThat(cardMs).as("任务数 caller 时长 %dms ≥ 110ms（注入 120ms）", cardMs)
                    .isGreaterThanOrEqualTo(110L);
            // 并行证据：两 caller 起止时间重叠
            assertThat(recallCaller.startNanos() < cardCaller.endNanos()
                    && cardCaller.startNanos() < recallCaller.endNanos())
                    .as("召回与任务数分析起止重叠（并行执行）").isTrue();
            // 路由收口不早于最晚 caller；总耗时不按串行相加（相对判定，不受
            // caller 端网络绝对抖动影响：并行时 routing ≈ max(两者) < sum(两者)）
            assertThat(routing.endNanos()).as("路由收口不早于并行调用最晚结束")
                    .isGreaterThanOrEqualTo(Math.max(recallCaller.endNanos(),
                            cardCaller.endNanos()));
            assertThat(routingMs).as("路由耗时 %sms 不串行相加（< 召回%dms+任务数%dms 之和）",
                            routingMs, recallMs, cardMs)
                    .isLessThan(recallMs + cardMs);
            assertThat(routing.attr("moa.routing.result")).as("路由结果=success")
                    .isEqualTo("success");
        }
    }

    /**
     * S26 候选三阶段区分：召回返回 A、B、C 三候选，仲裁选中 A 一个——caller Span
     * （召回候选数=3）、路由 Span 输入（仲裁输入=3）、路由 Span 选择结果（selected=1）
     * 分属不同 Span/不同属性前缀，三阶段记录不混淆；目标确定为 A。
     */
    @Story("decision: 候选三阶段记录区分")
    @DisplayName("FEAT-128.decision.s26: 召回3仲裁输入3选中1三阶段不混淆")
    @Test
    void feat128S26CandidateCountsAcrossStagesNotConfused() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Edpa2AgentHttpClient client = new Edpa2AgentHttpClient(l1.baseUrl());
            // 三关键词命中召回 3 候选；语句明确只办 A 驱动仲裁单选
            String query = "只查询可用容量，先不要预留资源也不查compute目录（工单 "
                    + Feat128SutHelper.uniqueToken("s26")
                    + UUID.randomUUID().toString().substring(0, 8) + "）";

            Edpa2AgentHttpClient.A2aResponse resp =
                    client.sendStreamingMessage(query, Feat128SutHelper.newContextId(),
                            Feat128SutHelper.INVOKE_TIMEOUT);

            assertThat(resp.statusCode()).as("业务通道有终态（S26 双通道门禁-业务侧）").isEqualTo(200);
            assertThat(resp.finalTaskState()).as("业务终态非空").isNotBlank();

            // 第一阶段：caller Span 记召回返回 3 候选（候选 JSON 在 caller 属性）
            OtlpSpanCollector.SpanData recallCaller = collector.awaitSpan(RECALL_CALLER,
                    s -> "3".equals(s.get("moa.recall.candidates.count")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S26 recall caller attrs=%s%n", recallCaller.attributes());

            assertThat(recallCaller.attr("moa.recall.candidates.count"))
                    .as("caller 记召回返回 3 候选").isEqualTo("3");
            assertThat(recallCaller.attr("moa.recall.candidates")).as("召回候选 JSON 含三卡")
                    .contains(CAPACITY).contains(RESERVATION).contains(CATALOG);

            // 第二/三阶段：路由 Span 记仲裁输入 3、选择结果 1（与 caller 的召回数分开）
            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING, s -> true,
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S26 routing attrs=%s%n", routing.attributes());

            assertThat(routing.attr("moa.arbitration.executed")).as("多候选触发仲裁")
                    .isEqualTo("true");
            assertThat(routing.attr("moa.arbitration.input.candidates.count"))
                    .as("仲裁输入 3 候选（路由侧记录）").isEqualTo("3");
            assertThat(routing.attr("moa.arbitration.selected.count"))
                    .as("仲裁选中 1 个").isEqualTo("1");
            assertThat(routing.attr("moa.arbitration.selected.ids"))
                    .as("仲裁选中 A（容量卡）").contains(CAPACITY);
            assertThat(routing.attr("moa.policy.candidates.count"))
                    .as("策略候选数=仲裁选择结果 1").isEqualTo("1");
            assertThat(routing.attr("moa.routing.target.determined")).as("目标已确定")
                    .isEqualTo("true");
            assertThat(routing.attr("moa.routing.target.id")).as("目标=A（容量卡）")
                    .isEqualTo(CAPACITY);
            assertThat(routing.attr("moa.routing.result")).as("路由结果=success")
                    .isEqualTo("success");
        }
    }

    /**
     * S14 仲裁空选择（P1）：SINGLE 多候选、仲裁正常执行但返回空选择——仲裁已执行
     * （executed=true）、结果"未解决"（unresolved，非 failure 未执行也非异常）、保留
     * 输入候选、按原规则走慢路径（SLOW/arbitration_no_match），目标未确定。
     *
     * <p>构造：查询含"可用容量""预留"关键词使召回返回 A、B 两候选（mock 关键词匹配
     * 不理解否定），无"再/然后"等多任务词 → SINGLE；真实诉求（退货退款）不在候选
     * 能力范围内 → 仲裁模型按提示词规则输出 -1（空选择，ModelIntentArbitration
     * parseAnswer L144：-1 → 空列表；RoutingObservation L167：空选择 → unresolved；
     * DefaultRequestRoutingPolicy L189：slow(candidates, arbitration_no_match)）。</p>
     */
    @Story("decision: 仲裁空选择走慢路径")
    @DisplayName("FEAT-128.decision.s14: 仲裁执行空选择未解决按原规则慢路径")
    @Test
    void feat128S14ArbitrationEmptySelectionUnresolvedSlowPath() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Edpa2AgentHttpClient client = new Edpa2AgentHttpClient(l1.baseUrl());
            String query = "我这次不查询可用容量，也不预留资源，要办理的是退货退款（工单 "
                    + Feat128SutHelper.uniqueToken("s14")
                    + UUID.randomUUID().toString().substring(0, 8) + "）";

            Edpa2AgentHttpClient.A2aResponse resp =
                    client.sendStreamingMessage(query, Feat128SutHelper.newContextId(),
                            Feat128SutHelper.INVOKE_TIMEOUT);

            assertThat(resp.statusCode()).as("业务通道有终态（S14 双通道门禁-业务侧）").isEqualTo(200);
            assertThat(resp.finalTaskState()).as("业务终态非空").isNotBlank();

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING, s -> true,
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S14 routing attrs=%s%n", routing.attributes());

            // 仲裁确实执行了（不是未执行），且无技术失败（result=unresolved 非 failure）
            assertThat(routing.attr("moa.arbitration.executed")).as("仲裁已执行")
                    .isEqualTo("true");
            assertThat(routing.attr("moa.arbitration.result")).as("仲裁结果=未解决")
                    .isEqualTo("unresolved");
            assertThat(routing.attr("moa.arbitration.selected.count"))
                    .as("空选择选中 0 个").isEqualTo("0");
            // 保留输入候选（2 候选仍完整记录）
            assertThat(routing.attr("moa.arbitration.input.candidates.count"))
                    .as("仲裁输入保留 2 候选").isEqualTo("2");
            assertThat(routing.attr("moa.arbitration.input.candidates.ids"))
                    .as("仲裁输入含 A、B").contains(CAPACITY).contains(RESERVATION);
            // 按原规则走慢路径：策略/实际均 SLOW，原因保留 arbitration_no_match
            assertThat(routing.attr("moa.policy.action")).as("策略动作=SLOW")
                    .isEqualTo("SLOW");
            assertThat(routing.attr("moa.policy.reason")).as("策略原因=arbitration_no_match")
                    .isEqualTo("arbitration_no_match");
            assertThat(routing.attr("moa.policy.candidates.count")).as("慢路径保留输入候选数")
                    .isEqualTo("2");
            assertThat(routing.attr("moa.routing.actual.path")).as("实际路径=SLOW")
                    .isEqualTo("SLOW");
            assertThat(routing.attr("moa.routing.actual.reason"))
                    .as("实际原因=arbitration_no_match").isEqualTo("arbitration_no_match");
            assertThat(routing.attr("moa.routing.target.determined")).as("空选择目标未确定")
                    .isEqualTo("false");
            assertThat(routing.attr("moa.routing.result")).as("路由结果=success")
                    .isEqualTo("success");
        }
    }

    private static long durationMs(OtlpSpanCollector.SpanData span) {
        return Math.max(0L, (span.endNanos() - span.startNanos()) / 1_000_000L);
    }
}

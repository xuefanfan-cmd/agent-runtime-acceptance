/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.ascend.sit.cases.integration.edpa2_feat128;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.Feat128A2aClient;
import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.Feat128SutHelper;
import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.OtlpSpanCollector;
import com.huawei.ascend.sit.cases.integration.edpa2_session_persistence.fixture.Edpa2DemoLauncher;
import io.qameta.allure.Feature;
import io.qameta.allure.Story;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FEAT-128 P0 §6.3 路由入口观测（RoutingEntry）——双通道断言：A2A 业务终态 + OTLP Span。
 *
 * <p>覆盖入口序：显式意图直达（S09a，RequestEnvelope intent 外壳）/ 挂起任务查询本地路径
 * （S09b/S15a，SuspendedTaskCarryout 触发词）/ 上游交接多选中断（S09c/S15d/S15e，A2A
 * {@code params.metadata.moa.intent_handoff} 注入，trustedMetadata 放行 moa.* 键）/
 * 恢复中断不重路由（S09d，同会话答复选择中断）/ 无效交互答复入口拒绝（S09e，
 * TextPart metadata.toolCallId 定向答复无有效凭据）/ 活动计划续行（S09f，continue_plan）/
 * 交接校验拒绝（S15b 混用、S15g 超 32 上限 → BLOCKED/analysis_invalid_handoff）/
 * 交接准备出错（S15c，serviceLeadOut 超预算 → BLOCKED/leadout_context_unavailable，
 * 保留实际异常）/ 交接超范围澄清（S15f，33 卡目录空 scope → REPLY）。</p>
 *
 * <p>S15 系列使用 testdata 宽目录 {@code candidates-l1-wide.json}（6 标准 + cap.test.c01~c27
 * 共 33 卡）；S09 系列使用缺省目录。S09b/S15a 的挂起任务查询为独立入口序：干净会话
 * 直发触发词（挂起任务查询与“继续已有中断”互斥，mock 业务轮必留未决交互中断）。</p>
 */
@Feature("FEAT-128: MoA 意图召回与路由决策可观测")
@Tag("integration")
@Tag("feat-128")
@DisplayName("FEAT-128.entry 路由入口观测")
final class RoutingEntryAcceptanceTest {

    private static final String ROUTING = "moa.routing.decision";
    private static final String RECALL = "moa.intent.recall.call";

    private static final String CAPACITY = "cap.resource.capacity.query";
    private static final String RESERVATION = "cap.resource.reservation";
    private static final String POINTS_DOMAIN = "cap.resource.points.domain";
    private static final String POINTS_DETAILS = "cap.resource.points.details";
    private static final String CATALOG = "cap.resource.catalog";
    private static final String PACKAGE = "cap.resource.package";
    private static final String UNSUPPORTED = "cap.test.unsupported";
    private static final String UNSUPPORTED2 = "cap.test.unsupported2";
    private static final List<String> FOUR = List.of(CAPACITY, RESERVATION, POINTS_DOMAIN, POINTS_DETAILS);

    /** 挂起控制/查询精确触发词（MoaPauseIngressHook / SuspendedTaskCarryout）。 */
    private static final String PAUSE_CMD = "挂起当前任务";
    private static final String SUSPENDED_QUERY = "查看挂起任务";

    /** S09a 显式意图：query JSON 外壳直达候选，无召回记录、无任务数分析、无策略动作。 */
    @Story("entry: 显式意图直达")
    @DisplayName("FEAT-128.entry.s09a: 显式意图标记直达候选且跳过召回与任务数分析")
    @Test
    void feat128S09aExplicitIntentEnvelopeRoutesWithoutRecall() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String query = Feat128SutHelper.uniqueQuery("s09a");
            String envelope = "{\"query\":\"" + query + "\",\"intent\":\"" + CAPACITY + "\"}";

            Feat128A2aClient.A2aResponse resp = client.send(envelope,
                    Feat128SutHelper.newContextId(), Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S09a taskState=%s statusText=%s%n",
                    resp.finalTaskState(), resp.statusText());

            assertThat(resp.statusCode()).as("业务通道有终态（S09a 双通道门禁-业务侧）").isEqualTo(200);
            assertThat(resp.finalTaskState()).as("业务终态非空").isNotBlank();

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING, s -> true,
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S09a routing attrs=%s%n", routing.attributes());

            assertThat(routing.attr("moa.routing.source")).as("路由来源=显式意图")
                    .isEqualTo("explicit_intent");
            assertThat(routing.attr("moa.routing.actual.path")).as("实际路径=FAST")
                    .isEqualTo("FAST");
            assertThat(routing.attr("moa.routing.target.determined")).as("目标确定")
                    .isEqualTo("true");
            assertThat(routing.attr("moa.routing.target.id")).as("目标=调用参数指定候选")
                    .isEqualTo(CAPACITY);
            assertThat(routing.attr("moa.policy.action")).as("显式意图不进策略（无策略动作）")
                    .isNull();
            assertThat(collector.spansByName(RECALL)).as("无召回记录（召回取得不适用）")
                    .isEmpty();
        }
    }

    /**
     * S09b 挂起任务查询：查询命中挂起任务展示词表（SuspendedTaskCarryout.matches）即走
     * LOCAL 路径——无策略动作、无 SPI 召回、路由在交出回复前结束。
     *
     * <p>会话构造：干净会话直发查询。挂起任务查询在入口判定表中是独立入口序（不与
     * “继续已有中断”并存）；本拓扑下 mock 业务轮必留未决交互中断（INPUT_REQUIRED），
     * 会把同会话后续查询导入 continue_interrupted_call（不生成新路由记录），故挂起态
     * 前置不可经 A2A 黑盒构造。LOCAL 路径对词表命中无条件生效（空列表回
     * “当前会话暂无挂起任务记录。”），与判定表 S09b 行“无策略动作、无 SPI 召回”一致。</p>
     */
    @Story("entry: 挂起任务查询本地路径")
    @DisplayName("FEAT-128.entry.s09b: 挂起任务查询 LOCAL 且无召回无策略动作")
    @Test
    void feat128S09bSuspendedTaskQueryRoutesLocal() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());

            Feat128A2aClient.A2aResponse list = client.send(SUSPENDED_QUERY,
                    Feat128SutHelper.newContextId(), Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S09b list taskState=%s statusText=%s artifact=%s%n",
                    list.finalTaskState(), list.statusText(), list.artifactText());

            assertThat(list.statusCode()).as("业务通道有终态（S09b 双通道门禁-业务侧）").isEqualTo(200);
            assertThat(list.finalTaskState()).as("业务终态非空").isNotBlank();
            assertThat(list.statusText()).as("LOCAL 路径交出挂起任务回复").contains("挂起任务");

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING,
                    s -> "suspended_tasks_query".equals(s.get("moa.routing.actual.reason")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S09b routing attrs=%s%n", routing.attributes());

            assertThat(routing.attr("moa.routing.actual.path")).as("挂起任务查询走 LOCAL")
                    .isEqualTo("LOCAL");
            assertThat(routing.attr("moa.routing.actual.reason")).as("原因=suspended_tasks_query")
                    .isEqualTo("suspended_tasks_query");
            assertThat(routing.attr("moa.policy.action")).as("无策略动作且未冒充 BLOCKED")
                    .isNull();
            assertThat(routing.attr("moa.recall.executed")).as("无 SPI 召回（未执行或未标记）")
                    .isNotEqualTo("true");
            assertThat(collector.spansByName(RECALL)).as("无 SPI 召回记录").isEmpty();
        }
    }

    /** S09c 交接多选：4 候选 FAST_SELECT 选择中断，目标未定，路由在交出选择请求前结束。 */
    @Story("entry: 上游交接多选中断")
    @DisplayName("FEAT-128.entry.s09c: 交接 4 候选 FAST_SELECT 中断且目标未定")
    @Test
    void feat128S09cHandoffSelectionInterruptKeepsTargetUndetermined() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String query = neutralQuery("s09c");
            ObjectNode handoff = Feat128A2aClient.handoff("SELECT", query, FOUR);

            Feat128A2aClient.A2aResponse resp = client.send(query,
                    Feat128SutHelper.newContextId(), handoff, null, Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S09c taskState=%s statusText=%s%n",
                    resp.finalTaskState(), resp.statusText());

            assertThat(resp.statusCode()).as("业务通道有终态（S09c 双通道门禁-业务侧）").isEqualTo(200);

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING,
                    s -> "FAST_SELECT".equals(s.get("moa.routing.actual.path")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S09c routing attrs=%s%n", routing.attributes());

            assertThat(routing.attr("moa.routing.source")).as("路由来源=上游交接")
                    .isEqualTo("handoff");
            assertThat(routing.attr("moa.policy.action")).as("策略动作=SELECT").isEqualTo("SELECT");
            assertThat(routing.attr("moa.routing.actual.path")).as("实际路径=FAST_SELECT")
                    .isEqualTo("FAST_SELECT");
            assertThat(routing.attr("moa.routing.target.determined")).as("目标未定（等用户选择）")
                    .isEqualTo("false");
            assertThat(routing.attr("moa.routing.output.candidates.count")).as("候选数=4")
                    .isEqualTo("4");
            assertThat(routing.attr("moa.routing.output.candidates.ids")).as("候选含指定交接卡")
                    .contains(CAPACITY);
            // S09c 判定表无召回要求：交接未决时 SUT 仍执行召回（0 命中，见 S15d 同场景），
            // 不对 RECALL span 缺席作断言
        }
    }

    /** S09d 恢复中断：同会话答复选择中断——不生成新路由记录，恢复原执行。 */
    @Story("entry: 恢复中断不重路由")
    @DisplayName("FEAT-128.entry.s09d: 同会话答复选择中断不生成新路由记录")
    @Test
    void feat128S09dResumeSelectionCreatesNoNewRoutingRecord() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String ctx = Feat128SutHelper.newContextId();
            String query = neutralQuery("s09d");
            ObjectNode handoff = Feat128A2aClient.handoff("SELECT", query, FOUR);

            Feat128A2aClient.A2aResponse interrupted = client.send(query, ctx, handoff, null,
                    Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S09d turn1 taskState=%s statusText=%s%n",
                    interrupted.finalTaskState(), interrupted.statusText());
            OtlpSpanCollector.SpanData first = collector.awaitSpan(ROUTING,
                    s -> "FAST_SELECT".equals(s.get("moa.routing.actual.path")),
                    Feat128SutHelper.SPAN_TIMEOUT);

            Feat128A2aClient.A2aResponse resumed = client.send("1", ctx,
                    Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S09d turn2 taskState=%s statusText=%s artifact=%s%n",
                    resumed.finalTaskState(), resumed.statusText(), resumed.artifactText());

            assertThat(resumed.statusCode()).as("业务通道有终态（S09d 双通道门禁-业务侧）")
                    .isEqualTo(200);
            assertThat(resumed.finalTaskState()).as("恢复后业务有终态").isNotBlank();

            Thread.sleep(3000);
            List<OtlpSpanCollector.SpanData> routingSpans = collector.spansByName(ROUTING);
            System.out.printf("[feat128] S09d routing span count=%d (first trace=%s)%n",
                    routingSpans.size(), first.traceId());
            assertThat(routingSpans).as("恢复中断不生成新路由记录（仅首轮一条）").hasSize(1);
        }
    }

    /**
     * S09e 无效恢复凭据的交互答复：任务已结束后以 TextPart metadata.toolCallId 定向答复
     * （runtime.remoteToolInputs 链路）——入口级拒绝，不冒充策略 BLOCKED，无新路由记录。
     */
    @Story("entry: 无效交互答复入口拒绝")
    @DisplayName("FEAT-128.entry.s09e: 无有效凭据的交互答复入口拒绝且不生成新路由记录")
    @Test
    void feat128S09eStaleInteractiveReplyRejectedAtEntry() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String ctx = Feat128SutHelper.newContextId();

            Feat128A2aClient.A2aResponse done = client.send(Feat128SutHelper.uniqueQuery("s09e"),
                    ctx, Feat128SutHelper.INVOKE_TIMEOUT);
            assertThat(done.statusCode()).as("首轮业务完成").isEqualTo(200);
            collector.awaitSpan(ROUTING, s -> true, Feat128SutHelper.SPAN_TIMEOUT);

            Feat128A2aClient.A2aResponse stale = client.send("1", ctx, null,
                    Map.of("toolCallId", "sit-stale-selection-" + Feat128SutHelper.newContextId()),
                    Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S09e stale taskState=%s statusText=%s%n",
                    stale.finalTaskState(), stale.statusText());

            boolean rejected = (stale.finalTaskState() != null
                    && (stale.finalTaskState().startsWith("ERROR")
                            || stale.finalTaskState().contains("FAILED")
                            || stale.finalTaskState().isBlank()))
                    || stale.allText().contains("已结束或恢复凭据已过期")
                    || stale.allText().contains("REMOTE_BATCH_PARENT_MISMATCH")
                    || stale.allText().contains("ERROR");
            assertThat(rejected).as("入口级拒绝（错误帧或过期话术），非路由 BLOCKED").isTrue();

            Thread.sleep(3000);
            assertThat(collector.spansByName(ROUTING))
                    .as("无效交互答复不生成新路由记录（仅首轮一条）").hasSize(1);
        }
    }

    /**
     * S09f 活动计划续行：选择中断期“暂停”将计划置为挂起（非终态、中断已清），
     * 随后新查询走 continue_plan——不生成新路由记录，沿原计划继续执行。
     */
    @Story("entry: 活动计划续行")
    @DisplayName("FEAT-128.entry.s09f: 会话内活动计划下新查询不生成新路由记录")
    @Test
    void feat128S09fActivePlanContinuesWithoutNewRoutingRecord() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String ctx = Feat128SutHelper.newContextId();
            String query = neutralQuery("s09f");
            ObjectNode handoff = Feat128A2aClient.handoff("SELECT", query, FOUR);

            Feat128A2aClient.A2aResponse turn1 = client.send(query, ctx, handoff, null,
                    Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S09f turn1 taskState=%s statusText=%s%n",
                    turn1.finalTaskState(), turn1.statusText());
            collector.awaitSpan(ROUTING,
                    s -> "FAST_SELECT".equals(s.get("moa.routing.actual.path")),
                    Feat128SutHelper.SPAN_TIMEOUT);

            Feat128A2aClient.A2aResponse pause = client.send(PAUSE_CMD, ctx,
                    Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S09f pause taskState=%s statusText=%s%n",
                    pause.finalTaskState(), pause.statusText());

            Feat128A2aClient.A2aResponse turn3 = client.send("继续处理", ctx,
                    Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S09f turn3 taskState=%s statusText=%s artifact=%s%n",
                    turn3.finalTaskState(), turn3.statusText(), turn3.artifactText());
            assertThat(turn3.statusCode()).as("业务通道有终态（S09f 双通道门禁-业务侧）")
                    .isEqualTo(200);

            Thread.sleep(3000);
            List<OtlpSpanCollector.SpanData> routingSpans = collector.spansByName(ROUTING);
            System.out.printf("[feat128] S09f routing span count=%d%n", routingSpans.size());
            assertThat(routingSpans).as("活动计划续行不生成新路由记录").hasSize(1);
        }
    }

    /**
     * S15a 交接在场的挂起任务查询：交接（params.metadata.moa.intent_handoff，宽目录环境）
     * 与挂起任务查询并存——presentSuspendedTasks 先于交接处理，仍走 LOCAL，不被交接
     * 接管成 FAST_SELECT/BLOCKED。
     *
     * <p>会话构造同 S09b：干净会话直发查询（挂起任务查询为独立入口序）。</p>
     */
    @Story("entry: 交接在场的挂起任务查询")
    @DisplayName("FEAT-128.entry.s15a: 交接在场时挂起任务查询仍走 LOCAL")
    @Test
    void feat128S15aSuspendedQueryWithHandoffStillLocal() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            ObjectNode handoff = Feat128A2aClient.handoff("SELECT", SUSPENDED_QUERY, FOUR);

            Feat128A2aClient.A2aResponse list = client.send(SUSPENDED_QUERY,
                    Feat128SutHelper.newContextId(), handoff, null, Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S15a list taskState=%s statusText=%s%n",
                    list.finalTaskState(), list.statusText());

            assertThat(list.statusCode()).as("业务通道有终态（S15a 双通道门禁-业务侧）").isEqualTo(200);
            assertThat(list.statusText()).as("LOCAL 路径交出挂起任务回复").contains("挂起任务");

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING,
                    s -> "suspended_tasks_query".equals(s.get("moa.routing.actual.reason")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S15a routing attrs=%s%n", routing.attributes());

            assertThat(routing.attr("moa.routing.actual.path")).as("挂起任务查询仍走 LOCAL")
                    .isEqualTo("LOCAL");
            assertThat(routing.attr("moa.routing.actual.reason"))
                    .isEqualTo("suspended_tasks_query");
            assertThat(routing.attr("moa.routing.actual.path")).as("未被交接冒充 BLOCKED")
                    .isNotEqualTo("BLOCKED");
            assertThat(collector.spansByName(RECALL)).as("无 SPI 召回记录").isEmpty();
        }
    }

    /** S15b 无效交接：SELECT 混用 TARGET 字段——BLOCKED/analysis_invalid_handoff，策略空。 */
    @Story("entry: 无效交接入口拒绝")
    @DisplayName("FEAT-128.entry.s15b: 混用字段的无效交接 BLOCKED 且策略空")
    @Test
    void feat128S15bInvalidHandoffBlockedAtEntry() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String query = Feat128SutHelper.uniqueQuery("s15b");
            ObjectNode handoff = Feat128A2aClient.intentHandoff("SELECT", query, FOUR);
            handoff.put("targetIntent", CAPACITY);

            Feat128A2aClient.A2aResponse resp = client.send(query,
                    Feat128SutHelper.newContextId(), Feat128A2aClient.wrapHandoff(handoff), null,
                    Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S15b taskState=%s statusText=%s raw250=%s%n",
                    resp.finalTaskState(), resp.statusText(),
                    resp.raw().substring(0, Math.min(250, resp.raw().length())));

            assertThat(resp.statusCode()).as("业务通道有终态（S15b 双通道门禁-业务侧）").isEqualTo(200);

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING,
                    s -> "BLOCKED".equals(s.get("moa.routing.actual.path")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S15b routing attrs=%s%n", routing.attributes());

            assertThat(routing.attr("moa.routing.source")).isEqualTo("handoff");
            assertThat(routing.attr("moa.routing.actual.path")).as("入口校验拒绝 BLOCKED")
                    .isEqualTo("BLOCKED");
            assertThat(routing.attr("moa.routing.actual.reason"))
                    .isEqualTo("analysis_invalid_handoff");
            assertThat(routing.attr("moa.policy.action")).as("策略空（非策略 BLOCKED）").isNull();
            assertThat(routing.attr("moa.routing.output.candidates.ids")).as("无候选输出").isNull();
            assertThat(resp.allText()).as("拒绝话术保留实际校验错误").contains("交接上下文无效");
        }
    }

    /**
     * S15c 交接准备出错：serviceLeadOut 超预算使 prepareLeadOutContext 抛错——
     * BLOCKED/leadout_context_unavailable，保留实际异常（failure.stage=leadout）。
     */
    @Story("entry: 交接准备出错")
    @DisplayName("FEAT-128.entry.s15c: 交接带出超预算 BLOCKED 且保留实际异常")
    @Test
    void feat128S15cLeadOutPrepareFailureBlockedWithPreservedError() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String query = Feat128SutHelper.uniqueQuery("s15c");
            ObjectNode handoff = Feat128A2aClient.handoffWithOversizedLeadOut("SELECT", query, FOUR);

            Feat128A2aClient.A2aResponse resp = client.send(query,
                    Feat128SutHelper.newContextId(), handoff, null, Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S15c taskState=%s statusText=%s%n",
                    resp.finalTaskState(), resp.statusText());

            assertThat(resp.statusCode()).as("业务通道有终态（S15c 双通道门禁-业务侧）").isEqualTo(200);

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING,
                    s -> "BLOCKED".equals(s.get("moa.routing.actual.path")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S15c routing attrs=%s%n", routing.attributes());

            assertThat(routing.attr("moa.routing.actual.path")).isEqualTo("BLOCKED");
            assertThat(routing.attr("moa.routing.actual.reason"))
                    .isEqualTo("leadout_context_unavailable");
            assertThat(routing.attr("moa.routing.failure.stage")).as("保留实际异常（leadout 阶段）")
                    .isEqualTo("leadout");
            assertThat(routing.attr("moa.policy.action")).as("策略空").isNull();
            assertThat(resp.allText()).contains("意图分析暂时不可用");
        }
    }

    /** S15d 宽目录交接多选：4 候选 FAST_SELECT，上限内。 */
    @Story("entry: 宽目录交接多选中断")
    @DisplayName("FEAT-128.entry.s15d: 宽目录交接 4 候选 FAST_SELECT 中断")
    @Test
    void feat128S15dWideCatalogHandoffSelectionInterrupt() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector.baseUrl(),
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl(),
                     Feat128SutHelper.candidatePackResource("candidates-l1-wide.json"), Map.of())
                     .start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String query = neutralQuery("s15d");
            ObjectNode handoff = Feat128A2aClient.handoff("SELECT", query, FOUR);

            Feat128A2aClient.A2aResponse resp = client.send(query,
                    Feat128SutHelper.newContextId(), handoff, null, Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S15d taskState=%s statusText=%s%n",
                    resp.finalTaskState(), resp.statusText());

            assertThat(resp.statusCode()).as("业务通道有终态（S15d 双通道门禁-业务侧）").isEqualTo(200);

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING,
                    s -> "FAST_SELECT".equals(s.get("moa.routing.actual.path")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S15d routing attrs=%s%n", routing.attributes());

            assertThat(routing.attr("moa.routing.source")).isEqualTo("handoff");
            assertThat(routing.attr("moa.policy.action")).isEqualTo("SELECT");
            assertThat(routing.attr("moa.routing.actual.path")).isEqualTo("FAST_SELECT");
            assertThat(routing.attr("moa.routing.target.determined"))
                    .isEqualTo("false");
            assertThat(routing.attr("moa.routing.output.candidates.count")).isEqualTo("4");
        }
    }

    /** S15e 32 候选：交接候选清单上限内（≤32）→ 仍 FAST_SELECT 选择中断。 */
    @Story("entry: 交接候选上限内")
    @DisplayName("FEAT-128.entry.s15e: 交接 32 候选 FAST_SELECT 中断（上限内）")
    @Test
    void feat128S15eHandoff32CandidatesWithinLimitSelects() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector.baseUrl(),
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl(),
                     Feat128SutHelper.candidatePackResource("candidates-l1-wide.json"), Map.of())
                     .start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String query = neutralQuery("s15e");
            ObjectNode handoff = Feat128A2aClient.handoff("SELECT", query, wideIds(32));

            Feat128A2aClient.A2aResponse resp = client.send(query,
                    Feat128SutHelper.newContextId(), handoff, null, Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S15e taskState=%s statusText=%s%n",
                    resp.finalTaskState(), resp.statusText());

            assertThat(resp.statusCode()).as("业务通道有终态（S15e 双通道门禁-业务侧）").isEqualTo(200);

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING,
                    s -> "FAST_SELECT".equals(s.get("moa.routing.actual.path")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S15e routing attrs=%s%n", routing.attributes());

            assertThat(routing.attr("moa.policy.action")).isEqualTo("SELECT");
            assertThat(routing.attr("moa.routing.actual.path")).isEqualTo("FAST_SELECT");
            assertThat(routing.attr("moa.routing.target.determined")).isEqualTo("false");
            assertThat(routing.attr("moa.routing.output.candidates.count"))
                    .as("上限内候选全部进入选择中断").isEqualTo("32");
        }
    }

    /** S15f 超范围澄清：空 scope 下 33 卡目录超出 32 上限 → REPLY 请明确服务，不执行新任务。 */
    @Story("entry: 交接超范围澄清")
    @DisplayName("FEAT-128.entry.s15f: 33 卡目录交接超上限 REPLY 请明确服务")
    @Test
    void feat128S15fOversizedScopeRepliesClarification() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector.baseUrl(),
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl(),
                     Feat128SutHelper.candidatePackResource("candidates-l1-wide.json"), Map.of())
                     .start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String query = neutralQuery("s15f");
            ObjectNode handoff = Feat128A2aClient.handoff("SELECT", query, List.of());

            Feat128A2aClient.A2aResponse resp = client.send(query,
                    Feat128SutHelper.newContextId(), handoff, null, Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S15f taskState=%s statusText=%s artifact=%s%n",
                    resp.finalTaskState(), resp.statusText(), resp.artifactText());

            assertThat(resp.statusCode()).as("业务通道有终态（S15f 双通道门禁-业务侧）").isEqualTo(200);

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING,
                    s -> "REPLY".equals(s.get("moa.routing.actual.path")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S15f routing attrs=%s%n", routing.attributes());

            assertThat(routing.attr("moa.policy.action")).as("策略动作=SELECT（保留）")
                    .isEqualTo("SELECT");
            assertThat(routing.attr("moa.routing.actual.path")).isEqualTo("REPLY");
            assertThat(routing.attr("moa.routing.target.determined")).isEqualTo("false");
            assertThat(resp.allText()).as("澄清话术：请明确具体服务").contains("请明确您");
        }
    }

    /** S15g 33 ID 显式清单：交接候选超 32 上限——入口校验拒绝 BLOCKED，策略空。 */
    @Story("entry: 交接候选超上限拒绝")
    @DisplayName("FEAT-128.entry.s15g: 33 ID 显式清单 BLOCKED 入口拒绝")
    @Test
    void feat128S15gHandoff33ExplicitIdsBlockedAtEntry() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector.baseUrl(),
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl(),
                     Feat128SutHelper.candidatePackResource("candidates-l1-wide.json"), Map.of())
                     .start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String query = neutralQuery("s15g");
            ObjectNode handoff = Feat128A2aClient.handoff("SELECT", query, wideIds(33));

            Feat128A2aClient.A2aResponse resp = client.send(query,
                    Feat128SutHelper.newContextId(), handoff, null, Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S15g taskState=%s statusText=%s%n",
                    resp.finalTaskState(), resp.statusText());

            assertThat(resp.statusCode()).as("业务通道有终态（S15g 双通道门禁-业务侧）").isEqualTo(200);

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING,
                    s -> "BLOCKED".equals(s.get("moa.routing.actual.path")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S15g routing attrs=%s%n", routing.attributes());

            assertThat(routing.attr("moa.routing.source")).isEqualTo("handoff");
            assertThat(routing.attr("moa.routing.actual.path"))
                    .as("入口校验拒绝（超 32 上限）BLOCKED").isEqualTo("BLOCKED");
            assertThat(routing.attr("moa.routing.actual.reason"))
                    .isEqualTo("analysis_invalid_handoff");
            assertThat(routing.attr("moa.policy.action")).as("策略空").isNull();
            assertThat(resp.allText()).contains("交接上下文无效");
        }
    }

    /**
     * S17 空查询：公共观测开启，提交空查询——沿既有入口处理，不虚构路由：
     * 不生成路由记录、不生成召回记录，业务原有行为不变。
     */
    @Story("entry: 空查询不虚构路由")
    @DisplayName("FEAT-128.entry.s17: 空查询无路由记录无召回记录")
    @Test
    void feat128S17EmptyQueryProducesNoRoutingRecord() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());

            Feat128A2aClient.A2aResponse resp = client.send("",
                    Feat128SutHelper.newContextId(), Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S17 taskState=%s statusText=%s text=%.120s%n",
                    resp.finalTaskState(), resp.statusText(), resp.allText());

            assertThat(resp.statusCode()).as("业务通道有响应（S17 双通道门禁-业务侧）").isEqualTo(200);

            assertThat(collector.spansByName(ROUTING)).as("空查询不生成路由记录")
                    .isEmpty();
            assertThat(collector.spansByName(RECALL)).as("空查询不生成召回记录")
                    .isEmpty();
        }
    }

    /**
     * S27a 交接空多选：交接 SELECT 携带空候选清单（通过入口校验，空清单经
     * {@code IntentHandoff.scope} 展开为全目录）但多选结果为空——目录全部为不可执行卡
     * （cap.test.unsupported/-2 均指向未部署 skill agent，ExecutionEngine.supports=false），
     * 可执行筛选后多选结果为空，选择决策落 REPLY 澄清、策略 SELECT 保留、记
     * selection_unsupported（校验未通过），目标未定、不执行新任务。
     *
     * <p>可达性说明（源码实证）：{@code selectHandoff} 字面 {@code candidates.isEmpty()}
     * 分支当前不可达——唯一 handoff 选择决策生产者 {@code DefaultRequestRoutingPolicy} L54
     * 的 guard 要求 selectionCandidates 非空，故 decision.candidates 恒非空；本用例以
     * "可执行筛选后为空"覆盖需求"交接多选为空 → REPLY"（FEAT-128 §5.1.7）的可达形态，
     * 与 S27b（显式指定不可执行候选）入口路径互补：本用例验证空清单 scope 展开路径。</p>
     */
    @Story("entry: 交接空多选澄清")
    @DisplayName("FEAT-128.entry.s27a: 交接空多选 REPLY 保留 SELECT 记校验未通过")
    @Test
    void feat128S27aEmptyHandoffSelectionRepliesClarification() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector.baseUrl(),
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl(),
                     Feat128SutHelper.candidatePackResource("candidates-l1-unsupported-only.json"), Map.of())
                     .start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String query = neutralQuery("s27a");
            ObjectNode handoff = Feat128A2aClient.handoff("SELECT", query, List.of());

            Feat128A2aClient.A2aResponse resp = client.send(query,
                    Feat128SutHelper.newContextId(), handoff, null, Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S27a taskState=%s statusText=%s text=%.120s%n",
                    resp.finalTaskState(), resp.statusText(), resp.allText());

            assertThat(resp.statusCode()).as("业务通道有终态（S27a 双通道门禁-业务侧）").isEqualTo(200);

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING,
                    s -> "handoff".equals(s.get("moa.routing.source")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S27a routing attrs=%s%n", routing.attributes());

            assertThat(routing.attr("moa.routing.source")).isEqualTo("handoff");
            assertThat(routing.attr("moa.policy.action")).as("策略动作=SELECT（保留）")
                    .isEqualTo("SELECT");
            assertThat(routing.attr("moa.policy.reason"))
                    .as("策略原因=handoff_select_unresolved（如实记决策原因）")
                    .isEqualTo("handoff_select_unresolved");
            assertThat(routing.attr("moa.policy.candidates.count"))
                    .as("策略候选=空清单 scope 展开全目录（2 卡）").isEqualTo("2");
            assertThat(routing.attr("moa.policy.candidates.ids"))
                    .as("策略候选含两张不可执行测试卡").contains(UNSUPPORTED).contains(UNSUPPORTED2);
            assertThat(routing.attr("moa.routing.input.candidates.count"))
                    .as("中性查询召回 0 命中（多选结果为空的召回侧事实）").isEqualTo("0");
            assertThat(routing.attr("moa.routing.actual.path"))
                    .as("空多选不执行新任务回 REPLY").isEqualTo("REPLY");
            assertThat(routing.attr("moa.routing.actual.reason"))
                    .as("记校验未通过（selection_unsupported）")
                    .isEqualTo("selection_unsupported");
            assertThat(routing.attr("moa.routing.output.candidates.count"))
                    .as("输出候选如实保留（全目录展开的 2 卡）").isEqualTo("2");
            assertThat(routing.attr("moa.routing.output.candidates.ids"))
                    .as("输出候选保留不可执行记录").contains(UNSUPPORTED).contains(UNSUPPORTED2);
            assertThat(routing.attr("moa.routing.target.determined")).isEqualTo("false");
            assertThat(routing.attr("moa.routing.result")).isEqualTo("success");
            assertThat(resp.allText()).as("澄清话术：请明确具体服务").contains("请明确您");
        }
    }

    /**
     * S27b 交接含不可执行候选：通过入口校验（候选在目录内、上限内），但候选不可执行
     * （SKILL 卡指向未部署 skill agent，ExecutionEngine.supports=false）——多选校验
     * 不通过落 REPLY 澄清、策略 SELECT 保留、记 selection_unsupported，输出候选如实
     * 保留（含不可执行卡），目标未定、不执行新任务。
     */
    @Story("entry: 交接不可执行候选澄清")
    @DisplayName("FEAT-128.entry.s27b: 不可执行候选 REPLY 保留 SELECT 记校验未通过")
    @Test
    void feat128S27bNonExecutableHandoffCandidateRepliesClarification() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector.baseUrl(),
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl(),
                     Feat128SutHelper.candidatePackResource("candidates-l1-unsupported.json"), Map.of())
                     .start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String query = neutralQuery("s27b");
            ObjectNode handoff = Feat128A2aClient.handoff("SELECT", query, List.of(UNSUPPORTED));

            Feat128A2aClient.A2aResponse resp = client.send(query,
                    Feat128SutHelper.newContextId(), handoff, null, Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S27b taskState=%s statusText=%s text=%.120s%n",
                    resp.finalTaskState(), resp.statusText(), resp.allText());

            assertThat(resp.statusCode()).as("业务通道有终态（S27b 双通道门禁-业务侧）").isEqualTo(200);

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING,
                    s -> "handoff".equals(s.get("moa.routing.source")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S27b routing attrs=%s%n", routing.attributes());

            assertThat(routing.attr("moa.routing.source")).isEqualTo("handoff");
            assertThat(routing.attr("moa.policy.action")).as("策略动作=SELECT（保留）")
                    .isEqualTo("SELECT");
            assertThat(routing.attr("moa.routing.actual.path"))
                    .as("不可执行候选不执行新任务回 REPLY").isEqualTo("REPLY");
            assertThat(routing.attr("moa.routing.actual.reason"))
                    .as("记校验未通过（selection_unsupported）")
                    .isEqualTo("selection_unsupported");
            assertThat(routing.attr("moa.routing.output.candidates.count"))
                    .as("输出候选如实保留（含不可执行卡）").isEqualTo("1");
            assertThat(routing.attr("moa.routing.output.candidates.ids"))
                    .as("保留不可执行候选记录").contains(UNSUPPORTED);
            assertThat(routing.attr("moa.routing.target.determined")).isEqualTo("false");
            assertThat(routing.attr("moa.routing.result")).isEqualTo("success");
            assertThat(resp.allText()).as("澄清话术：请明确具体服务").contains("请明确您");
        }
    }

    // ---------- helpers ----------

    /**
     * 中性查询词（不含任何目录关键词）：handoff 组专用，确保目录召回 0 命中，
     * 路由决策由交接候选范围（handoff scope）接管，而非关键词直达。
     */
    private static String neutralQuery(String slug) {
        return "请协助办理以下事项（工单 " + Feat128SutHelper.uniqueToken(slug)
                + UUID.randomUUID().toString().substring(0, 8) + "）";
    }

    /** 宽目录（33 卡）前 count 个候选：6 标准 + cap.test.cNN。 */
    private static List<String> wideIds(int count) {
        List<String> ids = new ArrayList<>(
                List.of(CAPACITY, RESERVATION, POINTS_DOMAIN, POINTS_DETAILS, CATALOG, PACKAGE));
        for (int index = 1; ids.size() < count; index++) {
            ids.add("cap.test.c" + String.format("%02d", index));
        }
        return List.copyOf(ids.subList(0, count));
    }
}

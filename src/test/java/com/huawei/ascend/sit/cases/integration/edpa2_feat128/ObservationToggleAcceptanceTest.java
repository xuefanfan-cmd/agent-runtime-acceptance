/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.ascend.sit.cases.integration.edpa2_feat128;

import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.Feat128A2aClient;
import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.Feat128SutHelper;
import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.OtlpSpanCollector;
import com.huawei.ascend.sit.cases.integration.edpa2_session_persistence.fixture.Edpa2DemoLauncher;
import io.qameta.allure.Feature;
import io.qameta.allure.Story;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FEAT-128 P0 §6.5 观测开关与内容策略（Toggle）——覆盖 openjiuwen.service.otel.enabled
 * 总开关、OTLP 不可达容错、APP_POSTURE 正文采集/屏蔽、缺失字段不捏造兜底值。
 *
 * <p>posture 经 {@link Feat128SutHelper#buildL1} env 注入（APP_POSTURE=dev/research 允许
 * moa.request.query 与 exception.message；prod/strict 走 ObservationContentPolicy
 * fail-closed，正文字段整体省略而数量等非正文字段照写）。开关与端点经全参 buildL1 的
 * extraArgs/otlEndpoint 注入。</p>
 *
 * <p>manual 登记（黑盒不可注入，M4 差距清单复核）：
 * S12e 属性超长截断（真实 3 项结果截断为 1 项 + 保留真实总数）——demo 栈
 * OtelEnvProperties.toSdkConfig() 将 maxAttrLength 硬编码为 -1（禁用），env/命令行无
 * 配置通道；S30 序列化失败标记（moa.observation.serialization_failed）——无黑盒触发
 * 途径（序列化失败为防御性 catch，正常数据不可达）。</p>
 */
@Feature("FEAT-128: MoA 意图召回与路由决策可观测")
@Tag("integration")
@Tag("feat-128")
@DisplayName("FEAT-128.toggle 观测开关与内容策略")
final class ObservationToggleAcceptanceTest {

    private static final String ROUTING = "moa.routing.decision";
    private static final String RECALL_CALLER = "moa.intent.recall.call";

    /** OTel 批量导出默认周期 5s——关观测断言前的稳定等待。 */
    private static final long EXPORT_SETTLE_MS = 6_000;

    /**
     * S12a 观测关闭（openjiuwen.service.otel.enabled=false）：本特性三处新增记录
     * （routing/recall caller/cardinality caller）均不产生，业务照常有终态。
     */
    @Story("toggle: 观测总开关")
    @DisplayName("FEAT-128.toggle.s12a: 关观测无新增记录业务照常")
    @Test
    void feat128S12aObservationDisabledNoRoutingRecords() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector.baseUrl(),
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl(), null, Map.of(),
                     "--openjiuwen.service.otel.enabled=false").start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String query = Feat128SutHelper.uniqueQuery("s12a");

            Feat128A2aClient.A2aResponse resp = client.send(query,
                    Feat128SutHelper.newContextId(), Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S12a taskState=%s statusText=%s%n",
                    resp.finalTaskState(), resp.statusText());

            assertThat(resp.statusCode()).as("关观测不影响业务终态").isEqualTo(200);

            // 覆盖默认 5s 批量导出周期后再判定无推送
            Thread.sleep(EXPORT_SETTLE_MS);
            System.out.printf("[feat128] S12a collector spanNames after settle=%s%n",
                    collector.spanNames());
            assertThat(collector.spanNames()).as("本特性三处新增记录均不产生")
                    .doesNotContain(ROUTING, RECALL_CALLER, "moa.task.cardinality");
        }
    }

    /**
     * S12b 本地 Collector 不可达（OTLP 端点指向未监听端口）：业务结果不变、无观测故障
     * 冒充业务异常（异步导出不阻塞请求路径）。
     */
    @Story("toggle: 导出端点容错")
    @DisplayName("FEAT-128.toggle.s12b: Collector 不可达业务结果不变")
    @Test
    void feat128S12bUnreachableCollectorBusinessUnchanged() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, "http://127.0.0.1:9",
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl(), null, Map.of()).start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String query = Feat128SutHelper.uniqueQuery("s12b");
            long begin = System.nanoTime();

            Feat128A2aClient.A2aResponse resp = client.send(query,
                    Feat128SutHelper.newContextId(), Feat128SutHelper.INVOKE_TIMEOUT);
            long elapsedMs = (System.nanoTime() - begin) / 1_000_000;
            System.out.printf("[feat128] S12b elapsedMs=%d taskState=%s statusText=%s%n",
                    elapsedMs, resp.finalTaskState(), resp.statusText());

            assertThat(resp.statusCode()).as("导出不可达不改变业务结果").isEqualTo(200);
            assertThat(resp.finalTaskState()).as("业务终态照常产出").isNotBlank();
            assertThat(elapsedMs).as("导出失败异步丢弃不加业务等待")
                    .isLessThan(Feat128SutHelper.INVOKE_TIMEOUT.toMillis());
        }
    }

    /**
     * S12c dev 允许正文采集：请求 query 全文写入 routing 与 recall caller 两处
     * （moa.request.query 与发送内容一致）。
     */
    @Story("toggle: 正文采集允许")
    @DisplayName("FEAT-128.toggle.s12c: dev 采集请求 query 全文")
    @Test
    void feat128S12cDevPostureCapturesRequestQuery() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String query = Feat128SutHelper.uniqueQuery("s12c");

            Feat128A2aClient.A2aResponse resp = client.send(query,
                    Feat128SutHelper.newContextId(), Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S12c taskState=%s statusText=%s%n",
                    resp.finalTaskState(), resp.statusText());

            assertThat(resp.statusCode()).as("业务通道有终态（S12c 双通道门禁-业务侧）").isEqualTo(200);

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING,
                    m -> query.equals(m.get("moa.request.query")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            assertThat(routing.attr("moa.request.query")).as("routing 采集 query 全文")
                    .isEqualTo(query);

            OtlpSpanCollector.SpanData caller = collector.awaitSpan(RECALL_CALLER,
                    m -> query.equals(m.get("moa.request.query")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            assertThat(caller.attr("moa.request.query")).as("recall caller 采集 query 全文")
                    .isEqualTo(query);
        }
    }

    /**
     * S12d prod 屏蔽正文（fail-closed）：moa.request.query 整体省略（非空值、非掩码冒充），
     * 数量等非正文字段照写（candidates.count 真实保留，与空结果可区分）。
     */
    @Story("toggle: 正文屏蔽")
    @DisplayName("FEAT-128.toggle.s12d: prod 屏蔽正文保留非正文字段")
    @Test
    void feat128S12dProdPostureOmitsContentKeepsCounts() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_PROD, mock.baseUrl()).start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String query = "查询可用容量并预留资源以及compute目录（工单 sit-128-s12d）";

            Feat128A2aClient.A2aResponse resp = client.send(query,
                    Feat128SutHelper.newContextId(), Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S12d taskState=%s statusText=%s%n",
                    resp.finalTaskState(), resp.statusText());

            assertThat(resp.statusCode()).as("业务通道有终态（S12d 双通道门禁-业务侧）").isEqualTo(200);

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING,
                    m -> m.get("moa.routing.input.candidates.count") != null,
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S12d routing attrs=%s%n", routing.attributes());

            assertThat(routing.attr("moa.request.query")).as("prod 正文整体省略")
                    .isNull();
            assertThat(routing.attr("moa.routing.input.candidates.count")).as("非正文字段照写（真实计数）")
                    .isEqualTo("3");
            assertThat(routing.attr("moa.recall.obtained")).as("与未取得可区分")
                    .isEqualTo("true");

            OtlpSpanCollector.SpanData caller = collector.awaitSpan(RECALL_CALLER,
                    m -> "success".equals(m.get("moa.recall.result"))
                            && m.get("moa.recall.candidates.count") != null,
                    Feat128SutHelper.SPAN_TIMEOUT);
            assertThat(caller.attr("moa.request.query")).as("caller 侧正文同样省略")
                    .isNull();
            assertThat(caller.attr("moa.recall.candidates.count")).isEqualTo("3");
        }
    }

    /**
     * S12f 外接实现返回缺少分数的意图候选：调用侧候选记录中分数字段保持缺失，
     * 不以 0 兜底冒充（mock 意图列表天然无分数，序列化照实缺省）。
     */
    @Story("toggle: 缺失字段不兜底")
    @DisplayName("FEAT-128.toggle.s12f: 缺分数保持缺失不填 0")
    @Test
    void feat128S12fMissingScoreStaysAbsentNotZeroed() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String query = "查询可用容量并预留资源以及compute目录（工单 sit-128-s12f）";

            Feat128A2aClient.A2aResponse resp = client.send(query,
                    Feat128SutHelper.newContextId(), Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S12f taskState=%s statusText=%s%n",
                    resp.finalTaskState(), resp.statusText());

            assertThat(resp.statusCode()).as("业务通道有终态（S12f 双通道门禁-业务侧）").isEqualTo(200);

            OtlpSpanCollector.SpanData caller = collector.awaitSpan(RECALL_CALLER,
                    m -> "success".equals(m.get("moa.recall.result"))
                            && "3".equals(m.get("moa.recall.candidates.count")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            String candidates = caller.attr("moa.recall.candidates");
            System.out.printf("[feat128] S12f candidates=%s%n", candidates);

            assertThat(candidates).as("候选记录存在（对账面）").isNotBlank();
            assertThat(candidates).as("缺分数不填 0 兜底").doesNotContain("score");
        }
    }

}

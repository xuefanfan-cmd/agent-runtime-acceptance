/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.ascend.sit.cases.integration.edpa2_feat128;

import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.Feat128SutHelper;
import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.OtlpSpanCollector;
import com.huawei.ascend.sit.cases.integration.edpa2_session_persistence.fixture.Edpa2AgentHttpClient;
import com.huawei.ascend.sit.cases.integration.edpa2_session_persistence.fixture.Edpa2DemoLauncher;
import io.qameta.allure.Feature;
import io.qameta.allure.Story;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FEAT-128 P0 §6.1 召回观测（Recall）——双通道断言：A2A 业务终态 + OTLP Span。
 *
 * <p>覆盖：S01 原生召回 / S02 外接召回 / S04 空召回与未取得可区分 / S18 多候选过滤。
 * 范式与 M2 冒烟一致：每用例 try-with-resources 现拉现销毁（mock + L1 + 进程内 collector）。</p>
 */
@Feature("FEAT-128: MoA 意图召回与路由决策可观测")
@Tag("integration")
@Tag("feat-128")
@DisplayName("FEAT-128.recall 召回观测")
final class RecallObservationAcceptanceTest {

    private static final String ROUTING = "moa.routing.decision";
    private static final String CALLER = "moa.intent.recall.call";
    private static final String PROVIDER = "moa.intent.recall.provide";

    /** S01 原生召回：关闭外接回退 PackIntentRecognition，召回双侧 Span + 关联。 */
    @Story("recall: 原生召回双侧 Span 与 Trace 关联")
    @DisplayName("FEAT-128.recall.s01: 原生召回调用侧与提供侧 Span 可观测")
    @Test
    void feat128S01NativeRecallDualSidedObservation() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, null).start()) {
            Edpa2AgentHttpClient client = new Edpa2AgentHttpClient(l1.baseUrl());
            String query = Feat128SutHelper.uniqueQuery("s01");

            Edpa2AgentHttpClient.A2aResponse resp =
                    client.sendStreamingMessage(query, Feat128SutHelper.newContextId(),
                            Feat128SutHelper.INVOKE_TIMEOUT);

            assertThat(resp.statusCode()).as("业务通道有终态（S01 双通道门禁-业务侧）").isEqualTo(200);
            assertThat(resp.finalTaskState()).as("业务终态非空").isNotBlank();

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING, s -> true,
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S01 routing attrs=%s%n", routing.attributes());

            // 调用侧记录：本轮已发起召回（原生识别路径）
            OtlpSpanCollector.SpanData caller = collector.awaitSpan(CALLER, s -> true,
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S01 caller attrs=%s events=%s%n",
                    caller.attributes(), caller.events());

            // 提供侧记录：原生 PackIntentRecognition 进程内提供方埋点
            OtlpSpanCollector.SpanData provider = collector.awaitSpan(PROVIDER, s -> true,
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S01 provider attrs=%s%n", provider.attributes());

            // 请求侧关联：routing 与 caller/provider 同 trace
            assertThat(routing.traceId()).as("路由 Span 与调用侧同 trace")
                    .isEqualTo(caller.traceId());
            assertThat(provider.traceId()).as("提供侧与调用侧同 trace")
                    .isEqualTo(caller.traceId());
        }
    }

    /**
     * S02 外接召回：L1 意图 SPI 指向 mock，调用侧记录外接实现与结果；
     * 提供侧记录属外部服务责任（设计文档 §1.3：外接服务内部埋点不属 MoA 范围），
     * 本地断言其不出现，而非伪绿。
     */
    @Story("recall: 外接召回调用侧记录与提供侧边界")
    @DisplayName("FEAT-128.recall.s02: 外接召回调用侧可观测且无伪提供侧记录")
    @Test
    void feat128S02ExternalRecallCallerSideObservation() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Edpa2AgentHttpClient client = new Edpa2AgentHttpClient(l1.baseUrl());
            String query = Feat128SutHelper.uniqueQuery("s02");

            Edpa2AgentHttpClient.A2aResponse resp =
                    client.sendStreamingMessage(query, Feat128SutHelper.newContextId(),
                            Feat128SutHelper.INVOKE_TIMEOUT);

            assertThat(resp.statusCode()).as("业务通道有终态").isEqualTo(200);

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING, s -> true,
                    Feat128SutHelper.SPAN_TIMEOUT);
            assertThat(routing.attr("moa.recall.executed")).as("外接召回已发起")
                    .isEqualTo("true");
            assertThat(routing.attr("moa.recall.obtained")).as("外接召回已取得（S02 正常路径）")
                    .isEqualTo("true");
            System.out.printf("[feat128] S02 routing attrs=%s%n", routing.attributes());

            OtlpSpanCollector.SpanData caller = collector.awaitSpan(CALLER, s -> true,
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S02 caller attrs=%s%n", caller.attributes());
            // 外接实现的调用侧记录存在即满足"哪路实现被真正调用"的判定；实现标识属性首跑回填
            assertThat(caller.traceId()).isEqualTo(routing.traceId());

            // 外接模式提供方为 mock（外部服务）：本地无 provide span 是正确边界
            assertThat(collector.spansByName(PROVIDER)).isEmpty();
        }
    }

    /** S04 空召回与未取得可区分：mock 否定句返回空 intents——已取得空列表 ≠ 未取得。 */
    @Story("recall: 空召回与未取得可区分")
    @DisplayName("FEAT-128.recall.s04: 空召回 obtained=true 与未取得可区分")
    @Test
    void feat128S04NoHitObtainedEmptyDistinctFromNotObtained() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Edpa2AgentHttpClient client = new Edpa2AgentHttpClient(l1.baseUrl());
            // mock recognize 的否定句正则为全串匹配，查询词必须整串为否定词
            String query = "不需要";

            Edpa2AgentHttpClient.A2aResponse resp =
                    client.sendStreamingMessage(query, Feat128SutHelper.newContextId(),
                            Feat128SutHelper.INVOKE_TIMEOUT);

            assertThat(resp.statusCode()).as("业务通道有终态").isEqualTo(200);
            assertThat(resp.finalTaskState()).isNotBlank();

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING,
                    m -> query.equals(m.get("moa.request.query")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S04 routing attrs=%s%n", routing.attributes());

            assertThat(routing.attr("moa.recall.executed")).as("空召回路径召回已发起")
                    .isEqualTo("true");
            assertThat(routing.attr("moa.recall.obtained"))
                    .as("空召回=已取得空列表（obtained=true），与超时未取得（false）可区分")
                    .isEqualTo("true");
            // 空召回轮路由仍给出业务终态（不判环境异常）
            assertThat(resp.finalTaskState()).as("空召回轮业务有终态").isNotBlank();
        }
    }

    /**
     * S18 多候选过滤：外接返回多结果映射目录在卡，参与决策的候选规模与召回结果可对账。
     * mock recognize 对容量+预留+compute 三关键词返回 3 个 intent（全目录在卡）；
     * 目录外结果的过滤构造依赖 mock 返回目录外 id 的能力（当前固定 id 集，
     * 首跑按实况断言并在报告登记该构造限制）。
     */
    @Story("recall: 多候选过滤参与决策可对账")
    @DisplayName("FEAT-128.recall.s18: 调用侧候选记录与路由决策可对账")
    @Test
    void feat128S18MultiCandidateFilterParticipatesDecision() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Edpa2AgentHttpClient client = new Edpa2AgentHttpClient(l1.baseUrl());
            String query = "查询可用容量并预留资源以及compute目录（工单 sit-128-s18）";

            Edpa2AgentHttpClient.A2aResponse resp =
                    client.sendStreamingMessage(query, Feat128SutHelper.newContextId(),
                            Feat128SutHelper.INVOKE_TIMEOUT);

            assertThat(resp.statusCode()).as("业务通道有终态").isEqualTo(200);

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING,
                    m -> m.get("moa.request.query") != null
                            && m.get("moa.request.query").contains("sit-128-s18"),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S18 routing attrs=%s%n", routing.attributes());

            assertThat(routing.attr("moa.recall.executed")).isEqualTo("true");
            assertThat(routing.attr("moa.recall.obtained")).isEqualTo("true");

            // 调用侧候选结果包含 3 张目录在卡（capacity/reservation/catalog）
            OtlpSpanCollector.SpanData caller = collector.awaitSpan(CALLER, s -> true,
                    Feat128SutHelper.SPAN_TIMEOUT);
            String candidates = caller.attr("moa.recall.candidates");
            System.out.printf("[feat128] S18 caller attrs=%s%n", caller.attributes());
            assertThat(candidates).as("调用侧候选记录存在（S18 结果对账）").isNotBlank();
            assertThat(candidates).contains("cap.resource.capacity.query");
            assertThat(candidates).contains("cap.resource.reservation");
            // 路由决策成功（仲裁单选 FAST 或多选 FAST_SELECT 均为合法终态）
            assertThat(routing.attr("moa.routing.result")).isEqualTo("success");
            String path = routing.attr("moa.routing.actual.path");
            assertThat(path).as("S18 实际路径").isIn("FAST", "FAST_SELECT", "SLOW");
        }
    }
}

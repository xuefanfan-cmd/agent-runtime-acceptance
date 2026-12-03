/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.ascend.sit.cases.integration.edpa2_feat128;

import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.Feat128SutHelper;
import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.OtlpSpanCollector;
import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.OtlpSpanCollector.SpanData;
import com.huawei.ascend.sit.cases.integration.edpa2_session_persistence.fixture.Edpa2AgentHttpClient;
import com.huawei.ascend.sit.cases.integration.edpa2_session_persistence.fixture.Edpa2AgentHttpClient.A2aResponse;
import com.huawei.ascend.sit.cases.integration.edpa2_session_persistence.fixture.Edpa2DemoLauncher;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FEAT-128 首跑冒烟（M2 校准入口）：起最小 resource 栈（mock + L1，外接意图直连），
 * 发一条容量查询，验证双通道同时可见——
 *
 * <ul>
 *   <li>业务通道：A2A 终态（HTTP 200 + 非失败终态）</li>
 *   <li>观测通道：L1 经 OTLP/HTTP-protobuf 导出 {@code moa.routing.decision}，
 *       属性面（moa.request.query 关联键、moa.recall.executed）可解析，
 *       同一 Trace 下 {@code moa.intent.recall.call} 与 {@code moa.task.cardinality} 存在</li>
 * </ul>
 *
 * <p>span 名称/属性均取自 moa-agent 源码（RoutingObservation/RoutingServices）；
 * 框架层 span 名已冒烟实测回填设计文档（{@code http.request}、
 * {@code chain.moa-resource-l1} 即 {@code chain.}+agent-id、{@code sub_agent.dispatch}），
 * S02 祖先链断言在 M3 正式用例接入。</p>
 */
@Tag("integration")
@Tag("feat-128")
@Tag("slow")
@Tag("manual")
final class Feat128ObservationSmokeTest {

    @Test
    void smokeExternalIntentRoutingSpansVisible() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector otlp = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE);
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(
                     llm, otlp, Feat128SutHelper.POSTURE_DEV, mock.baseUrl())) {
            mock.start();
            l1.start();

            Edpa2AgentHttpClient client = new Edpa2AgentHttpClient(l1.baseUrl());
            String token = Feat128SutHelper.uniqueToken("smoke");
            String query = Feat128SutHelper.uniqueQuery("smoke");

            A2aResponse resp = client.sendStreamingMessage(query, null, Feat128SutHelper.INVOKE_TIMEOUT);

            // 业务通道：请求受理 + 任务到达稳定状态。M2 实测（mock 意图为确定性
            // 关键词分类，不依赖 LLM）：容量查询 → 3 候选 → 多选澄清，终态恒为
            // TASK_STATE_INPUT_REQUIRED
            assertThat(resp.statusCode())
                    .as("a2a statusCode; finalTaskState=%s, error=%s, artifact=%s",
                            resp.finalTaskState(), resp.errorJson(), resp.artifactText())
                    .isEqualTo(200);
            assertThat(resp.finalTaskState())
                    .as("a2a finalTaskState; error=%s", resp.errorJson())
                    .isEqualTo("TASK_STATE_INPUT_REQUIRED");

            // 观测通道：路由决策 span 存在且查询关联键落属性（APP_POSTURE=dev 允许正文采集）
            SpanData routing = otlp.awaitSpan("moa.routing.decision",
                    m -> m.getOrDefault("moa.request.query", "").contains(token),
                    Feat128SutHelper.SPAN_TIMEOUT);
            assertThat(routing.attr("moa.recall.executed")).isEqualTo("true");

            // 同一 Trace 下的召回调用与基数分析 span（外接模式）
            SpanData recall = otlp.awaitSpan("moa.intent.recall.call",
                    m -> true, Feat128SutHelper.SPAN_TIMEOUT);
            SpanData cardinality = otlp.awaitSpan("moa.task.cardinality",
                    m -> true, Feat128SutHelper.SPAN_TIMEOUT);
            assertThat(recall.traceId()).isEqualTo(routing.traceId());
            assertThat(cardinality.traceId()).isEqualTo(routing.traceId());

            // M2 校准输出（诊断保留）：框架层 span 全集供 S02 祖先链断言核对
            System.out.println("[feat128-calibrate] finalTaskState=" + resp.finalTaskState());
            System.out.println("[feat128-calibrate] spanNames=" + otlp.spanNames());
        }
    }
}

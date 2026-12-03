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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FEAT-128 P0 §6.7 异步与关联性（AsyncCorrelation）——本地版双通道断言。
 *
 * <p>S03：请求轮 routing span 与 worker caller span（召回/任务数分析）同 traceId 且
 * 父子链有效（parentSpanId 落在同 trace 已收集 span 集内）；OTLP 报文重投一次验证
 * 解析侧幂等语义——不产生新 trace、路由终态集合不变（exporter 重试不冒充新请求）。</p>
 *
 * <p>manual 登记（黑盒不可观测，M4 差距清单复核）：
 * S11 worker 线程收敛执行——JDK 21 上 OpenJiuwenExecutors.newBoundedModulePool 为
 * 虚拟线程执行器（无界），单线程池注入与收敛序均无黑盒观测面；本类以并行分发
 * traceId 隔离（无串扰）作为可观测替身断言。</p>
 */
@Feature("FEAT-128: MoA 意图召回与路由决策可观测")
@Tag("integration")
@Tag("feat-128")
@DisplayName("FEAT-128.async 异步分发与跨度关联")
final class AsyncCorrelationAcceptanceTest {

    private static final String ROUTING = "moa.routing.decision";
    private static final String RECALL_CALLER = "moa.intent.recall.call";

    /**
     * S03 本地版 跨线程父子和重投幂等：routing 与 caller spans 同 trace、父子链有效；
     * 原始 OTLP 报文重投一次不产生新 trace（路由终态集合不变）。
     */
    @Story("async: 跨线程跨度关联")
    @DisplayName("FEAT-128.async.s03: caller 父子同 trace 重投不增 trace")
    @Test
    void feat128S03CallerParentChildAndReplayIdempotent() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String query = Feat128SutHelper.uniqueQuery("s03");

            Feat128A2aClient.A2aResponse resp = client.send(query,
                    Feat128SutHelper.newContextId(), Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S03 taskState=%s statusText=%s%n",
                    resp.finalTaskState(), resp.statusText());

            assertThat(resp.statusCode()).as("业务通道有终态（S03 双通道门禁-业务侧）").isEqualTo(200);

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING,
                    m -> query.equals(m.get("moa.request.query")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            OtlpSpanCollector.SpanData recallCaller = collector.awaitSpan(RECALL_CALLER,
                    m -> query.equals(m.get("moa.request.query")),
                    Feat128SutHelper.SPAN_TIMEOUT);

            assertThat(recallCaller.traceId()).as("caller 与 routing 同 trace")
                    .isEqualTo(routing.traceId());
            Set<String> sameTraceIds = new HashSet<>();
            for (OtlpSpanCollector.SpanData s : collector.allSpans()) {
                if (routing.traceId().equals(s.traceId())) {
                    sameTraceIds.add(s.spanId());
                }
            }
            assertThat(recallCaller.parentSpanId()).as("caller 父链落在同 trace span 集内")
                    .isNotNull()
                    .isIn(sameTraceIds);

            Set<String> tracesBefore = traceIdSet(collector);
            int pushesBefore = collector.pushCount();
            byte[] lastBody = collector.lastRequestBody();
            assertThat(lastBody).as("已有可重投的原始报文").isNotNull();

            // 模拟 exporter 重投：把最近一条原始 OTLP 报文原样再 POST 一次
            HttpClient http = HttpClient.newHttpClient();
            HttpRequest replay = HttpRequest.newBuilder(
                            URI.create(collector.baseUrl() + "/v1/traces"))
                    .header("Content-Type", "application/x-protobuf")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(lastBody))
                    .build();
            HttpResponse<Void> replayResp =
                    http.send(replay, HttpResponse.BodyHandlers.discarding());
            assertThat(replayResp.statusCode()).as("重投报文被接收端接受").isEqualTo(200);

            assertThat(collector.pushCount()).as("重投到达（推送数 +1）")
                    .isEqualTo(pushesBefore + 1);
            assertThat(traceIdSet(collector)).as("重投不产生新 trace（路由终态集合不变）")
                    .isEqualTo(tracesBefore);
        }
    }

    /**
     * S11 可观测替身 并行分发 trace 隔离：两并发请求各自 routing/caller span 独立成
     * trace，无跨请求串扰（traceId 两两互异且 caller 归属各自请求的 trace）。
     */
    @Story("async: 并行分发隔离")
    @DisplayName("FEAT-128.async.s11: 并行请求 trace 隔离无串扰")
    @Test
    void feat128S11ConcurrentRequestsKeepTraceIsolated() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl()).start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String queryA = Feat128SutHelper.uniqueQuery("s11a");
            String queryB = Feat128SutHelper.uniqueQuery("s11b");

            ExecutorService pool = Executors.newFixedThreadPool(2);
            Future<Feat128A2aClient.A2aResponse> fa;
            Future<Feat128A2aClient.A2aResponse> fb;
            try {
                fa = pool.submit(() -> client.send(queryA,
                        Feat128SutHelper.newContextId(), Feat128SutHelper.INVOKE_TIMEOUT));
                fb = pool.submit(() -> client.send(queryB,
                        Feat128SutHelper.newContextId(), Feat128SutHelper.INVOKE_TIMEOUT));
            } finally {
                pool.shutdown();
            }
            Feat128A2aClient.A2aResponse respA =
                    fa.get(Feat128SutHelper.INVOKE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            Feat128A2aClient.A2aResponse respB =
                    fb.get(Feat128SutHelper.INVOKE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            System.out.printf("[feat128] S11 taskStateA=%s taskStateB=%s%n",
                    respA.finalTaskState(), respB.finalTaskState());

            assertThat(respA.statusCode()).as("并发请求 A 有终态").isEqualTo(200);
            assertThat(respB.statusCode()).as("并发请求 B 有终态").isEqualTo(200);

            OtlpSpanCollector.SpanData routingA = collector.awaitSpan(ROUTING,
                    m -> queryA.equals(m.get("moa.request.query")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            OtlpSpanCollector.SpanData routingB = collector.awaitSpan(ROUTING,
                    m -> queryB.equals(m.get("moa.request.query")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            OtlpSpanCollector.SpanData callerA = collector.awaitSpan(RECALL_CALLER,
                    m -> queryA.equals(m.get("moa.request.query")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            OtlpSpanCollector.SpanData callerB = collector.awaitSpan(RECALL_CALLER,
                    m -> queryB.equals(m.get("moa.request.query")),
                    Feat128SutHelper.SPAN_TIMEOUT);

            assertThat(routingA.traceId()).as("并发请求各自独立 trace")
                    .isNotEqualTo(routingB.traceId());
            assertThat(callerA.traceId()).as("A 的 caller 归属 A trace").isEqualTo(routingA.traceId());
            assertThat(callerB.traceId()).as("B 的 caller 归属 B trace").isEqualTo(routingB.traceId());
            assertThat(callerA.traceId()).as("caller 无跨请求串扰")
                    .isNotEqualTo(callerB.traceId());
        }
    }

    private static Set<String> traceIdSet(OtlpSpanCollector collector) {
        Set<String> out = new HashSet<>();
        for (OtlpSpanCollector.SpanData s : collector.allSpans()) {
            out.add(s.traceId());
        }
        return out;
    }
}

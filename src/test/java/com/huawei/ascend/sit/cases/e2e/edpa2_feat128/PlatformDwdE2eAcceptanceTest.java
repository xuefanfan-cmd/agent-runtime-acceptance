/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.ascend.sit.cases.e2e.edpa2_feat128;

import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.ClickHouseTraceProbe;
import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.ClickHouseTraceProbe.Row;
import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.Feat128A2aClient;
import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.Feat128SutHelper;
import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.LangfuseOtlpProxy;
import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.OtlpSpanCollector;
import com.huawei.ascend.sit.cases.integration.edpa2_session_persistence.fixture.Edpa2DemoLauncher;

import io.qameta.allure.Feature;
import io.qameta.allure.Story;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FEAT-128 e2e（M5）：平台侧观测落地验收——Langfuse + ClickHouse 真实栈。
 *
 * <p>本地 45 条用例只验证"SUT 会导出结构正确的 span"（OTLP 进程内接收端）；
 * 平台摄入后的落地行为从未被验证（用例设计 §6.7）。本类在真实栈上补齐 3 条：
 * <ul>
 *   <li>e2e-1（S16）：接收记录类型按 FEAT-117 §5.1.3 归一登记 + 四项计量面不增加</li>
 *   <li>e2e-2（S03 平台重投）：OTLP 原文重投如实按次登记（at-least-once、不改写）+ 同输入两次真实调用独立</li>
 *   <li>e2e-3（S12b 真实栈）：观测投递侧故障（上游不可达）业务照常 + 数据不完整交付如实登记</li>
 * </ul></p>
 *
 * <p>部署形态：测试 JVM 与 Langfuse/ClickHouse 同机（服务器 113.44.88.199）——
 * 测试 JVM 内起 {@link LangfuseOtlpProxy}（补 Basic auth 转发 + 捕获 OTLP 原文），
 * SUT 三进程（mock:3001 / l2:18229 / l1:18219，fork 黑盒）经 proxy 入 Langfuse:3000
 * → ClickHouse:8123；业务断言打 l1 A2A，平台断言 {@link ClickHouseTraceProbe} 直查
 * events_core（Langfuse traces REST 在 events_only 组合下禁用，直查是唯一通道）。</p>
 *
 * <p>组合登记口径（真实 SUT 报文实测回填设计文档）：Langfuse OTLP 摄入按 SpanKind
 * 归一——入口 http（SERVER）落 {@code type=SPAN}，moa.* 过程观测（INTERNAL）落
 * {@code type=CHAIN}；span 属性以 {@code attributes.<key>} 前缀落 metadata 数组。
 * 摄入语义为 at-least-once：无 trace_id 幂等去重，OTLP 原文重投会如实新增
 * 同 span_id 的重复行（不改写、不产生新记录）。</p>
 *
 * <p>env 门卫（缺失即 skip 记 INCONCLUSIVE，见设计 §4.2）：
 * {@code CLICKHOUSE_PASSWORD}（URL/USER 有默认）+ {@code LANGFUSE_PUBLIC_KEY/SECRET_KEY}
 * （S12b 不需要 Langfuse 凭据）+ 既有 LLM/jar 门卫。</p>
 */
@Feature("FEAT-128: MoA 意图召回与路由决策可观测")
@Tag("e2e")
@Tag("feat-128")
@Tag("slow")
@DisplayName("FEAT-128.e2e 平台侧观测落地（真实 Langfuse + ClickHouse）")
final class PlatformDwdE2eAcceptanceTest {

    private static final String ROUTING = "moa.routing.decision";
    private static final String CALLER = "moa.intent.recall.call";
    private static final String PROVIDER = "moa.intent.recall.provide";

    /** moa.* span 已知全集（moa.task.cardinality 为预存在产品指标，非本需求新增记录）。 */
    private static final Set<String> KNOWN_MOA_SPANS =
            Set.of(ROUTING, CALLER, PROVIDER, "moa.task.cardinality");

    /** §4.3：平台侧入库轮询上限。 */
    private static final Duration INGEST_TIMEOUT = Duration.ofSeconds(60);

    // ---------- env 门卫 ----------

    private static ClickHouseTraceProbe assumeProbe() {
        ClickHouseTraceProbe probe = ClickHouseTraceProbe.tryFromEnv().orElse(null);
        Assumptions.assumeTrue(probe != null,
                "CLICKHOUSE_PASSWORD（及可选 CLICKHOUSE_URL/CLICKHOUSE_USER）未配置 — INCONCLUSIVE");
        Assumptions.assumeTrue(probe.ping(),
                "ClickHouse 不可达: " + probe.url() + " — INCONCLUSIVE");
        return probe;
    }

    private static void assumeLangfuseEnv() {
        Assumptions.assumeTrue(LangfuseOtlpProxy.envCredentialsPresent(),
                "LANGFUSE_PUBLIC_KEY/SECRET_KEY 未配置 — INCONCLUSIVE");
    }

    private static long countName(List<Row> rows, String name) {
        return rows.stream().filter(r -> r.name().equals(name)).count();
    }

    // ---------- e2e-1：S16 接收记录类型与四项计量面 ----------

    /**
     * S16：三处新增记录（routing/caller/provider）经真实 Langfuse 落 ClickHouse，
     * 按 FEAT-117 §5.1.3 归一后登记为过程观测（本平台组合口径为 type=CHAIN——
     * SpanKind.INTERNAL 的 Langfuse 归一结果，真实报文实测），不出现第四种
     * "提供侧路由"记录；四项计量面（model_id/tool_calls/usage_details/
     * cost_details）对 moa.* 记录全部为空（不因新增记录增加 LLM/工具计量，计量不重复
     * 计算）；慢路径能力发现复用匹配算法不新增意图提供侧记录，原生调用仍为 1 次逻辑召回。
     */
    @Story("e2e: 接收记录类型归一登记与四项计量面")
    @DisplayName("FEAT-128.e2e.s16: 平台侧类型登记与计量面不增")
    @Test
    void feat128S16PlatformTypeAndMetrics() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();
        ClickHouseTraceProbe probe = assumeProbe();
        assumeLangfuseEnv();

        // 原生召回模式（intentBaseUrl=null）：三处记录齐备（外接模式无 provide，见 S02 边界）
        try (LangfuseOtlpProxy proxy = LangfuseOtlpProxy.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, proxy.baseUrl(),
                     Feat128SutHelper.POSTURE_DEV, null, null, Map.of()).start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String query = Feat128SutHelper.uniqueQuery("s16f");

            // 快路径：单候选容量查询，业务 + 观测全链路（SUT 导出→Langfuse→ClickHouse）
            Feat128A2aClient.A2aResponse resp = client.send(query,
                    Feat128SutHelper.newContextId(), Feat128SutHelper.INVOKE_TIMEOUT);
            assertThat(resp.statusCode()).as("业务通道有终态（S16 双通道门禁-业务侧）").isEqualTo(200);
            assertThat(resp.finalTaskState()).as("业务终态非空").isNotBlank();

            OtlpSpanCollector.SpanData routing = proxy.awaitSpan(ROUTING,
                    s -> query.equals(s.attr("moa.request.query")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            String traceId = routing.traceId();
            System.out.printf("[feat128] S16 traceId=%s proxy statuses=%s bodies=%d%n",
                    traceId, proxy.forwardStatuses(), proxy.requestBodies().size());

            Row routingRow = probe.awaitRow(traceId, ROUTING, INGEST_TIMEOUT);
            assertThat(routingRow.spanId()).as("平台落地行与 SUT 导出 span 同源（span_id 对账）")
                    .isEqualTo(routing.spanId());
            assertThat(routingRow.type()).as("过程观测按平台组合口径登记为 CHAIN（SpanKind.INTERNAL 归一）")
                    .isEqualTo("CHAIN");
            assertThat(routingRow.serviceName()).isEqualTo(Feat128SutHelper.L1_AGENT_ID);
            assertThat(routingRow.source()).isEqualTo("otel");
            assertThat(routingRow.attr("moa.request.query"))
                    .as("moa.* span 属性落平台 metadata").isEqualTo(query);
            assertThat(routingRow.attr("moa.recall.executed")).isEqualTo("true");

            List<Row> rows = probe.rowsByTraceId(traceId);
            List<String> moaNames = rows.stream().map(Row::name)
                    .filter(n -> n.startsWith("moa.")).toList();
            assertThat(moaNames).as("三处新增记录齐备").contains(ROUTING, CALLER, PROVIDER);
            assertThat(moaNames).as("不出现第四种 moa.* 记录").isSubsetOf(KNOWN_MOA_SPANS);
            assertThat(countName(rows, CALLER)).as("原生调用仍为 1 次逻辑召回").isEqualTo(1);

            for (Row row : rows) {
                assertThat(row.modelId()).as("[%s] model_id 计量面不增", row.name()).isBlank();
                assertThat(row.toolCalls()).as("[%s] tool_calls 计量面不增", row.name()).isEmpty();
                assertThat(row.usageDetails()).as("[%s] usage_details 计量面不增", row.name()).isEmpty();
                assertThat(row.costDetails()).as("[%s] cost_details 计量面不增", row.name()).isEmpty();
            }

            // 慢路径：目录外查询（无命中→空召回→慢路径能力发现），复用匹配算法不新增提供侧记录
            String slowQuery = "讲个冷笑话（工单 " + Feat128SutHelper.uniqueToken("s16s")
                    + UUID.randomUUID().toString().substring(0, 8) + "）";
            Feat128A2aClient.A2aResponse slowResp = client.send(slowQuery,
                    Feat128SutHelper.newContextId(), Feat128SutHelper.INVOKE_TIMEOUT);
            assertThat(slowResp.statusCode()).as("慢路径业务也有终态").isEqualTo(200);

            OtlpSpanCollector.SpanData slowRouting = proxy.awaitSpan(ROUTING,
                    s -> slowQuery.equals(s.attr("moa.request.query")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S16 slow-path routing attrs=%s%n", slowRouting.attributes());

            probe.awaitRow(slowRouting.traceId(), ROUTING, INGEST_TIMEOUT);
            List<Row> slowRows = probe.rowsByTraceId(slowRouting.traceId());
            assertThat(countName(slowRows, CALLER)).as("慢路径仍是 1 次逻辑召回").isEqualTo(1);
            assertThat(countName(slowRows, PROVIDER))
                    .as("能力发现复用匹配算法不新增意图提供侧记录").isLessThanOrEqualTo(1);
        }
    }

    // ---------- e2e-2：S03 平台重投去重 ----------

    /**
     * S03（平台侧重投）：R6a 落地后将 proxy 捕获的 OTLP 原文逐份重发——
     * Langfuse 摄入为 at-least-once（实测回填，无即时幂等去重）：重投被受理且
     * 如实新增重复行，但重复行 span_id 与原始行完全一致（路由记录不被改写、不产生
     * 第四种新记录）；重复行为暂态——events_core 为 ReplacingMergeTree
     * （ORDER BY 含 span_id+start_time），后台 merge 最终折叠同键重复行（最终
     * 一致幂等；高写入量下 merge 秒级触发，run4 实测）；同查询文本独立再提交
     * R6c 走独立 trace 正常落地（同输入两次真实调用不去重，独立关联键可查）。
     * 重投原料为 proxy 捕获的实际导出原文（events_core 只存解析后列，无法还原）。
     */
    @Story("e2e: 平台重投按次登记如实暴露与独立调用隔离")
    @DisplayName("FEAT-128.e2e.s03: OTLP 原文重投如实按次登记且独立调用不被去重")
    @Test
    void feat128S03PlatformReplayAtLeastOnceAndIndependence() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();
        ClickHouseTraceProbe probe = assumeProbe();
        assumeLangfuseEnv();

        try (LangfuseOtlpProxy proxy = LangfuseOtlpProxy.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, proxy.baseUrl(),
                     Feat128SutHelper.POSTURE_DEV, null, null, Map.of()).start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            // R6a 与 R6c 同查询文本：验证"同输入两次真实调用不被去重"
            String query = Feat128SutHelper.uniqueQuery("s03");

            // R6a：第一次提交
            Feat128A2aClient.A2aResponse r6a = client.send(query,
                    Feat128SutHelper.newContextId(), Feat128SutHelper.INVOKE_TIMEOUT);
            assertThat(r6a.statusCode()).as("R6a 业务受理").isEqualTo(200);

            OtlpSpanCollector.SpanData routingA = proxy.awaitSpan(ROUTING,
                    s -> query.equals(s.attr("moa.request.query")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            String traceA = routingA.traceId();
            System.out.printf("[feat128] S03 R6a traceId=%s proxy statuses=%s bodies=%d%n",
                    traceA, proxy.forwardStatuses(), proxy.requestBodies().size());
            Row rowA = probe.awaitRow(traceA, ROUTING, INGEST_TIMEOUT);
            assertThat(rowA.spanId()).as("R6a 平台行与导出 span 同源").isEqualTo(routingA.spanId());

            // 计数快照：等原始推送全部入库且稳定（避免晚到推送被误计为重投增量）
            Feat128SutHelper.drainLogs();
            int snapshot = probe.awaitStableCount(traceA, Duration.ofSeconds(30));
            assertThat(snapshot).as("R6a 已落地行数").isGreaterThanOrEqualTo(1);
            Set<String> spanIdsBefore = probe.rowsByTraceId(traceA).stream()
                    .map(Row::spanId).collect(java.util.stream.Collectors.toSet());

            // 平台重投：捕获的 OTLP 原文逐份再提交（同 SUT 路径、同认证）
            List<byte[]> bodies = proxy.requestBodies();
            assertThat(bodies).as("重投原料：捕获到的 OTLP 原文推送").isNotEmpty();
            for (byte[] body : bodies) {
                int status = proxy.postToUpstream(body);
                assertThat(status).as("平台重投被受理（OTLP 入口 2xx）")
                        .isGreaterThanOrEqualTo(200).isLessThan(300);
            }

            // at-least-once 实测口径：重投如实新增行（无即时幂等去重），且重复行与原始行
            // span_id 完全一致——不改写记录、不产生新记录（无"第四种记录"）。
            // 重复行为暂态：ReplacingMergeTree 后台 merge 最终折叠同键重复行
            // （原始行键唯一不受影响；高写入量下 merge 秒级触发）
            int afterReplay = awaitCountAtLeast(probe, traceA, snapshot + 1);
            System.out.printf("[feat128] S03 replay: snapshot=%d afterReplay=%d (bodies=%d)%n",
                    snapshot, afterReplay, bodies.size());
            assertThat(afterReplay).as("重投后行数如实增长（平台按次登记）")
                    .isGreaterThan(snapshot);
            List<Row> rowsAfter = probe.rowsByTraceId(traceA);
            assertThat(rowsAfter).as("重投后行数与轮询一致").hasSize(afterReplay);
            assertThat(rowsAfter.stream().map(Row::spanId).collect(java.util.stream.Collectors.toSet()))
                    .as("重投只产生同 span_id 重复行（不改写不新增记录）").isEqualTo(spanIdsBefore);

            // 重投不改写路由记录关键字段（重复行与原始行同源）
            Row rowA2 = probe.rowByName(traceA, ROUTING).orElseThrow();
            assertThat(rowA2.spanId()).as("重投不改写路由记录（span_id）").isEqualTo(rowA.spanId());
            assertThat(rowA2.type()).isEqualTo(rowA.type());
            assertThat(rowA2.attr("moa.routing.actual.path"))
                    .as("重投不改写路由终态字段").isEqualTo(rowA.attr("moa.routing.actual.path"));

            // R6c：同查询文本独立提交 → 独立 trace（不因同输入被去重）
            Feat128A2aClient.A2aResponse r6c = client.send(query,
                    Feat128SutHelper.newContextId(), Feat128SutHelper.INVOKE_TIMEOUT);
            assertThat(r6c.statusCode()).as("R6c 业务受理").isEqualTo(200);

            OtlpSpanCollector.SpanData routingC = proxy.awaitSpan(ROUTING,
                    s -> query.equals(s.attr("moa.request.query"))
                            && !s.traceId().equals(traceA),
                    Feat128SutHelper.SPAN_TIMEOUT);
            String traceC = routingC.traceId();
            assertThat(traceC).as("R6c 独立 trace（同输入两次真实调用不去重）")
                    .isNotEqualTo(traceA);
            probe.awaitRow(traceC, ROUTING, INGEST_TIMEOUT);
            assertThat(probe.countByTraceId(traceC)).as("R6c 独立落地").isGreaterThanOrEqualTo(1);
            // R6c 不给 traceA 增行（上限 afterReplay）；下限 snapshot——原始行键唯一，
            // merge 只折叠重投产生的同键重复行（ReplacingMergeTree 最终一致幂等）
            assertThat(probe.countByTraceId(traceA)).as("R6c 不影响 R6a（不增行，merge 容忍）")
                    .isBetween(snapshot, afterReplay);
        }
    }

    /** 轮询等待 trace 行数达到下限（at-least-once 摄入落地需要数秒）。 */
    private static int awaitCountAtLeast(ClickHouseTraceProbe probe, String traceId, int min)
            throws InterruptedException {
        long deadline = System.nanoTime() + INGEST_TIMEOUT.toNanos();
        int count = 0;
        while (System.nanoTime() < deadline) {
            count = probe.countByTraceId(traceId);
            if (count >= min) {
                return count;
            }
            Thread.sleep(2000);
        }
        return count;
    }

    // ---------- e2e-3：S12b 真实栈投递故障降级 ----------

    /**
     * S12b（真实栈）：观测投递侧故障——proxy 上游指向不可达端口（连接拒绝→对 SUT 回 502，
     * exporter 记失败按 SDK 策略重试/丢弃），真实 Langfuse/ClickHouse 在场。断言：
     * 业务照常返回终态（不被观测故障阻断/拖长、异常不被观测故障覆盖）；投递失败被如实
     * 暴露（非静默 200）；平台侧该 trace 零落地——数据不完整交付如实登记，不宣布完整交付。
     */
    @Story("e2e: 观测投递故障降级（业务不受影响、不完整交付如实登记）")
    @DisplayName("FEAT-128.e2e.s12b: 投递侧不可达时业务照常且平台如实未收到")
    @Test
    void feat128S12bDeliveryFailureBusinessUnaffected() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();
        ClickHouseTraceProbe probe = assumeProbe();

        // 外接召回模式（与本地 S12b 同构）：mock 意图正常，仅观测投递链路故障
        try (LangfuseOtlpProxy proxy = LangfuseOtlpProxy.startDeadUpstream();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, proxy.baseUrl(),
                     Feat128SutHelper.POSTURE_DEV, mock.baseUrl(), null, Map.of()).start()) {
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String query = Feat128SutHelper.uniqueQuery("s12b");

            long t0 = System.currentTimeMillis();
            Feat128A2aClient.A2aResponse resp = client.send(query,
                    Feat128SutHelper.newContextId(), Feat128SutHelper.INVOKE_TIMEOUT);
            long elapsedMs = System.currentTimeMillis() - t0;

            assertThat(resp.statusCode()).as("观测投递故障不阻断业务（S12b）").isEqualTo(200);
            assertThat(resp.finalTaskState()).as("业务终态照常（异常不被观测故障覆盖）").isNotBlank();
            assertThat(elapsedMs).as("业务不被投递故障拖长")
                    .isLessThan(Feat128SutHelper.INVOKE_TIMEOUT.toMillis());

            // SUT 确实产生并尝试导出了观测数据（原文在代理处捕获——故障是投递侧的）
            OtlpSpanCollector.SpanData routing = proxy.awaitSpan(ROUTING,
                    s -> query.equals(s.attr("moa.request.query")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            assertThat(proxy.forwardFailures()).as("投递失败被如实暴露（非静默成功）")
                    .isGreaterThan(0);

            // 平台侧如实未收到：该 trace 零落地（数据不完整交付如实登记）
            Thread.sleep(5000);
            assertThat(probe.countByTraceId(routing.traceId()))
                    .as("投递故障下 events_core 零落地").isZero();
        }
    }
}

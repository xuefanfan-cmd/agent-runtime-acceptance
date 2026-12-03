/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.ascend.sit.cases.integration.edpa2_feat128;

import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.Feat128A2aClient;
import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.Feat128SutHelper;
import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.IntentMockProxy;
import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.OtlpSpanCollector;
import com.huawei.ascend.sit.cases.integration.edpa2_session_persistence.fixture.Edpa2DemoLauncher;
import io.qameta.allure.Feature;
import io.qameta.allure.Story;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FEAT-128 P0 §6.6 路由故障路径观测（RoutingFault）——双通道断言：A2A 业务终态 + OTLP Span。
 *
 * <p>故障注入经 {@link IntentMockProxy} 按路径注入（l1 的 intent SPI 指向代理而非直连 mock）：
 * failPath 注入 503（召回/任务数分析报错），delayPath 注入晚于分析超时（默认 5s）的迟到响应。
 * 失败口径对照 SUT RoutingSpan/RoutingObservation：caller span 记 {@code <prefix>.result=failure}
 * + {@code <prefix>.failure.category} + {@code exception.type[/message]}；路由 span 记
 * {@code moa.routing.failure.stage/category} + 各 obtained 留初始 false，BLOCKED 决策统一回
 * “意图分析暂时不可用”话术（IntentRoutingRail）。</p>
 *
 * <p>manual 登记（黑盒不可达，M4 差距清单复核）：
 * S08b 仲裁 SPI 报错降级——demo 栈仲裁走 LLM（ModelIntentArbitration），无独立故障注入通道；
 * S08c 仲裁 SPI 报错阻断——ResourceRoutingPolicy 委托 DefaultRequestRoutingPolicy，仲裁
 * Failure 一律降级 SLOW（arbitration_unavailable），阻断分叉在 demo 栈不可达；
 * S10c 执行资源进入 SPI 前拒绝（无 caller span + rejected）——JDK 21 上
 * OpenJiuwenExecutors.newBoundedModulePool 返回虚拟线程执行器（无界），RejectedExecution
 * 路径不可触发（RoutingServices.submit 的 catch RejectedExecutionException 不可达）；
 * S10b 中断退出归因（须本地停止请求 + 中断退出证据齐全才记调用方中断）与 S21a/b
 * 中断归因证据（证据齐全/不足两分支）——testplan §5.21 自身登记为实现差距/阻塞项
 * （基线无"停止请求+中断退出证据"关联机制，L2 §7.4，预期 FAIL 属产品差距非环境异常）；
 * demo 栈中断经 A2A 取消报文走请求级取消，无 SPI 级中断注入面，两分支黑盒均不可构造
 * （S21b 证据不足分支：失败类型已知为中断、不适用 unknown 分类，同样不可注入核对），
 * 登记 G6 差距，M5 服务器栈复核。</p>
 */
@Feature("FEAT-128: MoA 意图召回与路由决策可观测")
@Tag("integration")
@Tag("feat-128")
@DisplayName("FEAT-128.fault 路由故障路径观测")
final class RoutingFaultObservationAcceptanceTest {

    private static final String ROUTING = "moa.routing.decision";
    private static final String RECALL_CALLER = "moa.intent.recall.call";
    private static final String CARD_CALLER = "moa.task.cardinality";
    private static final String CAPACITY_ID = "cap.resource.capacity.query";

    /** 晚于命令行缩至 6s 的分析超时、早于命令行放至 20s 的意图客户端超时（S10a 注入）。 */
    private static final long LATE_MS = 12_000;

    /**
     * S08a 分析服务报错（任务数分析 503，召回正常）：cardinality.obtained=false、不填
     * UNKNOWN、路由保留失败阶段与原错误（caller span exception.type），BLOCKED 拒绝。
     */
    @Story("fault: 任务数分析报错")
    @DisplayName("FEAT-128.fault.s08a: 任务数分析报错不填 UNKNOWN 保留原错误")
    @Test
    void feat128S08aCardinalityFailureNoUnknownFallback() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             IntentMockProxy proxy = IntentMockProxy.start(mock.baseUrl());
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, proxy.baseUrl()).start()) {
            proxy.failPath("/cardinality", 503);
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String query = Feat128SutHelper.uniqueQuery("s08a");

            Feat128A2aClient.A2aResponse resp = client.send(query,
                    Feat128SutHelper.newContextId(), Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S08a taskState=%s statusText=%s%n",
                    resp.finalTaskState(), resp.statusText());

            assertThat(resp.statusCode()).as("业务通道有终态（S08a 双通道门禁-业务侧）").isEqualTo(200);

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING,
                    s -> "BLOCKED".equals(s.get("moa.routing.actual.path"))
                            && "cardinality".equals(s.get("moa.routing.failure.stage")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S08a routing attrs=%s%n", routing.attributes());

            assertThat(routing.attr("moa.routing.actual.path")).as("任务数分析失败按原规则阻断")
                    .isEqualTo("BLOCKED");
            assertThat(routing.attr("moa.cardinality.obtained")).as("任务数结果记未取得")
                    .isEqualTo("false");
            assertThat(routing.attr("moa.cardinality.result")).as("分类不填 UNKNOWN 冒充结果")
                    .isNull();
            assertThat(routing.attr("moa.recall.obtained")).as("召回在等待序内先取得")
                    .isEqualTo("true");
            assertThat(routing.attr("moa.routing.failure.stage")).as("保留失败阶段")
                    .isEqualTo("cardinality");
            assertThat(routing.attr("moa.routing.failure.category")).as("保留失败归类")
                    .isEqualTo("execution_error");

            OtlpSpanCollector.SpanData cardCaller = collector.awaitSpan(CARD_CALLER,
                    s -> "failure".equals(s.get("moa.cardinality.result")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S08a cardinality caller attrs=%s%n", cardCaller.attributes());

            assertThat(cardCaller.attr("moa.cardinality.result")).as("caller 记失败")
                    .isEqualTo("failure");
            assertThat(cardCaller.attr("moa.cardinality.failure.category")).as("caller 失败归类")
                    .isEqualTo("execution_error");
            assertThat(cardCaller.attr("exception.type")).as("保留原错误类型").isNotBlank();

            assertThat(resp.allText()).as("BLOCKED 统一话术").contains("意图分析暂时不可用");
        }
    }

    /**
     * S08d 并行分析未读取（召回 503）：路由任务数结果记"未取得"（obtained=false、
     * 分类留空）、失败阶段记召回。判定表仅要求路由侧三断言；召回先失败时后台任务数
     * 分析被框架中断收尾（RoutingServices.close() 对在途 future cancel(true)），其结果
     * 不补进路由输入（不回填 obtained、不冒充 SINGLE）。
     */
    @Story("fault: 召回等待失败")
    @DisplayName("FEAT-128.fault.s08d: 召回失败任务数分类留空失败阶段记召回")
    @Test
    void feat128S08dRecallFailureLeavesCardinalityUnread() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             IntentMockProxy proxy = IntentMockProxy.start(mock.baseUrl());
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, proxy.baseUrl()).start()) {
            proxy.failPath("/intent", 503);
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String query = Feat128SutHelper.uniqueQuery("s08d");

            Feat128A2aClient.A2aResponse resp = client.send(query,
                    Feat128SutHelper.newContextId(), Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S08d taskState=%s statusText=%s%n",
                    resp.finalTaskState(), resp.statusText());

            assertThat(resp.statusCode()).as("业务通道有终态（S08d 双通道门禁-业务侧）").isEqualTo(200);

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING,
                    s -> "BLOCKED".equals(s.get("moa.routing.actual.path"))
                            && "recall".equals(s.get("moa.routing.failure.stage")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S08d routing attrs=%s%n", routing.attributes());

            assertThat(routing.attr("moa.recall.obtained")).as("召回未取得").isEqualTo("false");
            assertThat(routing.attr("moa.cardinality.obtained")).as("等待序先失败任务数未读")
                    .isEqualTo("false");
            assertThat(routing.attr("moa.cardinality.result")).as("分类留空不冒充").isNull();
            assertThat(routing.attr("moa.routing.failure.stage")).as("失败阶段记召回")
                    .isEqualTo("recall");
            assertThat(routing.attr("moa.routing.failure.category")).isEqualTo("execution_error");

            OtlpSpanCollector.SpanData recallCaller = collector.awaitSpan(RECALL_CALLER,
                    s -> "failure".equals(s.get("moa.recall.result")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            assertThat(recallCaller.attr("moa.recall.failure.category")).isEqualTo("execution_error");

            assertThat(resp.allText()).as("BLOCKED 统一话术").contains("意图分析暂时不可用");
        }
    }

    /**
     * S10a 路由等待超时（统一延迟晚于分析超时）：routing 记 timeout + obtained=false，
     * caller span 仅按 SPI 实际返回/异常结束、不标记 timeout——超时后框架对在途 SPI
     * 中断（Pending.await 超时后 future.cancel(true)），caller 如实以 failure + 中断
     * 异常收尾，迟到结果不补进路由输入（不回填 obtained）。
     *
     * <p>时序注入：demo 栈缺省分析超时 30s（moa.orchestration.analysis-timeout，
     * yml 覆盖 @DefaultValue 5s）、意图客户端 HTTP 超时 10s（moa.demo.resource.intent
     * .timeout，yml 覆盖 @Value 3s），缺省下 12s 延迟会被客户端 10s 超时抢先、以
     * 客户端超时冒充路由等待超时。故命令行双向覆盖：分析超时缩至 6s、客户端超时放至
     * 20s，确保 6s 路由等待超时先于 12s 迟到返回与 20s 客户端超时。</p>
     */
    @Story("fault: 路由等待超时")
    @DisplayName("FEAT-128.fault.s10a: 超时路由记 timeout caller 按实际返回结束")
    @Test
    @Timeout(240)
    void feat128S10aAnalysisTimeoutCallerSpanEndsWithActualReturn() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             IntentMockProxy proxy = IntentMockProxy.start(mock.baseUrl());
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector.baseUrl(),
                     Feat128SutHelper.POSTURE_DEV, proxy.baseUrl(), null, Map.of(),
                     "--moa.orchestration.analysis-timeout=6s",
                     "--moa.demo.resource.intent.timeout=20s").start()) {
            proxy.delayPath("/intent", LATE_MS);
            proxy.delayPath("/cardinality", LATE_MS);
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String query = Feat128SutHelper.uniqueQuery("s10a");

            Feat128A2aClient.A2aResponse resp = client.send(query,
                    Feat128SutHelper.newContextId(), Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S10a taskState=%s statusText=%s%n",
                    resp.finalTaskState(), resp.statusText());

            assertThat(resp.statusCode()).as("业务通道有终态（S10a 双通道门禁-业务侧）").isEqualTo(200);

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING,
                    s -> "BLOCKED".equals(s.get("moa.routing.actual.path"))
                            && "timeout".equals(s.get("moa.routing.failure.category")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S10a routing attrs=%s%n", routing.attributes());

            assertThat(routing.attr("moa.routing.failure.category")).as("路由侧记本地等待超时")
                    .isEqualTo("timeout");
            assertThat(routing.attr("moa.recall.obtained")).as("等待超时召回未取得")
                    .isEqualTo("false");
            assertThat(routing.attr("moa.cardinality.obtained")).as("等待超时任务数未读")
                    .isEqualTo("false");

            OtlpSpanCollector.SpanData recallCaller = collector.awaitSpan(RECALL_CALLER,
                    s -> "failure".equals(s.get("moa.recall.result")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S10a recall caller attrs=%s%n", recallCaller.attributes());

            assertThat(recallCaller.attr("moa.recall.result")).as("caller 按 SPI 实际异常结束（框架中断）")
                    .isEqualTo("failure");
            assertThat(recallCaller.attr("moa.recall.failure.category")).as("caller 不标记 timeout")
                    .isNotEqualTo("timeout");
            assertThat(recallCaller.attr("exception.type")).as("保留实际中断异常类型").isNotBlank();

            OtlpSpanCollector.SpanData cardCaller = collector.awaitSpan(CARD_CALLER,
                    s -> "failure".equals(s.get("moa.cardinality.result")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            assertThat(cardCaller.attr("moa.cardinality.result")).as("任务数 caller 同按实际异常结束")
                    .isEqualTo("failure");
            assertThat(cardCaller.attr("moa.cardinality.failure.category")).as("任务数 caller 不标记 timeout")
                    .isNotEqualTo("timeout");

            assertThat(resp.allText()).as("BLOCKED 统一话术").contains("意图分析暂时不可用");
        }
    }

    /**
     * S10d SPI 调用异常结束（召回 503）：caller span 记 execution_error + 异常类型与消息
     * （DEV 采集正文），路由侧失败阶段归类一致。
     */
    @Story("fault: SPI 调用异常")
    @DisplayName("FEAT-128.fault.s10d: caller 记 execution_error 与异常类型消息")
    @Test
    void feat128S10dCallerSpanRecordsExecutionError() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             IntentMockProxy proxy = IntentMockProxy.start(mock.baseUrl());
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, proxy.baseUrl()).start()) {
            proxy.failPath("/intent", 503);
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String query = Feat128SutHelper.uniqueQuery("s10d");

            Feat128A2aClient.A2aResponse resp = client.send(query,
                    Feat128SutHelper.newContextId(), Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S10d taskState=%s statusText=%s%n",
                    resp.finalTaskState(), resp.statusText());

            assertThat(resp.statusCode()).as("业务通道有终态（S10d 双通道门禁-业务侧）").isEqualTo(200);

            OtlpSpanCollector.SpanData recallCaller = collector.awaitSpan(RECALL_CALLER,
                    s -> "failure".equals(s.get("moa.recall.result")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S10d recall caller attrs=%s%n", recallCaller.attributes());

            assertThat(recallCaller.attr("moa.recall.result")).isEqualTo("failure");
            assertThat(recallCaller.attr("moa.recall.failure.category")).as("caller 归类执行错误")
                    .isEqualTo("execution_error");
            assertThat(recallCaller.attr("exception.type")).as("记异常类型").isNotBlank();
            assertThat(recallCaller.attr("exception.message")).as("DEV 采集正文记异常消息")
                    .isNotBlank();

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING,
                    s -> "BLOCKED".equals(s.get("moa.routing.actual.path"))
                            && "recall".equals(s.get("moa.routing.failure.stage")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            assertThat(routing.attr("moa.routing.failure.category")).isEqualTo("execution_error");

            assertThat(resp.allText()).as("BLOCKED 统一话术").contains("意图分析暂时不可用");
        }
    }

    /**
     * S22 取得候选后分析失败并存（任务数分析 503，召回正常）：路由输入已取得召回
     * 候选（caller 记 success + 候选 JSON、routing 记 input.candidates.count=1）与
     * 任务数结果未取得（obtained=false、stage=cardinality）两类事实并存——取得候选
     * 不等于选定目标（BLOCKED 下目标未定），已取得信息不因后续失败被抹除。
     */
    @Story("fault: 候选取得与分析失败并存")
    @DisplayName("FEAT-128.fault.s22: 召回候选已取得任务数失败事实并存")
    @Test
    void feat128S22RecallCandidatesCoexistWithCardinalityFailure() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             IntentMockProxy proxy = IntentMockProxy.start(mock.baseUrl());
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, proxy.baseUrl()).start()) {
            proxy.failPath("/cardinality", 503);
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String query = Feat128SutHelper.uniqueQuery("s22");

            Feat128A2aClient.A2aResponse resp = client.send(query,
                    Feat128SutHelper.newContextId(), Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S22 taskState=%s statusText=%s%n",
                    resp.finalTaskState(), resp.statusText());

            assertThat(resp.statusCode()).as("业务通道有终态（S22 双通道门禁-业务侧）").isEqualTo(200);

            // 并存事实一：召回已取得（caller 成功 + 候选 JSON 保留）
            OtlpSpanCollector.SpanData recallCaller = collector.awaitSpan(RECALL_CALLER,
                    s -> "success".equals(s.get("moa.recall.result")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S22 recall caller attrs=%s%n", recallCaller.attributes());
            assertThat(recallCaller.attr("moa.recall.result")).as("召回 caller 成功")
                    .isEqualTo("success");
            assertThat(recallCaller.attr("moa.recall.candidates"))
                    .as("caller 保留召回候选 JSON").contains(CAPACITY_ID);

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING,
                    s -> "BLOCKED".equals(s.get("moa.routing.actual.path"))
                            && "cardinality".equals(s.get("moa.routing.failure.stage")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S22 routing attrs=%s%n", routing.attributes());

            // 并存事实二：路由输入已取得候选（不因后续分析失败抹除）
            assertThat(routing.attr("moa.recall.obtained")).as("召回已取得").isEqualTo("true");
            assertThat(routing.attr("moa.routing.input.candidates.count"))
                    .as("路由输入保留 1 候选").isEqualTo("1");
            assertThat(routing.attr("moa.routing.input.candidates.ids"))
                    .as("路由输入含容量卡").contains(CAPACITY_ID);
            // 并存事实三：任务数未取得、失败阶段保留
            assertThat(routing.attr("moa.cardinality.obtained"))
                    .as("任务数结果未取得（与候选取得并存）").isEqualTo("false");
            assertThat(routing.attr("moa.routing.failure.stage")).as("失败阶段=cardinality")
                    .isEqualTo("cardinality");
            // 取得候选不等于选定目标：BLOCKED 下目标未定
            assertThat(routing.attr("moa.routing.target.determined"))
                    .as("取得候选不等于选定目标").isEqualTo("false");
            assertThat(routing.attr("moa.routing.target.id")).as("目标未定").isNull();

            assertThat(resp.allText()).as("BLOCKED 统一话术").contains("意图分析暂时不可用");
        }
    }

    /**
     * S23 下游超时不冒充本地超时（预期 FAIL，known-gap 差距证据）：任务数分析注入
     * 12s 延迟、缺省超时不动（意图客户端 10s &lt; 12s &lt; 分析超时 30s）——下游 HTTP
     * 客户端超时应记 {@code execution_error} 并保留原异常类型（HttpTimeoutException），
     * 而非冒充本地路由等待超时 {@code timeout}。判定表差距项 G2（两层证据）：实测
     * caller/routing 均记 timeout；且 caller {@code exception.type} 被包装为
     * {@code IllegalStateException}（Intent service unavailable），下游原异常类型
     * 丢失。三条差距断言按"期望"写、实跑红即差距证据（业务面断言先置绿）。
     */
    @Story("fault: 下游超时归类差距")
    @DisplayName("FEAT-128.fault.s23: 下游HTTP超时应记execution_error差距证据")
    @Test
    @Tag("known-gap")
    @Timeout(240)
    void feat128S23DownstreamTimeoutCategoryGapEvidence() throws Exception {
        Feat128SutHelper.assumePrerequisites();
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();

        try (OtlpSpanCollector collector = OtlpSpanCollector.start();
             Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE).start();
             IntentMockProxy proxy = IntentMockProxy.start(mock.baseUrl());
             Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, collector,
                     Feat128SutHelper.POSTURE_DEV, proxy.baseUrl()).start()) {
            proxy.delayPath("/cardinality", 12_000);
            Feat128A2aClient client = new Feat128A2aClient(l1.baseUrl());
            String query = Feat128SutHelper.uniqueQuery("s23");

            Feat128A2aClient.A2aResponse resp = client.send(query,
                    Feat128SutHelper.newContextId(), Feat128SutHelper.INVOKE_TIMEOUT);
            System.out.printf("[feat128] S23 taskState=%s statusText=%s%n",
                    resp.finalTaskState(), resp.statusText());

            // 业务面（绿）：统一阻断话术
            assertThat(resp.statusCode()).as("业务通道有终态（S23 双通道门禁-业务侧）").isEqualTo(200);
            assertThat(resp.allText()).as("BLOCKED 统一话术").contains("意图分析暂时不可用");

            OtlpSpanCollector.SpanData routing = collector.awaitSpan(ROUTING,
                    s -> "BLOCKED".equals(s.get("moa.routing.actual.path"))
                            && "cardinality".equals(s.get("moa.routing.failure.stage")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S23 routing attrs=%s%n", routing.attributes());

            OtlpSpanCollector.SpanData cardCaller = collector.awaitSpan(CARD_CALLER,
                    s -> "failure".equals(s.get("moa.cardinality.result")),
                    Feat128SutHelper.SPAN_TIMEOUT);
            System.out.printf("[feat128] S23 cardinality caller attrs=%s%n",
                    cardCaller.attributes());

            // 差距断言（G2 第一层，预期 FAIL=差距证据）：原异常类型应保留
            assertThat(cardCaller.attr("exception.type"))
                    .as("G2 差距：下游 HTTP 客户端超时应保留原异常类型（HttpTimeoutException/Timeout），"
                            + "实测被包装为 IllegalStateException（Intent service unavailable），"
                            + "下游异常类型信息丢失")
                    .contains("Timeout");

            // 差距断言（G2 第二层，预期 FAIL=差距证据）：期望 execution_error，实测冒充 timeout
            assertThat(cardCaller.attr("moa.cardinality.failure.category"))
                    .as("G2 差距：下游 HTTP 客户端超时（12s>10s 客户端超时）应记 execution_error "
                            + "而非冒充本地路由超时 timeout（testplan §5.23 判定表-期望列）")
                    .isEqualTo("execution_error");
            assertThat(routing.attr("moa.routing.failure.category"))
                    .as("G2 差距（路由侧同因）：本地分析未超时（30s>12s）下游超时不应记 "
                            + "moa.routing.failure.category=timeout 冒充路由等待超时")
                    .isNotEqualTo("timeout");
        }
    }
}

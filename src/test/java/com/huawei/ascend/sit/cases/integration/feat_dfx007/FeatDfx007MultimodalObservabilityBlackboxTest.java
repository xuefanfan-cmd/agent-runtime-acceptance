package com.huawei.ascend.sit.cases.integration.feat_dfx007;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.ascend.sit.base.BaseManagedStackTest;
import com.huawei.ascend.sit.config.TestConfig;
import com.huawei.ascend.sit.lifecycle.SutStack;
import com.huawei.ascend.sit.cases.integration.feat_dfx007.Dfx007OtlpSpanCollector.SpanRecord;
import io.qameta.allure.Feature;
import io.qameta.allure.Story;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * FEAT-DFX-007 多模态可观测性黑盒验收（faq-poc-agent 真实 SUT + 内嵌 OTLP collector）。
 *
 * <p>SUT：multi-modal-FAQ-agent 0.1.2（agentcore-ext handler + custom-rest multipart
 * 入口 + 视觉 LLM + A2A 出站 FAQ 替身）。观察面：测试内嵌 OTLP/HTTP 接收器
 * （{@link Dfx007OtlpSpanCollector}，零依赖 protobuf wire 解析）解码出的 span 属性
 * —— openjiuwen.multimodal.request/output.{has_media,count,types,bytes} 八键契约
 * （L2 §2.2）、无键不变式（§2.4）、multipart 非 JSON body 静默跳过 + request_body
 * 原样（§3.3）、计数不合并口径（§2.4）。断言不读 SUT 内部状态。</p>
 *
 * <p>trace 隔离：每请求注入独立 W3C traceparent，断言按 traceId 收敛；
 * BatchSpanProcessor 默认 5s 导出周期，特征 span 出现后静置等待导出平息再做全
 * trace 断言。场景矩阵见 docs/cases/FEAT-DFX-007-multimodal-observability.md。</p>
 */
@Tag("integration")
@Tag("feat-dfx-007")
@Feature("FEAT-DFX-007: 多模态可观测性")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class FeatDfx007MultimodalObservabilityBlackboxTest extends BaseManagedStackTest {

    private static final String SUT = "faq-poc-agent";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String MM_PREFIX = "openjiuwen.multimodal.";
    private static final String REQUEST_HAS_MEDIA = "openjiuwen.multimodal.request.has_media";
    private static final String REQUEST_COUNT = "openjiuwen.multimodal.request.count";
    private static final String REQUEST_TYPES = "openjiuwen.multimodal.request.types";
    private static final String REQUEST_BYTES = "openjiuwen.multimodal.request.bytes";
    private static final String OUTPUT_HAS_MEDIA = "openjiuwen.multimodal.output.has_media";
    private static final String OUTPUT_COUNT = "openjiuwen.multimodal.output.count";
    private static final String OUTPUT_TYPES = "openjiuwen.multimodal.output.types";
    private static final String REQUEST_BODY = "openjiuwen.http.request_body";
    private static final Duration UPLOAD_TIMEOUT = Duration.ofSeconds(300);
    private static final int UPLOAD_ATTEMPTS = 3;
    private static final long ATTEMPT_WAIT_MS = 90_000L;
    private static final long EXPORT_SETTLE_MS = 20_000L;

    private static Dfx007OtlpSpanCollector collector;
    private static Dfx007FaqStub faq;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).build();

    @Override
    protected SutStack.Builder buildStack(TestConfig config) {
        // SUT 版本指纹：启动即输出坐标，防止跑旧产物全绿
        System.out.printf("[FEAT-DFX-007 SUT 指纹] %s -> %s:%s:%s%n", SUT,
                config.getString("sut.agents." + SUT + ".group", "?"),
                config.getString("sut.agents." + SUT + ".artifact", "?"),
                config.getString("sut.agents." + SUT + ".version", "?"));
        try {
            collector = new Dfx007OtlpSpanCollector();
            faq = new Dfx007FaqStub();
        } catch (IOException e) {
            throw new IllegalStateException("FEAT-DFX-007 fixture 启动失败", e);
        }
        String apiKey = System.getenv("LLM_API_KEY");
        String apiBase = System.getenv("LLM_API_BASE");
        assumeTrue(apiKey != null && !apiKey.isBlank() && apiBase != null && !apiBase.isBlank(),
                "FEAT-DFX-007 dependency-gated: LLM_API_KEY/LLM_API_BASE 未注入（模型网关凭据）");
        String visionKey = firstNonBlank(System.getenv("VISION_API_KEY"), apiKey);
        String visionBase = firstNonBlank(System.getenv("VISION_BASE_URL"), apiBase);
        String visionModel = firstNonBlank(System.getenv("VISION_MODEL"), System.getenv("LLM_MODEL"));
        return SutStack.builder(config)
                .streaming(false)
                .agent(SUT, a -> a
                        // FAQ A2A 目标（card 发现 + message/send 同源）与深链补全基准
                        .env("FAQ_BASE_URL", faq.a2aUrl())
                        .env("APP_BASE_URL", "http://127.0.0.1:39001")
                        .env("OPENJIUWEN_SERVICE_A2A_REMOTEAGENTS_0_NAME", "faq-workflow")
                        .env("OPENJIUWEN_SERVICE_A2A_REMOTEAGENTS_0_URL", faq.a2aUrl())
                        .env("OPENJIUWEN_SERVICE_A2A_REMOTEAGENTS_0_TIMEOUTSECONDS", "60")
                        .env("OPENJIUWEN_SERVICE_A2A_REMOTEAGENTS_0_STREAMING", "false")
                        // 视觉模型三件套（凭据经环境变量，不落库；私有 CA 关闭 SSL 校验，
                        // 与仓库既有用例口径一致）
                        .env("VISION_API_KEY", visionKey)
                        .env("VISION_BASE_URL", visionBase)
                        .env("VISION_MODEL", visionModel)
                        .env("VISION_SSL_VERIFY", "false")
                        // OTLP/HTTP 导出指向内嵌 collector（无新增配置键，L2 §6.1）
                        .property("openjiuwen.service.otel.enabled", "true")
                        .property("openjiuwen.service.otel.endpoint", collector.endpoint())
                        .property("openjiuwen.service.otel.protocol", "http")
                        .property("openjiuwen.service.otel.timeout", "5s")
                        .property("openjiuwen.service.otel.service-name", "faq-poc-agent-dfx007"));
    }

    @AfterAll
    static void tearDownFixtures() {
        if (collector != null) {
            collector.close();
            collector = null;
        }
        if (faq != null) {
            faq.close();
            faq = null;
        }
    }

    // ------------------------------------------------------------------
    // F007-01 含图 multipart -> llm.* request 摘要（主门禁）
    // ------------------------------------------------------------------
    @Test
    @Order(1)
    @Tag("story-feat-dfx-007-01")
    @Story("FEAT-DFX-007.F007-01: 含图请求 llm.* span 写 request 摘要四字段且 gen_ai.prompt 不变")
    @DisplayName("F007-01 llm.* request 摘要 has_media/count/types/bytes 契约")
    void f00701LlmSpanCarriesRequestMultimodalSummary() throws Exception {
        byte[] image = anomalySampleBytes("F00701");
        String traceId = uploadAndAwaitLlm(List.of(image), traceId("f7-01-"));
        List<SpanRecord> trace = collector.spansOfTrace(traceId);
        SpanRecord llm = trace.stream().filter(s -> s.name().startsWith("llm"))
                .filter(s -> Boolean.TRUE.equals(s.attr(REQUEST_HAS_MEDIA)))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "trace " + traceId + " 未找到携带 request.has_media=true 的 llm span："
                                + describe(trace)));
        long expectedBytes = base64Of(image).length() * 3L / 4L;
        assertThat(llm.attr(REQUEST_HAS_MEDIA)).as("request.has_media").isEqualTo(Boolean.TRUE);
        assertThat(llm.attr(REQUEST_COUNT)).as("request.count（wire 投影后按模型实收 media part 计）")
                .isEqualTo(1L);
        assertThat(llm.attr(REQUEST_TYPES)).as("request.types（原始类型声明原文，wire 形态）")
                .isEqualTo("[\"image_url\"]");
        assertThat(llm.attr(REQUEST_BYTES)).as("request.bytes（data URL 逗号后 payload *3/4）")
                .isEqualTo(expectedBytes);
        Object prompt = llm.attr("gen_ai.prompt");
        assertThat(prompt).as("gen_ai.prompt 原样透传（正文不变契约 §2.3）").isNotNull();
        JsonNode promptJson = JSON.readTree(String.valueOf(prompt));
        assertThat(promptJson.toString()).as("gen_ai.prompt 含 image_url wire 块").contains("image_url");
    }

    // ------------------------------------------------------------------
    // F007-02 同请求 -> chain.* request 摘要（主门禁）
    // ------------------------------------------------------------------
    @Test
    @Order(2)
    @Tag("story-feat-dfx-007-02")
    @Story("FEAT-DFX-007.F007-02: chain.* span 写 request 摘要，types 为内部块形态原文")
    @DisplayName("F007-02 chain.* request 摘要 types=[image,image/png,raw]")
    void f00702ChainSpanCarriesRequestMultimodalSummary() throws Exception {
        byte[] image = anomalySampleBytes("F00702");
        String traceId = uploadAndAwaitLlm(List.of(image), traceId("f7-02-"));
        List<SpanRecord> trace = collector.spansOfTrace(traceId);
        SpanRecord chain = trace.stream().filter(s -> s.name().startsWith("chain"))
                .filter(s -> Boolean.TRUE.equals(s.attr(REQUEST_HAS_MEDIA)))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "trace " + traceId + " 未找到携带 request.has_media=true 的 chain span："
                                + describe(trace)));
        long expectedBytes = base64Of(image).length() * 3L / 4L;
        assertThat(chain.attr(REQUEST_HAS_MEDIA)).as("request.has_media").isEqualTo(Boolean.TRUE);
        assertThat(chain.attr(REQUEST_COUNT)).as("request.count").isEqualTo(1L);
        assertThat(chain.attr(REQUEST_TYPES))
                .as("request.types（L2 §5.3 内部块形态示例原文，TreeSet 字典序）")
                .isEqualTo("[\"image\",\"image/png\",\"raw\"]");
        assertThat(chain.attr(REQUEST_BYTES)).as("request.bytes（source.bytes base64 *3/4）")
                .isEqualTo(expectedBytes);
    }

    // ------------------------------------------------------------------
    // F007-03 FAQ 方案卡片 -> tool.* output 摘要
    // ------------------------------------------------------------------
    @Test
    @Order(3)
    @Tag("story-feat-dfx-007-03")
    @Story("FEAT-DFX-007.F007-03: tool.* output 方向——FAQ 方案卡片以文本字符串承载，String 不深入扫描不产摘要键")
    @DisplayName("F007-03 tool.* output 无摘要键（方案卡片 JSON 内嵌于字符串，L2 §5.2 口径）")
    void f00703ToolOutputEmbeddedInStringStaysKeyFree() throws Exception {
        byte[] image = anomalySampleBytes("F00703");
        // FAQ 出站 tool span 经独立 traceId 导出（egress 无 stashed/bridge 上下文，观察项见
        // 执行报告），按 chain span 的 session.id（conversationId）关联同会话 tool span；
        // 重试语义：判类由真实模型驱动（可能 unclear→ask_user 不发起 FAQ 调用）。
        AssertionError lastFailure = null;
        for (int attempt = 1; attempt <= UPLOAD_ATTEMPTS; attempt++) {
            String marker = traceId("f7-03-") + "T" + attempt;
            String conversationId = upload(List.of(image), marker, marker + "0");
            long deadline = System.currentTimeMillis() + ATTEMPT_WAIT_MS;
            SpanRecord chain = null;
            while (System.currentTimeMillis() < deadline && chain == null) {
                Thread.sleep(2000);
                chain = collector.spans().stream()
                        .filter(sp -> sp.name().startsWith("chain"))
                        .filter(sp -> String.valueOf(sp.attr("openjiuwen.agent.inputs")).contains(marker))
                        .findFirst().orElse(null);
            }
            if (chain == null) {
                lastFailure = new AssertionError("第 " + attempt + " 次上传（锚点 " + marker
                        + "）未出现 chain span");
                continue;
            }
            String sessionId = String.valueOf(chain.attr("session.id"));
            SpanRecord tool = awaitToolSpan(sessionId, deadline);
            if (tool == null) {
                lastFailure = new AssertionError("第 " + attempt + " 次上传（会话 " + sessionId
                        + "）未出现 tool span（FAQ 判类可能收敛为 ask_user，不发起 FAQ 调用）");
                continue;
            }
            settle(EXPORT_SETTLE_MS);
            // 工具结果含方案卡片（type=web url=https），但以文本字符串承载——L2 §5.2
            // 「String 值不做内容扫描」：tool output 方向不产摘要键。
            SpanRecord settled = collector.spans().stream()
                    .filter(sp -> sp.name().startsWith("tool")
                            && sessionId.equals(String.valueOf(sp.attr("session.id"))))
                    .findFirst().orElse(null);
            assertThat(settled).as("tool span（会话 " + sessionId + "）").isNotNull();
            String toolOutput = String.valueOf(settled.attr("gen_ai.tool.output"))
                    + String.valueOf(settled.attr("openjiuwen.agent.outputs"));
            assertThat(toolOutput).as("工具结果确实内嵌方案卡片 JSON（url 计数键存在于字符串文本中）")
                    .contains("https://bank.example.com/help/9527");
            List<String> outputKeys = settled.attributes().keySet().stream()
                    .filter(k -> k.startsWith("openjiuwen.multimodal.output.")).toList();
            assertThat(outputKeys)
                    .as("tool span output 方向 multimodal 键（媒体 URL 内嵌于字符串，不深入扫描）")
                    .isEmpty();
            return;
        }
        throw new AssertionError("重试 " + UPLOAD_ATTEMPTS + " 次后仍未到达 FAQ 工具调用；"
                + (lastFailure == null ? "" : lastFailure.getMessage()));
    }

    /** 等待指定会话的 tool span（含 session.id 关联）。 */
    private SpanRecord awaitToolSpan(String sessionId, long deadline) {
        while (System.currentTimeMillis() < deadline) {
            SpanRecord tool = collector.spans().stream()
                    .filter(sp -> sp.name().startsWith("tool"))
                    .filter(sp -> sessionId.equals(String.valueOf(sp.attr("session.id"))))
                    .findFirst().orElse(null);
            if (tool != null) {
                return tool;
            }
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // F007-04 sub_agent.dispatch 纯文本出站无键
    // ------------------------------------------------------------------
    @Test
    @Order(4)
    @Tag("story-feat-dfx-007-04")
    @Story("FEAT-DFX-007.F007-04: dispatch span 存在且纯文本出站不写 multimodal 键")
    @DisplayName("F007-04 sub_agent.dispatch 无 multimodal 键且出站为纯文本")
    void f00704DispatchSpanStaysKeyFreeForTextOnlyEgress() throws Exception {
        byte[] image = anomalySampleBytes("F00704");
        AssertionError lastFailure = null;
        for (int attempt = 1; attempt <= UPLOAD_ATTEMPTS; attempt++) {
            String marker = traceId("f7-04-") + "T" + attempt;
            String conversationId = upload(List.of(image), marker, marker + "0");
            long deadline = System.currentTimeMillis() + ATTEMPT_WAIT_MS;
            SpanRecord chain = null;
            while (System.currentTimeMillis() < deadline && chain == null) {
                Thread.sleep(2000);
                chain = collector.spans().stream()
                        .filter(sp -> sp.name().startsWith("chain"))
                        .filter(sp -> String.valueOf(sp.attr("openjiuwen.agent.inputs")).contains(marker))
                        .findFirst().orElse(null);
            }
            if (chain == null) {
                lastFailure = new AssertionError("第 " + attempt + " 次上传（锚点 " + marker
                        + "）未出现 chain span");
                continue;
            }
            String sessionId = String.valueOf(chain.attr("session.id"));
            SpanRecord tool = awaitToolSpan(sessionId, deadline);
            if (tool == null) {
                lastFailure = new AssertionError("第 " + attempt + " 次上传（会话 " + sessionId
                        + "）未出现 tool span（FAQ 判类可能收敛为 ask_user）");
                continue;
            }
            settle(EXPORT_SETTLE_MS);
            // 本次会话触发的 dispatch span：以时间邻近度（tool span 开始时间 ±120s）圈定
            List<SpanRecord> sessionDispatches = collector.spans().stream()
                    .filter(sp -> sp.name().startsWith("sub_agent.dispatch"))
                    .filter(sp -> Math.abs(sp.startUnixNano() - tool.startUnixNano())
                            <= 120_000_000_000L)
                    .toList();
            assertThat(sessionDispatches)
                    .as("FAQ 出站 dispatch span（时间邻近 " + sessionId + " 的 tool span）").isNotEmpty();
            List<String> violations = sessionDispatches.stream()
                    .filter(sp -> sp.hasAnyAttributeWithPrefix(MM_PREFIX))
                    .map(SpanRecord::name).toList();
            assertThat(violations).as("dispatch span 上的 multimodal 键（纯文本出站应无键）").isEmpty();
            assertThat(faq.requestBodies()).as("FAQ 桩已收到出站请求").isNotEmpty();
            assertThat(String.join("", faq.requestBodies()))
                    .as("FAQ 出站文本不含媒体 base64 载荷")
                    .doesNotContain(base64Of(image));
            return;
        }
        throw new AssertionError("重试 " + UPLOAD_ATTEMPTS + " 次后仍未到达 FAQ 工具调用；"
                + (lastFailure == null ? "" : lastFailure.getMessage()));
    }

    // ------------------------------------------------------------------
    // F007-05 纯文本请求全 trace 无键（主门禁）
    // ------------------------------------------------------------------
    @Test
    @Order(5)
    @Tag("story-feat-dfx-007-05")
    @Story("FEAT-DFX-007.F007-05: 纯文本请求全 trace 无任何 multimodal 键（无键不变式）")
    @DisplayName("F007-05 纯文本 trace 无 openjiuwen.multimodal.* 键")
    void f00705PlainTextTraceCarriesNoMultimodalKeys() throws Exception {
        String traceId = uploadAndAwait(List.of(), traceId("f7-05-"),
                trace -> trace.stream().anyMatch(s -> s.name().startsWith("llm")),
                "llm span");
        settle(EXPORT_SETTLE_MS);
        List<SpanRecord> trace = collector.spansOfTrace(traceId);
        List<String> violations = trace.stream()
                .filter(s -> s.hasAnyAttributeWithPrefix(MM_PREFIX))
                .map(s -> s.name() + ":" + s.attributes().keySet().stream()
                        .filter(k -> k.startsWith(MM_PREFIX)).toList())
                .toList();
        assertThat(violations).as("纯文本 trace 上出现的 multimodal 键").isEmpty();
        assertThat(trace.stream().anyMatch(s -> s.name().startsWith("llm")))
                .as("trace 含 llm span（导出平息后核验面完整）").isTrue();
        assertThat(trace.stream().anyMatch(s -> s.name().startsWith("chain")))
                .as("trace 含 chain span").isTrue();
    }

    // ------------------------------------------------------------------
    // F007-07 多文件入站：count 与 wire part 数一致（边界口径）
    // ------------------------------------------------------------------
    @Test
    @Order(7)
    @Tag("story-feat-dfx-007-07")
    @Story("FEAT-DFX-007.F007-07: 多文件入站仅首个文件进入 agent 流程，count 与实际 wire part 数一致")
    @DisplayName("F007-07 双文件上传 llm.* request.count=1（faq-poc 契约 §5.1 取首个文件）")
    void f00707DuplicateImagePartsCountedTwice() throws Exception {
        byte[] image = anomalySampleBytes("F00707");
        String traceId = uploadAndAwaitLlm(List.of(image, image), traceId("f7-07-"));
        List<SpanRecord> trace = collector.spansOfTrace(traceId);
        SpanRecord llm = trace.stream().filter(s -> s.name().startsWith("llm"))
                .filter(s -> Boolean.TRUE.equals(s.attr(REQUEST_HAS_MEDIA)))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "trace " + traceId + " 未找到携带 request.has_media=true 的 llm span："
                                + describe(trace)));
        long expectedBytes = base64Of(image).length() * 3L / 4L;
        assertThat(llm.attr(REQUEST_COUNT))
                .as("request.count（入站仅首个文件进入流程，wire 仅 1 个 media part）").isEqualTo(1L);
        assertThat(llm.attr(REQUEST_BYTES)).as("request.bytes（单份 data URL 估算）")
                .isEqualTo(expectedBytes);
    }

    // ------------------------------------------------------------------
    // 驱动与断言支撑
    // ------------------------------------------------------------------

    /** 上传（图文/纯文本）并等待 llm span（含 request.has_media=true）出现。 */
    private String uploadAndAwaitLlm(List<byte[]> images, String traceId) throws Exception {
        return uploadAndAwait(images, traceId,
                trace -> trace.stream().anyMatch(s -> s.name().startsWith("llm")
                        && Boolean.TRUE.equals(s.attr(REQUEST_HAS_MEDIA))),
                "携带 request.has_media=true 的 llm span");
    }

    /**
     * 上传并等待谓词满足（最多 UPLOAD_ATTEMPTS 次独立会话重试）；满足后静置
     * EXPORT_SETTLE_MS 等待导出平息（BatchSpanProcessor 默认 5s 周期）。
     *
     * <p>trace 归属发现：multipart 入口被 HttpRequestSpanFilter 显式跳过（不产生
     * http.request span、不解析 traceparent），span 落在服务端自行生成的 traceId 上——
     * 故按业务文本唯一锚点（工单编号，随 message 字段下发）在 chain agent.inputs /
     * llm gen_ai.prompt wire 上定位本次请求的 trace。</p>
     *
     * <p>重试语义：图文流程的判类由真实模型驱动，可能收敛为 unclear→ask_user
     * （INPUT_REQUIRED 终态，不发起 FAQ 调用）；以新会话重发提高到达目标链路的
     * 置信度，不改变断言口径。</p>
     */
    private String uploadAndAwait(List<byte[]> images, String traceId,
            Predicate<List<SpanRecord>> satisfied, String expectedSpan) throws Exception {
        AssertionError lastFailure = null;
        for (int attempt = 1; attempt <= UPLOAD_ATTEMPTS; attempt++) {
            String marker = traceId + "T" + attempt;
            upload(images, marker, traceId + "0" + attempt);
            long deadline = System.currentTimeMillis() + ATTEMPT_WAIT_MS;
            String resolvedTraceId = resolveTraceId(marker, traceId);
            List<SpanRecord> current = collector.spansOfTrace(resolvedTraceId);
            while (System.currentTimeMillis() < deadline && !satisfied.test(current)) {
                Thread.sleep(2000);
                resolvedTraceId = resolveTraceId(marker, resolvedTraceId);
                current = collector.spansOfTrace(resolvedTraceId);
            }
            if (satisfied.test(current)) {
                settle(EXPORT_SETTLE_MS);
                return resolvedTraceId;
            }
            lastFailure = new AssertionError("第 " + attempt + " 次上传（锚点 " + marker + "）未出现 "
                    + expectedSpan + "；trace " + resolvedTraceId + "：\n" + describe(current));
        }
        StringBuilder dump = new StringBuilder();
        dump.append("collector 总 span 数：").append(collector.spans().size()).append('\n');
        for (SpanRecord span : collector.spans()) {
            dump.append("  * trace=").append(span.traceIdHex())
                    .append(" name=").append(span.name()).append(" kind=").append(span.kind())
                    .append(" attrsKeys=").append(span.attributes().keySet()).append('\n');
            dump.append(valueDump(span, "gen_ai.prompt", 1200));
            dump.append(valueDump(span, "openjiuwen.agent.inputs", 1200));
            dump.append(valueDump(span, "gen_ai.completion", 600));
        }
        throw new AssertionError("重试 " + UPLOAD_ATTEMPTS + " 次后仍未出现 " + expectedSpan
                + "；\n" + lastFailure.getMessage() + "\n" + dump);
    }

    /** 按业务文本锚点（工单编号出现在 chain agent.inputs / llm gen_ai.prompt）定位 trace。 */
    private String resolveTraceId(String marker, String fallback) {
        for (SpanRecord span : collector.spans()) {
            Object inputs = span.attr("openjiuwen.agent.inputs");
            Object prompt = span.attr("gen_ai.prompt");
            if ((inputs != null && String.valueOf(inputs).contains(marker))
                    || (prompt != null && String.valueOf(prompt).contains(marker))) {
                return span.traceIdHex();
            }
        }
        return fallback;
    }

    private static void settle(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** multipart 上传到 custom-rest 入口，返回 conversationId（session.id 关联锚点）。 */
    private String upload(List<byte[]> images, String marker, String traceparentHex) throws Exception {
        String conversationId = "conv-" + UUID.randomUUID().toString().substring(0, 8);
        String boundary = "dfx007-" + UUID.randomUUID();
        String crlf = "\r\n";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(("--" + boundary + crlf
                + "Content-Disposition: form-data; name=\"message\"" + crlf + crlf
                + "手机银行转账时提示超出当日累计支付限额，错误码 E1203，该怎么处理？（工单编号 " + marker + "）" + crlf)
                .getBytes(StandardCharsets.UTF_8));
        int index = 0;
        for (byte[] image : images) {
            index++;
            out.write(("--" + boundary + crlf
                    + "Content-Disposition: form-data; name=\"screenshot\"; filename=\"error-page-"
                    + index + ".png\"" + crlf
                    + "Content-Type: image/png" + crlf + crlf)
                    .getBytes(StandardCharsets.UTF_8));
            out.write(image);
            out.write(crlf.getBytes(StandardCharsets.UTF_8));
        }
        out.write(("--" + boundary + "--" + crlf).getBytes(StandardCharsets.UTF_8));
        HttpRequest request = HttpRequest.newBuilder(URI.create(multipartUrl(conversationId)))
                .timeout(UPLOAD_TIMEOUT)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("traceparent", "00-" + traceparentHex + "-" + hex16() + "-01")
                .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("multipart 上传入口应接受请求（HTTP 200）").isEqualTo(200);
        return conversationId;
    }

    /** multipart 南向入口 URL（每请求独立 conversation，隔离上下文）。 */
    private String multipartUrl(String conversationId) {
        return client(SUT).getBaseUrl() + "/v1/projects/p-dfx007/conversations/" + conversationId;
    }

    /** traceId 固定前缀 + 随机 32hex（OTLP 解码后按 hex 收敛）。 */
    private static String traceId(String prefix) {
        return (prefix + UUID.randomUUID().toString().replace("-", "")).substring(0, 32);
    }

    private static String hex16() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    private static String base64Of(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static String firstNonBlank(String left, String right) {
        return left != null && !left.isBlank() ? left : right;
    }

    /** types 属性原文解析为元素列表（JSON 数组）。 */
    private static List<String> parseTypes(String typesJson) throws IOException {
        JsonNode array = JSON.readTree(typesJson);
        List<String> values = new ArrayList<>();
        array.forEach(node -> values.add(node.asText()));
        return values;
    }

    /** 关键属性值 dump（截断，含 image_url/base64 计数标记）。 */
    private static String valueDump(SpanRecord span, String key, int limit) {
        Object value = span.attr(key);
        if (value == null) {
            return "";
        }
        String text = String.valueOf(value);
        String marker = " imageUrl=" + text.contains("image_url")
                + " dataUrl=" + text.contains("data:image");
        String excerpt = text.length() <= limit ? text : text.substring(0, limit) + "...(len=" + text.length() + ")";
        return "    [" + span.name() + "] " + key + marker + " = " + excerpt + "\n";
    }

    private static String describe(List<SpanRecord> trace) {        StringBuilder sb = new StringBuilder();
        for (SpanRecord span : trace) {
            sb.append("  - ").append(span.name()).append(" kind=").append(span.kind())
                    .append(" attrs=").append(span.attributes().keySet()).append('\n');
        }
        return sb.isEmpty() ? "  （collector 未收到该 trace 的任何 span）" : sb.toString();
    }

    /** 异常页面样张（白底 + 唯一错误码 E1203，程序生成保证锚点真实）。 */
    private static byte[] anomalySampleBytes(String tag) throws IOException {
        java.awt.image.BufferedImage image = new java.awt.image.BufferedImage(
                480, 240, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = image.createGraphics();
        g.setColor(java.awt.Color.WHITE);
        g.fillRect(0, 0, 480, 240);
        g.setColor(new java.awt.Color(0xB4, 0x1B, 0x1B));
        g.setFont(new java.awt.Font("SansSerif", java.awt.Font.BOLD, 22));
        g.drawString("手机银行-转账页面异常", 24, 56);
        g.setColor(java.awt.Color.BLACK);
        g.setFont(new java.awt.Font("SansSerif", java.awt.Font.PLAIN, 18));
        g.drawString("错误码: E1203-" + tag, 24, 116);
        g.drawString("提示: 超出当日累计支付限额", 24, 156);
        g.dispose();
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "png", png);
        return png.toByteArray();
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * FEAT-128 专用 A2A 客户端：在 edpa2_session_persistence 的
 * {@link Edpa2AgentHttpClient}（不可改）之上补齐 Entry 场景所需能力：
 *
 * <ul>
 *   <li>MessageSendParams 级 {@code params.metadata} 注入（moa.intent_handoff 交接，
 *       trustedMetadata 放行 {@code moa.*} 键）</li>
 *   <li>TextPart 级 {@code metadata.toolCallId} 注入（交互答复定向，走
 *       runtime.remoteToolInputs 链路）</li>
 *   <li>任务终态 + 状态消息文本（statusUpdate.status.message）+ artifact 文本提取</li>
 * </ul>
 *
 * <p>传输层沿用既有范式：{@code POST /a2a/} + SSE + sendAsync/orTimeout 超时
 * （JDK 21 流式 body 需 future 取消才可靠），ConnectException 一次重试。</p>
 */
public final class Feat128A2aClient {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final String baseUrl;

    public Feat128A2aClient(String baseUrl) {
        this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl").endsWith("/")
                ? Objects.requireNonNull(baseUrl, "baseUrl").substring(0, baseUrl.length() - 1)
                : Objects.requireNonNull(baseUrl, "baseUrl");
    }

    /** 纯文本消息（同 contextId 复用即同会话）。 */
    public A2aResponse send(String prompt, String contextId, Duration timeout) throws Exception {
        return send(prompt, contextId, null, null, timeout);
    }

    /**
     * 全参消息。
     *
     * @param prompt        用户文本
     * @param contextId     会话；null=新会话
     * @param paramsMetadata MessageSendParams 级 metadata（如 moa.intent_handoff 交接对象）
     * @param partMetadata  TextPart 级 metadata（如 toolCallId 定向答复）
     * @param timeout       整体超时
     */
    public A2aResponse send(String prompt, String contextId, JsonNode paramsMetadata,
            Map<String, String> partMetadata, Duration timeout) throws Exception {
        Objects.requireNonNull(prompt, "prompt");
        Objects.requireNonNull(timeout, "timeout");
        String ctx = (contextId != null && !contextId.isBlank())
                ? contextId : "sit-" + UUID.randomUUID();
        String json = buildBody(prompt, ctx, paramsMetadata, partMetadata);
        try {
            HttpResponse<String> resp = post(json, timeout);
            return parse(resp, ctx);
        } catch (CompletionException e) {
            if (e.getCause() instanceof TimeoutException) {
                return new A2aResponse(0, ctx, null, "TIMEOUT", null, null, "");
            }
            if (e.getCause() instanceof ConnectException) {
                Thread.sleep(2000);
                try {
                    return parse(post(json, timeout), ctx);
                } catch (CompletionException retry) {
                    if (retry.getCause() instanceof TimeoutException) {
                        return new A2aResponse(0, ctx, null, "TIMEOUT", null, null, "");
                    }
                    throw retry;
                }
            }
            throw e;
        }
    }

    private HttpResponse<String> post(String json, Duration timeout) {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/a2a/"))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream, application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        return http.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .orTimeout(timeout.toSeconds(), TimeUnit.SECONDS)
                .join();
    }

    private String buildBody(String prompt, String ctx, JsonNode paramsMetadata,
            Map<String, String> partMetadata) throws Exception {
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("kind", "text");
        part.put("text", prompt);
        if (partMetadata != null && !partMetadata.isEmpty()) {
            part.put("metadata", new LinkedHashMap<>(partMetadata));
        }

        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "ROLE_USER");
        message.put("parts", List.of(part));
        message.put("contextId", ctx);
        message.put("messageId", "sit-msg-" + UUID.randomUUID());

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("message", message);
        if (paramsMetadata != null) {
            params.put("metadata", paramsMetadata);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("jsonrpc", "2.0");
        body.put("id", "sit-" + UUID.randomUUID());
        body.put("method", "SendStreamingMessage");
        body.put("params", params);
        return MAPPER.writeValueAsString(body);
    }

    private A2aResponse parse(HttpResponse<String> resp, String contextId) {
        String raw = resp.body();
        if (raw == null || raw.isBlank()) {
            return new A2aResponse(resp.statusCode(), contextId, null, null, null, null, "");
        }
        String taskState = null;
        String artifactText = null;
        String statusText = null;
        String taskId = null;
        String effectiveCtx = contextId;
        for (String line : raw.split("\n")) {
            String payload = line.strip();
            if (!payload.startsWith("data:")) {
                continue;
            }
            payload = payload.substring(5).strip();
            if (payload.isEmpty()) {
                continue;
            }
            JsonNode evt;
            try {
                evt = MAPPER.readTree(payload);
            } catch (Exception notJson) {
                continue;
            }
            JsonNode error = evt.path("error");
            if (!error.isMissingNode()) {
                taskState = "ERROR:" + error.path("code").asInt(-1);
                continue;
            }
            JsonNode result = evt.path("result");
            if (result.isMissingNode()) {
                continue;
            }
            JsonNode statusUpdate = result.path("statusUpdate");
            JsonNode stateNode = statusUpdate.path("status").path("state");
            if (!stateNode.isMissingNode() && !stateNode.asText("").isBlank()) {
                taskState = stateNode.asText();
            }
            JsonNode ctxNode = statusUpdate.path("contextId");
            if (!ctxNode.isMissingNode() && !ctxNode.asText("").isBlank()) {
                effectiveCtx = ctxNode.asText();
            }
            JsonNode artifactNode = result.path("artifactUpdate").path("artifact");
            if (!artifactNode.isMissingNode()) {
                JsonNode ctxInArtifact = result.path("artifactUpdate").path("contextId");
                if (!ctxInArtifact.isMissingNode() && !ctxInArtifact.asText("").isBlank()) {
                    effectiveCtx = ctxInArtifact.asText();
                }
                for (JsonNode p : artifactNode.path("parts")) {
                    String text = p.path("text").asText("");
                    if (!text.isBlank()) {
                        artifactText = text;
                        break;
                    }
                }
            }
            // 状态消息（中断问题 / 拒绝话术多落在 status.message.parts[].text）
            for (JsonNode p : statusUpdate.path("status").path("message").path("parts")) {
                String text = p.path("text").asText("");
                if (!text.isBlank()) {
                    statusText = text;
                }
            }
            // Task 直接形态（ingress 回执：result 即 Task——status.state/message.parts/artifacts）
            JsonNode directState = result.path("status").path("state");
            if (!directState.isMissingNode() && !directState.asText("").isBlank()) {
                taskState = directState.asText();
            }
            JsonNode directCtx = result.path("contextId");
            if (!directCtx.isMissingNode() && !directCtx.asText("").isBlank()) {
                effectiveCtx = directCtx.asText();
            }
            for (JsonNode artifact : result.path("artifacts")) {
                for (JsonNode p : artifact.path("parts")) {
                    String text = partText(p);
                    if (!text.isBlank()) {
                        artifactText = text;
                    }
                }
            }
            for (JsonNode p : result.path("status").path("message").path("parts")) {
                String text = partText(p);
                if (!text.isBlank()) {
                    statusText = text;
                }
            }
            // taskId（CancelTask 取流式任务 id）：包装形态 statusUpdate.taskId，直接形态 result.id
            for (JsonNode idNode : List.of(statusUpdate.path("taskId"), result.path("id"))) {
                if (!idNode.isMissingNode() && !idNode.asText("").isBlank()) {
                    taskId = idNode.asText();
                }
            }
        }
        return new A2aResponse(resp.statusCode(), effectiveCtx, taskId, taskState, artifactText,
                statusText, raw);
    }

    /** Part 文本：text 字段，缺失时取 data 序列化（DataPart，如 moa.control 回执 payload）。 */
    private static String partText(JsonNode part) {
        String text = part.path("text").asText("");
        if (!text.isBlank()) {
            return text;
        }
        JsonNode data = part.path("data");
        return data.isMissingNode() ? "" : data.toString();
    }

    /** SSE 聚合结果。 */
    public record A2aResponse(int statusCode, String contextId, String taskId, String finalTaskState,
            String artifactText, String statusText, String raw) {

        /** 全通道文本（断言话术时用，避免句式落点差异）。 */
        public String allText() {
            return (statusText() == null ? "" : statusText()) + "\n"
                    + (artifactText() == null ? "" : artifactText()) + "\n" + raw();
        }
    }

    /** 构造 params.metadata 级交接元数据（已按 moa.intent_handoff 键包装，可直接作 paramsMetadata）。 */
    public static ObjectNode handoff(String mode, String query, List<String> candidateIds) {
        return wrapHandoff(intentHandoff(mode, query, candidateIds));
    }

    /** 交接对象本体（用例需改字段时使用，发送前必须经 {@link #wrapHandoff} 包装）。 */
    public static ObjectNode intentHandoff(String mode, String query, List<String> candidateIds) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("mode", mode);
        node.put("query", query);
        node.put("targetIntent", "TARGET".equals(mode) && candidateIds.size() == 1
                ? candidateIds.get(0) : "");
        ArrayNode ids = node.putArray("candidateCapabilityIds");
        candidateIds.forEach(ids::add);
        node.putObject("serviceLeadOut");
        return node;
    }

    /** 把交接对象包进 params.metadata 的 moa.intent_handoff 键（IntentHandoff.METADATA_KEY）。 */
    public static ObjectNode wrapHandoff(ObjectNode handoff) {
        ObjectNode wrapped = MAPPER.createObjectNode();
        wrapped.set("moa.intent_handoff", handoff);
        return wrapped;
    }

    /** 构造超预算 serviceLeadOut 的交接元数据（S15c 交接准备出错，已包装）。 */
    public static ObjectNode handoffWithOversizedLeadOut(String mode, String query,
            List<String> candidateIds) {
        ObjectNode node = intentHandoff(mode, query, candidateIds);
        ObjectNode leadOut = node.putObject("serviceLeadOut");
        // 65_510：入口构造的投影预算（65536 字符）内通过，进入 save 阶段叠加 reply 字段后
        // 超出预算——精确触发 ServiceLeadOutRoutingContext.save 抛错（leadout_context_unavailable），
        // 而非入口校验拒绝（analysis_invalid_handoff）。
        leadOut.put("input", "x".repeat(65_510));
        return wrapHandoff(node);
    }
}

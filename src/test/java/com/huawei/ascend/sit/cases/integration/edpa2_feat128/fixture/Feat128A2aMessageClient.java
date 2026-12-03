/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.ascend.sit.cases.integration.edpa2_session_persistence.fixture.Edpa2AgentHttpClient;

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
 * FEAT-128 专用 A2A 发送客户端（Edpa2AgentHttpClient 的不可变兄弟，不改动既有 fixture）。
 *
 * <p>既有 {@code Edpa2AgentHttpClient} 仅支持纯文本 parts 的 SendStreamingMessage；
 * FEAT-128 路由入口分支场景需要框架支持的两种扩展载荷：</p>
 * <ul>
 *   <li>message 级 {@code metadata}（IntentHandoff 交接入口，"moa.intent_handoff" 键，
 *       S09c/S15 系列报文构造通道）；</li>
 *   <li>DataPart 控制消息（{@code {"moa.control":{"action":...}}}，S09d/S10b 暂停-中断
 *       先例，见 Edpa2PauseResumeTestBase）。</li>
 * </ul>
 *
 * <p>响应聚合沿用既有客户端的 A2aResponse 记录类型（最终任务态 + artifact 文本），
 * SSE 帧解析为独立最小实现：逐帧取 {@code result.status.state}，
 * text/event-stream 与 application/json 两种 Content-Type 兼容。</p>
 */
public final class Feat128A2aMessageClient {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final String baseUrl;

    public Feat128A2aMessageClient(String baseUrl) {
        this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl").endsWith("/")
                ? baseUrl.substring(0, baseUrl.length() - 1)
                : baseUrl;
    }

    /**
     * 发送带 message 级 metadata 的文本消息（IntentHandoff 交接构造通道）。
     *
     * @param text         用户可见文本（交接场景下必须与 handoff.query 全等）
     * @param contextId    会话 contextId
     * @param messageMetadata message 级 metadata（如 {"moa.intent_handoff": {...}}）；null 则退化为纯文本消息
     */
    public Edpa2AgentHttpClient.A2aResponse sendMessageWithMetadata(
            String text, String contextId, Map<String, Object> messageMetadata, Duration timeout)
            throws Exception {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "ROLE_USER");
        message.put("parts", List.of(Map.of("kind", "text", "text", text)));
        message.put("contextId", contextId);
        message.put("messageId", "sit-msg-" + UUID.randomUUID());
        if (messageMetadata != null && !messageMetadata.isEmpty()) {
            message.put("metadata", messageMetadata);
        }
        return post(message, timeout);
    }

    /**
     * 发送 DataPart 控制消息（{"moa.control":{"action":action}}，无文本 parts；
     * 暂停/恢复/停止先例见 Edpa2PauseResumeTestBase）。
     */
    public Edpa2AgentHttpClient.A2aResponse sendControl(String action, String contextId,
            Duration timeout) throws Exception {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "ROLE_USER");
        message.put("parts", List.of(Map.of(
                "kind", "data",
                "data", Map.of("moa.control", Map.of("action", action)))));
        message.put("contextId", contextId);
        message.put("messageId", "sit-msg-" + UUID.randomUUID());
        return post(message, timeout);
    }

    private Edpa2AgentHttpClient.A2aResponse post(Map<String, Object> message, Duration timeout)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("jsonrpc", "2.0");
        body.put("id", "sit-" + UUID.randomUUID());
        body.put("method", "SendStreamingMessage");
        body.put("params", Map.of("message", message));

        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/a2a/"))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream, application/json")
                .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)))
                .build();
        try {
            HttpResponse<String> resp = http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                    .orTimeout(timeout.toSeconds(), TimeUnit.SECONDS)
                    .join();
            return parse(resp);
        } catch (CompletionException e) {
            if (e.getCause() instanceof TimeoutException) {
                return new Edpa2AgentHttpClient.A2aResponse(0, ctx(message), "TIMEOUT", null, null, "");
            }
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw e;
        }
    }

    private static String ctx(Map<String, Object> message) {
        Object ctx = message.get("contextId");
        return ctx == null ? "" : ctx.toString();
    }

    private Edpa2AgentHttpClient.A2aResponse parse(HttpResponse<String> resp) throws Exception {
        String ctx = extractContext(resp.body());
        String contentType = resp.headers().firstValue("Content-Type").orElse("");
        String lastState = null;
        String artifactText = null;
        String errorJson = null;
        if (contentType.contains("text/event-stream")) {
            for (String frame : resp.body().split("\\n\\n")) {
                for (String line : frame.split("\\n")) {
                    if (!line.startsWith("data:")) {
                        continue;
                    }
                    String payload = line.substring("data:".length()).trim();
                    JsonNode node = MAPPER.readTree(payload);
                    lastState = firstNonBlank(lastState,
                            node.path("result").path("status").path("state").asText(null));
                    String text = node.path("result").path("artifacts").path(0)
                            .path("parts").path(0).path("text").asText(null);
                    if (text != null && !text.isBlank()) {
                        artifactText = text;
                    }
                    if (!node.path("error").isMissingNode() && !node.path("error").isNull()) {
                        errorJson = node.path("error").toString();
                    }
                }
            }
        } else {
            JsonNode node = MAPPER.readTree(resp.body());
            lastState = node.path("result").path("status").path("state").asText(null);
            artifactText = node.path("result").path("artifacts").path(0)
                    .path("parts").path(0).path("text").asText(null);
            if (!node.path("error").isMissingNode() && !node.path("error").isNull()) {
                errorJson = node.path("error").toString();
            }
        }
        if (lastState == null) {
            lastState = resp.statusCode() == 200 ? "UNKNOWN" : "HTTP_" + resp.statusCode();
        }
        return new Edpa2AgentHttpClient.A2aResponse(resp.statusCode(), ctx, lastState,
                artifactText, errorJson, resp.body());
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        return b == null || b.isBlank() ? null : b;
    }

    private static String extractContext(String rawBody) {
        try {
            JsonNode node = MAPPER.readTree(rawBody);
            // SSE：任一帧的 result.contextId；JSON：result.contextId
            if (node.isObject()) {
                return node.path("result").path("contextId").asText("");
            }
            for (String line : rawBody.split("\\n")) {
                if (line.startsWith("data:")) {
                    JsonNode frame = MAPPER.readTree(line.substring("data:".length()).trim());
                    String ctx = frame.path("result").path("contextId").asText("");
                    if (!ctx.isBlank()) {
                        return ctx;
                    }
                }
            }
        } catch (Exception ignored) {
            // contextId 提取失败不阻断断言
        }
        return "";
    }
}

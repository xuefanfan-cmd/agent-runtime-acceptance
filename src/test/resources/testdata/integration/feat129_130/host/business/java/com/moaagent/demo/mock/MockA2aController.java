/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.demo.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.jsonrpc.common.wrappers.GetTaskResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendStreamingMessageResponse;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.AgentProvider;
import org.a2aproject.sdk.spec.AgentSkill;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * SDK A2A transport; mutable task state belongs only to MockTaskService.
 *
 * @since 2026-01-01
 */
@RestController
@Profile("mock")
@RequestMapping("/a2a/mock")
public class MockA2aController {
    private final ObjectMapper mapper = new ObjectMapper();

    private final MockTaskService tasks;

    MockA2aController(MockTaskService tasks) {
        this.tasks = tasks;
    }

    @GetMapping("/health")
    Map<String, Object> health() {
        return Map.of("business", tasks.businessName(), "ready", true, "state", "in-memory");
    }

    @GetMapping("/.well-known/agent-card.json")
    ResponseEntity<String> card() {
        String publicUrl = ServletUriComponentsBuilder.fromCurrentContextPath().path("/a2a/mock").toUriString();
        boolean resource = "RESOURCE".equals(tasks.businessName());
        AgentCard card = AgentCard.builder().name(resource ? "mock-resource" : "mock-tourism")
                        .description(resource ? "合成资源业务 A2A 服务" : "虚构旅游业务 A2A 服务").version("1.0")
                        .provider(new AgentProvider("moa-agent-demo", ""))
                        .capabilities(new AgentCapabilities(true, false, false, List.of()))
                        .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of(
                                        AgentSkill.builder().id(resource ? "resource" : "tourism")
                                                .name(resource ? "演示资源服务" : "演示旅游服务").description(resource
                                                                ? "容量、预留、资源目录和只读平台积分" : "虚构景点、行程和酒店")
                                                .tags(List.of("demo")).build())).securitySchemes(Map.of())
                        .securityRequirements(List.of()).supportedInterfaces(
                                List.of(new AgentInterface("JSONRPC", publicUrl, null, "1.0"))).url(publicUrl)
                        .preferredTransport("JSONRPC").additionalInterfaces(List.of()).build();
        return jsonResponse(json(card));
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> rpc(@RequestBody String rawRequest) {
        JsonNode request;
        try {
            request = mapper.readTree(rawRequest);
        } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
            return jsonResponse(error(mapper.nullNode(), -32700, "Invalid JSON"));
        }
        JsonNode rpcId = request == null ? mapper.nullNode() : request.path("id");
        boolean validJsonRpc = request != null && request.isObject() && "2.0".equals(request.path("jsonrpc").asText())
                        && request.path("method").isTextual();
        boolean validId = rpcId.isTextual() || rpcId.isNumber() || rpcId.isNull();
        if (!validJsonRpc || !validId) {
            return jsonResponse(error(mapper.nullNode(), -32600, "Expected a JSON-RPC 2.0 request with id"));
        }
        String method = request.path("method").asText();
        if ("GetTask".equals(method)) {
            try {
                String taskId = MockTaskService.requiredText(request.path("params"), "id");
                return jsonResponse(json(new GetTaskResponse(id(rpcId).orElse(null), tasks.get(taskId))));
            } catch (MockTaskService.MissingTaskException exception) {
                return jsonResponse(error(rpcId, -32001, exception.getMessage()));
            } catch (IllegalArgumentException exception) {
                return jsonResponse(error(rpcId, -32602, exception.getMessage()));
            }
        }
        if (!"SendStreamingMessage".equals(method)) {
            return jsonResponse(error(rpcId, -32601, "Method not supported"));
        }
        SseEmitter emitter = new SseEmitter(30_000L);
        try {
            execute(emitter, rpcId, request.path("params").path("message"), request.path("params").path("metadata"));
        } catch (MockTaskService.MissingTaskException exception) {
            send(emitter, error(rpcId, -32001, exception.getMessage()));
        } catch (IllegalArgumentException | com.fasterxml.jackson.core.JsonProcessingException exception) {
            send(emitter, error(rpcId, -32602, exception.getMessage()));
        } finally {
            emitter.complete();
        }
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).body(emitter);
    }

    private void execute(SseEmitter emitter, JsonNode rpcId, JsonNode message, JsonNode metadata)
            throws com.fasterxml.jackson.core.JsonProcessingException {
        if (!message.isObject() || !List.of("ROLE_USER", "user").contains(message.path("role").asText())) {
            throw new IllegalArgumentException("Expected a user message");
        }
        MockTaskService.requiredText(message, "messageId");
        String context = message.path("contextId").asText();
        if (message.has("contextId") && !message.path("contextId").isNull() && !message.path("contextId").isTextual()) {
            throw new IllegalArgumentException("Invalid contextId");
        }
        if (message.has("taskId") && !message.path("taskId").isNull() && !message.path("taskId").isTextual()) {
            throw new IllegalArgumentException("Invalid taskId");
        }
        StringBuilder text = new StringBuilder();
        if (!message.path("parts").isArray() || message.path("parts").isEmpty()) {
            throw new IllegalArgumentException("Message parts are required");
        }
        for (JsonNode part : message.path("parts")) {
            if (!part.path("text").isTextual() || (part.has("kind") && !"text".equals(part.path("kind").asText()))
                    || part.has("data") || part.has("raw") || part.has("url")) {
                throw new IllegalArgumentException("Mock input requires TextPart");
            }
            text.append(part.path("text").asText());
        }
        JsonNode envelope = mapper.readTree(text.toString());
        if (!message.path("taskId").asText().isBlank()) {
            Task task = tasks.resume(MockTaskService.requiredText(message, "taskId"), context, envelope);
            publish(emitter, rpcId, task, false);
            return;
        }
        if (envelope == null || !envelope.isObject() || envelope.has("type")) {
            throw new IllegalArgumentException("Expected a business envelope, not an interaction reply");
        }
        String intent = MockTaskService.requiredText(envelope, "intent");
        String input = MockTaskService.requiredText(envelope, "query");
        Task task = tasks.execute(context.isBlank() ? UUID.randomUUID().toString() : context, intent, input,
                        envelope.path("idempotencyKey").asText(""));
        publish(emitter, rpcId, task, true);
    }

    private void publish(SseEmitter emitter, JsonNode rpcId, Task task, boolean first) {
        for (TaskState state : first ? List.of(TaskState.TASK_STATE_SUBMITTED, TaskState.TASK_STATE_WORKING)
                        : List.of(TaskState.TASK_STATE_WORKING)) {
            stream(emitter, rpcId, new TaskStatusUpdateEvent(
                            task.id(), new TaskStatus(state), task.contextId(), Map.of()));
        }
        for (var artifact : task.artifacts()) {
            stream(emitter, rpcId, new TaskArtifactUpdateEvent(
                            task.id(), artifact, task.contextId(), false, true, Map.of()));
        }
        stream(emitter, rpcId, new TaskStatusUpdateEvent(task.id(), task.status(), task.contextId(), Map.of()));
    }

    private void stream(SseEmitter emitter, JsonNode rpcId, StreamingEventKind event) {
        send(emitter, json(new SendStreamingMessageResponse(id(rpcId).orElse(null), event)));
    }

    private static java.util.Optional<Object> id(JsonNode rpcId) {
        if (rpcId.isNull()) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(rpcId.isNumber() ? rpcId.numberValue() : rpcId.asText());
    }

    private static String json(Object value) {
        try {
            return JsonUtil.toJson(value);
        } catch (org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException exception) {
            throw new IllegalStateException("Cannot serialize mock A2A response", exception);
        }
    }

    private String error(JsonNode rpcId, int code, String message) {
        var response = mapper.createObjectNode();
        response.put("jsonrpc", "2.0").set("id", rpcId);
        response.putObject("error").put("code", code).put("message", message == null ? "Invalid request" : message);
        return response.toString();
    }

    private static ResponseEntity<String> jsonResponse(String body) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
    }

    private static void send(SseEmitter emitter, String body) {
        try {
            emitter.send(SseEmitter.event().name("jsonrpc").data(body));
        } catch (IOException exception) {
            throw new IllegalStateException("Mock SSE disconnected", exception);
        }
    }
}

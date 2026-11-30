/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.demo.mock;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory task lifecycle shared by mock operations. Tourism remains immediate; resource scenarios
 * retain their finite steps across SDK task replies.
 *
 * @since 2026-01-01
 */
@Service
@Profile("mock")
public class MockTaskService {
    private final ObjectMapper mapper = new ObjectMapper();

    private final Map<String, MockTaskRecord> tasks = new ConcurrentHashMap<>();

    private final MockBusinessService business;

    private final String businessName;

    MockTaskService(MockBusinessService business,
            @Value("${moa.demo.mock.business:TOURISM}") String businessName) {
        require(List.of("TOURISM", "RESOURCE").contains(businessName), "Unsupported Mock business");
        this.business = business;
        this.businessName = businessName;
    }

    String businessName() {
        return businessName;
    }

    Task execute(String contextId, String intent, String query) {
        return execute(contextId, intent, query, "");
    }

    Task execute(String contextId, String intent, String query, String idempotencyKey) {
        if ("RESOURCE".equals(businessName)) {
            require(ResourceJourneyService.supports(intent), "Unsupported resource intent: " + intent);
            Task created = create(contextId, intent, query);
            MockTaskRecord record = record(created.id());
            synchronized (record) {
                try {
                    record.flow = business.startResource(contextId, intent, query, idempotencyKey);
                    return project(record);
                } catch (IllegalArgumentException | IllegalStateException | ArithmeticException exception) {
                    return fail(record.id, exception.getMessage());
                }
            }
        }
        require(List.of("attractions.search", "trip.plan", "hotel.search", "hotel.quote", "hotel.book")
                        .contains(intent), "Unsupported tourism intent: " + intent);
        Task created = create(contextId, intent, query);
        try {
            Map<String, Object> result = "attractions.search".equals(intent) && !query.startsWith("city=")
                            ? business.attractionsQuery(query) : business.execute(intent, query);
            return complete(created.id(), result);
        } catch (IllegalArgumentException | IllegalStateException | DateTimeException exception) {
            return fail(created.id(), exception.getMessage());
        }
    }

    Task resume(String taskId, String contextId, JsonNode response) {
        MockTaskRecord record = record(taskId);
        synchronized (record) {
            require(record.flow != null, "no pending interaction to resume");
            // Validate the protocol and duplicate identity before executing any business
            // transition.
            validateReply(record, contextId, response);
            if (response.path("submissionId").asText().equals(record.lastSubmissionId)) {
                return record.snapshot();
            }
            // Advance a copy first: invalid user data leaves the current waiting state intact.
            MockBusinessService.ResourceFlow next = business.advanceResource(record.flow, response.path("payload"));
            acceptReply(taskId, contextId, response);
            record.flow = next;
            return project(record);
        }
    }

    private Task project(MockTaskRecord record) {
        if (record.flow.result != null) {
            return complete(record.id, record.flow.result);
        }
        return requireInput(record.id, record.flow.step, record.flow.command, record.flow.uiHint, record.flow.payload);
    }

    Task create(String contextId, String intent, String query) {
        require(contextId != null && !contextId.isBlank(), "contextId is required");
        require(intent != null && !intent.isBlank() && query != null, "Business input is required");
        MockTaskRecord record = new MockTaskRecord(UUID.randomUUID().toString(), contextId);
        tasks.put(record.id, record);
        return record.snapshot();
    }

    Task get(String taskId) {
        MockTaskRecord record = record(taskId);
        synchronized (record) {
            return record.snapshot();
        }
    }

    Task requireInput(String taskId, String step, String command, Map<String, Object> payload) {
        return requireInput(taskId, step, command, "result-form", payload);
    }

    private Task requireInput(String taskId, String step, String command, String uiHint, Map<String, Object> payload) {
        MockTaskRecord record = record(taskId);
        synchronized (record) {
            require(record.status.state() == TaskState.TASK_STATE_WORKING, "Task is not working");
            require(step != null && !step.isBlank() && command != null && !command.isBlank(),
                    "Interaction step and command are required");
            record.interactionId = UUID.randomUUID().toString();
            var data = Map.of("schemaVersion", "1.0", "interactionId", record.interactionId, "stepId", step, "mode",
                            "MANUAL", "command", command, "uiHint", uiHint, "payload", payload);
            var interaction = Map.of("type", "custom", "payload", Map.of("event", "demo.interaction.request",
                                    "moa.semanticType", "demo.interaction.request", "data", data));
            // Store a defensive copy; callers must not mutate a pending task through their input
            // Map.
            Object detached = mapper.convertValue(mapper.valueToTree(interaction), Object.class);
            // Runtime forwards status prompt text through nested delegation. Keep a single
            // structured source, mirrored as JSON text for that existing SDK projection.
            try {
                record.status = new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED, Message.builder()
                                        .role(Message.Role.ROLE_AGENT).messageId(UUID.randomUUID().toString())
                                        .taskId(record.id).contextId(record.contextId).parts(List.of(
                                                        new DataPart(detached), new TextPart(mapper.writeValueAsString(
                                                                        detached)))).build(), OffsetDateTime.now());
            } catch (JsonProcessingException exception) {
                throw new IllegalStateException("Cannot encode interaction", exception);
            }
            return record.snapshot();
        }
    }

    Submission acceptReply(String taskId, String contextId, JsonNode response) {
        MockTaskRecord record = record(taskId);
        synchronized (record) {
            validateReply(record, contextId, response);
            if (response.path("submissionId").asText().equals(record.lastSubmissionId)) {
                return new Submission(false, response.path("payload").deepCopy());
            }
            record.lastSubmissionId = requiredText(response, "submissionId");
            record.lastResponse = response.deepCopy();
            record.interactionId = null;
            record.status = new TaskStatus(TaskState.TASK_STATE_WORKING);
            return new Submission(true, response.path("payload").deepCopy());
        }
    }

    private void validateReply(MockTaskRecord record, String contextId, JsonNode response) {
        require(record.contextId.equals(contextId), "Reply context does not match task");
        require(response != null && response.isObject()
                        && "demo.interaction.response".equals(response.path("type").asText())
                        && "1.0".equals(response.path("schemaVersion").asText()), "Unsupported interaction response");
        String interaction = requiredText(response, "interactionId");
        String submission = requiredText(response, "submissionId");
        require(response.path("payload").isObject() && !response.path("payload").isEmpty(),
                "Business payload is required");
        if (submission.equals(record.lastSubmissionId)) {
            require(response.equals(record.lastResponse), "submissionId conflicts with previous content");
            return;
        }
        require(record.status.state() == TaskState.TASK_STATE_INPUT_REQUIRED
                        && interaction.equals(record.interactionId), "No matching pending interaction");
    }

    Task complete(String taskId, Map<String, Object> result) {
        MockTaskRecord record = record(taskId);
        synchronized (record) {
            require(record.status.state() == TaskState.TASK_STATE_WORKING, "Task is not working");
            try {
                record.artifacts = List.of(Artifact.builder().artifactId(UUID.randomUUID().toString()).parts(
                                                List.of(new TextPart(mapper.writeValueAsString(result)))).build());
            } catch (JsonProcessingException exception) {
                throw new IllegalStateException("Cannot serialize business result", exception);
            }
            record.status = new TaskStatus(TaskState.TASK_STATE_COMPLETED);
            return record.snapshot();
        }
    }

    Task fail(String taskId, String reason) {
        MockTaskRecord record = record(taskId);
        synchronized (record) {
            require(!record.status.state().isFinal(), "Task is already final");
            record.interactionId = null;
            record.status = new TaskStatus(TaskState.TASK_STATE_FAILED, agentMessage(record, new TextPart(
                                            reason == null ? "Business operation failed" : reason)),
                            OffsetDateTime.now());
            return record.snapshot();
        }
    }

    private static Message agentMessage(MockTaskRecord record, Part<?> part) {
        return Message.builder().role(Message.Role.ROLE_AGENT).messageId(UUID.randomUUID().toString())
                .taskId(record.id).contextId(record.contextId).parts(List.of(part)).build();
    }

    private MockTaskRecord record(String taskId) {
        MockTaskRecord record = taskId == null ? null : tasks.get(taskId);
        if (record == null) {
            throw new MissingTaskException();
        }
        return record;
    }

    static String requiredText(JsonNode value, String key) {
        require(value.path(key).isTextual() && !value.path(key).asText().isBlank(), key + " is required");
        return value.path(key).asText();
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }

    record Submission(boolean accepted, JsonNode payload) {}

    /**
     * Resource demo MissingTaskException.
     *
     * @since 2026-11-09
     */
    static class MissingTaskException extends IllegalArgumentException {
        MissingTaskException() {
            super("Task not found");
        }
    }

    /**
     * Resource demo MockTaskRecord.
     *
     * @since 2026-11-09
     */
    private static class MockTaskRecord {
        private final String id;

        private final String contextId;

        private TaskStatus status = new TaskStatus(TaskState.TASK_STATE_WORKING);

        private List<Artifact> artifacts = List.of();

        private String interactionId;

        private String lastSubmissionId;

        private JsonNode lastResponse;

        private MockBusinessService.ResourceFlow flow;

        MockTaskRecord(String id, String contextId) {
            this.id = id;
            this.contextId = contextId;
        }

        Task snapshot() {
            return Task.builder().id(id).contextId(contextId).status(status).artifacts(artifacts)
                    .history(List.of()).metadata(Map.of()).build();
        }
    }
}

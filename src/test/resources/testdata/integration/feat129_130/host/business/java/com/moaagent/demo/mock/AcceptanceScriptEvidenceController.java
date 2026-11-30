/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.moaagent.demo.mock;

import com.moaagent.agent.support.Json;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Script-entry evidence is independent of MOA's success/failure judgment. */
@RestController
@ConditionalOnProperty(name = "moa.acceptance.tools.enabled", havingValue = "true")
public class AcceptanceScriptEvidenceController {
    private final Map<String, List<Map<String, Object>>> records = new LinkedHashMap<>();
    private final String token;

    AcceptanceScriptEvidenceController(@Value("${RESOURCE_INTENT_TOKEN}") String token) {
        if (token.isBlank()) {
            throw new IllegalArgumentException("Test control token required");
        }
        this.token = token;
    }

    private void authorize(String supplied) {
        if (!token.equals(supplied)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }

    @PostMapping("/acceptance/scripts/events")
    public synchronized Map<String, Object> event(@RequestHeader("token") String supplied, @RequestBody String raw) {
        authorize(supplied);
        Map<String, Object> event;
        try {
            event = Json.object(Json.MAPPER.readValue(raw, Object.class));
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        String run = String.valueOf(event.getOrDefault("run_id", ""));
        if (!run.matches("[A-Za-z0-9_-]{1,128}")
                || !Set.of("before_script", "result_script").contains(event.getOrDefault("phase", ""))
                || !Set.of("entered", "delay_completed").contains(event.getOrDefault("event", "")) || raw.length() > 4096) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        if (!records.containsKey(run) && records.size() >= 1000) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        }
        List<Map<String, Object>> calls = records.computeIfAbsent(run, key -> new ArrayList<>());
        if (calls.size() >= 1000) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        }
        calls.add(new LinkedHashMap<>(event));
        return Map.of("accepted", true, "sequence", calls.size());
    }

    @GetMapping("/acceptance/scripts/events/{runId}")
    public synchronized Map<String, Object> snapshot(@RequestHeader("token") String supplied,
            @PathVariable String runId) {
        authorize(supplied);
        return Map.of("run_id", runId, "events", List.copyOf(records.getOrDefault(runId, List.of())));
    }

    @DeleteMapping("/acceptance/scripts/events/{runId}")
    public synchronized Map<String, Object> reset(@RequestHeader("token") String supplied,
            @PathVariable String runId) {
        authorize(supplied);
        records.remove(runId);
        return Map.of("run_id", runId, "events", List.of());
    }
}

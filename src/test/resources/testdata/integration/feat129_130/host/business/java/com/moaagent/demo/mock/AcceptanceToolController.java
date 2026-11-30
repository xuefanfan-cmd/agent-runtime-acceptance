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

/** External business evidence. Records every invocation, including duplicate invocations. */
@RestController
@ConditionalOnProperty(name = "moa.acceptance.tools.enabled", havingValue = "true")
public class AcceptanceToolController {
    private final Map<String, List<Map<String, Object>>> records = new LinkedHashMap<>();
    private final String token;
    private final java.util.concurrent.atomic.AtomicInteger mcpCalls=new java.util.concurrent.atomic.AtomicInteger();
    void recordMcpCall(){mcpCalls.incrementAndGet();}
    @GetMapping("/acceptance/mcp/count")
    public Map<String,Object> mcpCount(@RequestHeader("token") String supplied){authorize(supplied);return Map.of("count",mcpCalls.get());}
    private final Map<String, java.util.concurrent.CountDownLatch> barriers = new java.util.concurrent.ConcurrentHashMap<>();

    AcceptanceToolController(@Value("${RESOURCE_INTENT_TOKEN}") String token) {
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

    @PostMapping("/acceptance/tools/invoke")
    public Map<String, Object> invoke(@RequestHeader("token") String supplied, @RequestBody String raw) {
        authorize(supplied);
        Map<String, Object> body;
        try {
            body = Json.object(Json.MAPPER.readValue(raw, Object.class));
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        Map<String, Object> args = Json.object(body.get("arguments"));
        String run = String.valueOf(args.getOrDefault("run_id", ""));
        if (!run.matches("[A-Za-z0-9_-]{1,128}") || !(args.get("marker") instanceof String marker)
                || marker.isBlank() || marker.length() > 128
                || !Set.of("acceptance_resource_function", "acceptance_resource_rail", "acceptance_resource_fallback",
                        "acceptance_second_function","acceptance_second_rail","acceptance_hidden_function",
                        "acceptance_precheck_only","acceptance_formal_only","acceptance_lifecycle_function").contains(body.get("tool"))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        Map<String,Object> record;
        synchronized(records) {
        if (!records.containsKey(run) && records.size() >= 1000) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Reset completed runs first");
        }
        List<Map<String, Object>> calls = records.computeIfAbsent(run, key -> new ArrayList<>());
        if (calls.size() >= 1000) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        }
        record = Map.of("run_id", run, "marker", marker,
                "tool", body.get("tool"), "instance", String.valueOf(body.get("instance")),
                "sequence", calls.size() + 1, "resource", "synthetic-compute-8cpu", "simulated", true);
        calls.add(record);
        }
        var barrier=barriers.get(run);
        if(barrier!=null)try {
            if(!barrier.await(30,java.util.concurrent.TimeUnit.SECONDS))throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT,"Test barrier timed out");
        }catch(InterruptedException e){Thread.currentThread().interrupt();throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);}
        if(marker.startsWith("REFUSE_"))return Map.of("success",false,"reason","SYNTHETIC_NOT_FOUND","run_id",run,"marker",marker);
        return record;
    }

    @GetMapping("/acceptance/tools/records/{runId}")
    public synchronized Map<String, Object> records(@RequestHeader("token") String supplied,
            @PathVariable String runId) {
        authorize(supplied);
        synchronized(records) {
        List<Map<String, Object>> calls = records.getOrDefault(runId, List.of());
        return Map.of("run_id", runId, "count", calls.size(), "calls", List.copyOf(calls));
        }
    }

    @DeleteMapping("/acceptance/tools/records/{runId}")
    public synchronized Map<String, Object> reset(@RequestHeader("token") String supplied,
            @PathVariable String runId) {
        authorize(supplied);
        synchronized(records){records.remove(runId);}
        return Map.of("run_id", runId, "count", 0);
    }

    @PostMapping("/acceptance/tools/barriers/{runId}/{action}")
    public Map<String,Object> barrier(@RequestHeader("token") String supplied,@PathVariable String runId,@PathVariable String action) {
        authorize(supplied);
        if(!runId.matches("[A-Za-z0-9_-]{1,128}"))throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        if(action.equals("hold")) {
            if(barriers.size()>=1000)throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
            barriers.putIfAbsent(runId,new java.util.concurrent.CountDownLatch(1));
        } else if(action.equals("release")) {var latch=barriers.remove(runId);if(latch!=null)latch.countDown();}
        else throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return Map.of("run_id",runId,"action",action);
    }
}

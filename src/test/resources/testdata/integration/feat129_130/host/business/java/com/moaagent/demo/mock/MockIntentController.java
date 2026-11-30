/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.demo.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Request-scoped HTTP fixtures; no workflow protocol, conversation state or offer ledger.
 *
 * @since 2026-11-09
 */
@RestController
@Profile("mock")
@ConditionalOnProperty(name = "moa.demo.mock.intent.enabled", havingValue = "true")
public class MockIntentController {
    private final ObjectMapper json = new ObjectMapper();

    private final String token;

    private final String fault;

    private final boolean diagnostics;

    private final ResourceJourneyService resource;

    MockIntentController(
            @Value("${moa.demo.mock.business:TOURISM}") String business,
            @Value("${moa.demo.mock.intent.token:demo-intent-token}") String token,
            @Value("${moa.demo.mock.intent.fault:NONE}") String fault,
            @Value("${moa.demo.mock.resource.diagnostics:false}") boolean diagnostics,
            ResourceJourneyService resource) {
        if (!"RESOURCE".equals(business) || token.isBlank()
                || !Set.of("NONE", "HTTP503", "BAD_JSON", "BAD_ENUM").contains(fault)) {
            throw new IllegalArgumentException("Invalid synthetic intent configuration");
        }
        this.token = token;
        this.fault = fault;
        this.diagnostics = diagnostics;
        this.resource = resource;
    }

    @PostMapping(value = "/intent", consumes = "application/json")
    ResponseEntity<?> intent(
            @RequestHeader(value = "token", defaultValue = "") String supplied,
            @RequestBody String raw) {
        JsonNode body = decode(supplied, raw);
        ResponseEntity<?> failure = failure();
        if (failure != null) {
            return failure;
        }
        return ResponseEntity.ok(Map.of("intents", recognize(body.path("query").asText(),
                                body.path("serviceLeadOut").path("offers"))));
    }

    @PostMapping(value = "/cardinality", consumes = "application/json")
    ResponseEntity<?> cardinality(
            @RequestHeader(value = "token", defaultValue = "") String supplied,
            @RequestBody String raw) {
        JsonNode body = decode(supplied, raw);
        ResponseEntity<?> failure = failure();
        if (failure != null) {
            return failure;
        }
        String q = body.path("query").asText();
        String count = q.matches("(?s).*(再|然后|同时|并且|接着|随后).*") ? "MULTIPLE" : "SINGLE";
        return ResponseEntity.ok(Map.of("cardinality", "BAD_ENUM".equals(fault) ? "INVALID" : count));
    }

    static List<String> recognize(String query, JsonNode offers) {
        String q = query.trim();
        if (q.toUpperCase(java.util.Locale.ROOT).contains("FEAT129")) {
            return List.of("acceptance.tools");
        }
        if (q.toUpperCase(java.util.Locale.ROOT).contains("FEAT130")) {
            return List.of("acceptance.scripts");
        }
        if (q.matches("(?:暂时|先)?(?:不需要|不用了?|不要了?|算了)[。！!\\s]*")) {
            return List.of();
        }
        if (offers.isArray() && offers.size() == 1 && (q.matches("(?:好的?|可以|继续|需要|是的|接受|1)[。！!\\s]*")
                        || q.equals(offers.get(0).path("title").asText()) || "查看积分明细".equals(q))) {
            String id = offers.get(0).path("capabilityId").asText();
            if ("cap.resource.points.details".equals(id)) {
                return List.of("resource.points.details");
            }
        }
        // Unsupported points writes must not silently become a read query.
        if (q.contains("积分") && q.matches("(?s).*(使用|消耗|兑换|赚取|获取|发放|活动|组合).*")) {
            return List.of();
        }
        if (q.contains("积分")) {
            return List.of(q.contains("明细") ? "resource.points.details" : "resource.points.query");
        }
        Set<String> found = new LinkedHashSet<>();
        if (q.contains("套餐")) {
            return List.of("resource.package");
        }
        if (q.contains("容量") && (q.contains("查") || q.contains("可用"))) {
            found.add("resource.capacity.query");
        }
        if (q.contains("预留")) {
            found.add("resource.reservation");
        }
        if (q.contains("目录") || q.contains("compute") || q.contains("storage")) {
            found.add("resource.catalog");
        }
        return List.copyOf(found);
    }

    @GetMapping("/diagnostics/resource")
    Map<String, Object> snapshot(
            @RequestHeader(value = "token", defaultValue = "") String supplied) {
        diagnosticAccess(supplied);
        return resource.snapshot();
    }

    @PostMapping("/diagnostics/resource/reset")
    Map<String, Object> reset(
            @RequestHeader(value = "token", defaultValue = "") String supplied,
            @RequestBody String raw) {
        diagnosticAccess(supplied);
        JsonNode body;
        try {
            body = json.readTree(raw);
        } catch (java.io.IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        if (body == null || !body.isObject()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        boolean validValues = body.path("points").isInt() && body.path("pointsFailure").isBoolean();
        boolean knownFixture = body.path("packageFixture").isTextual()
                        && Set.of("NORMAL", "SUFFICIENT", "ALLOCATION_FAIL", "SHORT_DELIVERY")
                                .contains(body.path("packageFixture").asText());
        boolean validShape = body.size() == 2 || body.size() == 3 && knownFixture;
        if (!validValues || !validShape) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        resource.reset(body.path("points").intValue(), body.path("pointsFailure").booleanValue());
        if (body.has("packageFixture")) {
            resource.packageFixture(body.path("packageFixture").asText());
        }
        return resource.snapshot();
    }

    private void diagnosticAccess(String supplied) {
        if (!diagnostics) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        if (!token.equals(supplied)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
    }

    private JsonNode decode(String supplied, String raw) {
        if (!token.equals(supplied)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        if (raw.length() > 32000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        try {
            JsonNode body = json.readTree(raw);
            if (body == null || !body.isObject()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            }
            boolean invalidQuery = !body.path("query").isTextual() || body.path("query").asText().isBlank()
                            || body.path("query").asText().length() > 16000;
            boolean invalidLeadOut = body.has("serviceLeadOut") && !body.path("serviceLeadOut").isObject();
            boolean invalidRequestId = body.has("requestId") && (!body.path("requestId").isTextual()
                                    || body.path("requestId").asText().length() > 128);
            if (invalidQuery || invalidLeadOut || invalidRequestId) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            }
            return body;
        } catch (java.io.IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
    }

    private ResponseEntity<?> failure() {
        return switch (fault) {
            case "HTTP503" -> ResponseEntity.status(503).body(Map.of("error", "unavailable"));
            case "BAD_JSON" -> ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body("{invalid");
            default -> null;
        };
    }
}

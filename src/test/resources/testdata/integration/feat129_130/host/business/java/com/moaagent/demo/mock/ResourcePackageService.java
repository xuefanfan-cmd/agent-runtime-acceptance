/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.demo.mock;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Deterministic external resource system. MOA owns dialogue, scripts and approvals.
 *
 * @since 2026-11-09
 */
final class ResourcePackageService {
    private static final Set<String> OPERATIONS =
            Set.of("recommend", "bind", "project_quota", "shared_quota", "allocate", "activate");

    private static final List<List<Map<String, Object>>> BATCHES = List.of(
                    List.of(item("starter", "计算入门套餐", 60), item("standard", "计算标准套餐", 80)),
                    List.of(item("compact", "计算轻量套餐", 60), item("extended", "计算扩展套餐", 80)));

    private final Map<String, Journey> journeys = new HashMap<>();

    private final Map<String, Receipt> receipts = new HashMap<>();

    private final Duration ttl;

    private int project = 20;

    private int shared = 100;

    private int activations;

    private String fixture = "NORMAL";

    ResourcePackageService(Duration ttl) {
        this.ttl = ttl;
    }

    static boolean supports(String intent) {
        return intent.startsWith("resource.package.")
                && OPERATIONS.contains(intent.substring("resource.package.".length()));
    }

    Map<String, Object> execute(String context, String intent, Map<String, String> input, String key) {
        String op = intent.substring("resource.package.".length());
        String fingerprint = context + "|" + op + "|" + new TreeMap<>(input);
        if (Set.of("allocate", "activate").contains(op)) {
            require(key != null && !key.isBlank(), "Host idempotency key required");
            Receipt replay = receipts.get(key);
            if (replay != null) {
                require(replay.fingerprint.equals(fingerprint), "Conflicting idempotency parameters");
                return replay.data;
            }
        }
        if ("recommend".equals(op)) {
            return recommend(context, input);
        }
        Journey journey = owned(context);
        if ("bind".equals(op)) {
            return bind(context, journey, input);
        }
        validatePackageInput(op, journey, input);
        var selected = BATCHES.get(journey.batch).stream().filter(p -> p.get("id").equals(input.get("package_id")))
                        .findFirst().orElseThrow(() -> new IllegalArgumentException(
                                                "Package not in current recommendation"));
        int cost = packageCost(selected);
        if ("project_quota".equals(op)) {
            return projectQuota(context, journey, selected, input);
        }
        require(journey.projectRead && Objects.equals(journey.selected, input.get("package_id"))
                        && journey.projectSnapshot == project, "Fresh project quota required");
        if ("shared_quota".equals(op)) {
            return sharedQuota(context, journey, selected, cost);
        }
        Map<String, Object> data = "allocate".equals(op) ? allocate(journey, input, cost)
                        : activate(op, journey, selected, cost);
        return saveReceipt(context, journey, key, fingerprint, data);
    }

    private Map<String, Object> recommend(String context, Map<String, String> input) {
        keys(input, "action");
        require("recommend".equals(input.get("action")), "Invalid action");
        require(!journeys.containsKey(context), "Recommendation already started");
        require(journeys.size() < 1000, "Resource journey limit reached");
        var journey = new Journey(Instant.now().plus(ttl));
        journeys.put(context, journey);
        return directory(context, journey);
    }

    private Map<String, Object> bind(String context, Journey journey, Map<String, String> input) {
        keys(input, "recommendation_id", "proposal_id");
        current(journey, input);
        boolean currentProposal = journey.proposal != null && journey.proposal.equals(input.get("proposal_id"));
        require(currentProposal && journey.batch == 0 && !journey.allocated && !journey.activated,
                "Invalid or consumed proposal");
        journey.batch = 1;
        journey.recommendation = UUID.randomUUID().toString();
        journey.proposal = null;
        journey.selected = null;
        journey.projectRead = false;
        journey.sharedRead = false;
        return directory(context, journey);
    }

    private static void validatePackageInput(String op, Journey journey, Map<String, String> input) {
        if ("allocate".equals(op)) {
            keys(input, "recommendation_id", "package_id", "quantity");
        } else {
            keys(input, "recommendation_id", "package_id");
        }
        current(journey, input);
    }

    private static int packageCost(Map<String, Object> selected) {
        if (selected.get("cost") instanceof Integer cost) {
            return cost;
        }
        throw new IllegalArgumentException("Integer package cost required");
    }

    private Map<String, Object> projectQuota(String context, Journey journey, Map<String, Object> selected,
            Map<String, String> input) {
        require(!journey.activated, "Already activated");
        if (!Objects.equals(journey.selected, input.get("package_id"))) {
            journey.sharedRead = false;
        }
        journey.selected = input.get("package_id");
        journey.projectRead = true;
        journey.projectSnapshot = project;
        return quota("project", context, journey, selected, project);
    }

    private Map<String, Object> sharedQuota(String context, Journey journey, Map<String, Object> selected, int cost) {
        require(project < cost && !journey.allocated && !journey.activated, "Shared quota not needed");
        journey.sharedRead = true;
        journey.sharedSnapshot = shared;
        return quota("shared", context, journey, selected, shared);
    }

    private Map<String, Object> allocate(Journey journey, Map<String, String> input, int cost) {
        require(!journey.allocated && !journey.activated && journey.sharedRead && journey.sharedSnapshot == shared,
                "Allocation not allowed");
        int quantity = Integer.parseInt(input.get("quantity"));
        require(quantity > 0 && quantity == cost - project && shared >= quantity, "Exact affordable gap required");
        require(!"ALLOCATION_FAIL".equals(fixture), "ALLOCATION_FIXTURE_FAILURE");
        int delivered = "SHORT_DELIVERY".equals(fixture) ? quantity - 1 : quantity;
        int before = project;
        shared -= delivered;
        project += delivered;
        journey.allocated = true;
        journey.projectRead = false;
        return new LinkedHashMap<>(Map.of("action", "allocated", "success", true, "simulated", true, "receipt_id",
                        UUID.randomUUID().toString(), "quantity", delivered, "requested_quantity", quantity,
                        "project_before", before, "project_after", project, "shared_after", shared));
    }

    private Map<String, Object> activate(String op, Journey journey, Map<String, Object> selected, int cost) {
        require("activate".equals(op) && !journey.activated && project >= cost,
                "Activation not allowed or insufficient quota");
        int before = project;
        project -= cost;
        journey.activated = true;
        activations++;
        return new LinkedHashMap<>(Map.of("action", "activated", "success", true, "simulated", true, "receipt_id",
                        UUID.randomUUID().toString(), "package_id", selected.get("id"), "name", selected.get("name"),
                        "cost", cost, "project_before", before, "project_after", project));
    }

    private Map<String, Object> saveReceipt(String context, Journey journey, String key, String fingerprint,
            Map<String, Object> data) {
        data.put("context_id", context);
        data.put("recommendation_id", journey.recommendation);
        Map<String, Object> frozen = Map.copyOf(data);
        receipts.put(key, new Receipt(fingerprint, frozen));
        return frozen;
    }

    Map<String, Object> propose(String context, String recommendation) {
        Journey j = owned(context);
        require(j.recommendation.equals(recommendation), "Stale recommendation");
        require(j.batch == 0 && j.proposal == null && !j.allocated && !j.activated, "Only one batch change allowed");
        j.proposal = UUID.randomUUID().toString();
        return Map.of("action", "proposal", "success", true, "simulated", true, "context_id", context,
                "recommendation_id", recommendation, "proposal_id", j.proposal, "batch", 2, "packages", BATCHES.get(1));
    }

    Map<String, Object> snapshot() {
        return Map.of("project_quota", project, "shared_quota", shared, "activation_count", activations, "fixture",
                fixture);
    }

    void reset(String requested) {
        require(Set.of("NORMAL", "SUFFICIENT", "ALLOCATION_FAIL", "SHORT_DELIVERY").contains(requested),
                "Invalid package fixture");
        fixture = requested;
        project = "SUFFICIENT".equals(requested) ? 80 : 20;
        shared = 100;
        activations = 0;
        journeys.clear();
        receipts.clear();
    }

    private Journey owned(String context) {
        Journey j = journeys.get(context);
        require(j != null && j.expires.isAfter(Instant.now()), "Journey missing, expired or foreign");
        return j;
    }

    private static void current(Journey j, Map<String, String> in) {
        require(j.recommendation.equals(in.get("recommendation_id")), "Stale recommendation");
    }

    private static Map<String, Object> directory(String context, Journey j) {
        return Map.of("action", "recommended", "success", true, "simulated", true, "context_id", context,
                "recommendation_id", j.recommendation, "batch", j.batch + 1, "packages", BATCHES.get(j.batch));
    }

    private static Map<String, Object> quota(
            String scope, String context, Journey j, Map<String, Object> item, int available) {
        return Map.of("action", "quota", "success", true, "simulated", true, "context_id", context,
                "recommendation_id", j.recommendation, "package_id", item.get("id"), "scope", scope, "available",
                available);
    }

    private static Map<String, Object> item(String id, String name, int cost) {
        return Map.of("id", id, "name", name, "cost", cost);
    }

    private static void keys(Map<?, ?> in, String... fields) {
        require(in.keySet().equals(Set.of(fields)), "Unexpected or missing package fields");
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new IllegalArgumentException(message);
        }
    }

    private record Receipt(String fingerprint, Map<String, Object> data) {}

    /**
     * Resource demo Journey.
     *
     * @since 2026-11-09
     */
    private static final class Journey {
        final Instant expires;

        String recommendation = UUID.randomUUID().toString();

        String proposal;

        String selected;

        int batch;

        int projectSnapshot;

        int sharedSnapshot;

        boolean projectRead;

        boolean sharedRead;

        boolean allocated;

        boolean activated;

        Journey(Instant expires) {
            this.expires = expires;
        }
    }
}

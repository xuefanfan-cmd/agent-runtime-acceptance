/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.demo.mock;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Only synthetic external state. Routing, planning, approval and Skill execution stay in MOA.
 *
 * @since 2026-11-09
 */
@Service
@Profile("mock")
public class ResourceJourneyService {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final Set<String> INTENTS = Set.of("resource.capacity.query", "resource.reservation.prepare",
                    "resource.reservation.execute", "resource.points.query", "resource.points.details",
                    "resource.catalog.open", "resource.catalog.bind", "resource.acceptance.pay", "resource.acceptance.next");

    private final String user;

    private final Duration ttl;

    private final ResourcePackageService packages;

    private final Clock clock = Clock.systemUTC();

    private final List<Map<String, Object>> catalog;

    private final Map<String, Ref> refs = new LinkedHashMap<>();

    private final Map<String, SavedReceipt> receipts = new LinkedHashMap<>();

    private final List<Map<String, Object>> audit = new ArrayList<>();

    private int capacity = 80;

    private int points = 2000;

    private boolean pointsFailure;

    private long sequence;

    /**
     * Creates the ResourceJourneyService with its configured dependencies.
     *
     * @param user the configured user
     * @param ttlSeconds the configured ttlSeconds
     */
    public ResourceJourneyService(
            @Value("${moa.demo.mock.resource.user:demo-user-a}") String user,
            @Value("${moa.demo.mock.resource.ttl-seconds:7200}") long ttlSeconds) {
        require(user != null && !user.isBlank() && ttlSeconds > 0, "Invalid synthetic configuration");
        this.user = user;
        this.ttl = Duration.ofSeconds(ttlSeconds);
        this.packages = new ResourcePackageService(this.ttl);
        try (var in = getClass().getResourceAsStream("/mock-resource-data.json")) {
            require(in != null, "Missing synthetic catalog");
            catalog = JSON.readValue(in, new TypeReference<Map<String, List<Map<String, Object>>>>() {}).get("items");
            require(catalog != null && catalog.size() == 3, "Expected three synthetic catalog entries");
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Invalid synthetic catalog", e);
        }
    }

    /**
     * Reports whether the synthetic resource backend supports this intent.
     *
     * @param intent the intent input
     * @return the validated operation result
     */
    public static boolean supports(String intent) {
        return INTENTS.contains(Objects.toString(intent, ""))
                || ResourcePackageService.supports(Objects.toString(intent, ""));
    }

    synchronized MockBusinessService.ResourceFlow start(String context, String intent, String query, String key) {
        require(context != null && !context.isBlank() && supports(intent), "Unsupported resource request");
        Map<String, String> input = new LinkedHashMap<>();
        // Capacity query is the remote AGENT's natural language boundary; other operations are
        // frozen templates.
        if (!"resource.capacity.query".equals(intent)) {
            for (String part : query.split("[\n;]")) {
                String[] pair = part.split("=", 2);
                require(pair.length == 2 && !pair[0].trim().isBlank() && !pair[1].trim().isBlank(),
                        "Expected key=value");
                require(input.putIfAbsent(pair[0].trim(), pair[1].trim()) == null, "Duplicate parameter");
            }
        }
        var flow = new MockBusinessService.ResourceFlow(context);
        if ("resource.capacity.query".equals(intent)) {
            record(context, "capacity.query", Map.of(), Map.of("waiting", true));
            waitFor(flow, "capacity-spaces", "spaces", "回填当前用户的资源空间列表", Map.of("spaces", spaces()));
        } else {
            flow.result = execute(context, intent, input, key);
        }
        return flow;
    }

    synchronized MockBusinessService.ResourceFlow advance(MockBusinessService.ResourceFlow original, JsonNode reply) {
        var flow = original.copy();
        Map<String, Object> input = JSON.convertValue(reply, new TypeReference<>() {});
        if ("capacity-spaces".equals(flow.step)) {
            keys(input, "spaces");
            require(Objects.equals(input.get("spaces"), spaces()),
                    "Space ownership/default flags do not match current user");
            Map<String, Object> selected = spaces().stream().filter(s -> Boolean.TRUE.equals(s.get("is_default")))
                            .findFirst().orElseThrow();
            waitFor(flow, "capacity-detail", "capacity_detail", "回填默认空间的本次容量结果", Map.of("user_id", user, "space_id",
                            selected.get("space_id"), "total_units", 100, "available_units", capacity));
            record(flow.context, "capacity.spaces", input, Map.of("space_id", selected.get("space_id")));
        } else if ("capacity-detail".equals(flow.step)) {
            keys(input, "user_id", "space_id", "total_units", "available_units");
            require(user.equals(input.get("user_id")) && "space-primary".equals(input.get("space_id")),
                    "Capacity owner mismatch");
            int total = integer(input.get("total_units"));
            int available = integer(input.get("available_units"));
            require(total == 100 && available >= 0 && available <= total, "Invalid client capacity");
            flow.result = Map.of("action", "capacity", "success", true, "simulated", true, "user_id", user, "space_id",
                            "space-primary", "total_units", total, "available_units", available);
            record(flow.context, "capacity.detail", input, flow.result);
        } else {
            throw new IllegalArgumentException("No resource input is pending");
        }
        return flow;
    }

    /**
     * Executes a validated resource operation and records its audited outcome.
     *
     * @param context the context input
     * @param intent the intent input
     * @param in the in input
     * @param key the key input
     * @return the validated operation result
     */
    public synchronized Map<String, Object> execute(
            String context, String intent, Map<String, String> in, String key) {
        require(context != null && !context.isBlank() && supports(intent), "Unsupported resource request");
        refs.values().removeIf(ref -> !ref.expires.isAfter(clock.instant()));
        String op = intent.substring("resource.".length());
        if ("resource.reservation.execute".equals(intent) && key != null && receipts.containsKey(key)) {
            SavedReceipt previous = receipts.get(key);
            require(previous.fingerprint.equals(context + "|" + new TreeMap<>(in)),
                    "Conflicting idempotency parameters");
            record(context, op + ".replay", in, previous.result);
            return previous.result;
        }
        Map<String, Object> result;
        try {
            result = switch (intent) {
                        case "resource.acceptance.pay", "resource.acceptance.next" -> {
                            keys(in,"run_id");
                            yield Map.of("success",true,"simulated",true,"action",intent.endsWith(".pay")?"pay":"next",
                                    "run_id",in.get("run_id"),"receipt","RECEIPT_"+in.get("run_id"));
                        }
                        case "resource.reservation.prepare" -> prepareReservation(context, in);
                        case "resource.reservation.execute" -> executeReservation(context, in, key);
                        case "resource.points.query", "resource.points.details" -> readPoints(intent, in);
                        case "resource.catalog.open" -> openCatalog(context, in);
                        case "resource.catalog.bind" -> bindCatalog(context, in);
                        default -> executePackage(context, intent, in, key);
                    };
        } catch (IllegalArgumentException | IllegalStateException e) {
            record(context, op, in, Map.of("success", false, "error",
                            Objects.toString(e.getMessage(), "operation rejected")));
            throw e;
        }
        record(context, op, in, result);
        return result;
    }

    /**
     * Creates a catalog proposal bound to the owning context and current catalog.
     *
     * @param context the context input
     * @param catalogId the catalogId input
     * @param kind the kind input
     * @return the validated operation result
     */
    public synchronized Map<String, Object> propose(String context, String catalogId, String kind) {
        load(context, catalogId, "catalog");
        require(Set.of("compute", "storage").contains(kind), "Unsupported catalog kind");
        var items = catalog.stream().filter(i -> kind.equals(i.get("kind"))).toList();
        String id = save(context, "proposal", Map.of("catalog_id", catalogId, "items", items));
        Map<String, Object> result = Map.of("action", "proposal", "success", true, "simulated", true, "catalog_id",
                        catalogId, "context_id", context, "proposal_id", id, "items", items);
        record(context, "catalog.filter", Map.of("catalog_id", catalogId, "kind", kind), result);
        return result;
    }

    synchronized Map<String, Object> snapshot() {
        return Map.of("user_id", user, "available_units", capacity, "available_points", points, "points_failure",
                pointsFailure, "audit", List.copyOf(audit), "package_state", packages.snapshot());
    }

    synchronized void reset(int fixturePoints, boolean queryFailure) {
        require(fixturePoints >= 0 && fixturePoints < 1000000, "Invalid points fixture");
        capacity = 80;
        points = fixturePoints;
        pointsFailure = queryFailure;
        refs.clear();
        receipts.clear();
        audit.clear();
        sequence = 0;
        packages.reset("NORMAL");
    }

    synchronized void packageFixture(String fixture) {
        packages.reset(fixture);
    }

    /**
     * Creates an alternate package proposal for the current recommendation.
     *
     * @param context the context input
     * @param recommendation the recommendation input
     * @return the validated operation result
     */
    public synchronized Map<String, Object> proposePackages(String context, String recommendation) {
        var result = packages.propose(context, recommendation);
        record(context, "package.refine", Map.of("recommendation_id", recommendation), result);
        return result;
    }

    private List<Map<String, Object>> spaces() {
        return List.of(Map.of("space_id", "space-backup", "user_id", user, "name", "备用空间", "is_default", false),
                Map.of("space_id", "space-primary", "user_id", user, "name", "默认空间", "is_default", true));
    }

    private static void waitFor(MockBusinessService.ResourceFlow flow, String step, String command, String title,
            Map<String, Object> initial) {
        flow.step = step;
        flow.command = "demo.resource." + command;
        flow.uiHint = "result-form";
        flow.payload = Map.of("title", title, "initial", initial, "fields",
                        initial.keySet().stream().sorted().toList());
    }

    private static Map<String, Object> directory(String context, String id, Object items) {
        return Map.of("action", "directory", "success", true, "simulated", true, "catalog_id", id, "context_id",
                context, "items", items);
    }

    private String save(String context, String kind, Map<String, Object> data) {
        require(refs.size() < 1000, "Synthetic reference limit reached; restart the Mock");
        String id = UUID.randomUUID().toString();
        refs.put(id, new Ref(context, kind, Map.copyOf(data), clock.instant().plus(ttl)));
        return id;
    }

    private Ref load(String context, String id, String kind) {
        Ref ref = refs.get(id);
        require(ref != null && ref.context.equals(context) && ref.kind.equals(kind)
                        && ref.expires.isAfter(clock.instant()),
                "Reference missing, expired or belongs to another context");
        return ref;
    }

    private void record(String context, String operation, Map<?, ?> input, Map<?, ?> result) {
        require(audit.size() < 5000, "Synthetic audit limit reached; reset diagnostics before a new run");
        audit.add(Map.of("sequence", ++sequence, "context_id", context, "user_id", user, "operation", operation,
                        "input", Map.copyOf(input), "result", Map.copyOf(result), "available_units", capacity,
                        "available_points", points));
    }

    private static int integer(Object value) {
        if (value instanceof Integer integer) {
            return integer;
        }
        throw new IllegalArgumentException("Integer value required");
    }

    private static void keys(Map<?, ?> in, String... names) {
        require(in.keySet().equals(Set.of(names)), "Unexpected or missing fields");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }

    private Map<String, Object> prepareReservation(String context, Map<String, String> in) {
        keys(in, "quantity");
        int quantity = Integer.parseInt(in.get("quantity"));
        require(quantity > 0 && quantity <= capacity, "Invalid reservation quantity or insufficient capacity");
        String text = "为合成资源空间space-primary预留" + quantity + "单位容量。确认后可用容量将减少。";
        String id = save(context, "prepare", Map.of("quantity", quantity, "confirmation_text", text));
        return Map.of("action", "prepared", "success", true, "simulated", true, "prepare_id", id, "space_id",
                "space-primary", "quantity", quantity, "available_units", capacity, "confirmation_text", text);
    }

    private Map<String, Object> executeReservation(String context, Map<String, String> in, String key) {
        keys(in, "prepare_id", "confirmation_text");
        require(key != null && !key.isBlank(), "Host idempotency key required");
        String fingerprint = context + "|" + new TreeMap<>(in);
        Ref prepare = load(context, in.get("prepare_id"), "prepare");
        require(!prepare.used && prepare.data.get("confirmation_text").equals(in.get("confirmation_text")),
                "Prepare already consumed or text mismatch");
        int quantity = integer(prepare.data.get("quantity"));
        int before = capacity;
        require(quantity <= capacity, "Capacity changed since preparation");
        capacity -= quantity;
        prepare.used = true;
        Map<String, Object> receipt = Map.of("action", "reserved", "success", true, "simulated", true, "receipt_id",
                        UUID.randomUUID().toString(), "space_id", "space-primary", "quantity", quantity, "before_units",
                        before, "after_units", capacity);
        receipts.put(key, new SavedReceipt(fingerprint, receipt));
        return receipt;
    }

    private Map<String, Object> readPoints(String intent, Map<String, String> in) {
        keys(in, "action");
        String action = intent.endsWith("details") ? "details" : "query";
        require(action.equals(in.get("action")), "Read action mismatch");
        require(!pointsFailure || "details".equals(action), "POINTS_QUERY_FIXTURE_FAILURE");
        return Map.of("action", action, "success", true, "simulated", true, "user_id", user, "available_points",
                points, "point_entries", List.of(Map.of("entry_id", "synthetic-opening", "label", "合成期初记录", "points",
                                points)));
    }

    private Map<String, Object> openCatalog(String context, Map<String, String> in) {
        keys(in, "action");
        require("open".equals(in.get("action")), "Invalid catalog action");
        String id = save(context, "catalog", Map.of());
        return directory(context, id, catalog);
    }

    private Map<String, Object> bindCatalog(String context, Map<String, String> in) {
        keys(in, "catalog_id", "proposal_id");
        load(context, in.get("catalog_id"), "catalog");
        Ref proposal = load(context, in.get("proposal_id"), "proposal");
        require(in.get("catalog_id").equals(proposal.data.get("catalog_id")) && !proposal.used,
                "Proposal mismatch or already bound");
        proposal.used = true;
        return directory(context, in.get("catalog_id"), proposal.data.get("items"));
    }

    private Map<String, Object> executePackage(String context, String intent, Map<String, String> in, String key) {
        require(ResourcePackageService.supports(intent), "Capacity uses task interaction, not direct dispatch");
        return packages.execute(context, intent, in, key);
    }

    private record SavedReceipt(String fingerprint, Map<String, Object> result) {}

    /**
     * Resource demo Ref.
     *
     * @since 2026-11-09
     */
    private static final class Ref {
        final String context;

        final String kind;

        final Map<String, Object> data;

        final Instant expires;

        boolean used;

        Ref(String context, String kind, Map<String, Object> data, Instant expires) {
            this.context = context;
            this.kind = kind;
            this.data = data;
            this.expires = expires;
        }
    }
}

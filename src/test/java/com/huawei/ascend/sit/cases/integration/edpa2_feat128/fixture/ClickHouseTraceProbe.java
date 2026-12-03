/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * FEAT-128 e2e 的平台侧观测断言通道：直查 Langfuse 落地的 ClickHouse
 * {@code default.events_core}（只读 SELECT）。
 *
 * <p>e2e 测试 JVM 与 ClickHouse 同机（127.0.0.1:8123 HTTP）直连，无需 SSH 隧道；
 * Langfuse traces REST 在 events_only 组合下禁用，ClickHouse 直查是平台落地
 * 断言的唯一通道（探针实验结论：trace_id 为 32 位 hex 小写直存；span 属性以
 * {@code attributes.<key>} 前缀落 {@code metadata_names/metadata_values} 数组；
 * Langfuse OTLP 摄入把过程观测登记为 {@code type=SPAN}——组合登记口径）。</p>
 *
 * <p>接线（env，见设计文档 §4.2）：
 * <ul>
 *   <li>{@code CLICKHOUSE_URL} 默认 {@code http://127.0.0.1:8123}</li>
 *   <li>{@code CLICKHOUSE_USER} 默认 {@code clickhouse}</li>
 *   <li>{@code CLICKHOUSE_PASSWORD} 必需（缺失即认为未配 e2e 环境）</li>
 * </ul></p>
 *
 * <p>零新增依赖：JDK 自带 HttpClient + 既有 Jackson（FORMAT JSON 解析）。</p>
 */
public final class ClickHouseTraceProbe {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String SELECT_COLUMNS =
            "trace_id, span_id, name, type, service_name, source, model_id, "
                    + "tool_calls, usage_details, cost_details, metadata_names, metadata_values";

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private final String url;
    private final String authHeader;

    private ClickHouseTraceProbe(String url, String user, String password) {
        this.url = url;
        this.authHeader = "Basic " + Base64.getEncoder().encodeToString(
                (user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    /** env 门卫：必需项齐全才返回实例（URL/USER 有默认，PASSWORD 必需）。 */
    public static Optional<ClickHouseTraceProbe> tryFromEnv() {
        String password = env("CLICKHOUSE_PASSWORD");
        if (password == null) {
            return Optional.empty();
        }
        String url = envOrDefault("CLICKHOUSE_URL", "http://127.0.0.1:8123");
        String user = envOrDefault("CLICKHOUSE_USER", "clickhouse");
        return Optional.of(new ClickHouseTraceProbe(url, user, password));
    }

    private static String env(String key) {
        String v = System.getenv(key);
        return v == null || v.isBlank() ? null : v;
    }

    private static String envOrDefault(String key, String def) {
        String v = env(key);
        return v != null ? v : def;
    }

    /** 连通性检查（e2e 门卫用）。 */
    public boolean ping() {
        try {
            return "1".equals(query("SELECT 1 FORMAT TabSeparated").strip());
        } catch (RuntimeException e) {
            return false;
        }
    }

    public String url() {
        return url;
    }

    // ---------- 行查询 ----------

    /** 按 trace_id 取全部未删除事件行（按 start_time 排序）。 */
    public List<Row> rowsByTraceId(String traceId) {
        String sql = "SELECT " + SELECT_COLUMNS
                + " FROM default.events_core"
                + " WHERE trace_id = '" + escape(traceId) + "' AND is_deleted = 0"
                + " ORDER BY start_time FORMAT JSON";
        JsonNode data = queryJson(sql);
        List<Row> rows = new ArrayList<>();
        for (JsonNode n : data) {
            rows.add(parseRow(n));
        }
        return rows;
    }

    /** 该 trace 的未删除行数（S03 去重断言 / S12b 零落地断言）。 */
    public int countByTraceId(String traceId) {
        String sql = "SELECT count() FROM default.events_core"
                + " WHERE trace_id = '" + escape(traceId) + "' AND is_deleted = 0"
                + " FORMAT TabSeparated";
        String body = query(sql);
        try {
            return Integer.parseInt(body.strip());
        } catch (NumberFormatException e) {
            throw new IllegalStateException("unexpected count() response: " + body);
        }
    }

    /** 指定名字的行（先到先得；SUT 侧 span 与平台落地行对账用）。 */
    public Optional<Row> rowByName(String traceId, String name) {
        return rowsByTraceId(traceId).stream()
                .filter(r -> r.name().equals(name))
                .findFirst();
    }

    /** 轮询等待指定名字的事件行入库（§4.3：最多 60s）；超时附行集诊断。 */
    public Row awaitRow(String traceId, String name, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            Optional<Row> hit = rowByName(traceId, name);
            if (hit.isPresent()) {
                return hit.get();
            }
            Thread.sleep(2000);
        }
        throw new AssertionError("events_core row not ingested within " + timeout
                + ": trace_id=" + traceId + " name=" + name
                + " — current rows=" + rowsByTraceId(traceId));
    }

    /**
     * 等待行数稳定（连续 4s 不变即返回，最多 timeout）。S03 重投前的计数快照基线，
     * 避免原始推送晚到被误计为重投增量。
     */
    public int awaitStableCount(String traceId, Duration timeout) throws InterruptedException {
        int last = countByTraceId(traceId);
        long stableSince = System.nanoTime();
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            Thread.sleep(2000);
            int now = countByTraceId(traceId);
            if (now == last) {
                if (System.nanoTime() - stableSince >= Duration.ofSeconds(4).toNanos()) {
                    return last;
                }
            } else {
                last = now;
                stableSince = System.nanoTime();
            }
        }
        return last;
    }

    // ---------- 内部 ----------

    private JsonNode queryJson(String sql) {
        String body = query(sql);
        try {
            JsonNode root = MAPPER.readTree(body);
            JsonNode data = root.path("data");
            if (!data.isArray()) {
                throw new IllegalStateException("unexpected ClickHouse JSON: " + body);
            }
            return data;
        } catch (IOException e) {
            throw new IllegalStateException("cannot parse ClickHouse JSON: " + body, e);
        }
    }

    private Row parseRow(JsonNode n) {
        Map<String, String> metadata = new LinkedHashMap<>();
        List<String> names = stringList(n.path("metadata_names"));
        List<String> values = stringList(n.path("metadata_values"));
        for (int i = 0; i < Math.min(names.size(), values.size()); i++) {
            metadata.put(names.get(i), values.get(i));
        }
        return new Row(
                text(n, "trace_id"),
                text(n, "span_id"),
                text(n, "name"),
                text(n, "type"),
                text(n, "service_name"),
                text(n, "source"),
                metadata,
                text(n, "model_id"),
                stringList(n.path("tool_calls")),
                stringMap(n.path("usage_details")),
                stringMap(n.path("cost_details")));
    }

    private static String text(JsonNode row, String column) {
        JsonNode v = row.path(column);
        return v.isTextual() ? v.asText() : (v.isNull() ? null : v.toString());
    }

    private static List<String> stringList(JsonNode arr) {
        List<String> out = new ArrayList<>();
        if (arr.isArray()) {
            arr.forEach(e -> out.add(e.asText()));
        }
        return out;
    }

    private static Map<String, String> stringMap(JsonNode obj) {
        Map<String, String> out = new LinkedHashMap<>();
        if (obj.isObject()) {
            obj.fields().forEachRemaining(e -> out.put(e.getKey(), e.getValue().asText()));
        }
        return out;
    }

    private static String escape(String s) {
        return s == null ? "" : s.replace("'", "");
    }

    private String query(String sql) {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", authHeader)
                .POST(HttpRequest.BodyPublishers.ofString(sql, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp;
        try {
            resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException("ClickHouse query failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("ClickHouse query interrupted", e);
        }
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("ClickHouse HTTP " + resp.statusCode()
                    + " — " + resp.body());
        }
        return resp.body();
    }

    /** events_core 一行（span 属性以 attributes.<key> 前缀落 metadata，attr() 已屏蔽前缀）。 */
    public record Row(
            String traceId,
            String spanId,
            String name,
            String type,
            String serviceName,
            String source,
            Map<String, String> metadata,
            String modelId,
            List<String> toolCalls,
            Map<String, String> usageDetails,
            Map<String, String> costDetails) {

        /** SUT span 属性键（moa.*）在平台侧的落地值；缺失返回 null。 */
        public String attr(String key) {
            return metadata.get("attributes." + key);
        }
    }
}

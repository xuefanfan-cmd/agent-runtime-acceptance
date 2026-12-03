/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

/**
 * FEAT-128 e2e 用 OTLP 转发代理（Langfuse 认证接入 + 原文捕获）。
 *
 * <p>e2e（服务器真实栈）与本地 {@link OtlpSpanCollector} 的差别：Langfuse OTLP 入口
 * {@code /api/public/otel/v1/traces} 需要 Basic auth（pk:sk），SUT 侧不注入凭据，
 * 由本代理补上再转发——SUT 仍按"OTLP 端点直连"黑盒导出。转发同时保留全部原始
 * protobuf 报文字节（S03 平台重投的原料：ClickHouse events_core 只存解析后列，
 * 无法还原 OTLP 原文）并按 {@link OtlpSpanCollector.Wire} 解析出 span 供测试侧
 * 获取 trace_id（跨通道对账：SUT 导出报文 ↔ 平台落地行）。</p>
 *
 * <p>接线（env，见设计文档 §4.2）：
 * <ul>
 *   <li>{@code LANGFUSE_OTLP_URL} 上游入口，默认 {@code http://127.0.0.1:3000/api/public/otel/v1/traces}</li>
 *   <li>{@code LANGFUSE_PUBLIC_KEY} / {@code LANGFUSE_SECRET_KEY} 必需（缺失即认为未配 e2e 环境）</li>
 * </ul></p>
 *
 * <p>另提供 {@link #startDeadUpstream()}：上游指向不可达端口（连接拒绝 → 对 SUT 回 502），
 * 供 S12b 真实栈降级用例构造"投递侧故障"——捕获照常进行（证明 SUT 确实产生了观测数据），
 * 平台侧如实收不到。</p>
 */
public final class LangfuseOtlpProxy implements AutoCloseable {

    /** S12b：不可达上游（端口 1，连接立即拒绝）。 */
    static final String DEAD_UPSTREAM = "http://127.0.0.1:1/api/public/otel/v1/traces";

    private static final String DEFAULT_UPSTREAM =
            "http://127.0.0.1:3000/api/public/otel/v1/traces";

    private final HttpServer server;
    // 显式 HTTP/1.1：JDK HttpClient 默认 HTTP/2 会在明文连接上发 h2c 升级请求，
    // Langfuse web 容器对带 POST body 的升级请求直接断连（EOF → IOException），
    // 转发全部失败且表现为网络故障（实测 HTTP/1.1 同报文 200）
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final String upstreamUrl;
    private final String authHeader;

    private final List<byte[]> bodies = new CopyOnWriteArrayList<>();
    private final List<OtlpSpanCollector.SpanData> spans = new CopyOnWriteArrayList<>();
    private final List<Integer> forwardStatuses = new CopyOnWriteArrayList<>();
    private volatile int forwardFailures;

    private LangfuseOtlpProxy(String upstreamUrl, String authHeader) throws IOException {
        this.upstreamUrl = upstreamUrl;
        this.authHeader = authHeader;
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.createContext("/", exchange -> handle(exchange));
        this.server.start();
    }

    /** Langfuse 凭据是否已配（e2e 环境门卫；URL 走默认本机入口）。 */
    public static boolean envCredentialsPresent() {
        return env("LANGFUSE_PUBLIC_KEY") != null && env("LANGFUSE_SECRET_KEY") != null;
    }

    /** 正常模式：env 凭据 + env/默认上游。凭据缺失抛 IllegalStateException（调用方先门卫）。 */
    public static LangfuseOtlpProxy start() throws IOException {
        String pk = env("LANGFUSE_PUBLIC_KEY");
        String sk = env("LANGFUSE_SECRET_KEY");
        if (pk == null || sk == null) {
            throw new IllegalStateException("LANGFUSE_PUBLIC_KEY/SECRET_KEY not set");
        }
        String url = envOrDefault("LANGFUSE_OTLP_URL", DEFAULT_UPSTREAM);
        return new LangfuseOtlpProxy(url, basicAuth(pk, sk));
    }

    /** S12b 模式：上游不可达（凭据无关——请求到不了上游）。 */
    public static LangfuseOtlpProxy startDeadUpstream() throws IOException {
        return new LangfuseOtlpProxy(DEAD_UPSTREAM, null);
    }

    private static String basicAuth(String pk, String sk) {
        String token = Base64.getEncoder()
                .encodeToString((pk + ":" + sk).getBytes(StandardCharsets.UTF_8));
        return "Basic " + token;
    }

    private static String env(String key) {
        String v = System.getenv(key);
        return v == null || v.isBlank() ? null : v;
    }

    private static String envOrDefault(String key, String def) {
        String v = env(key);
        return v != null ? v : def;
    }

    // ---------- 接收 + 转发 ----------

    private void handle(HttpExchange exchange) throws IOException {
        byte[] bytes;
        try (InputStream in = exchange.getRequestBody()) {
            bytes = in.readAllBytes();
        }
        if (bytes.length > 0) {
            bodies.add(bytes);
            dumpBody(bodies.size(), bytes);
            try {
                spans.addAll(OtlpSpanCollector.Wire.parseSpans(bytes));
            } catch (Exception parseFailed) {
                // 解析失败不影响转发（原文已保留）
            }
        }
        int upstreamStatus = forward(bytes);
        if (upstreamStatus >= 200 && upstreamStatus < 300) {
            respond(exchange, upstreamStatus);
        } else {
            // 投递侧故障对 SUT 可见（exporter 记失败并按 SDK 策略重试/丢弃），
            // 不吞错、不伪造 200 —— S12b 断言"业务不受影响"而非"导出成功"
            respond(exchange, 502);
        }
    }

    private void respond(HttpExchange exchange, int status) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/x-protobuf");
        exchange.sendResponseHeaders(status, -1);
        exchange.close();
    }

    private int forward(byte[] bytes) {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(upstreamUrl))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-protobuf")
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes));
        if (authHeader != null) {
            req.header("Authorization", authHeader);
        }
        try {
            HttpResponse<Void> resp = http.send(req.build(), HttpResponse.BodyHandlers.discarding());
            forwardStatuses.add(resp.statusCode());
            return resp.statusCode();
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            forwardStatuses.add(-1);
            forwardFailures++;
            return -1;
        }
    }

    /** 诊断用：每次收到的原始报文落盘（java.io.tmpdir/feat128-otlp-dump/，上限 200 份）。 */
    private static void dumpBody(int seq, byte[] bytes) {
        try {
            java.nio.file.Path dir = java.nio.file.Path.of(
                    System.getProperty("java.io.tmpdir", "/tmp"), "feat128-otlp-dump");
            if (seq > 200) {
                return;
            }
            java.nio.file.Files.createDirectories(dir);
            java.nio.file.Files.write(dir.resolve("push-" + seq + ".bin"), bytes);
        } catch (Exception dumpFailed) {
            // dump 失败不影响接收/转发
        }
    }

    /** S03 平台重投：把原文直接再提交一次上游（同 SUT 路径、同认证）。 */
    public int postToUpstream(byte[] body) {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(upstreamUrl))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-protobuf")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (authHeader != null) {
            req.header("Authorization", authHeader);
        }
        try {
            HttpResponse<Void> resp = http.send(req.build(), HttpResponse.BodyHandlers.discarding());
            return resp.statusCode();
        } catch (IOException e) {
            throw new UncheckedIOException("replay to " + upstreamUrl + " failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("replay interrupted", e);
        }
    }

    /** OTEL_EXPORTER_OTLP_ENDPOINT 用（OTel SDK 自动追加 /v1/traces）。 */
    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    // ---------- 查询 ----------

    public List<byte[]> requestBodies() {
        return List.copyOf(bodies);
    }

    public List<OtlpSpanCollector.SpanData> allSpans() {
        return List.copyOf(spans);
    }

    /** 转发失败次数（S12b：投递侧故障被如实暴露，非静默成功）。 */
    public int forwardFailures() {
        return forwardFailures;
    }

    /** 每次转发的上游 HTTP 状态码序列（诊断：4xx=上游拒绝但非网络故障）。 */
    public List<Integer> forwardStatuses() {
        return List.copyOf(forwardStatuses);
    }

    /** 名字 + SpanData 谓词（可按 traceId/属性过滤）轮询等待；超时抛 AssertionError。 */
    public OtlpSpanCollector.SpanData awaitSpan(String name,
            Predicate<OtlpSpanCollector.SpanData> matcher, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            Optional<OtlpSpanCollector.SpanData> hit = allSpans().stream()
                    .filter(s -> s.name().equals(name) && matcher.test(s))
                    .reduce((first, second) -> second);
            if (hit.isPresent()) {
                return hit.get();
            }
            Thread.sleep(500);
        }
        throw new AssertionError("span [" + name + "] not forwarded within " + timeout
                + " — captured bodies=" + bodies.size()
                + ", span names=" + allSpans().stream().map(OtlpSpanCollector.SpanData::name)
                .distinct().toList());
    }

    @Override
    public void close() {
        server.stop(0);
    }
}

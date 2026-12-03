/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 意图链路延迟注入代理（进程内、零第三方依赖）。
 *
 * <p>FEAT-128 S10a（慢而不超时）、S23（超时归因）、S08d（延迟竞态）等场景的延迟通道：
 * L1 的 {@code moa.demo.resource.intent.base-url} 指向本代理（默认 mock :3001 的前置），
 * 代理先 sleep 固定毫秒再原样转发（方法、路径、头、正文逐项透传），并把 mock 的
 * 应答原样回传。转发发生的时间戳与路径留痕，供用例断言"请求确实走了代理"。</p>
 *
 * <p>线程模型：转发与 /intent、/cardinality 的两路并行调用都可能命中本代理，故使用
 * 线程池 executor（JDK HttpServer 默认 executor 串行会把并行两路串成一路）。</p>
 *
 * <p>代理不注入任何延迟以外的影响：Token 鉴权头、Content-Type 均由 L1 原文携带，
 * 代理不做解析、不做改写——黑盒原则下代理只搬运字节与时间。</p>
 */
public final class DelayingIntentProxy implements AutoCloseable {

    private static final Set<String> HOP_BY_HOP = Set.of(
            "host", "content-length", "connection", "transfer-encoding",
            "keep-alive", "proxy-authorization", "proxy-connection", "upgrade");

    private final HttpServer server;
    private final ExecutorService executor;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final String targetBaseUrl;
    private final long delayMillis;

    private final List<Instant> forwardedAt = new CopyOnWriteArrayList<>();
    private final List<String> forwardedPaths = new CopyOnWriteArrayList<>();
    private final AtomicInteger responses = new AtomicInteger();

    private DelayingIntentProxy(String targetBaseUrl, long delayMillis) throws IOException {
        this.targetBaseUrl = targetBaseUrl.endsWith("/")
                ? targetBaseUrl.substring(0, targetBaseUrl.length() - 1)
                : targetBaseUrl;
        this.delayMillis = delayMillis;
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.executor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "feat128-intent-proxy");
            t.setDaemon(true);
            return t;
        });
        this.server.setExecutor(executor);
        this.server.createContext("/", this::handle);
    }

    /**
     * 启动代理。
     *
     * @param targetBaseUrl 目标（mock）意图服务基址，如 http://127.0.0.1:3001
     * @param delayMillis   每个请求转发前的固定延迟毫秒
     * @return 已监听的代理实例
     */
    public static DelayingIntentProxy start(String targetBaseUrl, long delayMillis) {
        try {
            DelayingIntentProxy proxy = new DelayingIntentProxy(targetBaseUrl, delayMillis);
            proxy.server.start();
            return proxy;
        } catch (IOException e) {
            throw new IllegalStateException("feat128 intent proxy failed to start", e);
        }
    }

    /** 代理监听基址，供 L1 {@code moa.demo.resource.intent.base-url} 指向。 */
    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** 已转发请求数（含 /intent、/cardinality 与诊断路径）。 */
    public int forwardedCount() {
        return forwardedAt.size();
    }

    /** 已转发路径留痕（按到达顺序）。 */
    public List<String> forwardedPaths() {
        return new ArrayList<>(forwardedPaths);
    }

    /** 第 n 次（0 起）转发发生时刻；n 越界返回 null。 */
    public Instant forwardedAt(int n) {
        return n >= 0 && n < forwardedAt.size() ? forwardedAt.get(n) : null;
    }

    /** 已回传 mock 应答的请求数。 */
    public int respondedCount() {
        return responses.get();
    }

    /**
     * 轮询等待转发数达到期望值，超时抛 AssertionError。
     *
     * @param expected 期望转发数
     * @param timeout  等待时长
     */
    public void awaitForward(int expected, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (forwardedCount() < expected) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("intent proxy forwarded " + forwardedCount()
                        + " < " + expected + " within " + timeout
                        + "; paths=" + forwardedPaths);
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while awaiting intent proxy forward", e);
            }
        }
    }

    private void handle(HttpExchange exchange) {
        try {
            if (delayMillis > 0) {
                Thread.sleep(delayMillis);
            }
            forward(exchange);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            answer(exchange, 503, "proxy interrupted");
        } catch (Exception failure) {
            answer(exchange, 502, "feat128 intent proxy forward failed: "
                    + failure.getClass().getSimpleName());
        } finally {
            exchange.close();
        }
    }

    private void forward(HttpExchange exchange) throws Exception {
        byte[] body = exchange.getRequestBody().readAllBytes();
        forwardedAt.add(Instant.now());
        forwardedPaths.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());

        HttpRequest.Builder request = HttpRequest.newBuilder()
                .uri(URI.create(targetBaseUrl + exchange.getRequestURI()))
                .timeout(Duration.ofSeconds(60));
        exchange.getRequestHeaders().forEach((key, values) -> {
            String lower = key.toLowerCase(Locale.ROOT);
            if (HOP_BY_HOP.contains(lower)) {
                return;
            }
            for (String value : values) {
                request.header(key, value);
            }
        });
        switch (exchange.getRequestMethod().toUpperCase(Locale.ROOT)) {
            case "POST" -> request.POST(HttpRequest.BodyPublishers.ofByteArray(body));
            case "PUT" -> request.PUT(HttpRequest.BodyPublishers.ofByteArray(body));
            case "DELETE" -> request.DELETE();
            default -> request.GET();
        }

        HttpResponse<byte[]> response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        responses.incrementAndGet();
        exchange.getResponseHeaders().set("Content-Type",
                response.headers().firstValue("Content-Type").orElse("application/octet-stream"));
        answer(exchange, response.statusCode(), body(response));
    }

    private void answer(HttpExchange exchange, int status, byte[] body) {
        try (OutputStream out = exchange.getResponseBody()) {
            exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                out.write(body);
            }
        } catch (IOException ignored) {
            // 调用方已超时断开：L1 侧意图超时场景下属预期（S23），代理侧不视为故障
        }
    }

    private void answer(HttpExchange exchange, int status, String message) {
        answer(exchange, status, message.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] body(HttpResponse<byte[]> response) {
        return response.body() == null ? new byte[0] : response.body();
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}

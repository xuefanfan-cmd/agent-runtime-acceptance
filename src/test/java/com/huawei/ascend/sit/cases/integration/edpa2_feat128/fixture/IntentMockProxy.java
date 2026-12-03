/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * FEAT-128 S08d/S10a/S10b 意图外接注入代理：默认全量透传 mock 意图服务，支持按路径注入
 * 延迟（晚到/超时/中断场景）与直返故障（召回失败、任务数分析后台先得）。仅位于 src/test，
 * 不改动产品代码与 mock 服务。
 */
public final class IntentMockProxy implements AutoCloseable {

    private final HttpServer server;
    private final String target;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, Long> delayMillis = new ConcurrentHashMap<>();
    private final Map<String, Integer> failStatus = new ConcurrentHashMap<>();
    private final Map<String, String> rewriteBodies = new ConcurrentHashMap<>();

    private IntentMockProxy(String targetBaseUrl) throws IOException {
        String base = targetBaseUrl.trim();
        this.target = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.setExecutor(workers);
        this.server.createContext("/", this::handle);
        this.server.start();
    }

    /**
     * 启动透传代理。
     *
     * @param targetBaseUrl mock 意图服务基址（透传目标）
     * @return 代理实例
     * @throws IOException 端口绑定失败
     */
    public static IntentMockProxy start(String targetBaseUrl) throws IOException {
        return new IntentMockProxy(targetBaseUrl);
    }

    /** @return 代理基址，作为 l1 的 intentBaseUrl */
    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /**
     * 对指定路径（如 /intent）注入延迟毫秒数：响应在转发前挂起，模拟 SPI 晚到。
     *
     * @param path 路径（精确匹配）
     * @param millis 延迟毫秒
     */
    public void delayPath(String path, long millis) {
        delayMillis.put(path, millis);
    }

    /**
     * 对指定路径直返 HTTP 故障状态码（不转发），模拟该 SPI 单独报错、其余透传。
     *
     * @param path 路径（精确匹配）
     * @param status 直返状态码（如 503）
     */
    public void failPath(String path, int status) {
        failStatus.put(path, status);
    }

    /**
     * 对指定路径在转发后改写响应体（状态码透传，仅替换 body）——构造 mock
     * 永不返回的业务取值（如 /cardinality 的 UNKNOWN 分类，S13b）。
     *
     * @param path 路径（精确匹配）
     * @param body 改写后的响应体（JSON 文本）
     */
    public void rewritePath(String path, String body) {
        rewriteBodies.put(path, body);
    }

    @Override
    public void close() {
        server.stop(0);
        workers.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String path = exchange.getRequestURI().getPath();
            Integer fail = failStatus.get(path);
            if (fail != null) {
                byte[] body = ("sit-feat128-fault-" + fail).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/plain");
                exchange.sendResponseHeaders(fail, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
                return;
            }
            Long delay = delayMillis.get(path);
            if (delay != null) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            forward(exchange, path);
        } finally {
            exchange.close();
        }
    }

    private void forward(HttpExchange exchange, String path) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        String query = exchange.getRequestURI().getRawQuery();
        URI uri = URI.create(target + path + (query == null || query.isEmpty() ? "" : "?" + query));
        HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
        try {
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(10_000);
            connection.setReadTimeout(180_000);
            connection.setDoOutput(true);
            exchange.getRequestHeaders().forEach((key, values) -> {
                if (!skipHeader(key)) {
                    values.forEach(value -> connection.addRequestProperty(key, value));
                }
            });
            try (OutputStream out = connection.getOutputStream()) {
                out.write(body);
            }
            int status = connection.getResponseCode();
            byte[] response = readAll(connection, status);
            String rewrite = rewriteBodies.get(path);
            if (rewrite != null) {
                // 改写分支不复制上游响应头（长度头与替换体不符），只保 Content-Type
                response = rewrite.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
            } else {
                connection.getHeaderFields().forEach((key, values) -> {
                    if (key != null && !skipHeader(key)) {
                        values.forEach(value -> exchange.getResponseHeaders().add(key, value));
                    }
                });
            }
            exchange.sendResponseHeaders(status, response.length == 0 ? -1 : response.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(response);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static byte[] readAll(HttpURLConnection connection, int status) throws IOException {
        InputStream stream = null;
        try {
            stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
            if (stream == null) {
                return new byte[0];
            }
            return stream.readAllBytes();
        } finally {
            if (stream != null) {
                stream.close();
            }
        }
    }

    private static boolean skipHeader(String key) {
        String lower = key == null ? "" : key.toLowerCase(java.util.Locale.ROOT);
        return lower.equals("host") || lower.equals("content-length");
    }

    /** 预留给调用侧确认透传请求路径（调试输出用）。 */
    static List<String> pathOnly(URI uri) {
        return List.of(uri.getPath());
    }
}

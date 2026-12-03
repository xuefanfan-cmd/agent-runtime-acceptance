package com.huawei.ascend.sit.cases.integration.feat_dfx007;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * FEAT-DFX-007 FAQ 工作流 A2A 替身（Fixture，对齐 FRS-058 FaqStub 契约）。
 *
 * <p>AgentCard 发现（/.well-known/agent-card.json）+ message/send 应答：
 * 工具结果文本尾部携带 {"matched":true,"solutions":[...]} JSON——
 * solutions 含 text/web/image/deeplink 四形态 item（url 由 SUT adapter 补全），
 * 其中 type=web 的 item 携带 https url（FEAT-DFX-007 tool.* output 摘要的
 * url 计数键锚点，http url 计 0 字节）。请求 wire 捕获供出站文本断言。</p>
 */
final class Dfx007FaqStub implements AutoCloseable {

    static final ObjectMapper JSON = new ObjectMapper();

    private final HttpServer server;
    private final List<String> requestBodies = new ArrayList<>();
    private final AtomicInteger totalRequests = new AtomicInteger();

    Dfx007FaqStub() throws IOException {
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.createContext("/a2a", this::handleA2a);
        this.server.createContext("/.well-known", this::handleA2a);
        this.server.start();
    }

    String a2aUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a";
    }

    synchronized List<String> requestBodies() {
        return List.copyOf(requestBodies);
    }

    int totalRequests() {
        return totalRequests.get();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handleA2a(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().toString();
        if ("GET".equalsIgnoreCase(exchange.getRequestMethod())
                && (path.endsWith("/.well-known/agent-card.json")
                || path.endsWith("/.well-known/agent.json"))) {
            byte[] card = ("{\"name\":\"faq-workflow\",\"description\":\"FEAT-DFX-007 FAQ workflow stub\","
                    + "\"provider\":{\"organization\":\"sit-test\",\"url\":\"\"},\"version\":\"1.0.0\","
                    + "\"documentationUrl\":null,"
                    + "\"capabilities\":{\"streaming\":false,\"pushNotifications\":false,"
                    + "\"extendedAgentCard\":false,\"extensions\":[]},"
                    + "\"defaultInputModes\":[\"text\",\"text/plain\"],"
                    + "\"defaultOutputModes\":[\"text\",\"text/plain\"],"
                    + "\"skills\":[{\"id\":\"faq-retrieval\",\"name\":\"faq-retrieval\","
                    + "\"description\":\"text-only FAQ retrieval\",\"tags\":[],\"examples\":[],"
                    + "\"inputModes\":[\"text\",\"text/plain\"],"
                    + "\"outputModes\":[\"text\",\"text/plain\"],\"securityRequirements\":[]}],"
                    + "\"securitySchemes\":{},\"securityRequirements\":[],\"iconUrl\":null,"
                    + "\"supportedInterfaces\":[{\"protocolBinding\":\"JSONRPC\",\"url\":\""
                    + a2aUrl() + "\",\"tenant\":null,\"protocolVersion\":\"1.0\"}],"
                    + "\"signatures\":[],\"url\":\"" + a2aUrl()
                    + "\",\"preferredTransport\":\"JSONRPC\",\"additionalInterfaces\":[]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, card.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(card);
            }
            return;
        }
        byte[] bodyBytes;
        try (InputStream in = exchange.getRequestBody()) {
            bodyBytes = in.readAllBytes();
        }
        String body = new String(bodyBytes, StandardCharsets.UTF_8);
        totalRequests.incrementAndGet();
        synchronized (this) {
            requestBodies.add(body);
        }
        String rpcId = "unknown";
        try {
            rpcId = JSON.readTree(body).path("id").asText("unknown");
        } catch (IOException ignored) {
            // 非 JSON 请求体照常记录（出站 wire 断言用）
        }
        // 工具结果契约（multi-modal-FAQ-agent FaqPocSolutionRail）：主答复文本 + 尾部
        // matched/solutions JSON；type=web item 的 url 为 https（url 计数键、0 字节估算）
        String artifactText = "解决方案：请进入 我的-安全中心-账户安全 完成重置。"
                + "帮助页：https://bank.example.com/help/9527"
                + "{\"matched\":true,\"solutions\":["
                + "{\"type\":\"text\",\"title\":\"处理步骤\",\"content\":\"进入 我的-安全中心-账户安全，在账户安全页完成登录密码重置\"},"
                + "{\"type\":\"web\",\"title\":\"帮助页\",\"url\":\"https://bank.example.com/help/9527\"},"
                + "{\"type\":\"image\",\"title\":\"重置示意图\",\"url\":\"/static/faq/9527.png\"},"
                + "{\"type\":\"deeplink\",\"title\":\"安全中心页面\",\"url\":\"/#/page/security-center\"}]}";
        ObjectNode responseRoot = JSON.createObjectNode();
        responseRoot.put("jsonrpc", "2.0");
        responseRoot.put("id", rpcId);
        ObjectNode taskNode = responseRoot.putObject("result").putObject("task");
        taskNode.put("id", "faq-task-dfx007-" + requestBodies.size());
        taskNode.put("contextId", "ctx-faq-dfx007");
        ObjectNode statusNode = taskNode.putObject("status");
        statusNode.put("state", "TASK_STATE_COMPLETED");
        statusNode.put("timestamp", "2026-01-01T00:00:00Z");
        ObjectNode artifactNode = taskNode.putArray("artifacts").addObject();
        artifactNode.put("artifactId", "faq-art-dfx007-1");
        artifactNode.putArray("parts").addObject().put("text", artifactText);
        taskNode.putArray("history");
        byte[] payload = responseRoot.toString().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, payload.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(payload);
        }
    }
}

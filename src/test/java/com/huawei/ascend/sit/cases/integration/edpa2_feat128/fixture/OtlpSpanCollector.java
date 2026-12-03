/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

/**
 * 进程内受控 OTLP/HTTP traces 接收端（http/protobuf）。
 *
 * <p>FEAT-128 验收的观测通道断言核心：l1 的 OTel exporter 指向本接收端的随机端口，
 * 所有 span 推送被解析成 {@link SpanData} 供查询断言（span 名 / 属性 / 父子关系）。
 * 原始报文字节同步保留（S03 重投、离线 replay 用）。
 *
 * <p>wire 解析为手写 protobuf 最小解析（无 protobuf 依赖），模式同
 * {@code DaReflectionCostSupport.OtlpWire}（先例：FEAT-111 metrics 接收端）。
 * traces 解析路径：
 * <pre>
 * ExportTraceServiceRequest → ResourceSpans[1] → ScopeSpans[2] → Span[2]
 * Span{trace_id=1, span_id=2, parent_span_id=4, name=5,
 *      start_time_unix_nano=7(fixed64), end_time_unix_nano=8(fixed64),
 *      attributes=9, events=11, status=16}
 * KeyValue{key=1, value=2} → AnyValue{string=1, bool=2, int=3, double=4,
 *                                    array=5, kvlist=6, bytes=7}
 * Event{time=1, name=2, attributes=3}；Status{message=2, code=3}
 * </pre>
 *
 * <p>属性统一字符串化（bool→"true"/"false"，int→十进制，double→Java 默认，
 * array→逗号连接，kvlist→"k=v;"连接）——用例断言全部按字符串比对。
 *
 * <p><b>Langfuse 镜像（可选，env 门禁，服务器全量轮启用）</b>：设置
 * {@code FEAT128_MIRROR_URL} 且 {@code LANGFUSE_PUBLIC_KEY/SECRET_KEY} 齐备时，
 * 收到的每条 OTLP 原文报文会异步转发一份到该 Langfuse OTLP 入口（Basic auth），
 * 使 integration 层用例的观测数据同样实时落 Langfuse UI。断言通道不变
 * （仍以本地解析结果为准）；转发失败仅记 stderr、不影响断言与响应（SUT 视角
 * 接收端始终 200）。S12b（endpoint 指死端口）/S12a（开关关闭）类用例因无数据
 * 到达本接收端而自然无镜像，无需特判。重复推送（如 S03 重投）会产生平台侧
 * 重复行，属 Langfuse at-least-once 已登记语义（设计文档 §6.7）。
 */
public final class OtlpSpanCollector implements AutoCloseable {

    /** 一条已解析的 span（属性/事件已字符串化）。 */
    public record SpanData(
            String name,
            String traceId,
            String spanId,
            String parentSpanId,
            long startNanos,
            long endNanos,
            Map<String, String> attributes,
            List<EventData> events,
            int statusCode,
            String statusMessage) {

        /** 取属性值（缺失返回 null——断言方自行判空）。 */
        public String attr(String key) {
            return attributes.get(key);
        }
    }

    /** 一条 span 事件（如 exception 事件：name="exception" + exception.type/message 属性）。 */
    public record EventData(String name, Map<String, String> attributes) {

        public String attr(String key) {
            return attributes.get(key);
        }
    }

    /** 一次 OTLP 推送（时间 + 原始报文 + 解析出的 spans）。解析失败时 spans 为空但报文保留。 */
    public record Push(Instant receivedAt, byte[] rawBody, List<SpanData> spans) {
    }

    private final HttpServer server;

    private final List<Push> pushes = new CopyOnWriteArrayList<>();

    // ---------- Langfuse 镜像（env 门禁，类加载时读一次） ----------

    private static final String MIRROR_URL = env("FEAT128_MIRROR_URL");
    private static final String MIRROR_AUTH = mirrorAuth();
    private static final HttpClient MIRROR_HTTP = MIRROR_URL == null || MIRROR_AUTH == null ? null
            : HttpClient.newBuilder()
                    // 显式 HTTP/1.1：JDK HttpClient 默认 HTTP/2 在明文连接上发 h2c 升级，
                    // Langfuse web 容器对带 POST body 的升级请求直接断连（见 LangfuseOtlpProxy 同款注释）
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();

    private static String mirrorAuth() {
        if (MIRROR_URL == null) {
            return null;
        }
        String pk = env("LANGFUSE_PUBLIC_KEY");
        String sk = env("LANGFUSE_SECRET_KEY");
        if (pk == null || sk == null) {
            System.err.println("[feat128-mirror] FEAT128_MIRROR_URL set but "
                    + "LANGFUSE_PUBLIC_KEY/SECRET_KEY missing — mirror disabled");
            return null;
        }
        return "Basic " + Base64.getEncoder()
                .encodeToString((pk + ":" + sk).getBytes(StandardCharsets.UTF_8));
    }

    private static String env(String key) {
        String v = System.getenv(key);
        return v == null || v.isBlank() ? null : v;
    }

    /** 异步原文转发（fire-and-forget daemon 线程；失败仅记 stderr）。 */
    private static void mirrorToLangfuse(byte[] body) {
        if (MIRROR_HTTP == null || body == null || body.length == 0) {
            return;
        }
        Thread worker = new Thread(() -> {
            HttpRequest req = HttpRequest.newBuilder(URI.create(MIRROR_URL))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/x-protobuf")
                    .header("Authorization", MIRROR_AUTH)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build();
            try {
                MIRROR_HTTP.send(req, HttpResponse.BodyHandlers.discarding());
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                System.err.println("[feat128-mirror] forward to " + MIRROR_URL
                        + " failed (assertions unaffected): "
                        + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }, "feat128-otlp-mirror");
        worker.setDaemon(true);
        worker.start();
    }

    private OtlpSpanCollector() throws IOException {
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.createContext("/", exchange -> handle(exchange));
        this.server.start();
    }

    public static OtlpSpanCollector start() throws IOException {
        return new OtlpSpanCollector();
    }

    private void handle(HttpExchange exchange) throws IOException {
        byte[] bytes;
        try (InputStream in = exchange.getRequestBody()) {
            bytes = in.readAllBytes();
        }
        if (bytes.length > 0) {
            List<SpanData> spans;
            try {
                spans = Wire.parseSpans(bytes);
            } catch (Exception parseFailed) {
                // 解析失败保留空推送留痕，不让接收端异常拖垮 SUT 推送（先例同 OtlpReceiverServer）
                spans = List.of();
            }
            pushes.add(new Push(Instant.now(), bytes, spans));
            mirrorToLangfuse(bytes);
        }
        exchange.getResponseHeaders().set("Content-Type", "application/x-protobuf");
        exchange.sendResponseHeaders(200, -1);
        exchange.close();
    }

    /** OTEL_EXPORTER_OTLP_ENDPOINT 用（OTel SDK 会自动追加 /v1/traces）。 */
    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    // ---------- 查询 ----------

    public int pushCount() {
        return pushes.size();
    }

    /** 全部推送累计解析出的 spans（按到达顺序）。 */
    public List<SpanData> allSpans() {
        List<SpanData> out = new ArrayList<>();
        for (Push p : pushes) {
            out.addAll(p.spans());
        }
        return out;
    }

    public List<SpanData> spansByName(String name) {
        List<SpanData> out = new ArrayList<>();
        for (SpanData s : allSpans()) {
            if (s.name().equals(name)) {
                out.add(s);
            }
        }
        return out;
    }

    /** 名字与属性都匹配的 spans（属性断言主要入口）。 */
    public List<SpanData> find(String name, Predicate<Map<String, String>> attrMatch) {
        List<SpanData> out = new ArrayList<>();
        for (SpanData s : spansByName(name)) {
            if (attrMatch.test(s.attributes())) {
                out.add(s);
            }
        }
        return out;
    }

    /** 名字与属性都匹配的最新一条。 */
    public Optional<SpanData> latest(String name, Predicate<Map<String, String>> attrMatch) {
        List<SpanData> matched = find(name, attrMatch);
        return matched.isEmpty() ? Optional.empty() : Optional.of(matched.get(matched.size() - 1));
    }

    /** 轮询等待（500ms 间隔）匹配的 span 出现；超时抛 AssertionError 并附诊断摘要。 */
    public SpanData awaitSpan(String name, Predicate<Map<String, String>> attrMatch, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            Optional<SpanData> hit = latest(name, attrMatch);
            if (hit.isPresent()) {
                return hit.get();
            }
            Thread.sleep(500);
        }
        throw new AssertionError("span [" + name + "] with matching attributes not received within "
                + timeout + " — received " + pushCount() + " pushes, span names: " + spanNames());
    }

    /** 轮询等待指定名字的 span（不看属性）。 */
    public SpanData awaitSpan(String name, Duration timeout) throws InterruptedException {
        return awaitSpan(name, m -> true, timeout);
    }

    /** S12a 断言用：t 时刻之后是否没有再出现任何推送。 */
    public boolean noPushesSince(Instant t) {
        for (Push p : pushes) {
            if (p.receivedAt().isAfter(t)) {
                return false;
            }
        }
        return true;
    }

    /** 已收到的全部 span 名字去重列表（诊断用）。 */
    public List<String> spanNames() {
        return allSpans().stream().map(SpanData::name).distinct().toList();
    }

    /** S03 重投用：全部原始报文字节（按到达顺序）。 */
    public List<byte[]> requestBodies() {
        return pushes.stream().map(Push::rawBody).toList();
    }

    public byte[] lastRequestBody() {
        return pushes.isEmpty() ? null : pushes.get(pushes.size() - 1).rawBody();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    // ---------- protobuf wire 最小解析（无依赖） ----------

    static final class Wire {

        private Wire() {
        }

        static List<SpanData> parseSpans(byte[] data) {
            List<SpanData> out = new ArrayList<>();
            for (byte[] resourceSpans : messages(data, 1)) {
                for (byte[] scopeSpans : messages(resourceSpans, 2)) {
                    for (byte[] span : messages(scopeSpans, 2)) {
                        parseSpan(span, out);
                    }
                }
            }
            return out;
        }

        private static void parseSpan(byte[] span, List<SpanData> out) {
            byte[] traceId = null;
            byte[] spanId = null;
            byte[] parentId = null;
            String name = null;
            long start = 0;
            long end = 0;
            Map<String, String> attrs = new LinkedHashMap<>();
            List<EventData> events = new ArrayList<>();
            int statusCode = 0;
            String statusMessage = null;
            for (Field f : fields(span)) {
                if (f.wireType() != 2 && f.wireType() != 1) {
                    continue;
                }
                switch (f.number()) {
                    case 1 -> { if (f.wireType() == 2) traceId = f.value(); }
                    case 2 -> { if (f.wireType() == 2) spanId = f.value(); }
                    case 4 -> { if (f.wireType() == 2) parentId = f.value(); }
                    case 5 -> { if (f.wireType() == 2) name = utf8(f.value()); }
                    case 7 -> { if (f.wireType() == 1) start = f.fixed64(); }
                    case 8 -> { if (f.wireType() == 1) end = f.fixed64(); }
                    case 9 -> { if (f.wireType() == 2) parseKeyValue(f.value(), attrs); }
                    case 11 -> { if (f.wireType() == 2) parseEvent(f.value(), events); }
                    case 16 -> { if (f.wireType() == 2) statusMessage = parseStatus(f.value()); }
                    default -> { }
                }
            }
            out.add(new SpanData(
                    name != null ? name : "(unnamed)",
                    hex(traceId),
                    hex(spanId),
                    hexOrNull(parentId),
                    start,
                    end,
                    Map.copyOf(attrs),
                    List.copyOf(events),
                    statusCode,
                    statusMessage));
        }

        private static void parseEvent(byte[] event, List<EventData> out) {
            String name = null;
            Map<String, String> attrs = new LinkedHashMap<>();
            for (Field f : fields(event)) {
                if (f.number() == 2 && f.wireType() == 2) {
                    name = utf8(f.value());
                } else if (f.number() == 3 && f.wireType() == 2) {
                    parseKeyValue(f.value(), attrs);
                }
            }
            if (name != null) {
                out.add(new EventData(name, Map.copyOf(attrs)));
            }
        }

        /** Status{message=2, code=3}——只取 message（code 暂不参与断言）。 */
        private static String parseStatus(byte[] status) {
            for (Field f : fields(status)) {
                if (f.number() == 2 && f.wireType() == 2) {
                    return utf8(f.value());
                }
            }
            return null;
        }

        private static void parseKeyValue(byte[] keyValue, Map<String, String> attrs) {
            String key = null;
            String value = null;
            for (Field f : fields(keyValue)) {
                if (f.number() == 1 && f.wireType() == 2) {
                    key = utf8(f.value());
                } else if (f.number() == 2 && f.wireType() == 2) {
                    value = stringifyAnyValue(f.value());
                }
            }
            if (key != null && value != null) {
                attrs.put(key, value);
            }
        }

        /** AnyValue → 字符串（string/bool/int/double/array/kvlist 分支全覆盖）。 */
        private static String stringifyAnyValue(byte[] any) {
            for (Field f : fields(any)) {
                switch (f.number()) {
                    case 1 -> { if (f.wireType() == 2) return utf8(f.value()); }
                    case 2 -> { if (f.wireType() == 0) return String.valueOf(f.varint() != 0); }
                    case 3 -> { if (f.wireType() == 0) return Long.toString(f.varint()); }
                    case 4 -> { if (f.wireType() == 1) return Double.toString(f.fixed64AsDouble()); }
                    case 5 -> { if (f.wireType() == 2) return stringifyArray(f.value()); }
                    case 6 -> { if (f.wireType() == 2) return stringifyKvList(f.value()); }
                    case 7 -> { if (f.wireType() == 2) return hex(f.value()); }
                    default -> { }
                }
            }
            return "";
        }

        private static String stringifyArray(byte[] arrayValue) {
            // ArrayValue{values=1 repeated AnyValue}
            List<String> items = new ArrayList<>();
            for (byte[] any : messages(arrayValue, 1)) {
                items.add(stringifyAnyValue(any));
            }
            return String.join(",", items);
        }

        private static String stringifyKvList(byte[] kvList) {
            // KeyValueList{values=1 repeated KeyValue}
            Map<String, String> m = new LinkedHashMap<>();
            for (byte[] kv : messages(kvList, 1)) {
                parseKeyValue(kv, m);
            }
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, String> e : m.entrySet()) {
                if (sb.length() > 0) {
                    sb.append(';');
                }
                sb.append(e.getKey()).append('=').append(e.getValue());
            }
            return sb.toString();
        }

        private static String utf8(byte[] b) {
            return new String(b, StandardCharsets.UTF_8);
        }

        private static String hex(byte[] b) {
            return b == null ? "" : HexFormat.of().formatHex(b);
        }

        private static String hexOrNull(byte[] b) {
            return b == null || b.length == 0 ? null : HexFormat.of().formatHex(b);
        }

        record Field(int number, int wireType, byte[] value) {

            long fixed64() {
                long result = 0;
                for (int i = 7; i >= 0; i--) {
                    result = (result << 8) | (value[i] & 0xFFL);
                }
                return result;
            }

            double fixed64AsDouble() {
                return Double.longBitsToDouble(fixed64());
            }

            long varint() {
                long result = 0;
                int shift = 0;
                for (byte b : value) {
                    result |= (long) (b & 0x7F) << shift;
                    if ((b & 0x80) == 0) {
                        break;
                    }
                    shift += 7;
                }
                return result;
            }
        }

        /** 顺序读取一个 length-delimited 缓冲内的全部字段（wire0 也捕获原始字节）。 */
        static List<Field> fields(byte[] buffer) {
            List<Field> out = new ArrayList<>();
            int pos = 0;
            while (pos < buffer.length) {
                int[] tag = readVarint(buffer, pos);
                pos = tag[1];
                int number = tag[0] >>> 3;
                int wireType = tag[0] & 0x7;
                if (wireType == 0) {
                    int[] v = readVarint(buffer, pos);
                    out.add(new Field(number, 0, Arrays.copyOfRange(buffer, pos, v[1])));
                    pos = v[1];
                } else if (wireType == 1) {
                    if (pos + 8 > buffer.length) {
                        break;
                    }
                    out.add(new Field(number, 1, Arrays.copyOfRange(buffer, pos, pos + 8)));
                    pos += 8;
                } else if (wireType == 5) {
                    if (pos + 4 > buffer.length) {
                        break;
                    }
                    out.add(new Field(number, 5, Arrays.copyOfRange(buffer, pos, pos + 4)));
                    pos += 4;
                } else if (wireType == 2) {
                    int[] len = readVarint(buffer, pos);
                    pos = len[1];
                    if (pos + len[0] > buffer.length) {
                        break;
                    }
                    out.add(new Field(number, 2, Arrays.copyOfRange(buffer, pos, pos + len[0])));
                    pos += len[0];
                } else {
                    break;
                }
            }
            return out;
        }

        /** 抽取指定编号的全部 length-delimited 子消息。 */
        static List<byte[]> messages(byte[] buffer, int fieldNumber) {
            List<byte[]> out = new ArrayList<>();
            for (Field field : fields(buffer)) {
                if (field.number() == fieldNumber && field.wireType() == 2) {
                    out.add(field.value());
                }
            }
            return out;
        }

        private static int[] readVarint(byte[] buffer, int pos) {
            int result = 0;
            int shift = 0;
            while (pos < buffer.length) {
                byte b = buffer[pos++];
                result |= (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    break;
                }
                shift += 7;
                if (shift > 35) {
                    break;
                }
            }
            return new int[] {result, pos};
        }
    }
}

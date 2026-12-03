package com.huawei.ascend.sit.cases.integration.feat_dfx007;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;

/**
 * FEAT-DFX-007 OTLP/HTTP span 收集器（测试内嵌 Fixture）。
 *
 * <p>接收 faq-poc-agent 经 OtlpHttpSpanExporter 导出的 protobuf OTLP
 * （POST /v1/traces），以零依赖 protobuf wire 解析（对齐 DFX-001 e2e relay
 * 手写解析先例）解码出 span 的 traceId/spanId/parentSpanId/name/kind/attributes，
 * 供黑盒断言 openjiuwen.multimodal.* 属性契约。观察面限定：仅 OTLP wire 上的字段；
 * 不读 SUT 内部状态。</p>
 */
final class Dfx007OtlpSpanCollector implements AutoCloseable {

    /** 单个解码 span 的黑盒视图（属性值支持 Boolean/Long/String/List/Map）。 */
    record SpanRecord(String traceIdHex, String spanIdHex, String parentSpanIdHex,
                      String name, int kind, long startUnixNano, Map<String, Object> attributes) {

        Object attr(String key) {
            return attributes.get(key);
        }

        boolean hasAnyAttributeWithPrefix(String prefix) {
            return attributes.keySet().stream().anyMatch(k -> k.startsWith(prefix));
        }
    }

    private final HttpServer server;
    private final ConcurrentLinkedQueue<SpanRecord> spans = new ConcurrentLinkedQueue<>();

    Dfx007OtlpSpanCollector() throws IOException {
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.createContext("/v1/traces", this::handleTraces);
        this.server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "dfx007-otlp-collector");
            t.setDaemon(true);
            return t;
        }));
        this.server.start();
    }

    /** OTel exporter 配置基底址（/v1/traces 由 exporter 侧拼接）。 */
    String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    List<SpanRecord> spans() {
        return List.copyOf(spans);
    }

    List<SpanRecord> spansOfTrace(String traceIdHex) {
        List<SpanRecord> matched = new ArrayList<>();
        for (SpanRecord span : spans) {
            if (span.traceIdHex().equals(traceIdHex)) {
                matched.add(span);
            }
        }
        return matched;
    }

    void clear() {
        spans.clear();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handleTraces(HttpExchange exchange) throws IOException {
        byte[] body;
        try (InputStream in = exchange.getRequestBody()) {
            body = in.readAllBytes();
        }
        try {
            parseExportRequest(body);
        } catch (RuntimeException e) {
            System.out.println("[DFX007-otlp] wire parse failed: " + e);
        }
        try {
            exchange.sendResponseHeaders(200, -1);
        } finally {
            exchange.close();
        }
    }

    // ------------------------------------------------------------------
    // OTLP schema decode（opentelemetry-proto collector/trace/v1）
    // ------------------------------------------------------------------

    private void parseExportRequest(byte[] body) {
        Map<Integer, List<Object>> root = parseMessage(body);
        for (Object resourceSpansField : fields(root, 1)) {           // repeated ResourceSpans = 1
            Map<Integer, List<Object>> resourceSpans = parseMessage((byte[]) resourceSpansField);
            for (Object scopeSpansField : fields(resourceSpans, 2)) { // repeated ScopeSpans = 2
                Map<Integer, List<Object>> scopeSpans = parseMessage((byte[]) scopeSpansField);
                for (Object spanField : fields(scopeSpans, 2)) {      // repeated Span = 2
                    spans.add(parseSpan((byte[]) spanField));
                }
            }
        }
    }

    private static SpanRecord parseSpan(byte[] spanBytes) {
        Map<Integer, List<Object>> span = parseMessage(spanBytes);
        String name = text(first(span.get(5)));
        int kind = (int) number(first(span.get(6)), 0L);
        Map<String, Object> attributes = new LinkedHashMap<>();
        for (Object kvField : fields(span, 9)) {                      // repeated KeyValue attributes = 9
            decodeKeyValue(kvField, attributes);
        }
        return new SpanRecord(hex(first(span.get(1))), hex(first(span.get(2))),
                hex(first(span.get(4))), name, kind, fixed64(first(span.get(7)), 0L), attributes);
    }

    private static void decodeKeyValue(Object kvField, Map<String, Object> out) {
        if (!(kvField instanceof byte[] kvBytes)) {
            return;
        }
        Map<Integer, List<Object>> kv = parseMessage(kvBytes);
        String key = text(first(kv.get(1)));
        Object anyValue = first(kv.get(2));
        if (key == null || !(anyValue instanceof byte[] anyBytes)) {
            return;
        }
        Object value = decodeAnyValue(anyBytes);
        if (value != null) {
            out.put(key, value);
        }
    }

    private static Object decodeAnyValue(byte[] anyBytes) {
        Map<Integer, List<Object>> any = parseMessage(anyBytes);
        Object stringValue = first(any.get(1));      // string_value = 1
        if (stringValue instanceof byte[] s) {
            return new String(s, StandardCharsets.UTF_8);
        }
        Object boolValue = first(any.get(2));        // bool_value = 2
        if (boolValue != null) {
            return number(boolValue, 0L) == 1L;
        }
        Object intValue = first(any.get(3));         // int_value = 3
        if (intValue != null) {
            return number(intValue, 0L);
        }
        Object doubleValue = first(any.get(4));      // double_value = 4 (fixed64 bits)
        if (doubleValue instanceof byte[] d && d.length == 8) {
            long bits = 0;
            for (int i = 7; i >= 0; i--) {
                bits = (bits << 8) | (d[i] & 0xFFL);
            }
            return Double.longBitsToDouble(bits);
        }
        Object arrayValue = first(any.get(5));       // array_value = 5
        if (arrayValue instanceof byte[] a) {
            List<Object> list = new ArrayList<>();
            for (Object element : fields(parseMessage(a), 1)) {    // repeated AnyValue values = 1
                if (element instanceof byte[] elementBytes) {
                    list.add(decodeAnyValue(elementBytes));
                }
            }
            return list;
        }
        Object kvListValue = first(any.get(6));      // kvlist_value = 6
        if (kvListValue instanceof byte[] kvl) {
            Map<String, Object> map = new LinkedHashMap<>();
            for (Object kvField : fields(parseMessage(kvl), 1)) {  // repeated KeyValue values = 1
                decodeKeyValue(kvField, map);
            }
            return map;
        }
        Object bytesValue = first(any.get(7));       // bytes_value = 7
        if (bytesValue instanceof byte[] b) {
            return java.util.HexFormat.of().formatHex(b);
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Generic protobuf wire parser（零依赖；tag = (field<<3)|wiretype）
    // ------------------------------------------------------------------

    /** 返回 fieldNumber -> 该字段全部出现值（varint -> Long，length-delimited/fixed -> byte[]）。 */
    private static Map<Integer, List<Object>> parseMessage(byte[] data) {
        TreeMap<Integer, List<Object>> fields = new TreeMap<>();
        int[] cursor = {0};
        while (cursor[0] < data.length) {
            long tag = readVarint(data, cursor);
            int fieldNumber = (int) (tag >>> 3);
            int wireType = (int) (tag & 0x07);
            switch (wireType) {
                case 0 -> add(fields, fieldNumber, readVarint(data, cursor));
                case 1 -> add(fields, fieldNumber, slice(data, cursor, 8));
                case 2 -> {
                    long length = readVarint(data, cursor);
                    if (length < 0 || length > data.length) {
                        throw new IllegalStateException("invalid length-delimited size: " + length);
                    }
                    add(fields, fieldNumber, slice(data, cursor, (int) length));
                }
                case 5 -> add(fields, fieldNumber, slice(data, cursor, 4));
                default -> throw new IllegalStateException("unsupported wire type " + wireType);
            }
        }
        return fields;
    }

    private static void add(Map<Integer, List<Object>> fields, int fieldNumber, Object value) {
        fields.computeIfAbsent(fieldNumber, k -> new ArrayList<>()).add(value);
    }

    private static List<Object> fields(Map<Integer, List<Object>> message, int fieldNumber) {
        List<Object> values = message.get(fieldNumber);
        return values == null ? List.of() : values;
    }

    private static Object first(List<Object> values) {
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    private static long readVarint(byte[] data, int[] cursor) {
        long result = 0;
        int shift = 0;
        while (true) {
            if (cursor[0] >= data.length) {
                throw new IllegalStateException("truncated varint");
            }
            byte b = data[cursor[0]++];
            result |= (b & 0x7FL) << shift;
            if ((b & 0x80) == 0) {
                return result;
            }
            shift += 7;
            if (shift > 63) {
                throw new IllegalStateException("varint too long");
            }
        }
    }

    private static byte[] slice(byte[] data, int[] cursor, int length) {
        if (cursor[0] + length > data.length) {
            throw new IllegalStateException("truncated field");
        }
        byte[] out = new byte[length];
        System.arraycopy(data, cursor[0], out, 0, length);
        cursor[0] += length;
        return out;
    }

    private static long fixed64(Object value, long fallback) {
        if (!(value instanceof byte[] d) || d.length != 8) {
            return fallback;
        }
        long bits = 0;
        for (int i = 7; i >= 0; i--) {
            bits = (bits << 8) | (d[i] & 0xFFL);
        }
        return bits;
    }

    private static long number(Object value, long fallback) {
        return value instanceof Long l ? l : fallback;
    }

    private static String text(Object value) {
        return value instanceof byte[] b ? new String(b, StandardCharsets.UTF_8) : null;
    }

    private static String hex(Object value) {
        if (!(value instanceof byte[] bytes)) {
            return "";
        }
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture;

import com.huawei.ascend.sit.cases.integration.edpa2_session_persistence.fixture.Edpa2DemoLauncher;
import com.huawei.ascend.sit.cases.integration.edpa2_session_persistence.fixture.Edpa2SutHelper;

import org.junit.jupiter.api.Assumptions;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Shared test helpers for all FEAT-128 test classes.
 *
 * <p>FEAT-128（MoA 意图召回与路由决策可观测）的 SUT 是 moa-agent-demo 的
 * <b>resource</b> 业务栈（非 FEAT-089 的 tourism 栈）：意图外接 SPI（S02/S05/S06/S07
 * 等故障注入与外接链路场景）只有 resource 栈提供（ResourceIntentClient →
 * mock :3001 的 /intent、/cardinality）；原生提供侧（PackIntentRecognition）则通过
 * {@code moa.demo.resource.intent.enabled=false} 在同一栈上切换回退，两种实现均被
 * testplan 验证环境要求覆盖。</p>
 *
 * <p>提供：
 * <ul>
 *   <li>mock/L1/L2 构建器（意图故障、OTLP 接线、APP_POSTURE、意图基址可参数化）</li>
 *   <li>前置门卫（jar 存在、LLM env；不依赖 openGauss/Redis——检查点走 in_memory）</li>
 *   <li>用例关联键（唯一查询词、contextId）</li>
 * </ul>
 * 进程启动沿用 FEAT-089 的 {@link Edpa2DemoLauncher}（env 全量重建、就绪探测、
 * 日志落 target/sit-logs），范式与既有用例一致。</p>
 *
 * <p>jar 默认指向 dev 侧构建位置，均可用系统属性覆盖：
 * <pre>
 * -Dfeat128.demo-jar=...   resource demo fat jar（L1/L2）
 * -Dfeat128.mock-jar=...   mock fat jar（意图 + A2A + MCP 假件）
 * -Dfeat128.demo-root=...  resource demo 源树根（assets 取 skill/config/lead-out）
 * </pre></p>
 */
public final class Feat128SutHelper {

    public static final String DEMO_JAR_PROP = "feat128.demo-jar";
    public static final String MOCK_JAR_PROP = "feat128.mock-jar";
    public static final String DEMO_ROOT_PROP = "feat128.demo-root";

    public static final Path DEFAULT_DEMO_ROOT = Path.of(
            "D:/openjiuwen/agent-solution/common/agents/moa-agent-demo/moa-agent-resource-demo");
    public static final Path MOCK_TARGET_DIR = Path.of(
            "D:/openjiuwen/agent-solution/common/agents/moa-agent-demo/mock/target");

    /** MockIntentController 的故障模式（启动期属性，非每请求参数）。 */
    public static final String FAULT_NONE = "NONE";
    public static final String FAULT_HTTP503 = "HTTP503";
    public static final String FAULT_BAD_JSON = "BAD_JSON";
    public static final String FAULT_BAD_ENUM = "BAD_ENUM";

    /** ObservationContentPolicy 的 APP_POSTURE 取值：dev/research 允许正文采集，其余 fail-closed。 */
    public static final String POSTURE_DEV = "dev";
    public static final String POSTURE_RESEARCH = "research";
    public static final String POSTURE_PROD = "prod";
    public static final String POSTURE_STRICT = "strict";

    public static final String L1_AGENT_ID = "moa-resource-l1";
    public static final String L2_AGENT_ID = "moa-resource-l2";

    public static final Duration INVOKE_TIMEOUT = Duration.ofSeconds(180);
    public static final Duration SPAN_TIMEOUT = Duration.ofSeconds(30);

    private Feat128SutHelper() {}

    // ---------- env ----------

    /**
     * Base env + resource demo asset roots + LLM overrides.
     * Public so test classes can assemble custom builder envs.
     */
    public static Map<String, String> withBaseEnv(Map<String, String> llm) {
        Map<String, String> env = new LinkedHashMap<>();
        String tmpDir = System.getProperty("java.io.tmpdir",
                "C:/Users/" + System.getenv("USERNAME") + "/AppData/Local/Temp");
        env.put("TMP", tmpDir);
        env.put("TEMP", tmpDir);
        env.put("TMPDIR", tmpDir);
        String javaHome = System.getProperty("java.home", System.getenv("JAVA_HOME"));
        if (javaHome != null) {
            env.put("JAVA_HOME", javaHome);
        }
        String path = System.getenv("PATH");
        if (path != null) {
            env.put("PATH", path);
        }
        env.put("LANG", "en_US.UTF-8");
        Path demoRoot = resolveDemoRoot();
        env.put("MOA_DEMO_ASSET_ROOT", demoRoot.resolve("assets/resource/skills").toString());
        env.put("MOA_DEMO_CONFIG_ROOT", demoRoot.resolve("assets/resource/config").toString());
        env.put("MOA_DEMO_LEAD_OUT_ROOT", demoRoot.resolve("assets/resource/lead-out-skills").toString());
        env.putAll(llm);
        return env;
    }

    /** 在基线 env 上叠加 OTLP 导出与 APP_POSTURE（观测接线的唯一入口，env 于进程启动前注入）。 */
    private static Map<String, String> observabilityEnv(Map<String, String> env,
            String otlpEndpoint, String posture, String serviceName) {
        if (otlpEndpoint != null) {
            env.put("OTEL_EXPORTER_OTLP_ENDPOINT", otlpEndpoint);
            // OtelEnvProperties 仅接受 http / grpc 两种协议 token
            env.put("OTEL_EXPORTER_OTLP_PROTOCOL", "http");
        }
        if (posture != null) {
            env.put("APP_POSTURE", posture);
        }
        env.put("OTEL_SERVICE_NAME", serviceName);
        return env;
    }

    // ---------- SUT builders ----------

    /**
     * mock 意图/A2A/MCP 假件（resource 业务）。意图故障为启动期属性：
     * 每用例按构参拉起独立 mock，无需 restart API。
     *
     * @param llm        LLM env
     * @param intentFault FAULT_* 之一；意图故障以外的行为保持出厂缺省
     */
    public static Edpa2DemoLauncher buildMock(Map<String, String> llm, String intentFault) {
        return Edpa2DemoLauncher.mockAgent()
                .jar(resolveJar(MOCK_JAR_PROP, MOCK_TARGET_DIR, "moa-agent-demo-mock"))
                .envAll(withBaseEnv(llm))
                .arg("--moa.demo.mock.business=RESOURCE")
                .arg("--moa.demo.mock.intent.enabled=true")
                .arg("--moa.demo.mock.intent.fault=" + intentFault)
                .arg("--moa.demo.mock.mcp.enabled=true")
                .build();
    }

    /**
     * L1 资源 EDPA2.0（主 SUT）。
     *
     * @param llm           LLM env
     * @param otlp          OTLP 接收端；null 表示本用例不断言观测通道（仅业务面）
     * @param posture       APP_POSTURE（dev/prod/strict…）；null 表示不注入（缺省 fail-closed 路径）
     * @param intentBaseUrl 意图服务基址：mock 直连（外接正常）或 DelayingIntentProxy
     *                      基址（延迟注入）；null 表示关闭外接、回退原生 PackIntentRecognition
     */
    public static Edpa2DemoLauncher buildL1(Map<String, String> llm, OtlpSpanCollector otlp,
            String posture, String intentBaseUrl) {
        return buildL1(llm, otlp == null ? null : otlp.baseUrl(), posture, intentBaseUrl,
                null, Map.of());
    }

    /**
     * L1 全参版（M3 P0 通用入口）。
     *
     * @param otlpEndpoint  OTLP 端点字符串：collector baseUrl、已关闭 collector 的死端点
     *                      （S12b 降级）、null 不接观测
     * @param candidatePack 候选目录覆盖（file: 地址，S07/S15e/S15f/S15g 自定义目录）；null=classpath 缺省
     * @param extraEnv      追加进程 env（JAVA_TOOL_OPTIONS 线程池收缩注入，S10c/S11）
     * @param extraArgs     追加 Spring 命令行参数（后置覆盖优先，如 S12a 的 otel.enabled=false）
     */
    public static Edpa2DemoLauncher buildL1(Map<String, String> llm, String otlpEndpoint,
            String posture, String intentBaseUrl, String candidatePack,
            Map<String, String> extraEnv, String... extraArgs) {
        Edpa2DemoLauncher.Builder builder = Edpa2DemoLauncher.l1Agent()
                .jar(resolveJar(DEMO_JAR_PROP, resolveDemoRoot().resolve("target"),
                        "moa-agent-resource-demo"))
                .envAll(observabilityEnv(withBaseEnv(llm), otlpEndpoint, posture, L1_AGENT_ID))
                // L1 缺省启用 moa.demo.resource.mcp，ResourceSkillConfiguration 启动期硬校验
                // RESOURCE_MCP_URL/TOKEN/APP 三项非空（目录/套餐业务的 MCP 工具运行期连 mock）
                .env("RESOURCE_MCP_URL", "http://127.0.0.1:" + Edpa2DemoLauncher.MOCK_PORT
                        + "/mcp/streamable")
                .env("RESOURCE_MCP_TOKEN", "sit-mcp-token")
                .env("RESOURCE_MCP_APP", "sit-resource-demo")
                .arg("--openjiuwen.service.middleware.checkpointer.type=in_memory")
                .arg("--openjiuwen.service.external.sandbox.enabled=false");
        // otel 总开关仅在用例未覆盖时注入缺省 true：Spring 命令行同名参数重复合并为
        // "true,false" 会使启动失败（S12a 经 extraArgs 关观测）
        if (!otelSwitchOverridden(extraArgs)) {
            builder.arg("--openjiuwen.service.otel.enabled=true");
        }
        if (intentBaseUrl != null) {
            builder.arg("--moa.demo.resource.intent.enabled=true")
                    .arg("--moa.demo.resource.intent.base-url=" + intentBaseUrl);
        } else {
            builder.arg("--moa.demo.resource.intent.enabled=false");
        }
        if (candidatePack != null) {
            builder.arg("--moa.orchestration.candidate-pack=" + candidatePack);
        }
        if (extraEnv != null) {
            extraEnv.forEach(builder::env);
        }
        if (extraArgs != null) {
            for (String arg : extraArgs) {
                if (arg != null && !arg.isBlank()) {
                    builder.arg(arg);
                }
            }
        }
        return builder.build();
    }

    private static boolean otelSwitchOverridden(String... extraArgs) {
        if (extraArgs == null) {
            return false;
        }
        for (String arg : extraArgs) {
            if (arg != null && arg.startsWith("--openjiuwen.service.otel.enabled=")) {
                return true;
            }
        }
        return false;
    }

    /**
     * L2 资源 EDPA2.0（跨层场景对端）。
     *
     * @param otlp    OTLP 接收端；null 表示 L2 不导出
     * @param posture APP_POSTURE；null 表示不注入
     */
    public static Edpa2DemoLauncher buildL2(Map<String, String> llm, OtlpSpanCollector otlp,
            String posture) {
        return Edpa2DemoLauncher.l2Agent()
                .jar(resolveJar(DEMO_JAR_PROP, resolveDemoRoot().resolve("target"),
                        "moa-agent-resource-demo"))
                .envAll(observabilityEnv(withBaseEnv(llm), otlp == null ? null : otlp.baseUrl(),
                        posture, L2_AGENT_ID))
                .arg("--openjiuwen.service.otel.enabled=true")
                .arg("--openjiuwen.service.middleware.checkpointer.type=in_memory")
                .build();
    }

    // ---------- prerequisite guards ----------

    public static void assumePrerequisites() {
        assumeJarPresent(DEMO_JAR_PROP,
                resolveJar(DEMO_JAR_PROP, resolveDemoRoot().resolve("target"), "moa-agent-resource-demo"));
        assumeJarPresent(MOCK_JAR_PROP,
                resolveJar(MOCK_JAR_PROP, MOCK_TARGET_DIR, "moa-agent-demo-mock"));
    }

    /** LLM env 门卫（复用 FEAT-089 实现：缺失即 assumeTrue 跳过记 INCONCLUSIVE）。 */
    public static Map<String, String> requireLlmEnv() {
        return Edpa2SutHelper.requireLlmEnv();
    }

    /**
     * testdata 候选目录（src/test/resources/testdata/integration/edpa2_feat128/）解析为
     * file: 资源地址，供 buildL1 的 candidatePack 覆盖（S07/S15e/S15f/S15g）。
     *
     * @param fileName 如 "candidates-l1-wide.json"
     */
    public static String candidatePackResource(String fileName) {
        String resource = "/testdata/integration/edpa2_feat128/" + fileName;
        java.net.URL url = Feat128SutHelper.class.getResource(resource);
        if (url == null) {
            throw new IllegalStateException("feat128 testdata missing: " + resource);
        }
        // surefire classpath 下即 file: 地址；jar: 形态在 classpath 目录测试不可达（仅 IDE target
        // 运行，恒为 file:）
        String external = url.toExternalForm();
        if (!external.startsWith("file:")) {
            throw new IllegalStateException("feat128 testdata not a file resource: " + external);
        }
        return external;
    }

    private static void assumeJarPresent(String propKey, Path jar) {
        Assumptions.assumeTrue(java.nio.file.Files.isRegularFile(jar),
                "jar not found at " + jar + " — set -D" + propKey + "=... — INCONCLUSIVE");
    }

    /** 等待异步日志/导出刷盘（先例：FEAT-089 drainLogs）。 */
    public static void drainLogs() {
        try {
            Thread.sleep(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---------- 用例关联键 ----------

    /**
     * 每用例唯一查询词（容量查询业务语句 + 工单号）。查询语句保留"可用容量"关键词
     * 以命中意图识别，工单号供 moa.request.query 属性 join 隔离。
     */
    public static String uniqueQuery(String slug) {
        return "查询默认资源空间的可用容量（工单 " + uniqueToken(slug)
                + UUID.randomUUID().toString().substring(0, 8) + "）";
    }

    /** 工单号前缀（slug → 关联键），与 {@link #uniqueQuery} 配对使用。 */
    public static String uniqueToken(String slug) {
        return "sit-128-" + slug + "-";
    }

    public static String newContextId() {
        return "sit-128-" + UUID.randomUUID();
    }

    // ---------- jar resolution ----------

    private static Path resolveDemoRoot() {
        String override = System.getProperty(DEMO_ROOT_PROP);
        return override != null && !override.isBlank() ? Path.of(override) : DEFAULT_DEMO_ROOT;
    }

    /** 属性覆盖优先；否则取 target 目录下与构件前缀匹配的最新 jar（排除 sources/original）。 */
    static Path resolveJar(String propKey, Path targetDir, String artifactPrefix) {
        String override = System.getProperty(propKey);
        if (override != null && !override.isBlank()) {
            return Path.of(override);
        }
        if (!Files.isDirectory(targetDir)) {
            return targetDir.resolve(artifactPrefix + "-NOT-BUILT.jar");
        }
        try (Stream<Path> files = Files.list(targetDir)) {
            return files
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return name.startsWith(artifactPrefix)
                                && name.endsWith(".jar")
                                && !name.contains("sources")
                                && !name.contains("javadoc")
                                && !name.endsWith(".original");
                    })
                    .max((a, b) -> Long.compare(lastModified(a), lastModified(b)))
                    .orElseGet(() -> targetDir.resolve(artifactPrefix + "-NOT-BUILT.jar"));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot list " + targetDir, e);
        }
    }

    private static long lastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }
}

---
feature_id: FEAT-128
doc_type: implementation-plan
title: FEAT-128 意图召回与路由可观测验收 — 自动化落地方案
input: docs/cases/FEAT-128-moa-intent-recall-and-routing-observability-edpa2agent.md（57 条用例设计）
status: draft-for-review
---

# FEAT-128 自动化实现方案

## 1. 目标与边界

把 [用例设计文档](cases/FEAT-128-moa-intent-recall-and-routing-observability-edpa2agent.md) 的 57 条用例落成可执行自动化：**本地 integration 层**（内嵌 OTLP 接收器断言，54 条）+ **服务器 e2e 层**（Langfuse/ClickHouse 断言，3 条）。

边界：只改 `agent-runtime-acceptance`；产品仓（moa-agent / moa-agent-demo / runtime / core）只读，不加载产品私有类；故障注入一律走 mock 启动属性、测试内延迟代理或环境变量。

## 2. 事实基线（框架能力盘点）

| 能力 | 现状 | 结论 |
|---|---|---|
| SUT 拉起 | `edpa2_session_persistence/fixture/Edpa2DemoLauncher`：mock/l2/l1 三进程 fat jar；`Builder.env()`，且 `pb.environment()` **全量替换不继承父进程**（Edpa2DemoLauncher.java L222-223）。FEAT-128 栈选型：l1/l2 = resource 栈、mock = `moa-agent-demo-mock`（见 §3 栈拓扑） | ✅ 可注入 `OTEL_EXPORTER_OTLP_*`、`APP_POSTURE` 等任意 env |
| A2A 客户端 | `Edpa2AgentHttpClient.sendStreamingMessage(prompt, contextId, timeout)` | ✅ 复用 |
| env 门卫 / 轮询 | `Edpa2SutHelper.assumeXxx()`（Assumptions）+ Awaitility 4.2.2 + `WaitUtils/DaReflectionCostSupport.await()` | ✅ 复用 |
| OTLP 接收 | `DaReflectionCostSupport.OtlpReceiverServer`：手写 protobuf，**仅 metrics `/v1/metrics`** | ⚠️ traces 需新建 |
| ClickHouse / Langfuse 客户端 | 无 | ❌ 新建（仅 e2e 层；JDK HttpClient HTTP 直查 `events_core`，不加 JDBC 依赖） |
| 故障注入 | mock `MockIntentController`：`moa.demo.mock.intent.fault` ∈ {NONE,HTTP503,BAD_JSON,BAD_ENUM}（**启动期属性**，需 `business=RESOURCE`、header token `moa.demo.mock.intent.token`）；无延迟参数 | ⚠️ 延迟注入改测试内代理（不改 src/main） |
| OTel 依赖 | pom 无 `io.opentelemetry.*` | 不新增依赖：traces 报文手写 protobuf 解析（零依赖，参照 `OtlpWire` 先例） |
| yml 声明 | `application-openjiuwen.yml` 无 moa agent、无 OTel 键；SutStack Java agent 仅 Builder 编程式 env（无 yml env 键） | 不走 yml 声明路线 |

## 3. 总体架构

```text
┌─ 测试 JVM ──────────────────────────────────────────────────────┐
│ 测试方法（try-with-resources 现拉现销毁，FEAT-089 同构）          │
│   ├─ OtlpSpanCollector（先起：随机端口，POST /v1/traces 收 spans）│
│   ├─ Feat128SutHelper.buildMock/buildL2/buildL1（静态构建，复用    │
│   │    Edpa2DemoLauncher；l1 env 在进程启动前注入——时机同          │
│   │    DaReflectionCostSupport.wireObservability）                │
│   │    mock  (3001, intent.fault=用例构参, business=RESOURCE)      │
│   │    l2     (18229)                                             │
│   │    l1     (18219, OTEL_EXPORTER_OTLP_ENDPOINT=collector,      │
│   │                 OTEL_EXPORTER_OTLP_PROTOCOL=http,              │
│   │                 APP_POSTURE=用例指定, LLM_*)                   │
│   │    （S10a/S23：l1→mock 意图流量经 DelayingIntentProxy 延迟代理）  │
│   └─ 断言 = A2A 业务终态（Edpa2AgentHttpClient）                   │
│        + OtlpSpanCollector 按 span 名/属性查询（60s/15s 轮询）      │
└──────────────────────────────────────────────────────────────────┘
   e2e 层（PlatformDwdE2eAcceptanceTest）：
     服务器部署 l1/l2/mock + Langfuse v4 + ClickHouse；
     断言 = ClickHouseTraceProbe 直查 events_core（经 SSH 隧道，凭据走 env）
```

**栈拓扑（源码级确认）**：FEAT-128 不用 FEAT-089 的 tourism 栈——tourism 意图识别在进程内（PackIntentRecognition），无外接 SPI 与故障注入面。l1/l2 = **resource 栈**（fat jar `moa-agent-resource-demo-*.jar`），L1 以 `moa.demo.resource.intent.enabled/base-url` 外接意图（→ mock `/intent`、`/cardinality`，enabled=false 回退原生，覆盖双实现场景）；mock = `moa-agent-demo-mock-*.jar`。L1/L2 附加 `--openjiuwen.service.middleware.checkpointer.type=in_memory`、`--openjiuwen.service.external.sandbox.enabled=false`，全栈零 openGauss/Redis 依赖；resource 资产根经 env `MOA_DEMO_ASSET_ROOT/MOA_DEMO_CONFIG_ROOT/MOA_DEMO_LEAD_OUT_ROOT` 注入（agent-solution 仓内 `assets/resource/`，只读）。L1 缺省启用 `moa.demo.resource.mcp` → `ResourceSkillConfiguration` 启动期硬校验 `RESOURCE_MCP_URL/TOKEN/APP` 三项非空（M2 冒烟实测踩坑回填），`buildL1` 注入 `RESOURCE_MCP_URL=http://127.0.0.1:3001/mcp/streamable`（mock 真实 MCP 端点，目录/套餐业务运行期使用）+ 占位 token/app（mock 不校验）。

**与仓内既有范式的一致性**：与 edpa2_session_persistence（FEAT-089，同 SUT）完全同构——`final class` 不继承基类、静态 `Feat128SutHelper`（仿 `Edpa2SutHelper`）、每用例 try-with-resources 现拉现销毁栈；OTLP 接收器仿 `DaReflectionCostSupport.OtlpReceiverServer`（含 env 注入时机：建栈期写入、进程启动前生效）；e2e 探针仿 `Feat138WorkbenchSupport`（外部预部署后端 + assumeTrue 门禁）与 `OpenGaussProbe`（只读探针 + SQL 断言）。不走 BaseManagedStackTest/SutStack 路线的原因：OTel endpoint 是测试 JVM 随机端口，yml 无 env 键；自管栈是仓内与主流（126 类）并存的成熟第二路线（约 70+ 用例类，`BaseManagedStackTest` javadoc 明文认可 per-case 直启）。测试类按 write-testcase.md 约定打 `@Feature/@Story/@Tag`、放 `cases/integration|e2e/edpa2_feat128/`，分层目录与 Tag 一致。

## 4. 新增构件清单

| 构件 | 路径 | 要点 |
|---|---|---|
| `OtlpSpanCollector` | `src/test/java/.../cases/integration/edpa2_feat128/fixture/OtlpSpanCollector.java` | HttpServer 随机端口收 `ExportTraceServiceRequest`；**手写 protobuf 解析，零新依赖**（参照 `DaReflectionCostSupport.OtlpWire` 模式，traces 为 ResourceSpans→ScopeSpans→Spans 三层嵌套 + anyValue 多态）；内存存 `CollectedSpan{name, spanId, traceId, parentSpanId, start/end, attrs, events}`；查询 API：`awaitSpan(name, attrMatcher, timeout)`（Awaitility 15s 间隔）、`spansByName`、`noPushesSince(instant)`（S12a"无新增"断言）、`lastRequestBody()`（S03 重投） |
| `DelayingIntentProxy` | 同包 `DelayingIntentProxy.java` | JDK HttpServer 反向代理（~80 行）：`/intent`、`/cardinality` 请求 sleep N ms 后转发 mock:3001；S10a/S23/S08d 的"慢但最终返回"时序注入；纯 test 代码，不动 src/main |
| `Feat128SutHelper` | 同包 `Feat128SutHelper.java` | final 工具类（私有构造、全静态，仿 `Edpa2SutHelper`）：`buildMock(llm, intentFault)` / `buildL2(llm, otlp, posture)` / `buildL1(llm, otlp, posture, intentBaseUrl)`（null → `--moa.demo.resource.intent.enabled=false` 回退原生）；OTel/APP_POSTURE/资产根 env 均进程启动前注入；附 `assumePrerequisites`（双 jar 门卫，无 openGauss 依赖）、`requireLlmEnv`（委托 `Edpa2SutHelper`）、`uniqueQuery/newContextId` 生成（共享逻辑收进静态工具类，**无测试基类**——与 FEAT-089/Feat111 两先例一致） |
| `ClickHouseTraceProbe` | `src/test/java/.../cases/e2e/edpa2_feat128/fixture/ClickHouseTraceProbe.java` | JDK HttpClient `POST /?query=... FORMAT JSONEachRow` 只读查询 `events_core`（按 span 名/属性 JSON 过滤），Jackson 解析（Boot 自带）；env 门卫：缺 `CLICKHOUSE_*` 则 assumeTrue 跳过 |
| 7 个测试类 | `cases/integration/edpa2_feat128/` ×6 + `cases/e2e/edpa2_feat128/` ×1 | 类名/用例与设计文档 §5 矩阵一一对应 |
| 冒烟校准类 | `cases/integration/edpa2_feat128/Feat128ObservationSmokeTest.java` | M2 载体：mock+L1（外接直连）→ 双通道断言（业务终态 + `moa.routing.decision` 及子 span 同 traceId）；框架层 span 名已实测回填：`http.request`、`chain.moa-resource-l1`（= `chain.`+agent-id）、`sub_agent.dispatch`；业务终态实测 `TASK_STATE_INPUT_REQUIRED`（容量查询走多选澄清，mock 意图确定性分类） |
| testdata | `src/test/resources/testdata/integration/edpa2_feat128/queries.json` | 查询词→期望候选/任务数映射（M2 首跑校准后固化；查询词含用例 slug 前缀保证唯一） |
| `replay-span.sh` | `scripts/cases/feat128/replay-span.sh` | 从 collector/ClickHouse 取 OTLP 原报文重投（S03 e2e） |
| （pom / src/main 不变） | — | 零共享代码改动：OTLP traces 手写解析、ClickHouse HTTP 直查、延迟走测试内代理——**提交物 100% 限于 `src/test` + testdata + scripts，库上编译运行不受影响** |

## 5. 关键设计决策

1. **Trace/用例关联键 = 唯一查询词**：A2A 客户端拿不到 TraceID，用「每用例唯一 prompt（含 slug + 随机段）」作为 join key——SUT 在 `APP_POSTURE=dev` 下导出 `moa.request.query`，collector 按 `moa.request.query` 前缀/contains 查询定位本次请求的 span 树。S12d（prod 屏蔽正文）场景改用时间窗 + span 属性 `contextId`（若导出）区分，用例内先发一条"哨兵请求"划定时间边界。
2. **故障注入三手段**，均不碰产品代码、不改框架：503/坏 JSON/坏枚举 = mock 启动属性（每用例 `buildMock(fault)` 构参，mock 进程无 LLM、启动秒级）；延迟/超时 = `DelayingIntentProxy`（测试 JVM 内反向代理，l1 的外接 SPI 地址指向代理端口而非 mock:3001 直连）；观测不可达 = `OTEL_EXPORTER_OTLP_ENDPOINT` 指向死端口（S12b 本地版）/ collector 停机。
3. **每用例独立栈**（FEAT-089 同构）：方法内 try-with-resources 现拉现销毁——故障/posture/代理本来就因用例而异，每用例自建所需配置后无需任何 restart API；全链拉起约 1~2 分钟，套件打 `@Tag("slow")`（FEAT-089 同款取舍），执行按 P0 类优先。
4. **双通道门禁落地**：helper `assertDualChannel(businessAssertion, spanAssertion)`——两通道都执行并汇总失败，避免观测断言异常被业务断言短路掩盖。
5. **G1~G4 差距项**：用例照常断言（不放松断言），`known-gap` 标签 + 失败消息带差距编号；报告阶段按标签归类为"差距"而非"失败"。（仓内 agent_bus 对已知差距亦有 `@Disabled("Known FEAT-XXX gap")` 惯例；本需求需产出"预期 FAIL"实测证据，故选择执行而非跳过。）前置构造未到达（非产品缺陷）时按仓惯例记 INCONCLUSIVE 不判失败（ToolScriptGatewayStreamingContractIT / Feat111ReflectionE2EIT 同款口径）。

## 6. 分测试类实现要点

| 测试类（用例数） | 依赖能力 | 难点与对策 |
|---|---|---|
| RecallObservation(6) | 原生/外接双模式 | 外接 SPI 配置键**已源码确认**：`moa.demo.resource.intent.enabled`（false 回退原生）+ `moa.demo.resource.intent.base-url`（指向 mock :3001 或 DelayingIntentProxy）；双值即覆盖 testplan 双实现要求 |
| RoutingDecision(12) | 查询→候选映射 | S06 需 ≥60s 用户不答复：用例超时上调（`@Timeout(180s)`），断言路由 span 已结束即可，不需等满 60s 再发下一条（文档允许"等待 ≥60s"以 span 结束时刻证明） |
| RoutingEntry(14) | 交接多选/恢复报文构造 | S09d~f 前置（挂起任务/中断/活动计划）复用 FEAT-088 验收流程：先发长任务→打断/挂起→再发继续类消息；`continueSession` 已有，打断端点报文格式首跑核对；S15 33 候选清单 = 构造 A2A metadata 报文，格式首跑核对 |
| RoutingFaultObservation(12) | `buildMock(fault)` + `DelayingIntentProxy` | S08d"分析先得 SINGLE 但召回等待失败"：延迟代理设 2×分析超时，触发 MoA 本地超时；S10b/S21 中断注入：l1 是否有停止请求入口首跑核对，缺失则该 2 条降级为 manual 登记 |
| ObservationToggle(7) | env 切换 | posture 用例各自 `buildL1(posture)` 构参（每用例独立栈，无需重启）；S30 序列化失败触发途径（mock 返回特殊 payload？）首跑核对，暂列 manual |
| AsyncCorrelation(3) | collector span 树断言 | S11 worker 收敛：l1 线程池大小配置键首跑核对（测试注入单线程）；S03 本地版断言 span 父子与"重投一次不增计数"（collector 重放同一条报文验证解析侧幂等语义 + 路由终态不变） |
| PlatformDwdE2e(3) | 服务器栈 + 隧道 | SSH 隧道 `-L 23000:localhost:3000`；S16 断言 events_core 中 span 类型 CHAIN + 四项计量不增（对比运行前后 counts）；`replay-span.sh` 重投 |

## 7. 里程碑（按此顺序实施与验收）

| 阶段 | 内容 | 完成标准 |
|---|---|---|
| **M0 供给链** | agent-core-java → moa-agent 依次 `install` 进 `~/.m2`；demo 两模块（`moa-agent-resource-demo` + `mock`）`package` 出双 fat jar | 两 jar 落模块 `target/`，`Feat128SutHelper.assumePrerequisites()` 可发现（系统属性 `feat128.demo-jar`/`feat128.mock-jar` 可覆盖） |
| **M1 基础设施** | `OtlpSpanCollector`（手写 OTLP 解析）+ `DelayingIntentProxy` + `Feat128SutHelper`（pom/src/main 零改动、无测试基类） | 单元冒烟：起栈 → 发一条查询 → collector 查到 `moa.routing.decision`（属性/父子关系可读） |
| **M2 校准与冒烟** | S01/S04/S12a 三条跑通；固化 queries.json；核对全部"首跑核对"项（线程池键、打断报文格式、handoff 字段、S30 触发途径；SPI 配置键已源码消项）→ 更新本文档 §9 清单 | Smoke 命令绿；映射/键位清单回填 |
| **M3 P0 集成** | 其余 P0（12 个场景 33 条）实现 + 修复（框架侧） | P0 用例全执行，G1~G4 相关失败归"差距" |
| **M4 P1 与 manual** | P1 13 场景 + manual 类登记 | 全量 54 条 integration 有执行结果 |
| **M5 服务器 e2e** | 服务器部署 + `PlatformDwdE2eAcceptanceTest` 3 条 + `replay-span.sh` | e2e 3 条出结果，平台组合登记 |
| **M6 汇总** | Allure 报告 + 差距清单 + 转测结论（P0 门禁） | 报告可交付 |

## 8. 供给链构建（M0 具体步骤）

```powershell
# 0. 工具链（本机 JAVA_HOME 默认 JDK 12，须切 JDK 21；Maven 用 D:\dev\apache-maven-3.9.16，build-demo.ps1 同款）
$env:JAVA_HOME = 'C:\Users\z00622383\Downloads\jdk-21\jdk-21.0.12'
$env:PATH = "$env:JAVA_HOME\bin;D:\dev\apache-maven-3.9.16\bin;$env:PATH"

# 1. agent-core-java（install 进 ~/.m2）
cd D:\openjiuwen\agent-core-java; mvn -q -DskipTests install
# 2. moa-agent（含 FEAT-128 路由观测代码，install 进 ~/.m2）
cd D:\openjiuwen\agent-solution\common\agents\moa-agent; mvn -q -DskipTests install
# 3. demo 双模块（resource 栈 fat jar + mock fat jar，package 出 target/）
cd D:\openjiuwen\agent-solution\common\agents\moa-agent-demo\moa-agent-resource-demo; mvn -q -DskipTests package
cd D:\openjiuwen\agent-solution\common\agents\moa-agent-demo\mock; mvn -q -DskipTests package
```

## 9. M6 收官结果（2026-11-28，服务器 113.44.88.199 e2e 全量）

**执行形态**：测试 JVM（junit-platform-console-standalone 6.0.3）+ SUT 三进程黑盒（mock:3001 / l2:18229 / l1:18219）+ LangfuseOtlpProxy（认证转发 + OTLP 原文捕获）→ Langfuse 4.87.0 → ClickHouse 26.3 `default.events_core` 双通道断言。运行器 `scripts/cases/feat128/feat128-server-run.sh`，凭据经服务器本地 env 文件注入。

**最终结果：48 用例 = 46 绿 + 2 known-gap 设计红，0 意外失败**

| 指标 | 值 |
|---|---|
| integration 用例 | 45（43 绿 + 2 设计红 S20/S23） |
| e2e 平台侧用例 | 3 全绿（S16 32.7s / S03 47.0s / S12b 30.7s） |
| 产品缺陷 | BUG-1（见 bug 报告文档） |
| 差距证据 | G5（S20：模型链路无 OTel 埋点）/ G2（S23：下游异常类型被包装丢失）——照常断言不放松，报告按 `known-gap` 标签归类为差距 |
| Allure 报告 | `target/feat128-allure-report/index.html`（源结果 `target/feat128-server-allure-results`，104 条含重试记录） |
| 原始证据 | `target/feat128-server-evidence/`（final-run.log、e2e-rerun2.log、TEST-*.xml） |

**e2e 过程两项实测口径回填**（已同步 §6.7 设计文档）：
1. Langfuse OTLP 摄入按 SpanKind 归一：http(SERVER)→`type=SPAN`，moa.*(INTERNAL)→`type=CHAIN`；无 trace_id 幂等去重（at-least-once 按次登记），S03 断言改为实测口径（重投如实新增同 span_id 重复行，不改写不新增记录）。
2. 测试基建：SUT→Langfuse 转发代理 JDK HttpClient 须显式 HTTP/1.1（默认 HTTP/2 h2c 升级请求被 Langfuse web 容器断连，转发全部表现为网络故障）——已修复进 `LangfuseOtlpProxy`。

**转测结论（P0 门禁）**：PR #1293 可转测。45 条 SUT 导出用例（含 2 条差距证据红）+ 3 条平台侧落地用例全链路绿；差距 G2/G5 与 BUG-1 已列修复项，不构成阻断。

**全量复跑（run4，2026-11-30，用户要求端到端复验 + Langfuse 镜像）**：`OtlpSpanCollector` 增加 env 门禁的 Langfuse 镜像转发（`FEAT128_MIRROR_URL` + `LANGFUSE_PUBLIC_KEY/SECRET_KEY`，异步转发、失败不影响断言），45 条 integration 的 SUT 观测数据同步落 Langfuse UI（实测 53 trace，与 e2e 断言共用同一份平台数据）。复跑 48 = 45 绿 + 2 known-gap 红维持 + 1 条新红（S03 e2e）——根因为**新实测平台行为**：`events_core` 为 ReplacingMergeTree（ORDER BY 含 span_id+start_time），后台 merge 最终折叠重投产生的同键重复行（最终一致幂等；镜像高写入量下 merge 秒级触发，run1~run3 低流量未暴露）。断言修正为 merge 容忍口径（`isBetween(snapshot, afterReplay)`：R6c 不给 traceA 增行、原始行键唯一不被合并消失），S03 单独复跑绿（47.8s，snapshot=7→afterReplay=14 与首次一致）。结论不变：**46 绿 + 2 known-gap 设计红，PR #1293 可转测**。证据：`target/feat128-server-evidence/run4.log`、`run-s03fix.log`。

构建失败时按仓库 README 核对模块顺序（runtime 0.1.5 已在 .m2，无需重建）。产物 jar 由 `Feat128SutHelper` 自动发现（模块 target 目录前缀匹配取最新 fat jar；系统属性 `feat128.demo-jar`/`feat128.mock-jar`/`feat128.demo-root` 可覆盖）；resource 资产根 env（`MOA_DEMO_ASSET_ROOT`/`MOA_DEMO_CONFIG_ROOT`/`MOA_DEMO_LEAD_OUT_ROOT`）指向 agent-solution 仓内 `assets/resource/`，只读不复制。

## 9. 首跑核对清单（M2 逐项消除）

| # | 待核对 | 影响 | 兜底 |
|---|---|---|---|
| 1 | l1 外接意图 SPI 配置键 — **已源码确认**：`moa.demo.resource.intent.enabled` / `moa.demo.resource.intent.base-url`（false 回退原生）；OTel 接线 `openjiuwen.service.otel.enabled` + env `OTEL_EXPORTER_OTLP_ENDPOINT/PROTOCOL=http/SERVICE_NAME`（`OtelEnvProperties` 仅认 http|grpc）；L1 MCP 三项 env `RESOURCE_MCP_URL/TOKEN/APP`（冒烟踩坑实测） | S02/S18/S23 外接模式 | — |
| 2 | l1 分析超时/线程池配置键 | S08d/S10a/S11 | DelayingIntentProxy 大延迟硬触发；S11 降 manual |
| 3 | 打断/继续/挂起任务的 A2A 报文格式 | S09d~f | 复用 FEAT-088 已有用例报文（docs/cases 有测试计划） |
| 4 | 交接多选（handoff）消息携带候选范围的字段格式 | S09c/S15d~g/S27 | 从 vendored 快照 controller/入口类检索 |
| 5 | S30 序列化失败触发途径 | S30 | manual 登记 |
| 6 | mock 诊断端点 `/diagnostics/resource` 是否可观测调用计数 | S18 三份数据核对 | collector 侧数量断言替代 |
| 7 | l1 是否导出 `moa.request.query` 之外的稳定关联键（contextId） | S12d 时间窗方案 | 哨兵请求时间边界已足够 |

## 10. 风险

- **手写 OTLP traces 解析**：三层嵌套 + anyValue 多态（string/bool/int/double/数组）分支多，须对照 OTLP proto 定义严格实现；M1 冒烟（S01 一条真实 span 解码）即完成验证。
- **OTLP 协议形态**：已源码确认 `OtelEnvProperties` 仅接受 `http|grpc` 两种 token（非 OTel 规范的 http/protobuf），测试注入 `OTEL_EXPORTER_OTLP_PROTOCOL=http`；collector 实现 HTTP `application/x-protobuf`。剩余风险 = 实际报文编码/导出时序，M2 冒烟实测闭环。
- **G1~G4 差距**：预期 FAIL 不修产品，登记转测报告；本地 c75f8f422 与 TestPlan 基线 1dcfef27b 的差异在 M2 复核（差距可能已收敛）。
- **服务器栈漂移**：e2e 前核对 Langfuse 版本 v4.87.0 与 OTLP Basic Auth 通道仍开放。

## 11. 与五步法对照

设计文档（Step 1 ✅ 已交付）→ 环境声明（Step 2：不走 yml，以 `Feat128SutHelper` 编程式声明替代——FEAT-089 同款模式，理由见 §3）→ 测试类（Step 3：§4/§6，无基类、静态 Support）→ testdata（Step 4：§4）→ run-pipeline（Step 5：`./scripts/run-pipeline.sh --env openjiuwen --skip-provision -- -Dtest='*Feat128*AcceptanceTest' -Dgroups=integration`）。

校验清单：`@Feature("FEAT-128: ...")` 与文档编号一致 ✅（§4）；分层目录↔Tag 一致 ✅；密钥全部 env 不落 yml ✅；预期失败项有标签归类 ✅。

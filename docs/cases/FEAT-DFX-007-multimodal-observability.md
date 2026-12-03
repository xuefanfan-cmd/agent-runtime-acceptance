---
feature_id: FEAT-DFX-007
feature_title: 多模态可观测性（Multimodal Media Observability）
scope: agent-solution common pr_1035@ddad86101（2026-11-26 复验轮 run15 最新源码打包）+ agent-core-java 0.1.17 + runtime 0.1.4（0dbb804c）
deployable_units: [faq-poc-agent (multi-modal-FAQ-agent 0.1.3, 内嵌 ext 0.1.4)]
sut: faq-poc-agent 服务进程经 OTLP/HTTP 导出的 span 属性契约
status: executed-real-artifacts
features: [FEAT-DFX-007, DFX-001, FEAT-032, FRS-058]
updated: 2026-11-26
---

# FEAT-DFX-007 — 多模态可观测性测试设计

## 1. 测试目标

验证多模态摘要属性族（8 个 openjiuwen.multimodal.* 键）在既有 OTel span（llm.*、chain.*、tool.*、sub_agent.dispatch、http.request）上的写入契约：含媒体 payload 在对应 span 方向写入 has_media/count/types/bytes 四字段，types 报原始类型声明原文（TreeSet 去重字典序），bytes 按长度估算；无媒体 payload 不写任何 openjiuwen.multimodal.* 键（无键不变式）；正文属性（request_body、gen_ai.prompt、agent.inputs/outputs）写入行为不变。

SUT 为黑盒管理的 faq-poc-agent 进程（multipart 入站 + 视觉 LLM + A2A 出站 FAQ 替身），观察 surface 限定为测试内嵌 OTLP/HTTP 接收器解码出的 span 属性与 SUT HTTP 入口响应。不编译、不调用 SUT 内部类，不读 SUT 内部状态与进程内 exporter；openjiuwen.multimodal.* 的语义判定只依据 OTLP wire 上出现的属性键与取值。

## 2. 范围与非范围

**范围**：

1. 含图 multipart 请求在 llm.* span 上的 request 摘要四字段（wire 投影后 count 反映模型实际收到的 media part 数，L2 §4.3）；
2. 同一请求在 chain.* span 上的 request 摘要（A2A normalized parts 内部块形态 type=image + source.kind=raw + bytes，types 计数相邻收集 ["image","image/png","raw"]，L2 §5.3 示例原文）；
3. FAQ 方案卡片（含 type=web + url=https item）经远程工具返回后在 tool.* span 上的 output 摘要（url 计数键，http URL 计 0 字节，L2 §5.2/§5.4）；
4. 纯文本请求全 trace 无任何 openjiuwen.multimodal.* 键（无键不变式，L2 §2.4/§7.1）；
5. multipart 非 JSON 请求体：request_body 原样写入、request 摘要静默跳过（L2 §3.3/§7.3）；
6. sub_agent.dispatch span 纯文本出站无键（L2 §1.1：dispatch 摘要仅在有媒体时写）；
7. 双图上传 count=2（每 media part 计 1、内容相同不合并，L2 §2.4 计费口径）。

**非范围**（均指名承接方）：

1. output 方向 llm 摘要（模型输出含 data URL）：真实模型输出 media 不可稳定构造，由 agent-solution 单测 OtelJsonAgentHandlerMultimodalTest 承接；
2. 扫描超限（深度>8 / 节点≥200）、循环引用 payload、null span 故障隔离：扫描器内部状态进程外不可注入，由 OtelRuntimeSupportMultimodalTest 承接；
3. http.request JSON body 正向摘要（bytes/url 计数键形态）：faq-poc-agent 无 JSON HTTP 入口（multipart 非 JSON、A2A raw part 的 raw 键不计数），由 HttpRequestSpanFilterMultimodalTest 承接；
4. versatile_adapter 不写摘要、dispatch stream 路径仅 request：versatile 为退役路径、stream 需流式桩，由 OtelRemoteClientDecoratorFactoryTest 承接；
5. 8 个 openjiuwen.multimodal.* 键常量字面值：由 agent-core 单测 SemConvMultimodalTest 承接（黑盒断言已逐字使用全键名）；
6. OTel Metrics 管线、类型归一化映射（看板侧）、媒体去重/独立存储：L2 §1.1 明确不包含。

## 3. 事实来源

| 文档 | 用途 |
|---|---|
| docs/develop/03-architecture/L2-Low-Level-Design/agent-runtime/Feat-DFX-007-multimodal-media-observability.md（2026-11-23 draft，兼特性文档与开发设计文档） | §2.2 8 属性契约、§2.4 语义约定（计数/计费口径/无键不变式）、§3.3 http.request 行为、§4.2 扫描器、§4.3 覆写挂接时序、§5.2 媒体识别键表、§5.3 types 计数相邻收集、§5.4 字节估算公式、§7 验收标准 |
| Feat-DFX-001-trajectory-observability.md | span 树骨架（http.request SERVER 根 → chain → llm/tool）、traceparent 入口、OTLP/HTTP 导出配置键 |

期望值判据逐字出处：属性键名 = L2 §2.2/§4.1；types 取值 = §5.3 示例（["image","image/png","raw"]）与 §2.4（wire 形态 image_url）；bytes 公式 = §5.4（len*3/4、data URL 逗号后 *3/4、http URL 计 0）；count 口径 = §2.4（每 media part 计 1、不合并）。

## 4. 部署拓扑

```text
junit（BaseManagedStackTest）
  |-- OtlpSpanCollector（测试内嵌 HttpServer /v1/traces，OTLP protobuf wire 解析）  [Fixture]
  |-- FaqStub（A2A JSONRPC：AgentCard 发现 + message/send 应答 SOLUTION 方案卡片 + wire 捕获）[Fixture]
  |-- faq-poc-agent 进程（java -jar，.m2 最新源码打包制品 0.1.2）                    [真实 SUT]
  |     |-- openjiuwen.service.otel.enabled=true -> OTLP/HTTP -> OtlpSpanCollector
  |     |-- VISION_* -> 真实模型网关（OpenAI 兼容）                                 [真实依赖]
  |     `-- remote-agents[0].url -> FaqStub.a2aUrl()
  `-- multipart 客户端（测试 HTTP 直连 custom-rest 入口，traceparent 注入隔离 trace）
```

边界要求：

- 真实依赖：模型网关（凭据仅经环境变量 LLM_API_KEY/VISION_API_KEY 注入，不落库）；其余外部面全部替身化；
- 真实 SUT：faq-poc-agent 从 SUT_SOURCE_DIR（agent-solution）+ AGENT_CORE_DIR（agent-core-java）最新源码 mvn install 打包，经 managed stack 启动；
- 观察 surface：仅 OTLP wire（/v1/traces 解码出的 span name/parent/kind/attributes）与 SUT HTTP 入口状态码/SSE；不观察 SUT 日志、不读进程内 exporter；
- 隔离策略：每用例独立 conversationId + 注入 W3C traceparent（每请求固定 traceId），断言按 traceId 收敛到单请求 span 集；
- 故障注入：仅进程外手段（FAQ 桩应答内容可控）；不修改任何产品对象。

## 5. 测试场景矩阵

| ID | 场景 | 前置条件 | 步骤 | 期望结果 | Fixture |
|---|---|---|---|---|---|
| F007-01 | 含图 multipart → llm.* request 摘要（主门禁） | collector 就绪；FAQ 桩 SOLUTION；VISION/LLM 凭据注入 | multipart 上传 1 个 image/png（字节 B 已知）+ 文字提问，traceparent 注入 traceId T；等待该 trace 出现 llm span | llm span 上：openjiuwen.multimodal.request.has_media=true；request.count=1；request.types=["image_url"]（JSON 数组原文）；request.bytes=Base64(B)长度*3/4（data URL 逗号后 payload 估算）；gen_ai.prompt 属性存在且为合法 JSON、含 image_url | collector + FaqStub |
| F007-02 | 同请求 → chain.* request 摘要（主门禁） | 同 F007-01 | 同一请求 trace T | chain span（http.request 直接子代）上：request.has_media=true；request.count=1；request.types=["image","image/png","raw"]（L2 §5.3 内部块形态示例原文，字典序）；request.bytes=Base64(B)长度*3/4 | collector |
| F007-03 | tool.* output 方向——方案卡片以文本字符串承载，String 不深入扫描不产摘要键 | 同 F007-01 且全链路至 FAQ 调用 | 按会话关联 tool span，取 gen_ai.tool.output/agent.outputs | 工具结果文本内嵌 https://bank.example.com/help/9527（url 计数键以字符串存在）；tool span 无任何 openjiuwen.multimodal.output.* 键（L2 §5.2 String 值不做内容扫描） | collector + FaqStub |
| F007-04 | sub_agent.dispatch 纯文本出站无键 | 同 F007-01 | 同一请求 trace T | trace T 存在 dispatch span（sub_agent.dispatch 前缀）；该 span 无任何 openjiuwen.multimodal.* 属性键；FaqStub 收到的 query 文本不含 base64/媒体载荷 | collector + FaqStub |
| F007-05 | 纯文本请求全 trace 无键（主门禁） | collector 就绪 | multipart 仅文字（无文件）+ 独立会话；等 trace 出现 llm+chain span 后再静置等待导出平息 | trace 全部 span 均无任何 openjiuwen.multimodal.* 属性键；trace 存在 llm span 与 chain span（核验面完整） | collector |
| F007-07 | 多文件入站 count 与 wire part 数一致（边界口径） | 同 F007-01 | multipart 上传同一字节 B 的两个 image/png 文件 + 文字（faq-poc 契约 §5.1 取首个文件，wire 仅 1 个 media part） | llm span 上：request.has_media=true；request.count=1（与实际 wire part 数一致）；request.bytes=Base64(B)长度*3/4 | collector + FaqStub |

分层交代：正例 = F007-01/02/07、不变式 = F007-03；边界 = F007-05（无键不变式）、F007-07（count 与 wire part 数一致）；时序 = output 摘要写入先于 span 结束（黑盒表现为 ended span 上可观察到 output 键，由 F007-03 覆盖）；权限/状态机非法迁移类对本特性无对应表面（无权限语义），矩阵外显式交代。

**2026-11-26 执行期修订**（依据实测证据，见执行报告）：
1. F007-06（multipart 非 JSON body：request_body 原样 + 摘要静默跳过）转入**非范围**——实测 faq-poc-agent 装配面 HttpRequestSpanFilter 对 multipart 请求整体跳过（不创建 http.request span、不写 request_body，代码注释声明为既有降级口径），与 L2 §3.3"非 JSON body：request_body 原样写入、摘要静默跳过"存在文档-实现偏差；黑盒面无 JSON HTTP 入口可承载该场景。承接方：agent-solution 单测 HttpRequestSpanFilterMultimodalTest；偏差观察项记入执行报告并提 draft issue。
2. F007-07 由"双图 count=2"改为"多文件入站 count 与 wire part 数一致"——faq-poc 入站契约（取第一个文件）使 wire 仅含 1 个 media part，"同 wire 两 part 计 2"口径由 SUT 单测 OtelRuntimeSupportMultimodalTest 承接。
3. 图文流程的 FAQ 判类由真实模型驱动（可能 unclear→ask_user 不发起 FAQ 调用），F007-03/04 以独立会话重试（≤3 次）提高到达置信度，不改变断言口径。
4. F007-03 由"FAQ 方案卡片→tool output 摘要"改为"String 内嵌 URL 不扫描不变式"——实测 FAQ 工具结果以文本字符串承载方案卡片 JSON（FaqPocSolutionRail 契约：主答复文本 + 尾部 matched/solutions JSON），url 计数键存在于字符串文本中，按 L2 §5.2「String 值不做内容扫描」不产摘要键；"工具输出含独立结构化 media part 的 output 摘要"黑盒不可构造，承接方：agent-solution 单测 OtelJsonAgentHandlerMultimodalTest。
5. 实测观察项（trace 关联缺口）：faq-poc custom-rest 路径上 FAQ 出站 tool/dispatch span 经独立 traceId 导出（SUT 日志 "otel egress span starts new trace (no stashed/bridge context)"），与入站 trace 不连续——用例以 session.id（chain span 属性）关联同会话 tool span，dispatch span 以时间邻近度圈定；该缺口属 DFX-001 trace 传播范畴，记入执行报告观察项。

### 5.1 显式 deferred / 白盒联动项

- 深度>8 / 节点≥200 扫描超限、循环引用、null span：进程外不可注入 → OtelRuntimeSupportMultimodalTest（agent-solution 单测）；
- output 方向 llm 摘要（模型输出 media）、chain output 摘要：真实模型不产 data URL → OtelJsonAgentHandlerMultimodalTest；
- http.request JSON body 正向摘要、versatile_adapter 不写、stream 仅 request：HttpRequestSpanFilterMultimodalTest / OtelRemoteClientDecoratorFactoryTest；
- 8 键常量字面值：SemConvMultimodalTest（agent-core 单测）。

## 6. Test Agent 与 Fixture

| 对象 | 类型 | 设计说明 |
|---|---|---|
| faq-poc-agent | 真实 SUT | multi-modal-FAQ-agent 0.1.2，最新源码打包；agentcore-ext handler + custom-rest multipart 入口 + A2A 出站 |
| OtlpSpanCollector | Fixture | 测试内嵌 HttpServer /v1/traces；OTLP protobuf 零依赖 wire 解析（traceId/spanId/parent/name/kind/attributes）；span 按 traceId 索引 |
| FaqStub | Fixture | A2A JSONRPC 替身（AgentCard 发现 + message/send 应答 SOLUTION/NO_MATCH 方案卡片 + 请求 wire 捕获），对齐 FRS-058 FaqStub 契约 |
| 模型网关（VISION_*） | 真实依赖 | OpenAI 兼容（modelarts MaaS），凭据经环境变量；VISION_SSL_VERIFY=false（私有 CA，与仓库既有用例口径一致） |
| multipart 客户端 | Fixture | java.net.http.HttpClient 直连 custom-rest 入口，构造 multipart/form-data 与 traceparent |
| traceparent 注入 | Fixture | W3C 00-<32hex>-<16hex>-01，隔离每请求 trace |

## 7. 关键链路断言（主门禁）

1. F007-01（llm request 摘要）任一断言失败即特性不通过：属性键名/取值须与 L2 §2.2/§5.4 逐字一致（count=1、types=["image_url"]、bytes=公式值）；
2. F007-02（chain request 摘要）：types 必须恰为 ["image","image/png","raw"]（L2 §5.3 内部块形态示例）——若实测为其它集合（如缺 image/png），按缺陷定位流程处置，不放宽断言；
3. F007-05（无键不变式）：纯文本 trace 上出现任何 openjiuwen.multimodal.* 键即不通过；
4. F007-06（正文不变）：request_body 缺失、被 JSON 化替换或出现摘要键均不通过；
5. 失败语义与基线同构：环境未就绪（凭据/端口/制品缺失）按 dependency-gated SKIPPED 收敛，不以硬失败冒充执行结果；环境问题必须解决后重跑，不允许静默跳过。

## 8. 执行策略

- Smoke 集合：F007-01、F007-02、F007-05（一次构建内必跑）；
- Full suite：F007-01 ~ F007-07 全量；
- P0 必须全绿：F007-01/02/05/06（主门禁四项）；
- 依赖门禁：LLM_API_KEY/LLM_API_BASE/LLM_MODEL、VISION_API_KEY（缺省回落 LLM_API_*）、最新源码打包制品在 .m2；
- BatchSpanProcessor 默认 5s 导出周期 + 真实模型延迟：单用例等待上限 120s（先等特征 span 出现，再静置 15s 等导出平息后做全 trace 断言）；
- 执行命令：

```bash
export SUT_SOURCE_DIR=/d/code/test/agent-solution
export AGENT_CORE_DIR=/d/code/test/agent-core-java
./scripts/sut/provision-sut.sh --env openjiuwen
./mvnw test -Dtest.env=openjiuwen -Dgroups=feat-dfx-007 -Dmaven.test.failure.ignore=true
```

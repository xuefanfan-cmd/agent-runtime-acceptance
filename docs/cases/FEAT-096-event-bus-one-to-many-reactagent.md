---
feature_id: FEAT-096
test_type: reactagent
scope: 工行招标本期
deployable_units: [agent-runtime, event-bus, rdc]
sut: multi-react-travel-callbatch-demo
features: [FEAT-096]
updated: 2026-11-20
---

# FEAT096 Event-Bus 异步协同支持一对多（智能体组）调用验收详细设计

## 1. 测试目标

验证固定有序目标调用的通信可靠性、按原始完整目标数分流、真实任务状态归集、Relay许可/批准、独立流式和作用域隔离。通过公开编程API、真实Broker协议、产品query、真实RDC调用和SSE判断结果；不验证内部算法/类/存储key。

方案覆盖所有本期REQ-001～015及A1～A26；测试范围来自Feature/L2，不由当前示例支持的流程决定。一个验收项可拆成多个独立错误、状态或操作场景；同一故障面的等价数据才参数化。

## 2. 范围与非范围

范围包括callOutcome、callBatch、query、stopNotStarted，DIRECT与AUTH/EXEC、Redis持久与ACK/缓冲、确定未发恢复与发送未知、容量/就绪、SSE隔离、原token和关联的identities:verify、invocations:check。下表为完整需求追溯；源文档未定义独立SHOULD等级，不自行添加性能阈值。

| 要求 | 级别/验收 | 文档承诺 | 场景追溯（省略FEAT-096.前缀；*为该域全部） |
|---|---|---|---|
| REQ-001 | MUST/C1/A1,A13 | 可靠接纳、持久父子关联 | store.admissionRestart,store.directWrite,store.authWrite,store.execWrite |
| REQ-002 | MUST/C2/A2,A6 | 响应保存后ACK；未匹配缓冲及死信 | ack.*,buffer.* |
| REQ-003 | MUST/C3/A3,A15 | 真实子状态、父汇总、原序 | state.*,query.child |
| REQ-004 | MUST/C4/A4,A7,A18,A22,A25,A26 | 完整N固定分流及父子/模式信封 | input.*,flow.*,wire.*,dispatch.* |
| REQ-005 | MUST/C5/A5,A7,A14 | 确定未发恢复、未知不重放 | recovery.*,dispatch.* |
| REQ-006 | MUST/C7/A11 | 硬上限/部署限额、有界并发/排队 | input.deploymentLimit,input.hardLimit,input.max64,capacity.* |
| REQ-007 | MUST/C8/A16 | 注册健康就绪、单实例发现 | registry.*,flow.singleReplica |
| REQ-008 | MUST/C9/A8,A18 | 独立SSE/隔离，非流式不订阅，混用拒绝 | stream.*,flow.nonStreaming,input.mixedMode |
| REQ-009 | MUST/C10/A9,A10,A19,A21,A25,A26 | Relay许可、整批协调、失败关闭 | auth.*,direct.*,approval.rdcDownAfterAllow,flow.batchThree,flow.batchTwo |
| REQ-010 | MUST/A12 | callOutcome参数及结果兼容 | direct.outcomeAllow,direct.outcomeMissing,direct.outcomeDeny |
| REQ-011 | MUST/A15,A17 | 当前作用域查询与本地停止 | query.*,stop.* |
| REQ-012 | MUST/A20,A24 | 批准TTL/绑定、无缓存和撤权边界 | approval.*,auth.revokeNextBatch,direct.revokeNextRequest |
| REQ-013 | MUST/A23 | 按AUTH/EXEC阶段持久和恢复 | store.authWrite,store.execWrite,ack.authVerdictSave,recovery.* |
| REQ-014 | MUST/A22,A24 | 原token透传、095复核、期限/清理/无泄漏 | wire.authToken,wire.execToken,wire.nestedToken,callee.*,token.* |
| REQ-015 | MUST/A12,A25,A26 | 所有N=1直接路径、拒绝/恢复不可降级 | direct.*,wire.noDowngrade,wire.missingMode,wire.unknownMode,wire.conflictingMode,wire.directMany,recovery.directUnsent,recovery.directUnknown |

非范围：C6回调去重/修订号、resume与轮次、caller额外提交幂等、同键返回原批次、跨Agent事务/补偿/精确一次/原子撤权、动态组展开、混合模式执行、流式逐token无损重放、跨批许可缓存、Gateway/RDC服务端开发，以及其他特性的独立验收。混合输入的拒绝、批准有效期内的撤权边界仍在范围内。上述OUT不生成Disabled占位，不包装为延期必交付。

幂等边界：只检查文档承诺的稳定关联、确定未发补发与未知不盲重放；不以重复响应或同键重复提交要求新增C6/精确一次。Redis主机故障按AOF/RDB实际恢复点登记，Runtime重启与基础设施零丢失不能混同。

## 3. 事实来源

| 文档 | 用途 |
|---|---|
| `develop/02-features/FEAT-096-Event Bus异步协同支持一对多(智能体组)调用.md`（2026-11-04） | 所有行为、REQ/A验收、OUT及冲突时的设计起点；SHA256 ee8eac6b17062f817a49dd3d1811bddf0a622f5e33b6c69bde5fd1a5676375db |
| `develop/03-architecture/L2-Low-Level-Design/agent-runtime/Feat-Func-096-Event Bus异步协同支持一对多(智能体组)调用.md`（v5，2026-11-04） | 公开API、AUTH/EXEC协议、错误表面、配置及与Feature差异；SHA256 4b6379a2a5128a1fbe60d4af89beb886eb51d5c31e3b1fc913d45dd62fc155ac |

已生成冲突点记录：`FEAT096-特性设计文档&L2文档冲突点.md`。Feature明确的语义保留断言；DIRECT具体编码、原始N/模式绑定、主体批准绑定及token期限/清理外部合同待冻结的部分标blocked。不得以L2旧口径静默降低Feature预期。

## 4. 部署拓扑

```text
主调A（正式Runtime、公开调用API）
  -> 真实RocketMQ -> 真实Relay -> 真实RDC invocations:check
  -> 真实RocketMQ deliver -> B / C / D（各自正式Runtime）
  -> callee真实RDC identities:verify -> 真实Agent业务
  <- 真实Task/状态/结果，经Bus响应回A，公开query取证
  <- 每子streamRef独立SSE（数据面不经Bus）
Redis保存通信状态；Relay正式存储及RDC数据库独立部署
```

主调和三个下游一起启动；单目标用例只提交一个目标但保留全拓扑。容量64、副本、多Relay和中间caller场景按行扩展对应真实实例。故障代理只能延迟、断开或观察真实通信；不能制造allow/成功业务。协议异常注入只用于其对应负向场景，不能抵扣正常SDK链路。查询不得由进程内临时观测缓冲替代。

## 5. 测试场景矩阵

通用Given：除本行故障外，其余依赖ready；独立run/context/parent/child/canary，真实RDC/Bus，生产Redis按实际持久策略部署。成功场景需真实允许身份和业务输入。Then逐行来自标注章节，故障未命中不能判通过。

| ID | 场景 | 前置条件 | 步骤 | 期望结果 | Fixture |
|---|---|---|---|---|---|
| FEAT-096.input.empty | 空目标拒绝（Feature §4） | 身份非空，其余参数有效 | callBatch提交空列表 | 参数错误在发送前返回；零请求、零下游Invoke，不以任意异常代替校验 |  真实全链路与协议观察 |
| FEAT-096.input.duplicate | 重复目标拒绝（Feature §4） | 身份非空，其余参数有效 | callBatch提交两个相同agentId | 参数错误在发送前返回；零请求、零下游Invoke，不以任意异常代替校验 |  真实全链路与协议观察 |
| FEAT-096.input.illegal | 非法目标拒绝（Feature §4） | 身份非空，其余参数有效 | callBatch提交空白或缺失agentId | 参数错误在发送前返回；零请求、零下游Invoke，不以任意异常代替校验 |  真实全链路与协议观察 |
| FEAT-096.input.deploymentLimit | 部署限额拒绝（Feature A11/§4） | 部署max-batch-size=16 | 提交17个不同有效目标 | 发送AUTH前明确超限拒绝，零业务调用 |  真实全链路与协议观察 |
| FEAT-096.input.hardLimit | 硬上限65拒绝（Feature A11/§4） | 部署max-batch-size=64；输入65个合法、不重复的agentId；无需部署65个实例 | 提交65个目标 | 拒绝输入，零AUTH、零EXEC、零业务调用 |  真实全链路与协议观察 |
| FEAT-096.input.max64 | 硬边界64合法（Feature A11） | 部署限额64，64个不同目标就绪且有权 | 提交64目标非流式批次 | 不因数量拒绝；64条AUTH，全allow后64条EXEC，结果含原序64目标 |  真实全链路与协议观察 |
| FEAT-096.input.mixedMode | 混合流式输入拒绝（Feature A18/§4） | 可表达逐目标模式的公开输入合同已冻结 | 同批包含流式和非流式目标 | 接纳前明确拒绝；零业务请求、零Invoke；不拆批、不改模式 |  公开API输入适配；合同待澄清： 混合输入表达Schema待冻结 |
| FEAT-096.flow.batchThree | 三目标完整成功（Feature A4/A19/§6.1） | B/C/D就绪、有权，真实业务可完成 | 按B/C/D顺序callBatch并查询最终结果 | 3 AUTH→3个真实allow→持久业务接纳→3 EXEC；3次relay许可RPC、caller许可RPC零；结果原序且可关联真实任务 |  真实全链路与协议观察 |
| FEAT-096.flow.batchTwo | 原始N=2分流边界（Feature A26） | 两个不同目标有权 | callBatch两目标 | 2 AUTH全allow后2 EXEC，不产生DIRECT、不按子请求重新分流 |  真实全链路与协议观察 |
| FEAT-096.direct.outcomeAllow | callOutcome直接调用成功（Feature A12/A25） | 目标就绪、有权、持久存储可用，无本批批准 | 使用callOutcome调用并查实际结果 | 1条显式直接鉴权请求、relay许可RPC=1、独立AUTH=0、后续EXEC=0；实际allow后转发，结果/原参数兼容；不以提交标识当成功 |  真实全链路与协议观察 |
| FEAT-096.direct.outcomeDeny | callOutcome许可拒绝（Feature A12/A25/§6.4） | 除许可拒绝外满足直接调用前置；真实依赖可控 | 通过callOutcome触发许可拒绝 | 许可拒绝详情保留目标、stage、decisionId，不伪装身份失败；零目标业务调用；无独立AUTH/后续EXEC，拒绝/故障可查询且不成功化 |  真实全链路与协议观察 |
| FEAT-096.direct.outcomeMissing | callOutcome缺失token（Feature A12/A25/§6.4） | 除缺失token外满足直接调用前置；真实依赖可控 | 通过callOutcome触发缺失token | AUTH_MISSING；零目标业务调用；无独立AUTH/后续EXEC，拒绝/故障可查询且不成功化 |  真实全链路与协议观察 |
| FEAT-096.direct.outcomeInvalid | callOutcome非法token（Feature A12/A25/§6.4） | 除非法token外满足直接调用前置；真实依赖可控 | 通过callOutcome触发非法token | AUTH_INVALID；零目标业务调用；无独立AUTH/后续EXEC，拒绝/故障可查询且不成功化 |  真实全链路与协议观察 |
| FEAT-096.direct.outcomeExpired | callOutcome过期token（Feature A12/A25/§6.4） | 除过期token外满足直接调用前置；真实依赖可控 | 通过callOutcome触发过期token | AUTH_EXPIRED且不自动刷新；零目标业务调用；无独立AUTH/后续EXEC，拒绝/故障可查询且不成功化 |  真实全链路与协议观察 |
| FEAT-096.direct.outcomeRdcDown | callOutcomeRDC不可达（Feature A12/A25/§6.4） | 除RDC不可达外满足直接调用前置；真实依赖可控 | 通过callOutcome触发RDC不可达 | RDC_UNAVAILABLE；零目标业务调用；无独立AUTH/后续EXEC，拒绝/故障可查询且不成功化 |  真实全链路与协议观察 |
| FEAT-096.direct.outcomeAuditDown | callOutcome审计失败（Feature A12/A25/§6.4） | 除审计失败外满足直接调用前置；真实依赖可控 | 通过callOutcome触发审计失败 | AUDIT_UNAVAILABLE；零目标业务调用；无独立AUTH/后续EXEC，拒绝/故障可查询且不成功化 |  真实全链路与协议观察 |
| FEAT-096.direct.batchOneAllow | callBatch单元素直接调用成功（Feature A12/A25） | 目标就绪、有权、持久存储可用，无本批批准 | 使用callBatch单元素调用并查实际结果 | 1条显式直接鉴权请求、relay许可RPC=1、独立AUTH=0、后续EXEC=0；实际allow后转发，结果/原参数兼容；不以提交标识当成功 |  真实全链路与协议观察 |
| FEAT-096.direct.batchOneDeny | callBatch单元素许可拒绝（Feature A12/A25/§6.4） | 除许可拒绝外满足直接调用前置；真实依赖可控 | 通过callBatch单元素触发许可拒绝 | 许可拒绝详情保留目标、stage、decisionId，不伪装身份失败；零目标业务调用；无独立AUTH/后续EXEC，拒绝/故障可查询且不成功化 |  真实全链路与协议观察 |
| FEAT-096.direct.batchOneMissing | callBatch单元素缺失token（Feature A12/A25/§6.4） | 除缺失token外满足直接调用前置；真实依赖可控 | 通过callBatch单元素触发缺失token | AUTH_MISSING；零目标业务调用；无独立AUTH/后续EXEC，拒绝/故障可查询且不成功化 |  真实全链路与协议观察 |
| FEAT-096.direct.batchOneInvalid | callBatch单元素非法token（Feature A12/A25/§6.4） | 除非法token外满足直接调用前置；真实依赖可控 | 通过callBatch单元素触发非法token | AUTH_INVALID；零目标业务调用；无独立AUTH/后续EXEC，拒绝/故障可查询且不成功化 |  真实全链路与协议观察 |
| FEAT-096.direct.batchOneExpired | callBatch单元素过期token（Feature A12/A25/§6.4） | 除过期token外满足直接调用前置；真实依赖可控 | 通过callBatch单元素触发过期token | AUTH_EXPIRED且不自动刷新；零目标业务调用；无独立AUTH/后续EXEC，拒绝/故障可查询且不成功化 |  真实全链路与协议观察 |
| FEAT-096.direct.batchOneRdcDown | callBatch单元素RDC不可达（Feature A12/A25/§6.4） | 除RDC不可达外满足直接调用前置；真实依赖可控 | 通过callBatch单元素触发RDC不可达 | RDC_UNAVAILABLE；零目标业务调用；无独立AUTH/后续EXEC，拒绝/故障可查询且不成功化 |  真实全链路与协议观察 |
| FEAT-096.direct.batchOneAuditDown | callBatch单元素审计失败（Feature A12/A25/§6.4） | 除审计失败外满足直接调用前置；真实依赖可控 | 通过callBatch单元素触发审计失败 | AUDIT_UNAVAILABLE；零目标业务调用；无独立AUTH/后续EXEC，拒绝/故障可查询且不成功化 |  真实全链路与协议观察 |
| FEAT-096.flow.nonStreaming | 全非流式不建SSE（Feature A8） | 三目标非流式、业务可完成 | 提交并观察整个调用窗口 | 逐子真实结果可查询；没有SSE连接或streamRef订阅 |  真实全链路与协议观察 |
| FEAT-096.flow.singleReplica | 一个目标不广播副本（Feature A16/§6.2） | B有两个健康副本，另有C/D | 提交固定B/C/D列表 | B仅选一个副本执行一次；三个逻辑子调用，结果不因副本数扩张 |  真实全链路与协议观察 |
| FEAT-096.auth.deny | 多目标一个目标无权（Feature A9/A10/A21/§6.4） | 三目标，其余分项均可allow；可触发一个目标无权 | callBatch三目标并收集实际判决 | BATCH_PERMISSION_DENIED，保留agentId/CALLER_NOT_AUTHORIZED/stage/decisionId；整批不接纳，零EXEC、零deliver业务、零Invoke；允许已发AUTH，不缩减目标 |  真实全链路与协议观察 |
| FEAT-096.auth.identityMissing | 多目标缺失原token（Feature A9/A10/A21/§6.4） | 三目标已就绪且可发现；仅省略原token，身份缺失应在许可判断前拒绝 | callBatch三目标并收集实际判决 | AUTH_MISSING；整批不接纳，零EXEC、零deliver业务、零Invoke；允许已发AUTH，不缩减目标 |  真实全链路与协议观察 |
| FEAT-096.auth.identityInvalid | 多目标真实身份校验非法（Feature A9/A10/A21/§6.4） | 三目标，其余分项均可allow；可触发真实身份校验非法 | callBatch三目标并收集实际判决 | AUTH_INVALID；整批不接纳，零EXEC、零deliver业务、零Invoke；允许已发AUTH，不缩减目标 |  真实全链路与协议观察 |
| FEAT-096.auth.identityExpired | 多目标真实身份过期（Feature A9/A10/A21/§6.4） | 三目标，其余分项均可allow；可触发真实身份过期 | callBatch三目标并收集实际判决 | AUTH_EXPIRED，不刷新；整批不接纳，零EXEC、零deliver业务、零Invoke；允许已发AUTH，不缩减目标 |  真实全链路与协议观察 |
| FEAT-096.auth.rdcDown | 多目标RDC不可达（Feature A9/A10/A21/§6.4） | 三目标，其余分项均可allow；可触发RDC不可达 | callBatch三目标并收集实际判决 | RDC_UNAVAILABLE；整批不接纳，零EXEC、零deliver业务、零Invoke；允许已发AUTH，不缩减目标 |  真实全链路与协议观察 |
| FEAT-096.auth.rdcTimeout | 多目标RDC不响应（Feature A9/A10/A21/§6.4） | 三目标，其余分项均可allow；可触发RDC不响应 | callBatch三目标并收集实际判决 | RDC_UNAVAILABLE且有界超时；整批不接纳，零EXEC、零deliver业务、零Invoke；允许已发AUTH，不缩减目标 |  真实全链路与协议观察 |
| FEAT-096.auth.rdcDatabase | 多目标RDC数据库故障（Feature A9/A10/A21/§6.4） | 三目标，其余分项均可allow；可触发RDC数据库故障 | callBatch三目标并收集实际判决 | RDC_UNAVAILABLE；整批不接纳，零EXEC、零deliver业务、零Invoke；允许已发AUTH，不缩减目标 |  真实全链路与协议观察 |
| FEAT-096.auth.identityDependency | 多目标身份依赖故障（Feature A9/A10/A21/§6.4） | 三目标，其余分项均可allow；可触发身份依赖故障 | callBatch三目标并收集实际判决 | IAM_UNAVAILABLE，不包装成无权；整批不接纳，零EXEC、零deliver业务、零Invoke；允许已发AUTH，不缩减目标 |  真实全链路与协议观察 |
| FEAT-096.auth.auditFailure | 多目标可靠审计失败（Feature A9/A10/A21/§6.4） | 三目标，其余分项均可allow；可触发可靠审计失败 | callBatch三目标并收集实际判决 | AUDIT_UNAVAILABLE；整批不接纳，零EXEC、零deliver业务、零Invoke；允许已发AUTH，不缩减目标 |  真实全链路与协议观察 |
| FEAT-096.auth.validationError | 多目标RDC真实400参数拒绝（Feature A9/A10/A21/§6.4） | 三目标，其余分项均可allow；可触发RDC真实400参数拒绝 | callBatch三目标并收集实际判决 | VALIDATION_FAILED，不包装成无权；整批不接纳，零EXEC、零deliver业务、零Invoke；允许已发AUTH，不缩减目标 |  真实全链路与协议观察 |
| FEAT-096.auth.missingVerdict | 丢失一个真实判决（Feature A21） | 真实RDC均allow；可仅截断C判决回向传输 | 提交三目标，保留B/D判决，阻断C直到期限 | 明确缺失/超时，整批零EXEC、零业务；不能用已有两项批准补足第三项 |  真实全链路与协议观察 |
| FEAT-096.auth.delayedVerdict | 判决未齐时禁止提前EXEC（Feature A19/A21） | B/D先allow，C真实响应被延迟且未超时 | 先观察延迟窗口，再放行C响应 | C判决到达前零EXEC、零业务投递、零Invoke；全量真实allow后才3 EXEC。父查询状态名仅记录，不要求新增AUTHORIZING或禁止ACTIVE等未冻结枚举 |  真实服务+延迟回向代理 |
| FEAT-096.auth.bypassed | 非实际allow不得批准（Feature A10） | 真实RDC存在可配置BYPASSED/非实际判决状态；合同可观测 | 触发非实际allow判决 | 不当作批准，不发EXEC，零Invoke；禁止用测试伪造allow替代真实结果 |  真实RDC配置；合同待澄清： BYPASSED合法触发及响应Schema需确认 |
| FEAT-096.auth.revokeNextBatch | 新批次实时见撤权（Feature A24） | 首批正常完成；真实RDC权限可更新 | 撤销C许可，再提交相同固定列表的新批次 | 新批AUTH重新实时查；C拒绝导致整批零EXEC；不复用上批allow |  真实全链路与协议观察 |
| FEAT-096.direct.revokeNextRequest | 新DIRECT实时见撤权（Feature A24） | 先有一次成功单调用；真实RDC权限可更新 | 撤销目标许可后再次单调用 | 第二次实时许可检查拒绝，目标无新增Invoke，不沿用旧allow |  真实全链路与协议观察 |
| FEAT-096.approval.missing | 无批准拒绝（Feature A20/§6.4） | 从未发送该批AUTH；请求协议冻结 | 向真实Broker发送对应EXEC | NO_APPROVAL，零投递/Invoke；不能转DIRECT或重新实时判权后绕过批准 |  真实AUTH+受控协议注入 |
| FEAT-096.approval.expired | 批准过期拒绝（Feature A20/§6.4） | 实际AUTH已allow，等待已配置批准TTL到期；请求协议冻结 | 向真实Broker发送对应EXEC | NO_APPROVAL，零投递/Invoke；不能转DIRECT或重新实时判权后绕过批准 |  真实AUTH+受控协议注入 |
| FEAT-096.approval.wrongParent | 跨父批次批准挪用拒绝（Feature A20/§6.4） | 实际批准属于原parent；同target/child/token，Relay不变且TTL内 | 更换parent发送EXEC；拒绝成立后用原parent发送EXEC作正对照 | 错parent返回NO_APPROVAL且零投递/Invoke、零重判/降级；原parent批准仍可投递且不重判 |  真实AUTH+受控协议注入 |
| FEAT-096.approval.wrongTarget | 跨目标批准挪用拒绝（Feature A20/§6.4） | 实际批准只属于B，EXEC目标为C；请求协议冻结 | 向真实Broker发送对应EXEC | NO_APPROVAL，零投递/Invoke；不能转DIRECT或重新实时判权后绕过批准 |  真实AUTH+受控协议注入 |
| FEAT-096.approval.wrongSubject | 跨主体批准挪用拒绝（Feature A20/§6.4） | 真实批准主体与EXEC主体不同；请求协议冻结 | 向真实Broker发送对应EXEC | NO_APPROVAL，零投递/Invoke；不能转DIRECT或重新实时判权后绕过批准 |  真实AUTH+受控协议注入；合同待澄清： 主体/租户/caller绑定Schema待TBD-06 |
| FEAT-096.approval.wrongTenant | 跨租户批准挪用拒绝（Feature A20/§6.4） | 真实批准租户与EXEC租户不同；请求协议冻结 | 向真实Broker发送对应EXEC | NO_APPROVAL，零投递/Invoke；不能转DIRECT或重新实时判权后绕过批准 |  真实AUTH+受控协议注入；合同待澄清： 主体/租户/caller绑定Schema待TBD-06 |
| FEAT-096.approval.wrongCaller | 跨caller批准挪用拒绝（Feature A20/§6.4） | 真实批准caller与EXEC caller不同；请求协议冻结 | 向真实Broker发送对应EXEC | NO_APPROVAL，零投递/Invoke；不能转DIRECT或重新实时判权后绕过批准 |  真实AUTH+受控协议注入；合同待澄清： 主体/租户/caller绑定Schema待TBD-06 |
| FEAT-096.approval.saveFailure | 批准保存失败不回allow（Feature A20） | 真实RDC allow，批准存储写入可被网络隔离 | 阻断批准存储写入后提交AUTH | 不返回allow，不发业务EXEC/不Invoke；恢复后也不能把未保存批准视作有效 |  真实批准存储故障 |
| FEAT-096.approval.relayRestart | Relay重启后验真实批准（Feature A20） | 真实AUTH已批准但EXEC未发 | 重启Relay后在TTL内发对应EXEC | TTL内真实批准可恢复并允许对应EXEC；批准丢失导致NO_APPROVAL虽保持fail-closed，仍判恢复要求失败；绝不因记录丢失直接放行 |  真实AUTH+Relay重启 |
| FEAT-096.approval.relaySwitch | 多Relay实例共享批准（Feature A20） | 两Relay共享正式批准存储，AUTH在实例1成功 | EXEC由实例2消费 | 可校验同一有效批准并转发；不能依赖实例1内存或跳过批准 |  多Relay真实部署 |
| FEAT-096.approval.rdcDownAfterAllow | 批准有效时EXEC不重查RDC（Feature A10/A19） | 三目标实际allow且批准有效；callee验证通道仍可用 | 只阻断Relay到RDC，再提交对应EXEC | EXEC仅验批准而投递，relay新增许可RPC零；不受新AUTH判权故障误阻断 |  分角色RDC网络故障 |
| FEAT-096.approval.revokeAfterAllow | 已有批准不承诺实时撤权（Feature A24） | AUTH实际allow且批准有效；callee身份仍有效 | 撤销Agent许可再执行原批准EXEC | Relay不再许可判权；按有效批准转发，保留已执行事实；不要求即时原子撤权 |  真实全链路与协议观察 |
| FEAT-096.wire.authToken | caller到Broker的AUTH原token透传（Feature A22/L2§3.1/4.7） | 非空唯一诊断token、三目标；仅检查传输不宣称身份allow | callBatch，观察caller→broker→relay真实请求 | 三目标各有独立AUTH/correlationId与childId；Broker请求authorization与原值相等，parent正确；token不入inlinePayload正文，仅输出脱敏布尔值 |  只读Broker与透明观察 |
| FEAT-096.wire.execToken | EXEC原token到callee（Feature A22/L2§3.1/4.7） | 真实AUTH全allow，token有效 | 继续EXEC并观察callee入口及身份复核请求 | 原token不改写地传至callee；父子目标不串线，原token不出现在业务正文 |  只读Broker与透明RDC观察 |
| FEAT-096.wire.nestedToken | 中间caller继续传原token（Feature L2§3.5/A22） | A经Bus调用B，B按正式入口再调用C/D | 发起嵌套协同 | B发起的下游AUTH/EXEC保留A原用户token；不替换为B服务身份 |  真实多跳Agent |
| FEAT-096.wire.missingMode | 缺失请求模式拒绝（Feature A22/A26） | 其余字段有效；原始N及模式绑定合同冻结 | 向真实Broker注入缺失请求模式请求 | 明确拒绝，零业务投递；不默认DIRECT、不绕过全量协调 |  真实Broker协议注入；合同待澄清： TBD-04模式/原始N绑定编码待冻结 |
| FEAT-096.wire.unknownMode | 未知请求模式拒绝（Feature A22/A26） | 其余字段有效；原始N及模式绑定合同冻结 | 向真实Broker注入未知请求模式请求 | 明确拒绝，零业务投递；不默认DIRECT、不绕过全量协调 |  真实Broker协议注入；合同待澄清： TBD-04模式/原始N绑定编码待冻结 |
| FEAT-096.wire.conflictingMode | 与原批固定模式冲突拒绝（Feature A22/A26） | 其余字段有效；原始N及模式绑定合同冻结 | 向真实Broker注入与原批固定模式冲突请求 | 明确拒绝，零业务投递；不默认DIRECT、不绕过全量协调 |  真实Broker协议注入；合同待澄清： TBD-04模式/原始N绑定编码待冻结 |
| FEAT-096.wire.directMany | DIRECT携带原始多目标拒绝（Feature A22/A26） | 其余字段有效；原始N及模式绑定合同冻结 | 向真实Broker注入DIRECT携带原始多目标请求 | 明确拒绝，零业务投递；不默认DIRECT、不绕过全量协调 |  真实Broker协议注入；合同待澄清： TBD-04模式/原始N绑定编码待冻结 |
| FEAT-096.wire.noDowngrade | NO_APPROVAL后不降级DIRECT（Feature A26） | 原始N>=2且EXEC因无批准被拒 | 观察拒绝后的完整期限窗口 | 保留NO_APPROVAL；无DIRECT补救，无缩批或额外业务执行 |  真实全链路与协议观察 |
| FEAT-096.wire.responseCompatible | 响应不按请求模式判权（Feature A22/§6.2） | 真实在途任务，响应仍按既有协议回传 | 完成任务并阻断新的Relay许可查询 | 响应可回原caller/子调用；不会因缺请求phase或被误标EXEC再次许可判权 |  真实业务响应与分方向网络故障 |
| FEAT-096.wire.payloadIsolation | 正文不得覆盖通信关联或身份（Feature §6.2/§8） | 请求正文含与真实父子/身份不同的canary字段 | 提交真实批次 | 以正式信封关联/身份为准；正文不能挪用其他批次、不能给无权目标授权 |  真实业务canary |
| FEAT-096.callee.verifySuccess | 每Invoke执行身份复核（Feature A22/§7.1） | Relay真实allow，callee身份有效 | 执行三目标并比较RDC与业务记录 | 每个实际Invoke之前有identities:verify成功；使用当前角色，不用Relay许可代替复核 |  真实RDC透明观察 |
| FEAT-096.callee.verifyFailure | callee身份失败不Invoke（Feature A22） | AUTH实际allow；在callee复核时真实身份变为不可接受 | 继续执行至callee身份复核 | 返回真实身份错误且该callee Invoke=0；其他已执行事实保留，不虚称整批回滚 |  真实RDC身份状态变更 |
| FEAT-096.callee.auditFailure | callee审计失败不Invoke（Feature A22） | Relay已允许；callee复核审计依赖可故障 | 触发callee复核的真实审计失败 | 失败明确返回，该callee Invoke=0，不用Relay审批代替callee检查 |  按角色审计故障 |
| FEAT-096.state.working | WORKING不是完成（Feature A3/A15/§6.3） | B完成、C/D工作中可由真实业务或公开任务动作稳定产生 | 执行并轮询产品query | 父保持ACTIVE/PENDING，工作中子非成功；结果始终按原目标顺序，不以RESPONSE到达当TERMINAL |  真实任务状态控制 |
| FEAT-096.state.inputRequired | INPUT_REQUIRED不是成功（Feature A3/A15/§6.3） | B完成、C等待输入、D工作中可由真实业务或公开任务动作稳定产生 | 执行并轮询产品query | C保持INPUT_REQUIRED，父ACTIVE/PENDING，不自动续跑；结果始终按原目标顺序，不以RESPONSE到达当TERMINAL |  真实任务状态控制 |
| FEAT-096.state.allSucceeded | 全成功归集（Feature A3/A15/§6.3） | 三个子均COMPLETED可由真实业务或公开任务动作稳定产生 | 执行并轮询产品query | 父SETTLED/ALL_SUCCEEDED，三个结果与任务一一对应；结果始终按原目标顺序，不以RESPONSE到达当TERMINAL |  真实任务状态控制 |
| FEAT-096.state.partialFailure | 部分失败归集（Feature A3/A15/§6.3） | B为COMPLETED，C为FAILED，D为COMPLETED；真实业务可稳定产生 | 执行并轮询产品query | 父SETTLED/PARTIAL_FAILURE，各失败终态原样保留；结果始终按原目标顺序，不以RESPONSE到达当TERMINAL |  真实任务状态控制 |
| FEAT-096.state.noSuccess | 全部无成功归集（Feature A3/A15/§6.3） | B 的真实 Task 为 FAILED、C 在接纳前明确拒绝、D 的真实 Task 为 CANCELED；独立观察任务与拒绝事实 | 执行并轮询产品query | 父 SETTLED/NO_SUCCESS，无伪造成功；B/D 保留真实终态，C 失败显式可见但不推断必须为 REJECTED；结果按原目标顺序，不以 RESPONSE 到达当 TERMINAL |  真实任务状态控制 |
| FEAT-096.state.arrivalOrder | 乱序完成仍按原目标序返回（Feature A4/§6.3） | 固定B/C/D且完成顺序D/B/C | 提交并查询各阶段结果 | 按child正确归集，数组仍B/C/D；不主张C6旧修订覆盖保护 |  真实业务延迟 |
| FEAT-096.query.child | 查询当前作用域的指定子调用（Feature A15/§4） | 同一父下三条真实子调用 | 按原parent+child查询 | 仅返回指定子正确状态与结果，不串其他子 |  产品query |
| FEAT-096.query.crossScope | 跨作用域查询拒绝（Feature A15/§4） | 两个主体/租户各自存在真实批次 | 使用另一作用域查询parent或child | 明确拒绝且不泄漏他人状态/结果；不限定403/404或精确错误码。作用域输入与可信绑定未冻结部分单列待澄清 |  正式query作用域输入；合同待澄清： QueryRequest作用域合同需冻结 |
| FEAT-096.store.admissionRestart | 受理后重启原记录可查（Feature A1/A13） | 实际接纳，Redis数据保留，已有父子任务关联 | 重启caller，以原ID调用query | 原父子、模式和任务关联可查；不重新提交业务，不恢复死亡future |  caller进程重启 |
| FEAT-096.store.directWrite | DIRECT保存失败（Feature A13/A23/§6.1） | 已定位对应阶段但尚未发送；真实Redis写故障 | 在DIRECT保存窗口阻断Redis后提交/继续 | 不发送该阶段请求，不返回对应成功接纳；公开存储错误，不静默用memory |  真实Redis故障与阶段屏障 |
| FEAT-096.store.authWrite | AUTH保存失败（Feature A13/A23/§6.1） | 已定位对应阶段但尚未发送；真实Redis写故障 | 在AUTH保存窗口阻断Redis后提交/继续 | 不发送该阶段请求，不返回对应成功接纳；公开存储错误，不静默用memory |  真实Redis故障与阶段屏障 |
| FEAT-096.store.directPendingWrite | DIRECT在途保存失败（Feature §6.1/A13/A26） | outbox可写但pending写权限被真实Redis拒绝；目标就绪 | 提交单调用并观察故障及恢复窗口 | 不因outbox已保存而继续发送；明确存储失败、零请求、零Invoke | 真实Redis分项写故障 |
| FEAT-096.store.authPendingWrite | AUTH在途保存失败（Feature §6.1/A23） | outbox可写但pending写权限被真实Redis拒绝；三个目标就绪 | 提交三目标批调用并观察故障及恢复窗口 | 不发送AUTH或EXEC；明确存储失败、零请求、零Invoke | 真实Redis分项写故障 |
| FEAT-096.store.execWrite | EXEC保存失败（Feature A13/A23/§6.1） | 已定位对应阶段但尚未发送；真实Redis写故障 | 在EXEC保存窗口阻断Redis后提交/继续 | 不发送该阶段请求，不返回对应成功接纳；公开存储错误，不静默用memory |  真实Redis故障与阶段屏障 |
| FEAT-096.store.productionMemory | 生产memory启动拒绝（Feature A13/§6.6） | 正式production profile，store.type=memory | 启动正式Runtime | 启动期明确拒绝，不进入ready；失败原因指向不满足持久存储前提 |  配置变体进程 |
| FEAT-096.store.redisAof | Redis AOF配置满足持久前提（Feature A13/§3.1） | Redis AOF everysec或always，正式production profile | 部署核验并执行受理/Runtime重启 | 配置可核验且原记录可查；不承诺基础设施任意崩溃零丢失 |  部署配置及重启查询 |
| FEAT-096.store.redisRdb | Redis RDB配置满足持久前提（Feature A13/§3.1） | Redis启用RDB持久化，正式production profile | 部署核验并执行受理/Runtime重启 | RDB已启用且Runtime重启原记录可查；不把快照间隔算零丢失承诺 |  部署配置及重启查询 |
| FEAT-096.store.redisVolatile | Redis无AOF/RDB部署不合格（Feature A13/§8） | Redis AOF和RDB均关闭 | 执行部署持久性检查 | 部署期不认定满足生产持久化前提；不擅自要求文档未规定的Java异常类 |  Redis部署配置核验 |
| FEAT-096.store.redisCrashBoundary | Redis基础设施故障恢复点（Feature §2/§6.1） | 已记录AOF/RDB策略与成功受理标识 | 受控Redis重启/恢复后查询原批次 | 记录实际恢复点与丢失窗口；按策略边界判断，不宣称everysec或RDB零丢失 |  真实Redis故障 |
| FEAT-096.ack.callerSaveFailure | caller响应保存失败不ACK（Feature A2/§6.1） | 真实callee响应已到达caller，持久存储故障 | 阻断caller保存后重启、恢复存储并重新消费 | 未保存响应可重投并最终query到正确结果；无静默确认丢失 |  方向性Redis故障+真实Broker消费观察 |
| FEAT-096.ack.calleeSaveFailure | callee投影失败不ACK（Feature A2/§6.6） | 真实业务执行后投影存储故障 | 阻断callee保存再恢复并重启消费 | 未持久化请求不提前确认；恢复后原关联结果可查，不承诺执行精确一次 |  callee存储故障 |
| FEAT-096.ack.authVerdictSave | AUTH判决保存失败不确认（Feature A23/§6.4.1） | 真实判决到达、caller存储不可写 | 阻断判决持久化并恢复 | 未保存判决可重新消费，不根据丢失判决猜allow，不发未经全量协调EXEC |  真实判决回向故障 |
| FEAT-096.buffer.matchAfterRestart | 响应先到后匹配（Feature A6） | caller重启窗口内响应先到、pending稍后恢复 | 恢复pending并query原批次 | 响应可靠保留并匹配原子，结果不丢；匹配保存后确认 |  caller重启及响应传输屏障 |
| FEAT-096.buffer.ttlDeadLetter | 未匹配响应到期可靠死信（Feature A6） | 真实响应持续未匹配直到配置TTL | 等待TTL并观察公开死信通道 | 原关联可靠转死信后才确认，不静默丢弃；公开持久记录/ACK观察缺失时相关检查BLOCKED。调用日志不证明持久保存，不限定死信Schema或保留期 |  真实响应延迟+公开死信观察 |
| FEAT-096.buffer.writeFailure | 未匹配缓冲写失败不ACK（Feature A6） | pending未恢复且缓冲存储故障 | 响应到达后恢复存储与pending | 响应仍可重新消费并匹配，不因缓冲失败丢弃 |  真实存储故障 |
| FEAT-096.buffer.deadLetterFailure | 死信转存失败不ACK（Feature A6） | 未匹配已超TTL，死信存储/通道故障 | 恢复死信通道 | 转存失败不ACK，恢复后可靠转存原关联；必须观察故障发生后消费位点，不能用TTL前位点证明转存后行为。观察不足BLOCKED，不按源码字符串判FAIL |  真实死信通道故障 |
| FEAT-096.recovery.authPending | AUTH未齐重启（Feature A5/A14/A23/A26） | 部分真实判决未到；Redis持久状态保留 | 证实阶段屏障命中后重启caller，再观察原调用 | 继续受控收集/恢复；未全allow零EXEC；模式父子不变；屏障未命中记INCONCLUSIVE，不把启动失败算产品恢复失败 |  外部阶段屏障+进程重启 |
| FEAT-096.recovery.approvedUnsent | 获批且EXEC确定未发重启（Feature A5/A14/A23/A26） | 全allow且批准TTL内，EXEC确定未发；Redis持久状态保留 | 证实阶段屏障命中后重启caller，再观察原调用 | 仅对可证明确定未发的意图要求按有效批准恢复；原模式/成员不变。SDK前屏障不自动证明SENDING可重放；不确定边界联动#781待澄清。真实Task产生后才检查结果投影 |  外部阶段屏障+进程重启 |
| FEAT-096.recovery.expiredUnsent | 批准过期且确定未发重启（Feature A5/A14/A23/A26） | EXEC确定未发，重启跨过批准TTL；Redis持久状态保留 | 证实阶段屏障命中后重启caller，再观察原调用 | 过期批准不得放行业务；若重AUTH，原完整成员全部真实allow后才EXEC。恢复呈现合同未冻结时不强制NO_APPROVAL或父终态，保留原关联、不盲重放 |  外部阶段屏障+进程重启 |
| FEAT-096.recovery.expiredDenied | 过期重新AUTH遇撤权（Feature A5/A14/A23/A26） | 批准过期、EXEC确定未发且C已撤权；Redis持久状态保留 | 证实阶段屏障命中后重启caller，再观察原调用 | 撤权后不得执行业务或缩减原成员；实际重AUTH遇deny不得EXEC。未采用重AUTH时不强制特定错误码/恢复终态，呈现部分待澄清 |  外部阶段屏障+进程重启 |
| FEAT-096.recovery.execUnknown | EXEC已发或发送未知重启（Feature A5/A14/A23/A26） | 至少一子发送结果无法确认；Redis持久状态保留 | 证实阶段屏障命中后重启caller，再观察原调用 | 保留UNRESOLVED及已发事实，不自动创建/重发业务；屏障未命中记INCONCLUSIVE，不把启动失败算产品恢复失败 |  外部阶段屏障+进程重启 |
| FEAT-096.recovery.directUnsent | DIRECT确定未发重启（Feature A5/A14/A23/A26） | 单目标DIRECT已保存且确定未发；Redis持久状态保留 | 证实阶段屏障命中后重启caller，再观察原调用 | 确定未发按原DIRECT模式恢复、Relay实时判权；无AUTH/EXEC。持久状态若为SENDING/UNRESOLVED则先明确发送边界，不强制盲重放；无真实Task时不独立报query丢结果 |  外部阶段屏障+进程重启 |
| FEAT-096.recovery.directUnknown | DIRECT已发未知重启（Feature A5/A14/A23/A26） | 单目标已发但结果未知；Redis持久状态保留 | 证实阶段屏障命中后重启caller，再观察原调用 | 保留UNRESOLVED，不盲重放也不改两阶段；屏障未命中记INCONCLUSIVE，不把启动失败算产品恢复失败 |  外部阶段屏障+进程重启 |
| FEAT-096.recovery.pendingResult | 在途重启后响应销账（Feature A5/A14/A23/A26） | 已提交真实业务，结果未回caller；Redis持久状态保留 | 证实阶段屏障命中后重启caller，再观察原调用 | 原pending恢复后接收真实响应，原IDquery可取结果；屏障未命中记INCONCLUSIVE，不把启动失败算产品恢复失败 |  外部阶段屏障+进程重启 |
| FEAT-096.dispatch.retryable | 第K条确定未发瞬时失败（Feature A7/A14/§6.5） | 全部AUTH通过、EXEC意图已保存，按目标可控故障 | 在第K条EXEC提交窗口触发第K条确定未发瞬时失败 | 已发不回滚；未发子RETRYABLE，故障恢复后补发；其他子DISPATCHED事实保留，不缩减、不伪造整批零执行 |  真实Broker方向性故障 |
| FEAT-096.dispatch.permanent | 第K条确定永久失败（Feature A7/A14/§6.5） | 全部AUTH通过、EXEC意图已保存，按目标可控故障 | 在第K条EXEC提交窗口触发第K条确定永久失败 | 该子FAILED，不无限重试；失败成员仍在结果集；其他子DISPATCHED事实保留，不缩减、不伪造整批零执行 |  真实Broker方向性故障 |
| FEAT-096.dispatch.unknown | 第K条发送确认丢失（Feature A7/A14/§6.5） | 全部AUTH通过、EXEC意图已保存，按目标可控故障 | 在第K条EXEC提交窗口触发第K条发送确认丢失 | 该子UNRESOLVED，保留可能已执行事实，不自动重发；其他子DISPATCHED事实保留，不缩减、不伪造整批零执行 |  真实Broker方向性故障 |
| FEAT-096.stop.unsent | 停止确定未发送（Feature A17/§4） | 存在确定未发的成员；本实现以AUTH未齐、三个EXEC均未发为窗口 | 调用stopNotStarted并query原批次，恢复判决传输后持续观察 | 未发成员标CANCELED且不发送；停止是本地动作，不产生额外判权/总线请求 |  产品stop/query+发送观察 |
| FEAT-096.stop.sent | 已发送成员不可召回（Feature A17/§4） | 至少一子已经派发 | 调用stopNotStarted并query原批次 | 已发子继续保留真实状态/结果，不伪造远程cancel；停止是本地动作，不产生额外判权/总线请求 |  产品stop/query+发送观察 |
| FEAT-096.stop.unknown | 发送未知成员不可假取消（Feature A17/§4） | 一子UNRESOLVED | 调用stopNotStarted并query原批次 | 未知事实保留，不改成确定未发取消；停止是本地动作，不产生额外判权/总线请求 |  产品stop/query+发送观察 |
| FEAT-096.stop.race | 停止与发送竞争（Feature A17/§4） | 可控制发送竞争窗口 | 调用stopNotStarted并query原批次 | 按实际已发/未发事实处理，无双重终态、无额外重发；停止是本地动作，不产生额外判权/总线请求 |  产品stop/query+发送观察 |
| FEAT-096.stop.crossScope | 跨作用域停止拒绝（Feature A17） | 另一个主体/租户有真实批次 | 以非法作用域调用stopNotStarted | 明确拒绝、不改变受害任务、不泄漏结果；200成功受理回执不能仅因无副作用就视为拒绝，不限定具体拒绝码 |  正式stop作用域输入；合同待澄清： StopRequest作用域合同需冻结 |
| FEAT-096.capacity.globalConcurrency | 总并发有界（Feature A11） | 配置可核验max-concurrency，真实下游长任务占满额度 | 提交超额调用后释放原任务 | 同时活跃数不超实际配置；超额可观察排队或明确拒绝，不静默丢失。接受future失败或批次子项失败，不限定顶层错误码 |  真实长任务与外部活跃计数 |
| FEAT-096.capacity.perAgentQuota | 单目标配额有界（Feature A11） | 配置可核验per-agent-quota，真实下游长任务占满额度 | 提交超额调用后释放原任务 | 单目标活跃数不超实际配置；超额可观察排队或明确拒绝，不静默丢失。接受future失败或批次子项失败，不限定错误Schema |  真实长任务与外部活跃计数 |
| FEAT-096.capacity.queueTimeout | 排队到期反馈（Feature A11） | 真实长任务占满配额直到queue-timeout | 提交并等待配置期限 | 在已核验排队期限内有界拒绝/失败；接受批次子项明确派发失败；被拒成员释放额度后不得晚执行，不误禁止同批已接受成员执行 |  真实业务延迟 |
| FEAT-096.capacity.calleeLanes | callee原车道并发保护保持（Feature A11） | callee既有配额已核验，caller多目标并发开启 | 并发发起不同既有车道请求 | 被调方原限额/拒绝语义仍成立，不被caller扇出替换；只验FEAT096回归边界 |  正式callee并发配置 |
| FEAT-096.registry.notReady | caller未就绪拒绝（Feature A16） | caller进程可接入但Agent尚未ready | 尝试callBatch/正式接收入口 | 明确不可用；该未就绪/不可发现目标Invoke=0，无缩批静默成功 |  真实RDC与生命周期控制 |
| FEAT-096.registry.registrationFailure | 登记失败拒绝（Feature A16） | 真实RDC登记通道受阻 | 尝试callBatch/正式接收入口 | 明确不可用；该未就绪/不可发现目标Invoke=0，无缩批静默成功 |  真实RDC与生命周期控制 |
| FEAT-096.registry.healthLost | 目标健康失效拒绝（Feature A16） | 已登记目标后来健康失效 | 尝试callBatch/正式接收入口 | 明确不可用；该未就绪/不可发现目标Invoke=0，无缩批静默成功 |  真实RDC与生命周期控制 |
| FEAT-096.registry.noCandidates | 无候选拒绝（Feature A16） | 目标没有注册候选 | 尝试callBatch/正式接收入口 | 明确不可用；该未就绪/不可发现目标Invoke=0，无缩批静默成功 |  真实RDC与生命周期控制 |
| FEAT-096.stream.independent | 每子独立SSE（Feature A8） | 三目标全流式且实际授权成功 | 分别订阅每子streamRef，交错产生真实输出 | 3独立引用/订阅，子canary不串线；流数据经SSE不进Bus正文 |  真实流式Agent+SSE客户端 |
| FEAT-096.stream.closeSibling | 单子流关闭不影响兄弟（Feature A8/SC-06） | 三个已建立SSE并仍工作中 | 关闭C订阅，继续读取B/D | B/D继续到达正确数据，C关闭不导致兄弟终止 |  独立SSE客户端 |
| FEAT-096.stream.eofNotTerminal | SSE EOF不当任务完成（Feature A8） | 任务WORKING且流可被网络中断 | 断开SSE后query/GetTask | 不因EOF标COMPLETED，按真实Task状态校准 |  SSE网络故障 |
| FEAT-096.stream.invalidRef | 非法引用拒绝（Feature A8） | 已有合法真实streamRef及可控非法引用条件 | 通过正式SSE订阅入口请求非法引用 | 明确拒绝，无目标流内容泄漏；不破坏已有合法订阅 |  正式streamRef/SSE作用域输入 |
| FEAT-096.stream.expiredRef | 过期引用拒绝（Feature A8） | 已有合法真实streamRef及可控过期引用条件 | 通过正式SSE订阅入口请求过期引用 | 明确拒绝，无目标流内容泄漏；不破坏已有合法订阅 |  正式streamRef/SSE作用域输入 |
| FEAT-096.stream.crossTenant | 跨租户引用拒绝（Feature A8） | 已有合法真实streamRef及可控跨租户引用条件 | 通过正式SSE订阅入口请求跨租户引用 | 明确拒绝，无目标流内容泄漏；不破坏已有合法订阅 |  正式streamRef/SSE作用域输入 |
| FEAT-096.stream.crossTask | 跨任务引用拒绝（Feature A8） | 同一Agent、身份和租户下两个真实WORKING Task，各自引用合法可订阅 | 对任务一提交任务二的真实引用，其余输入不变 | 明确拒绝，无目标流内容泄漏；任务一原合法订阅继续收帧 |  正式streamRef/SSE作用域输入 |
| FEAT-096.stream.overQuota | 订阅超限拒绝（Feature A8） | 已有合法真实streamRef及可控订阅超限条件 | 通过正式SSE订阅入口请求订阅超限 | A8超限拒绝要求保留；配额维度、实际限值及公开观察边界未冻结时BLOCKED，不以8或9个连接作为产品阈值 |  正式streamRef/SSE作用域输入 |
| FEAT-096.token.deadlineBudget | 期限超有效期接纳前拒绝（Feature A24） | 真实身份可提供可信token有效期，非从opaque字符串猜测 | 提交任务期限超出有效期/预算 | 可信有效期和预算合同冻结后验证接纳前拒绝，不新发DIRECT/EXEC、不刷新token；AUTH不等于业务发送。当前TBD-07未冻结为BLOCKED |  真实短期身份材料；合同待澄清： TBD-07可信有效期/预算合同待冻结 |
| FEAT-096.token.expireBeforeDirect | 运行中过期不发新DIRECT（Feature A24） | 单目标确定未发且token在等待时真实过期 | 解除发送屏障 | 可信有效期输入和产品发送边界明确后验证过期不新发DIRECT；区分任务deadline与token到期。当前合同/屏障不足BLOCKED，不要求特定过期错误码 |  真实短期token+发送屏障 |
| FEAT-096.token.expireBeforeExec | 运行中过期不发新EXEC（Feature A24） | AUTH已allow但EXEC未发，token随后过期 | 解除EXEC屏障 | 可信有效期输入和产品发送边界明确后验证过期不新发EXEC、保留已有事实；区分任务deadline与token到期。当前合同/屏障不足BLOCKED |  真实短期token+阶段屏障 |
| FEAT-096.token.noLeak | 日志模型结果不泄漏token（Feature A24/§6.4） | 唯一诊断canary作为真实可用token；安全内存比较 | 完成允许及拒绝路径，扫描本轮日志/审计正文/模型请求/结果 | 原token不出现在上述输出；只记录匹配布尔值/计数，不将信封可靠存储本身判泄漏 |  只读输出观察与内存canary |
| FEAT-096.token.terminalCleanup | 终态清理认证材料（Feature A24） | 真实任务终态且公开清理策略/观察面冻结 | 等待配置清理边界并核验公开保留证据 | 保留终态清理与无泄漏要求；按冻结清理边界核验材料处置及非敏感对账。当前TBD-07/公开观察不足BLOCKED，有限等待不证明永久不清理 |  正式清理观察面；合同待澄清： TBD-07清理期限与外部可观察证据待冻结 |
| FEAT-096.token.unresolvedRetention | 未知及死信有界保留处置（Feature A24） | 真实UNRESOLVED/缓冲/死信，正式保留策略冻结 | 跨保留边界观察处置与对账 | 按冻结保留边界核验显式处置和原关联，不自定30m/24h；当前TBD-07/公开观察不足BLOCKED，不把源码无TTL等同已实测永久保留 |  正式清理/死信观察面；合同待澄清： TBD-07保留处置及外部证据待冻结 |
| FEAT-096.direct.outcomeRdcDatabase | outcomeRDC数据库故障（Feature A25/§6.4） | 仅对应真实依赖故障，其余前置满足 | 通过对应单目标入口调用 | RDC_UNAVAILABLE且不投递，不把提交标识作为许可成功；明确失败持久可查；无AUTH/EXEC往返 |  真实服务与协议观察 |
| FEAT-096.direct.outcomeRdcTimeout | outcomeRDC无响应（Feature A25/§6.4） | 仅对应真实依赖故障，其余前置满足 | 通过对应单目标入口调用 | RDC_UNAVAILABLE且不投递，不把提交标识作为许可成功；明确失败持久可查；无AUTH/EXEC往返 |  真实服务与协议观察 |
| FEAT-096.direct.outcomeIdentityDependency | outcome身份依赖故障（Feature A25/§6.4） | 仅对应真实依赖故障，其余前置满足 | 通过对应单目标入口调用 | IAM_UNAVAILABLE且不投递，不把提交标识作为许可成功；明确失败持久可查；无AUTH/EXEC往返 |  真实服务与协议观察 |
| FEAT-096.direct.batchOneRdcDatabase | batchOneRDC数据库故障（Feature A25/§6.4） | 仅对应真实依赖故障，其余前置满足 | 通过对应单目标入口调用 | RDC_UNAVAILABLE且不投递，不把提交标识作为许可成功；明确失败持久可查；无AUTH/EXEC往返 |  真实服务与协议观察 |
| FEAT-096.direct.batchOneRdcTimeout | batchOneRDC无响应（Feature A25/§6.4） | 仅对应真实依赖故障，其余前置满足 | 通过对应单目标入口调用 | RDC_UNAVAILABLE且不投递，不把提交标识作为许可成功；明确失败持久可查；无AUTH/EXEC往返 |  真实服务与协议观察 |
| FEAT-096.direct.batchOneIdentityDependency | batchOne身份依赖故障（Feature A25/§6.4） | 仅对应真实依赖故障，其余前置满足 | 通过对应单目标入口调用 | IAM_UNAVAILABLE且不投递，不把提交标识作为许可成功；明确失败持久可查；无AUTH/EXEC往返 |  真实服务与协议观察 |
| FEAT-096.stream.rdcFailureAfterStart | 新判权故障不误停既有SSE（Feature A10） | 真实任务SSE已建立且身份有效 | 仅切断Relay到RDC的新许可查询 | 原SSE仍可传输/校准Task，不因AUTH服务不可用而停止既有数据流 |  按角色隔离网络 |
| FEAT-096.wire.authCorrelation | 每阶段独立关联且父子稳定（Feature A4/§6.2） | 三目标真实完整流程可完成 | 比较AUTH、判决、EXEC、结果的公开关联 | 每阶段三个目标correlationId独立；parent/child跨阶段稳定；不要求AUTH和EXEC之间correlationId必然相同或不同 |  真实服务与协议观察 |
| FEAT-096.wire.relayToken | Relay接收后原token传至真实RDC（Feature A22/L2§3.1/4.7） | caller/Broker已有正确AUTH与原token；RDC真实端点可观察 | 由正常SDK提交三目标并观察Relay到RDC的请求 | Relay每目标将原token用于真实invocations:check；不解析正文替代信封身份；诊断身份拒绝不影响对传输原值的判断 |  透明RDC观察，仅输出内存等值结果；合同待澄清： 原token布尔等值观察已补齐；公共消息编解码修复后执行，诊断身份不要求allow |

## 6. Test Agent 与 Fixture

| 对象 | 类型 | 设计说明 |
|---|---|---|
| 主调A与B/C/D | 真实SUT | 使用指定差旅调用宿主和正式Runtime；业务调用/状态由真实Agent产生，适配层只转发公开API，不实现被测校验/批准/状态机 |
| RDC、Relay、RocketMQ、Redis、PostgreSQL | 真实SUT/依赖 | 真实注册、身份、许可、批准、可靠消息和持久化；故障时保留实际错误，不用mock补齐链路 |
| Broker/RDC只读观察 | Fixture | 固定起止位点，关联messageId/parent/child；RPC与业务计数分开；仅内存比较token，不输出原值 |
| 进程/网络/存储故障控制 | Fixture | 只作用本轮拥有的进程和端口；需证明已命中目标阶段，不能以固定sleep猜测持久提交/发送状态 |
| 业务任务与SSE驱动 | Fixture | 通过公开业务输入/任务动作形成状态，唯一canary区分各子；不固定LLM轮数/措辞，不伪造终态事件 |
| 多实例及64目标变体 | Fixture | 自动准备独立逻辑目标/实例与真实配置；每次恢复原拓扑，不能用同一agentId重复列表充当64目标 |

## 7. 关键链路断言

- N按原始列表固定；只统计caller→Relay请求，排除转发、响应、ACK、SSE及重投。物理数与按messageId去重数都记录；重投不能误计新的业务请求。
- 原始N=1：无独立AUTH/后续EXEC/批准前置，Relay实时判权一次；N≥2：每目标AUTH、全部实际allow后才EXEC，EXEC不重新许可判权。caller发现RPC不计许可RPC，callee身份复核另计。
- 提交标识不是业务接纳、更不是授权成功；AUTH失败允许已发AUTH，但EXEC/业务投递/Invoke必须为零。EXEC部分失败不要求所有目标零执行。
- WORKING/INPUT_REQUIRED/响应/SSE EOF不能当完成；最终终态和父汇总由产品query核验，原目标顺序、child与Task关联不变。
- 落库后确认需真实保存失败、重投与恢复结果组成外部证据；数据库key/反射/内部仓库读数不能作为通过依据。
- 恢复只补确定未发，未知保持UNRESOLVED；批准恢复丢失虽可fail-closed，仍不满足可靠恢复成功条件。阶段未命中为INCONCLUSIVE，不将超时或启动失败冒充该恢复用例FAIL。
- 仅违反已明确要求的预期才为FAIL；合同待澄清为BLOCKED；Fixture/环境异常为ERROR；blocked/env-gated不计通过。禁止捕获任意异常当负向通过，不从源码异常文本推导精确错误。
- 每条用例都不额外断言内部线程/表/key、逐字自然语言、未承诺的重试次数、精确一次或任意故障零丢失。

## 8. 执行策略


补充判定边界：接纳前拒绝且未创建真实 Task 时，不推断必须映射为 REJECTED；按 §6.5 验证失败成员明确可见。只有已观察到的真实 Task 终态才按 §6.3 逐项比对。跨作用域 stop 的无返回值接口若被接入层包装为固定成功回执，且未观察到越权停止，不由回执推断产品缺陷；拒绝观察不足单列 BLOCKED。

2026-11-20 严格原文补充：每个验收检查必须对应 FEAT 明文，不能由实现、issue 回复或合理性推断新增要求。§4/§6.4 的失败可见与可靠记录不限定顶层异常或子项结果承载位置；A22/A26 模式拒绝不限定未写明的错误码或判权 RPC 顺序；A1/A5 恢复核验原父子关联与结果，不要求完整 JSON 字节相同。A3/A15 明确真实 WORKING/INPUT_REQUIRED 与原目标顺序，但未冻结在途 runtimeTaskId 字段出现时机；缺少该字段仅记观察，不单独判 FAIL。最终真实 Task/结果关联仍按 A1/C2 核验。A8 非法引用须拒绝，不限定错误文案、诊断 error.data、HTTP 编码；保留实际隔离、无业务内容泄漏和合法流对照。stop 的判权 RPC 数量不作为 FEAT 验收要求；仅按 A17 检查未发停止、已发/未知事实保留与非法作用域拒绝。安全上限超时只说明本次观察未完成，不自动变成产品性能要求。


2026-11-19 口径修订：仅以Feature已明确的行为要求作为本轮验收依据；L2用于解释既定行为，不将TBD中的状态名、错误码、字段、scope key、配额维度、保留期或建议类设计升级为新增门禁。Feature未明确的细节不得由测试自行补合同。已确认越权、错误执行、事实丢失等行为仍按对应明确要求判定，不能因部分合同待定而豁免。

结果分层：明确行为被违反为FAIL；已执行检查通过但必要合同/观察面缺失为BLOCKED（执行报告记SKIPPED/INCONCLUSIVE，不计PASS）；Fixture故障为ERROR。部分用例同时有明确失败和未评估项时保留FAIL及未评估明细，不能以BLOCKED覆盖已观察到的失败。所有场景编号保留；新口径的自动化状态为implemented-unverified，离线检查不代表产品验收通过。历史82条回归的26 PASS/56 FAIL是原口径快照，不回写，不推导新通过率。

本轮最小影响集：auth.delayedVerdict；capacity.globalConcurrency/perAgentQuota/queueTimeout；query.crossScope/stop.crossScope；buffer.ttlDeadLetter/deadLetterFailure；recovery.approvedUnsent/directUnsent/expiredUnsent/expiredDenied；stream.overQuota；token.deadlineBudget/expireBeforeDirect/expireBeforeExec/terminalCleanup/unresolvedRetention。真实Task/状态/结果投影与保存后ACK继续按A2/A6/A15核验；发送恢复边界与#781联合澄清。未冻结配额/清理/期限的6个场景先输出BLOCKED，不启动业务；死信和恢复中的可验证底线仍执行，缺失观察项单列。已通过且未受影响的用例不重跑。


全量本地执行补充条件：数据库故障只隔离真实鉴权 SELECT，避免同时阻断路由；审批存储场景装配原产品 RedisApprovalStore 并核验实例类型，原 AUTH 的 Broker 位点提交后才进行 Relay 重启。独立 caller 验证自身许可成功后进行跨作用域请求；64 个逻辑目标使用独立 Runtime 上下文、独立注册和真实授权，可将多个上下文组织在同一 JVM，不能减少逻辑目标数量。

过期引用从实际产品引用服务取得到期时间；callee 三车道用真实 BusConcurrencyGuard 独立配额，持有和释放有界，原业务随后继续执行；嵌套调用由实际入站 AgentHandler 发起。模型和审计观察使用透明协议转发，仅保留原 token 匹配计数。对混合输入、订阅配额和保留策略尚未冻结的合同，保留实际调用或合同探测及明确未交付事实，不发明 Schema、配额或清理时间，不能将方法调用或有限观测当作可靠持久保存证明。

先执行完整方案审查，再验证Fixture前置。执行顺序：独立输入/配置场景→原token/AUTH传输→允许及拒绝的完整调用→状态/查询/停止→流式/隔离→故障/恢复/批准/期限。全量集合是矩阵全部场景；OUT不在集合中。局部失败记录继续；共同链路失败后逐项判断能否通过独立外部证据进入后续场景；能补齐前置的继续执行，实际被已知问题阻断的记录原始尝试及问题编号，不把未运行算通过。

异步轮询以产品期限/配置TTL为判断边界，外部watchdog只防测试挂死；协议场景120秒、普通业务300秒作为测试安全上限，不是产品性能SLA。超长TTL使用正式配置缩短；无法核验实际配置时不执行该时限断言。所有排队/阶段/清理场景均先证明目标窗口到达。

状态与停止场景以原始EXEC的parent/child/correlation精确关联实际叶子响应，再用公开GetTask及真实执行计数确认WORKING窗口；产品query单独保留真实状态、Task关联和原目标顺序断言，不能因query缺字段就跳过本可独立执行的停止、流或重启操作。Relay转发响应的sourceServiceId可为Relay，不能误作叶子过滤条件。跨parent、跨叶子和冲突Task/reference拒绝作为前置证据。未命中真实窗口、进程变化或暂停控制超时记录为前置/观察ERROR。停止场景同时保留物理请求数和按messageId去重后的阶段数；相同消息重投不算新业务派发，新增消息、模式降级、父子关联改变仍拒绝。

公开HTTP Task/流观察携带原用户凭据及受信上下文；用户和期限由实际身份服务确认，接收端仍执行真实RDC复核，不关闭鉴权。保存后ACK场景只检查故障生效后实际受影响的消息：caller在响应到达前禁止写入；callee在真实非流式业务WORKING且原deliver尚未ACK时禁止后续投影写入，业务完成后检查原deliver消费位点。必须证实故障前该记录尚未ACK，且其他角色Lua读写不受影响，避免用已确认记录或跨角色故障作负向证据。有限故障可由同一owner在旧租期到期前续期，记录连续性并限制总时长；租期中断不得判通过。

非法及跨Task流引用允许标准TaskNotFound错误；仅在同一Task、身份、端点的合法连接攻击前后均正常且拒绝响应无数据时，才据此证明引用校验，不能将任意服务器错误当作拒绝。独立流标识在真实业务开始输出后生成，观察公开TextPart/DataPart内容及重叠输出窗口，不从元数据推断内容隔离。

确定未发送恢复使用demo的公开AgentBusRequestSubmitter装饰器，在真实持久意图后、委托SDK前持有原信封；不改写存储、返回值或授权结果。故障窗口使用受支持repairInterval=300s，重启恢复到5s；证明所有目标仅一个未委托命中、公开query原child一致及Broker零业务提交后，才对自有caller执行crash。Feature A23允许过期未发重AUTH；不强制自动重AUTH策略；过期批准不能放行业务，真实已产生结果仍应查询可见，尚未产生结果的恢复呈现另待合同冻结。

RDC断连/无响应场景先证明真实许可可用，再证实原调用命中网络故障且故障在取证结束前持续有效。完整独占观察区间内不得出现任何EXEC、DIRECT或业务投递，包括错误父子关联的消息；AUTH错误后的未发成员无需强行继续派发。故障未命中、租约提前失效、观察器进程变化或测试watchdog前未取得结果记录为ERROR。早到错误后至少继续观察12秒，故障后有限观察不代表任意未来期限无副作用。

每轮保留文档哈希、源码revision/脏状态、构建和嵌入JAR哈希、配置、精确选择器、协议证据与Surefire XML。相同快照且输入/Oracle/Fixture不变的有效证据可复用；其余只重跑受影响场景。正式产品缺陷按Skill的隔离仓与确定性确认规则处理；文档冲突先单列，疑似失败不生成正式缺陷。

每个独立场景保持唯一方法、Story、tag和DisplayName映射。执行状态、自动化完成情况及测试结论另行记录，不写入本设计文档；未实现的场景不得生成占位通过。Fixture控制与观察能力不足时保留原场景和Oracle，记录所需解锁条件；不能把服务未启动归为dependency-gated。

测试类型：138个场景计划通过公开网络/产品编程API及真实事件边界进行blackbox验收。现有五个HTTP适配探针仍需核验Adapter只转发、没有自定义产品判断；核验前保守记录为fixture-e2e证据，不能冒充138个黑盒已通过。协议注入不替代正常业务旅程。

实现落点：业务链路使用`src/test/java/com/huawei/ascend/sit/cases/integration/react_travel/Feat096CallBatchDemoTest.java`；生产memory拒绝使用同package的`Feat096StartupTest.java`，因预期启动失败而独立管理进程，不依赖ready共享栈，按矩阵独立方法复用Fixture。方法映射为`domain + 场景名首字母大写`（如input.empty→inputEmpty）；wire.authToken保留现有wireToken方法。Allure Feature=`FEAT-096: Event-Bus异步协同支持一对多（智能体组）调用`；Story逐行等于`ID: 场景`；DisplayName=`Feat-096 场景`；类标签integration/openjiuwen/feat-096，方法标签`story-feat-096-domain-scenario`（场景camelCase原样）。不得生成没有完整测试体的Disabled方法来凑数量。

实现边界核验：L2 query示例为BatchProgress，缺完整返回Schema；为判断适配返回如何读取，仅核对产品公开model中BatchOutcome/ChildResult及RemoteCallOutcome的record声明，确认childResults等字段。该查阅发生在场景矩阵完成之后，不从源码新增状态或错误预期；具体序列化仍须由真实响应核验。

入口和观察：现有demo `/demo/batches`、`/demo/single`适配公开调用；`/demo/batches/{id}`转发产品query，`/stop-not-started`转发停止。`/demo/observations`只用于捕获本进程future成功/失败，不用于证明持久接纳、重启query和产品状态。真实Broker只读扫描、透明RDC观察、callee执行计数仅用于佐证，不代替业务Task结果。非法输入测试须确认拒绝来自产品API，不能用ControllerAdvice自定义HTTP错误码作Oracle。

已核对依赖：测试POM支持Testcontainers/真实RocketMQ客户端，已有SutStack/remoteAgent和进程Fixture。默认application/sut-sources含较旧RDC及其他特性工作树，不能直接当本轮制品；使用本轮专用Skill配置指向指定三仓及最新安装仓，不改测试POM/框架。真实demo Maven坐标com.openjiuwen.example:travel-callbatch-mainplan/trip/hotel:0.1.2（Boot JAR，无classifier）；com.openjiuwen:agent-service-app:0.1.4，agent-core-java:0.1.17，agent-service-bus-consumer/event-bus-sdk/event-bus-spi/event-bus-relay/registry-discovery-center:0.1.3。target、安装仓和Boot内嵌依赖需SHA256相等。

运行环境：Windows PowerShell构建、WSL Ubuntu-24.04/Java21执行、WSL Docker/Compose。Maven仓由本轮execution配置的maven_repo_windows/maven_repo_wsl定义，两者必须为同一挂载仓；WSL同时设置SUT_M2_REPO。端口18191～18194（A/B/C/D）、18096～18098（RDC/透明观察）、16396/15496（Redis/PG）、19876/20911（RocketMQ）。启动前拒绝占用端口及不属于本轮的旧进程；结束仅停止本轮进程，Compose down保留恢复数据卷。

本轮完整拓扑由full_stack.py调用现有demo启动/清理入口，启动前校验端口空闲与制品哈希；所有角色ready后才使用既有WSL runner执行方法。LLM配置仅传给Agent进程环境，输入用例runner不持有模型密钥。所有权证据拒绝覆盖，结束仅停止本轮PID并保留Compose数据卷。

脚本实际使用的环境变量：FEAT096_DEMO_DIR指定现有demo；真实允许场景从进程环境读取RDC_USER_ID/RDC_USER_AUTHORIZATION，业务LLM使用LLM_API_KEY/API_BASE/MODEL/PROVIDER/SSL_VERIFY。未签发诊断token可用于字段传输及不要求许可成功的发送前校验、存储故障、本地停止观察；不可用来替代任何真实allow、许可deny或到期验证。输入与临时数据由测试自动生成；绝不将密钥写配置或报告。

按 [测试代码运行说明](../../src/test/resources/testdata/integration/feat096/README.md#开发修改后的制品) 构建 Demo 并启动共享拓扑。在同一 Linux 或 WSL 会话中，从验收仓根目录执行对应方法：

```bash
mvn -s src/test/resources/testdata/integration/feat096/maven-settings.xml \
    -Dmaven.repo.local="${SUT_M2_REPO:-$HOME/.m2/repository}" \
    -Dtest.env=openjiuwen '-Dtest=Feat096CallBatchDemoTest#wireToken' test
```

feature标签可通过 Maven 的`-Dgroups=feat-096`选择；Story标签用`-Dgroups=story-feat-096-wire-authToken`。本轮使用精确方法选择器，不启动整类重复制造共同阻断。


## 附录 A. 差异、门禁与待澄清项

| 项目 | 影响 | 当前状态 | 解锁条件 |
|---|---|---|---|
| DIRECT编码及原N/模式绑定 | direct.*语义可设计；模式异常注入Schema不可猜测 | Feature明确直接语义，L2仍phase=null；对应注入blocked | 冻结TBD-04，保留不降级/不免鉴权预期 |
| 批准作用域 | A20明确跨主体不得复用；租户/caller精确边界仍待定 | 第二真实主体及正向许可夹具已接通，保留原AUTH关联；其他边界仍受门禁 | 主体按A20独立执行；其他边界冻结TBD-06公开输入及可信关联 |
| 混合输入、query/stop作用域 | 预期拒绝明确，当前公开输入未定义 | 对应行blocked | 正式Schema提供表达和认证作用域 |
| token预算及清理 | 不猜opaque有效期或内部key，不虚称物理擦除 | introspection仅是测试观察，不代表产品合同已冻结；期限/发送边界和清理均BLOCKED | 冻结可信expiry输入/预算和发送边界；接纳前禁止新业务发送，不要求零AUTH；清理需公开处置边界 |


终态查询观察：先独立确认真实 Task 完成，再重新查询持久投影；不能将此前的 query 快照当作最终结果。观察预算内仍在途且没有明确错误终态的，标记观察不足；已明确收敛却与真实状态矛盾的，按 FEAT 真实状态要求判定。

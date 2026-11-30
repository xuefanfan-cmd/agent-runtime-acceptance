---
feature_id: FEAT-130
test_type: deepagent
scope: v1130
deployable_units: [moa-agent]
sut: moa-agent-with-in-process-skill-deepagent
features: [FEAT-130]
updated: 2026-11-20
---

# MOA 验收：MOA Skill 脚本本地与沙箱执行环境选择

## 1. 测试目标

验证v1130的MOA Skill 脚本本地与沙箱执行环境选择，覆盖 Feature 本期需求；L2 仅细化已规定行为的观察形式。主MOA、Skill子Agent和Core执行链保持真实；只以外部结果、模型请求、业务调用审计及文档承诺的日志判断。


本方案以真实应用的系统集成测试（SIT）验证特性契约。公开扩展由业务夹具提供，MOA、Core、Runtime 及默认执行链保持真实；不以组件单测、内部回调直调或模拟核心执行结果抵扣 SIT。材料交付检查单独统计。

## 2. 范围与非范围

R1、R2 等为本 Feature §3 的需求编号；A1、A2 等为本 Feature §9.2 的验收编号，不是测试场景 ID。范围表和场景名称括号中的裸 § 指本 Feature 章节，L2 § 指对应 L2 章节；正文“见 §”指本方案章节。测试判定基准（Oracle）以 Feature 为权威，L2 不增加或放宽需求。

下表提供需求→场景索引，§5 每行的来源提供场景→需求索引。矩阵场景均为 MUST（包含 Feature 正文要求及交付材料），没有 SHOULD/MAY 场景；OUT 不进入矩阵。

| 来源 | 级别 | 场景 ID（全称；区间含端点） | 处置与边界 |
|---|---|---|---|
| R1 | MUST | FEAT-130-A1—FEAT-130-A4、FEAT-130-A17、FEAT-130-A23 | 生效开关唯一选路、部署级和双阶段。 |
| R2 | MUST | FEAT-130-A3、FEAT-130-A4、FEAT-130-A56 | 有效沙箱与SESSION隔离。 |
| R3 | MUST | FEAT-130-A1、FEAT-130-A2 | 本地不依赖沙箱；其他业务依赖保留。 |
| R4 | MUST | FEAT-130-A5—FEAT-130-A9、FEAT-130-A12—FEAT-130-A16 | 默认/自定义来源、预算与启动拒绝。 |
| R5 | MUST | FEAT-130-A4、FEAT-130-A10—FEAT-130-A13、FEAT-130-A17、FEAT-130-A52—FEAT-130-A54、FEAT-130-A68 | 真实执行位置、禁止回退和重跑。 |
| R6 | MUST | FEAT-130-A18、FEAT-130-A57 | 同授权源码、拒绝临时代码。 |
| R7 | MUST | FEAT-130-A18、FEAT-130-A21—FEAT-130-A28、FEAT-130-A31—FEAT-130-A40 | 输入、显式变量、严格输出和公开投影。 |
| R8 | MUST | FEAT-130-A19—FEAT-130-A24、FEAT-130-A48、FEAT-130-A62 | 双阶段、SCRIPT/A2A及无脚本操作。 |
| R9 | MUST | FEAT-130-A19、FEAT-130-A20、FEAT-130-A25、FEAT-130-A29—FEAT-130-A42、FEAT-130-A57—FEAT-130-A59 | 失败保持、确认、授权、预算及结果规则。 |
| R10 | MUST | FEAT-130-A26、FEAT-130-A55、FEAT-130-A56 | 并发输入/变量/结果与会话隔离；非容量承诺。 |
| R11 | MUST | FEAT-130-A43—FEAT-130-A47、FEAT-130-A65 | sleep/CPU/多级子进程/继承句柄/持续输出、异常清理诊断。 |
| R12 | MUST | FEAT-130-A49—FEAT-130-A51、FEAT-130-A53、FEAT-130-A64、FEAT-130-A68 | 可区分超时异常、父业务reason与阶段、避免网络或文本误判。 |
| R13 | MUST | FEAT-130-A42、FEAT-130-A50、FEAT-130-A52—FEAT-130-A54、FEAT-130-A59、FEAT-130-A68 | 不重跑、不宣称已完成交易回滚。 |
| R14 | MUST | FEAT-130-A12、FEAT-130-A13、FEAT-130-A60、FEAT-130-A61、FEAT-130-A66 | 自定义来源/整体替换、禁用和旧公开构造兼容。 |
| R15/R16；§6.8 | OUT | 不进入矩阵 | 任意环境结果等价、全局执行模式等明确排除项。 |
| §4.1/6.3/6.5/9.1—9.2 | MUST（正文要求） | FEAT-130-A27、FEAT-130-A28、FEAT-130-A63、FEAT-130-A67；平台条件见执行策略 | 解释器/环境、诊断脱敏、交付材料与平台证据。 |

非范围：Python以外语言、模型临时代码、请求级混用/热切换、失败跨环境回退、新自动重试、自动安装依赖、全包文件同步/相对导入保证、调用级文件安全隔离、资源配额/容量压测、通用取消、外部交易回滚和跨环境恰好一次均为OUT（R15/R16、§6.8），不是未来交付承诺。本次测试无 deferred 项。

状态、隔离、幂等与恢复：两阶段分别计时；前置拒绝/超时阻止业务，结果失败不推进依赖步骤或写成功版本；已完成A2A不回滚、不自动重放。既有回执/版本规则不新增协议，功能并发不变成容量测试。

## 3. 事实来源

| 文档 | 版本锚 | 用途 |
|---|---|---|
| `develop/02-features/FEAT-130-moa-skill-script-execution-mode.md` | `34a8d7f06e7ef28be5e047025b89ea90a675dcc0` | 权威需求、R/A、范围和预期行为。 |
| `develop/03-architecture/L2-Low-Level-Design/moa-agent/Feat-Func-130-moa-skill-script-execution-mode.md` | `34a8d7f06e7ef28be5e047025b89ea90a675dcc0` | Feature 已规定行为的公开入口、诊断字段及错误承载。 |
| `develop/02-features/FEAT-076-moa-intent-orchestration-and-dynamic-execution.md` | `34a8d7f06e7ef28be5e047025b89ea90a675dcc0` | 既有 Skill 操作授权、确认、结果及完成语义；用于确定本特性兼容性验证的业务基线。 |

## 4. 部署拓扑

```text
调用方 → 真实 MOA → 同进程 Native Skill → 授权 before/result 脚本
                                          ├─ LOCAL：MOA所在主机/容器 Python
                                          └─ SANDBOX：真实 jiuwenbox / SESSION
                              A2A 操作 → 受控远端业务服务 → 原返回/回调
观察：MOA公开结果/模型请求、OS进程树、沙箱访问审计、执行日志
```

采用能证明Oracle的最小拓扑；Skill子Agent同进程，不另建远端Skill服务。无需为本特性引入Broker/Relay/RDC链路；A2A只在对应业务场景作为真实Runtime对外依赖使用。不得读取内部表、私有字段、缓存key或以fake核心组件制造成功证据。

## 5. 测试场景矩阵

域 A 表示本特性的验收场景，序号为场景的稳定标识，允许空号。矩阵共 68 项，其中 SIT 67 项、材料交付核对 1 项。所有行的 level=MUST；“冒烟”属于执行阶段，不是需求等级。

所有 SIT 行经完整应用的公开业务入口、启动入口或公开扩展接入点执行；禁止只实例化内部组件后直接断言其返回。SPI 指服务提供者接口，在此仅表示业务扩展 Fixture，不是组件级测试分类。每行必须保存触发证据和外部判据。

同一期望的输入/部署变体使用 `-local`、`-sandbox`、`-empty` 等小写后缀，并逐项记录结论；同一前置和步骤下的不同检查点可用 `.1`、`.2`。不同前置流程或步骤必须另建场景，不借测试点编号压缩。场景下任何必需变体未通过，不能将场景记 PASS。

标明“两模式”的行需分别记录LOCAL和SANDBOX参数结果；结果比较、超时分类和其他独立Oracle不因共用Fixture合并。

| ID | 场景 | 前置条件 | 步骤 | 期望结果 | Fixture |
|---|---|---|---|---|---|
| FEAT-130-A1 | 全配置源无开关走本地（A1；R1/R3；§4.1） | 完整 MOA 自定义宿主不打包官方 application.yml，清除环境、命令行和外部文件的 sandbox.enabled；无 Factory/servers；Python 可用；SIT | 记录最终配置来源后启动，从现有业务入口执行固定授权脚本 | 本地主机出现该调用进程并成功；沙箱请求零次；不依赖沙箱 | LOCAL+BOOT+PROC |
| FEAT-130-A2 | 显式关闭且保留 servers（A1/A12；R1—R3） | 官方配置上显式 enabled=false，servers 指向审计端点；SIT | 执行脚本 | MOA 同主机出现本次 Python 进程，审计端点连接与脚本请求均为零；stdout 为单个合法 JSON 对象且业务 success=true，返回固定输入对应 data/model_data | LOCAL+NET+PROC |
| FEAT-130-A3 | 官方默认 true 保持（A2；§4.1） | 官方打包配置，未设置开关环境变量；合法 SESSION 沙箱；SIT | 启动并执行 | 实际在沙箱执行，不能按属性 false 推断本地；MOA 本地 Python 次数零 | SANDBOX+PROC |
| FEAT-130-A4 | 显式有效沙箱（A2；R2/R5） | enabled=true，选定 ID 命中，真实沙箱；SIT | 执行授权脚本并记录沙箱访问与进程归属 | 沙箱网关执行记录的 SESSION/请求标识与本次调用对应，服务端进程属于该会话容器；本地观察器无本次 Python 进程；业务成功，不依赖脚本自报位置 | SANDBOX+PROC |
| FEAT-130-A5 | 默认接入空服务器（A12；R4） | enabled=true，默认 Factory，servers 为空；SIT | 启动应用 | 启动明确失败，指出配置问题，不执行本地脚本 | BOOT+PROC |
| FEAT-130-A6 | 引用 ID 未命中（A12；R4） | enabled=true，服务器列表非空但 ID 不匹配；SIT | 启动应用 | 启动失败，不选第一项、不回退本地 | BOOT+PROC |
| FEAT-130-A7 | 缺少接入能力（A12；R4） | enabled=true，无 Factory 或接入能力装配失败；SIT | 启动应用 | 明确启动失败，不将缺能力解释为未启用，不执行本地 | BOOT+PROC |
| FEAT-130-A8 | 接入字段无效（A12；§6.6） | 默认接入缺既有契约必填字段；不新增 URL 规则；SIT | 启动应用 | 启动拒绝并定位既有配置，脚本零次；不要求启动期网络探活 | BOOT+PROC |
| FEAT-130-A9 | SESSION 隔离不满足（A2/A12；L2 §2.2） | enabled=true；分别设置非 SESSION 范围、SESSION 携带非空自定义容器 ID；SIT | 两种变体分别独立启动 | 均明确启动拒绝，不转本地，脚本零次 | BOOT+PROC |
| FEAT-130-A10 | 禁止失败回退配置（A12；§6.1） | 真实接入配置 fallback_on_failure=true；SIT | 启动应用 | 启动拒绝且可识别禁止本地回退原因，脚本零次 | BOOT+PROC |
| FEAT-130-A11 | 禁止命令排除配置（A12；§6.1） | excluded_commands 非空；SIT | 启动应用 | 启动拒绝且可识别命令排除原因，不在宿主执行 | BOOT+PROC |
| FEAT-130-A12 | 自定义 Factory 独立来源（A12；R14；§6.6） | 公开 Factory 解析有效 SESSION 网关，Runtime servers 为空，enabled=true；SIT | 装配后执行业务脚本 | 按自定义源执行真实沙箱，不要求镜像 servers；仍无本地回退 | CUSTOM+SANDBOX |
| FEAT-130-A13 | 自定义来源无效配置（R4/R5；§6.6） | 完整应用通过公开 Factory 提供四组配置：空返回、缺必填字段、非 SESSION、启用回退；分别标记 -empty/-structure/-scope/-fallback；SIT | 每组配置独立启动，分别记录诊断和宿主/沙箱计数 | 每组均启动拒绝并定位对应配置问题，脚本零次；逐变体记录，不用首个失败代替其余结果 | CUSTOM+BOOT |
| FEAT-130-A14 | 预算下界非法（A12；§4.1） | script-timeout-seconds=0 或负数；SIT | 分别启动两模式应用 | 启动失败且指向预算，脚本零次 | LOCAL+SANDBOX+BOOT+PROC |
| FEAT-130-A15 | 预算上界非法（A12；§4.1） | script-timeout-seconds=121；SIT | 分别启动两模式应用 | 启动失败且指向预算，脚本零次 | LOCAL+SANDBOX+BOOT+PROC |
| FEAT-130-A16 | 预算合法边界和默认（§4.1；R7） | 配置 1、120 及省略值，短耗时授权脚本；两模式；SIT | 执行业务并记录下发预算/诊断 | 合法配置可执行，边界不拒绝，省略为30秒；不等待120秒证明启动校验 | LOCAL+SANDBOX+LOG |
| FEAT-130-A17 | 部署级选择不被请求覆盖（R1/R5；§6.1） | 分别建立固定 LOCAL、固定 SANDBOX 两套应用；每套含两个 Skill 定义，每个定义含多个操作及前后脚本；SIT | 用户文本、请求和脚本 JSON 自报相反 mode 后执行 | 均在部署选定位置，输出自报字段不是执行证据；A2A 远端环境不被改写 | LOCAL+SANDBOX+PROC |
| FEAT-130-A18 | 同源码同固定输入两环境一致（A3；R6/R7；§6.2） | 两套完整应用使用同一公开脚本接口业务适配器，传入版本化固定 SKILL_INPUT（含相同 execution_id/revision）、源码及变量；真实默认 Runner、LOCAL/SESSION 沙箱和兼容 Python；SIT | 通过适配器对外请求入口分别发相同固定快照；记录实际执行位置及原始 JSON；另按 FEAT-130-A19—FEAT-130-A24 执行真实 MOA 双阶段链路 | 全部固定输入（中文、嵌套、数组、null）对应输出深比较一致，业务结论一致；数组顺序、类型、缺失与 null 均保留；接口一致性和 MOA 链路分别有证据 | APP+LOCAL+SANDBOX+PROC |
| FEAT-130-A19 | 前置 allow=true（A4；R8/R9） | 授权 A2A 操作前置返回 allow=true；两模式；SIT | 发起已确认操作 | 前置成功后业务按原预算执行一次，结果继续处理 | LOCAL+SANDBOX+A2A |
| FEAT-130-A20 | 前置 allow=false（A4；R8/R9） | 相同操作前置返回 allow=false；两模式；SIT | 发起操作 | 按原业务拒绝，后续业务次数零；不误分为 SCRIPT_TIMEOUT | LOCAL+SANDBOX+A2A |
| FEAT-130-A21 | SCRIPT 结果与公开投影（A5；R7/R8） | 授权 SCRIPT 返回 success/data/model_data，含私有 唯一标记；两模式；SIT | 通过业务入口执行并采集模型后续请求 | 输出为单个 JSON 对象且 success=true，data 满足资产 Schema；公开 model_data 只含声明摘要字段；完整 data 的私有唯一标记在后续模型请求中不存在；正常完成 | LOCAL+SANDBOX+MODEL |
| FEAT-130-A22 | A2A 结果脚本（A5；R7/R8） | 受控远端返回已知业务结果，配置结果脚本；两模式；SIT | 执行原 A2A 操作 | result 输入正确，公开投影和结构化结果符合原合同；请求/响应关联保持 | LOCAL+SANDBOX+A2A+MODEL |
| FEAT-130-A23 | A2A 双阶段同选路（A6；R1/R8） | 同一操作配置 before/result；两模式独立部署；SIT | 执行并记录两个阶段位置及远端调用 | 两个脚本同选定位置；A2A 目标不变且只执行一次，父会话关联正确 | LOCAL+SANDBOX+A2A+PROC |
| FEAT-130-A24 | SKILL_INPUT 字段及阶段语义（R7；§4.2） | 两模式使用相同固定业务数据；授权诊断脚本仅输出测试输入字段快照；业务对端保存请求/回执；SIT | 记录操作参数、已完成结果及版本、资产 metadata、当前回执和会话执行标识；执行前后阶段并采集脚本快照 | arguments/results/versions/metadata/result/execution_id/revision 与对应调用的业务快照逐字段相符；result 只按阶段取本次业务回执，不取别的会话；中文 UTF-8 无损；禁止通过删除关联字段伪造双环境相等 | LOCAL+SANDBOX+MODEL |
| FEAT-130-A25 | 必需绑定变量缺失（§6.5；R7/R9） | 操作或阶段要求变量但提供器无值；SIT | 分别执行两阶段两模式 | 执行前拒绝并指出缺配置、不泄露值；前置业务零次，结果阶段不推进后续 | LOCAL+SANDBOX+A2A+LOG |
| FEAT-130-A26 | 显式变量按操作/阶段隔离（R7/R10；§4.2） | 操作及阶段注入不同无敏感 唯一标记；SIT | 两阶段顺序执行及跨操作执行 | 每次只使用本操作、本阶段显式绑定的唯一标记，不取其他操作/阶段并集；分别记录两模式结果 | LOCAL+SANDBOX |
| FEAT-130-A27 | 本地继承宿主环境并覆盖（§4.2/6.3；通用验收） | MOA 进程设无敏感变量，当前绑定覆盖同名变量；SIT | 执行只回传安全 唯一标记 的脚本 | 未覆盖值可继承，显式值覆盖宿主；不把绑定当环境白名单 | LOCAL+PROC |
| FEAT-130-A28 | Python 解释器优先级（§4.1；L2 §6.2） | 准备两个真实解释器 P1/P2 及可控制 PATH 的独立应用环境；按 §6 组合表启动；SIT | 各组合执行同一授权脚本，采集 OS 进程可执行路径和 Python 版本；逐组合记录 | 有 PYTHON 时选择其路径；否则有 PYTHON_EXECUTABLE 时选其路径；二者均无时按 PATH 的 python3、python 顺序解析；实际进程证据相符 | LOCAL+PROC |
| FEAT-130-A29 | 缺解释器或不可启动（A12；§6.5） | 本地指定不存在/不可执行的 Python，隔离 PATH；SIT | 发起前置或结果脚本 | 明确本地执行环境失败，不误报沙箱故障；不自动安装或切换；前置不调用业务 | LOCAL+PROC+NET |
| FEAT-130-A30 | 业务依赖缺失（A12；R9） | 授权脚本依赖测试专用不存在模块；SIT | 执行两模式脚本 | 明确失败，不自动下载安装或切换环境，不推进业务 | LOCAL+SANDBOX+NET |
| FEAT-130-A31 | 非零退出即使输出成功（A11；R9；§5） | 脚本 stdout 合法 success=true，退出码非零；成功完成事件监听有正向控制；SIT | 两模式执行，保存父结果、脚本次数、事件及后续动作计数 | 父结果失败，不采纳成功 JSON，后续动作零次、无成功完成事件、不跨环境重跑；不写成功版本另由状态层匹配场景补证 | LOCAL+SANDBOX+MODEL |
| FEAT-130-A32 | 额外 stdout 日志（A11；§4.2） | 合法 JSON 前/后附加日志；SIT | 两模式执行 | 严格解析拒绝，不采纳部分 JSON | LOCAL+SANDBOX |
| FEAT-130-A33 | 多份 JSON（A11；§4.2） | stdout 为两个连续合法对象；SIT | 两模式执行 | 结果不合法失败，不取第一份作为成功 | LOCAL+SANDBOX |
| FEAT-130-A34 | 非对象 JSON（A11；§4.2） | stdout 为数组/字符串/数字/null 等价变体；SIT | 两模式执行 | 明确拒绝，不能成为业务成功 | LOCAL+SANDBOX |
| FEAT-130-A35 | 非法或空 JSON（R9；§6.5） | stdout 为空或截断/语法错误；SIT | 两模式执行 | 明确输出协议失败，业务不成功 | LOCAL+SANDBOX |
| FEAT-130-A36 | UTF-16 长度上限内（A11；§4.2） | 单个合法 JSON 总长度 65535/65536 UTF-16 单元，含补充平面字符；填充置于外层 JSON，data 保持小且满足 Schema；SIT | 两模式逐长度执行，保存生成长度及原始输出 | 输出正常通过解析与业务校验，不按 UTF-8 字节或字符数误拒绝；独立验证 stdout 上限 | LOCAL+SANDBOX |
| FEAT-130-A37 | UTF-16 超长拒绝（A11；§4.2） | 单个合法 JSON 长度 65537 单元及代理对跨上限变体；填充在外层 JSON，data 小且有效；SIT | 两模式逐变体执行并记录完整输出长度和代理对位置 | 输出超限失败，不采纳截断结果；不由业务 data 大小限制提前拒绝 | LOCAL+SANDBOX |
| FEAT-130-A38 | 合法 JSON 与 stderr（A11；§4.2） | exitCode=0、stdout合法，stderr有安全诊断；SIT | 两模式执行 | 按业务Schema正常判断，不因stderr非空单独拒绝；stderr不混入结果 | LOCAL+SANDBOX |
| FEAT-130-A39 | 业务 success=false（R9；§6.5） | 执行状态成功，结果脚本返回业务未成功；SIT | 两模式执行 | 保持原业务失败，不误归类基础设施超时、不推进依赖步骤 | LOCAL+SANDBOX+A2A |
| FEAT-130-A40 | 输出业务 Schema 不满足（R7/R9；A14） | 合法JSON但字段类型或必填字段不符合业务契约；SIT | 两模式执行 | 业务校验拒绝，不被底层 code/exitCode 成功掩盖 | LOCAL+SANDBOX |
| FEAT-130-A41 | 前置基础设施失败收束（R9；L2 §3.4/7.3） | 两模式分别构造前置脚本非超时异常；SIT | 从真实MOA入口执行 | 结束本次 Skill，success=false、reason=BUSINESS_EXECUTION_FAILED、stage=before_script，operation 为当前操作名；业务零次，不迭代重试 | LOCAL+SANDBOX+A2A |
| FEAT-130-A42 | 结果基础设施失败收束（R9/R13；L2 §3.4） | 两模式：A2A 成功后结果脚本普通执行失败；next 有独立计数；成功完成事件监听有正向控制；SIT | 记录父结果、A2A 回执、后续计数和本次事件 | reason=BUSINESS_EXECUTION_FAILED、result_script 及 operation 保留；A2A 一次、next 零次、无成功完成事件、不宣称回滚；不写成功新版本由状态层匹配场景补证 | LOCAL+SANDBOX+A2A+MODEL |
| FEAT-130-A43 | 本地 sleep 超时（A7；R11/R12） | T=1秒，脚本未终止应运行≥10秒，>6秒后写标记；正常宿主；SIT | 执行并独立观察脚本开始、返回、PID和标记至≥10秒 | 从解释器执行开始≤6秒失败，明确超时；进程消失且无延迟标记，不只停止等待 | LOCAL+PROC |
| FEAT-130-A44 | 本地 CPU 死循环超时（A8；R11） | 普通可追踪CPU死循环，T=1，受控环境；SIT | 执行并采样进程/时间/延迟旁路标记 | ≤6秒返回超时，进程被终止，无后续标记 | LOCAL+PROC |
| FEAT-130-A45 | 多级子进程终止（A8；R11） | 脚本派生普通直接/间接子进程，登记PID与延迟标记；T=1；SIT | 执行并观察整棵受管理树 | ≤6秒失败，父子孙进程全部终止且无标记；不涵盖主动脱管 | LOCAL+PROC |
| FEAT-130-A46 | 子进程继承输出句柄（A8；§9.2） | 普通子进程继承stdout/stderr，父子原本持续≥10秒；SIT | 执行T=1秒超时并观察返回和进程树 | ≤6秒返回，输出读取不因继承句柄悬挂，父子终止，无延迟标记 | LOCAL+PROC |
| FEAT-130-A47 | 持续输出不重置预算（§6.4；R11） | 持续输出但在预算内不超输出上限的长脚本；T=1；SIT | 执行并记录开始到失败时间 | 仍按原预算超时且≤6秒返回，不能因持续输出延时或采纳部分stdout | LOCAL+PROC |
| FEAT-130-A48 | 两个脚本阶段独立预算（§6.4；R8） | 两模式分别执行；每阶段耗时低于 T、总和高于 T，受控 T=3 秒、各约 2 秒；无额外干扰；SIT | 同一A2A操作执行前后脚本 | 两阶段均成功，不把累计时间当单次预算；记录环境误差及实际耗时 | LOCAL+SANDBOX+A2A |
| FEAT-130-A49 | 前置超时贯穿父结果（A9；R12） | 真实MOA前置脚本耗尽T=1；SIT | 从业务入口执行并观察父结果和业务计数 | SCRIPT_TIMEOUT、operation、before_script可识别；Skill失败收束，业务零次，不进入后续步骤 | LOCAL+MODEL+A2A |
| FEAT-130-A50 | 结果超时不重放已完成业务（A9/A10/A14；R12/R13） | LOCAL，T=1 秒；授权 A2A 操作 pay 返回固定成功回执；result-script 等待至少 10 秒；next 独立计数；成功完成事件监听有正向控制；SIT | 确认并执行 pay；记录回执、脚本开始、父失败结果、next 计数及事件；观察至脚本开始后至少 10 秒 | success=false、reason=SCRIPT_TIMEOUT、operation=pay、stage=result_script；A2A 一次、next 零次、无成功完成事件，不宣称撤销外部业务；不写成功新版本由状态层匹配场景补证 | LOCAL+MODEL+A2A+PROC |
| FEAT-130-A51 | 公开脚本接口调用方识别超时（R12；§6.5；L2 §2.3） | 完整业务宿主按公开接口接入真实默认 Runner；授权长脚本、LOCAL、T=1 秒；适配器只采集原异常类型与 cause；SIT | 通过宿主对外入口提交执行请求；原样记录调用方捕获异常和实际进程证据；与 FEAT-130-A49/FEAT-130-A50 的父业务结果分别取证 | 公开调用方取得 IllegalStateException 且 cause 为 JDK TimeoutException；真实脚本预算耗尽；不能由适配器自造异常或直接实例化 Runner 冒充系统集成 | APP+LOCAL+PROC |
| FEAT-130-A52 | 沙箱连接失败不回退（A10；R5/R13） | 启动配置有效，但请求时服务不可达；SIT | 通过业务入口执行脚本 | 明确SANDBOX执行失败，宿主脚本次数零，无自动重试/跨环境重跑；不伪称脚本超时终止 | SANDBOX+NET+PROC |
| FEAT-130-A53 | 沙箱请求超时不冒充脚本终止（§6.4；L2 §6.2） | 真实 SESSION 沙箱前部署 NET 代理；固定脚本记录开始后立即返回合法结果，T=120 秒；冻结 Provider 请求上限 H；代理收到完整响应后延迟转发 H+5 秒；SIT | 从业务入口执行一次；保存服务端已完成证据、代理时序和调用方超时；取证后解除延迟并清理沙箱会话 | 本次未发生脚本预算耗尽，调用方归普通网关执行失败，不映射 SCRIPT_TIMEOUT、不声称由本次超时终止远端；宿主零次且无业务重放 | SANDBOX+NET+PROC |
| FEAT-130-A54 | 沙箱脚本退出失败不转本地（A10；R5/R13） | 真实沙箱脚本非零退出，可审计执行次数；SIT | 发起一次业务调用 | 沙箱失败，本地零次，不因失败再发脚本；业务次数符合原语义 | SANDBOX+PROC |
| FEAT-130-A55 | 多会话并发输入和变量隔离（A13；R10） | 两模式各固定并发4，记录CPU/JDK/Python；无文件副作用脚本；SIT | 交错执行不同输入、变量与唯一标记 | 每个结果/回填仅对应所属会话，不承诺容量或工作目录隔离 | LOCAL+SANDBOX+MODEL |
| FEAT-130-A56 | 沙箱会话隔离（A2；R2/R10） | 真实SESSION沙箱，两会话按既有隔离契约启动；SIT | 交错调用并核对服务端会话审计 | 两个会话实际隔离，不复用首次会话执行上下文；原隔离规则保持 | SANDBOX+PROC |
| FEAT-130-A57 | 未授权脚本拒绝（A14；R6/R9） | 部署仅授权脚本A，模型/请求诱导未授权B或临时代码；SIT | 从真实业务入口请求执行 | 未授权代码不执行，原权限拒绝有效，两模式相同 | LOCAL+SANDBOX+MODEL+PROC |
| FEAT-130-A58 | 操作确认不可绕过（A14；R9） | 授权操作要求精确确认；SIT | 未确认/拒绝/正确确认分别执行 | 前两者业务零次，正确确认后才按原规则执行，不因LOCAL放宽 | LOCAL+SANDBOX+MODEL+A2A |
| FEAT-130-A59 | 调用次数预算保持（A14；R9/R13） | 操作次数预算为1，首次执行完成；SIT | 同Skill继续请求同操作超过次数预算 | 超预算业务零新增次，不通过脚本重跑规避规则 | LOCAL+SANDBOX+A2A |
| FEAT-130-A60 | 自定义执行扩展覆盖（A15；R14） | 通过原SkillScriptRunner SPI整体替换；记录调用和默认Runner外部动作；SIT | 发起业务脚本 | 仅自定义实现收到本次调用并返回约定结果，默认 Runner 的本地进程及沙箱请求均为零 | CUSTOM+MODEL |
| FEAT-130-A61 | 关闭Native Skill兼容（A15；R14） | Skill disabled，无Python和沙箱配置，非Skill原请求具备依赖；SIT | 启动并执行非Skill路径 | 不因本特性要求Python/脚本沙箱，不新增脚本调用；不声称关闭其他沙箱消费者 | BOOT+PROC |
| FEAT-130-A62 | 无脚本操作不执行Python（§6.1；R8） | 纯说明Skill或未声明脚本的A2A操作；SIT | 执行原业务流程 | Python/沙箱脚本执行零次，原A2A或说明行为保持 | LOCAL+SANDBOX+A2A+PROC |
| FEAT-130-A63 | 日志关联与敏感数据保护（§6.5；通用验收） | 源码/完整输入/输出/变量放虚构敏感唯一标记；两模式成功及失败；需 elapsedMs 时为 SandboxScriptRunner 开启 DEBUG；SIT | 保存有效日志级别并采集诊断和业务结果 | 日志关联 session/operation/stage/mode/耗时/失败类别；不输出完整敏感内容，公开结果不泄露 stderr/路径 | LOCAL+SANDBOX+LOG |
| FEAT-130-A64 | 文本与主动退出不伪造超时分类（R9/R12；§6.5；L2 §4.3/7.3） | stdout/stderr 含 timeout 的成功及普通失败；另设脚本在 T=30 秒预算前主动 exit(124)；真实两模式；SIT | 逐变体记录脚本开始/退出时间、原退出码及原始沙箱响应；与 FEAT-130-A68 的真实预算耗尽证据配对 | 成功仍成功，普通失败和提前主动退出 124 均非 SCRIPT_TIMEOUT；服务端退出码与耗时证明未耗尽预算，不能靠文本或单一退出码认定超时 | LOCAL+SANDBOX+PROC |
| FEAT-130-A65 | 进程清理失败真实诊断（R11/R12；§6.4；L2 §7.3） | 专用隔离 Linux；授权脚本持续 60 秒，T=1 秒；FAULT 精确拒绝 JVM 对脚本树的终止；外部监督器可恢复；SIT | 先验证注入拦截及进程存活，分别记录原始超时、清理诊断、输出通道等待；20 秒取证后解除拒绝并恢复清理 | 有效注入后必须明确清理异常并保留超时原因，不宣称已终止；只有脚本超时且无清理诊断记实现缺口；20 秒为测试取证/恢复上限而非产品承诺，未成功注入不判通过 | LOCAL+FAULT+PROC |
| FEAT-130-A66 | 既有公开接入应用兼容（R14；§6.6；L2 §4.2） | 原对象和 Supplier 两种接入均传入真实 SysOperation；保留原宿主 SANDBOX，测 LOCAL 时宿主显式传入 LOCAL 操作；SIT | 分别启动完整宿主，通过对外入口执行固定脚本并取得位置和结果证据 | 两种接入均完成合法脚本；位置符合传入 SysOperation 模式；按部署开关自动选路由 FEAT-130-A1—FEAT-130-A4 验证 | APP+LOCAL+SANDBOX+PROC |
| FEAT-130-A67 | 使用指南与默认构建边界（§9.1） | 交付指南与默认构建配置；材料评审 | 静态评审既有开关/解释器/依赖/宿主环境/cwd/双阶段预算/请求超时/并发范围及模拟用例组织 | 开关默认值、解释器/依赖、宿主环境、工作目录、双阶段预算、Provider 请求时限、并发边界、平台证据及默认模拟测试组织各项均有说明且与交付配置一致；默认构建不要求真实 Python/沙箱，材料通过不代表运行通过 | DOC |
| FEAT-130-A68 | 真实沙箱脚本预算耗尽（§6.4；A9/A10；R12/R13） | 真实 SESSION 沙箱，脚本 T=1 秒且 Provider 实际请求上限 H 大于 T＋可观测清理时间；长脚本 ≥10 秒；前置/结果阶段分别构造独立调用；SIT | 从业务入口执行，保存服务端脚本开始/预算耗尽/进程状态及返回诊断；分别记录前置和结果阶段 | 只有可靠预算耗尽证据才映射 success=false、reason=SCRIPT_TIMEOUT、operation 和对应 stage；前置业务零次，结果后续零次；无本地回退或重跑 | SANDBOX+A2A+PROC |

## 6. Test Agent 与 Fixture

| 对象 | 类型 | 设计说明 |
|---|---|---|
| MOA 应用 | 真实 SUT | 真实 MOA 主 Agent、同进程 Skill DeepAgent、Core 与 Runtime；业务 demo 仅提供公开扩展、资产、外部服务和接口适配器。 |
| MOA主Agent + Skill子Agent + Core/Runtime | 真实 SUT | 使用正式产品模块和公开业务入口，不替换意图/委派/授权/执行核心；扩展样例仅承接业务输入。 |
| LOCAL / PROC | Fixture | 真实本地运行与外部进程观察；MOA JVM 与 Python 位于同一声明支持的 Windows 或 WSL/Linux 主机/容器。用独立 OS 观察器记录 PID、PPID、启动时间与临时标记；仅采集测试进程，不读产品内部状态。 |
| SANDBOX | Fixture | 真实外部依赖；真实jiuwenbox，按SESSION隔离；固定镜像/版本和Python依赖。采集服务端执行与容器证据。模拟HTTP仅可用于网络故障，不替代双环境一致性。 |
| MODEL / A2A | Fixture | 确定性外部依赖；模型只产生合法工具/业务动作；受控A2A服务记录目标、关联和次数并返回既定业务数据，不替代MOA、Core或Runtime。 |
| NET / BOOT / LOG | Fixture | 故障与诊断观察；故障代理区分连接失败、请求超时、真实脚本超时；每配置新启动。日志用虚构敏感唯一标记，不读取或记录真实密钥。 |
| CUSTOM / APP | Fixture | 公开扩展与完整业务宿主；CUSTOM 按公开 Factory/Runner 扩展接入；APP 为完整启动的业务应用及接口调用方，只传固定输入、采集原始结果/异常，保留真实默认 Runner 和 Core。适配器不自造结果或异常；接口契约证据不能代替 MOA 双阶段业务链路。 |
| FAULT / DOC | Fixture | 宿主故障与材料核对；FAULT 的终止权限故障构造与恢复见本节；DOC 按 FEAT-130-A67 清单逐项标记出处和结论。 |
| 固定输入 APP | Fixture | 通过业务适配器外部请求传入完整版本化快照；样本包含中文、嵌套、数组、null 和固定关联 ID。适配器只调用公开脚本接口，不替换默认 Runner。MOA 自身产生的动态关联字段在双阶段用例中分别核对，不能删字段后冒充完全相同输入。 |
| 解释器组合 | Fixture | P1/P2 均为真实 Python。组合为：PYTHON=P1 且 PYTHON_EXECUTABLE=P2；仅 PYTHON_EXECUTABLE=P2；两者为空且 PATH 同时有 python3/python；两者为空且 PATH 仅有 python。每组独立启动并记录实际 executable；PATH 不存在解释器归 FEAT-130-A29。 |
| NET | Fixture | 拓扑为 MOA→测试专用响应代理→真实 jiuwenbox。正常透传用于基线；连接拒绝用于 FEAT-130-A52；FEAT-130-A53 请求透传且服务端成功完成后，保留完整响应 H+5 秒。H 从实际 Provider 版本、有效配置及客户端时间线交叉记录；不能以 sandbox.timeout-ms 直接代替。该场景观察窗为 H+10 秒，覆盖请求时限，不使用普通 120 秒看门狗提前中止。每轮关闭延迟、清空本轮流量并销毁会话。 |
| FAULT | Fixture | 仅在一次性 Linux 虚机中，以支持 seccomp user notification 的外部监督器启动 JVM，保留真实脚本执行与进程管理。从 Python exec 事件登记 PID、启动时间和子孙树，在允许其继续前建立注入目标；监督器对 JVM 发往该树的 kill/tkill/tgkill/pidfd_send_signal 终止请求返回 EPERM，其余调用透传，监督器自身不受限制。pidfd 须解析到本轮目标，防止误拦截。必须保存实际拦截记录及目标存活证据；JDK 使用其他路径或未能精确登记目标时停止该轮并登记覆盖缺口，不以“挂起进程”替代终止失败。20 秒仅为测试取证与恢复上限，不是产品完成承诺；记录输出句柄等待及实际返回耗时。到达上限后监督器恢复允许终止并清理本轮测试树，核对退出；独立 30 秒看门狗可销毁测试虚机兜底。 |

## 7. 关键链路断言

| 判定规则 | 适用场景 | 明确判据 |
|---|---|---|
| 固定输入与 JSON 比较 | FEAT-130-A18、FEAT-130-A21—FEAT-130-A24、FEAT-130-A34—FEAT-130-A40 | 完整输入与关联字段先比对；结果只忽略对象键序与排版，数组顺序、类型、缺失/null 保持不同。stdout 单对象且 ≤65536 UTF-16 单元；执行状态及退出码均成功后再校验业务 Schema。 |
| 业务快照 | FEAT-130-A31、FEAT-130-A24、FEAT-130-A42、FEAT-130-A50、FEAT-130-A59 | FEAT-130-A24 通过授权脚本采集 SKILL_INPUT 的 results/versions；外部回执、输入与 metadata 为基线。失败终态的 skill_results 返回已保存失败结果，不能查询完整状态或证明版本不变。FEAT-130-A31/FEAT-130-A42/FEAT-130-A50 的 SIT 采用父失败结果、适用的 A2A 一次、后续零次及无成功完成事件；事件监听必须有正向控制且关联本次执行。无成功新版本仍为 MUST，以匹配失败阶段的状态层测试对失败前后 results/versions/revision 补证，不能用事件缺失代替；缺少补证须登记覆盖缺口，不能宣称该要求完整通过。 |
| 超时证据 | FEAT-130-A43—FEAT-130-A47、FEAT-130-A49—FEAT-130-A51、FEAT-130-A65、FEAT-130-A68 | 正常本地受控用例 T=1 秒，从解释器开始≤T+5 秒失败；同时记录进程树、输出通道及 >6 秒延迟标记，观察至少 10 秒。异常宿主 FEAT-130-A65 不适用固定清理上限。沙箱需要服务端执行超时证据，网络超时不能替代。FEAT-130-A48 为独立预算成功场景，不适用超时失败断言。 |
| 错误映射 | FEAT-130-A41、FEAT-130-A42、FEAT-130-A49、FEAT-130-A50、FEAT-130-A52—FEAT-130-A54、FEAT-130-A64 的失败变体、FEAT-130-A68 | success=false；reason 区分 SCRIPT_TIMEOUT 与 BUSINESS_EXECUTION_FAILED；operation 为当前名称，stage 为 before_script/result_script。正常业务拒绝保留既有业务原因；FEAT-130-A51 单独核对公开接口异常，不要求接口返回业务包装。 |
| 日志事件与字段 | FEAT-130-A16、FEAT-130-A41—FEAT-130-A54、FEAT-130-A63、FEAT-130-A65、FEAT-130-A68 | L2 §4.3 声明 [SKILL-SCRIPT] 开始/完成/失败语义，关联 session、operation、scriptStage、mode、elapsedMs 及失败类别；采集 elapsedMs 时给 SandboxScriptRunner 开启 DEBUG 并保存有效级别；逐调用关联，不按固定日志行数断言。不输出源码、完整输入/输出、变量值及凭据。 |
| 禁止断言 | 全部 | 不断言内部类、线程池、缓存 key、固定模型轮数；不使用脚本自报 mode 证明位置；不根据任意 timeout 文本判预算耗尽，不把网关错误当作远端已终止。 |

## 8. 执行策略

1. 冻结 §4 的制品、配置和依赖版本，按 §6 准备 Fixture，完成健康检查和计数器重置。入口统一为启动配置验收或真实 MOA 业务调用；公开接口集成由完整业务宿主发起，不以产品默认单测作为执行入口。
2. 先执行启动与配置检查，再执行主成功链路、授权/错误边界、并发/恢复，最后执行独立宿主故障场景；材料清单可独立核对。启动配置与故障场景每项新建应用实例，兼容对照的两套应用不得共享可变业务状态。
3. 冒烟集合：FEAT-130-A2、FEAT-130-A4、FEAT-130-A19、FEAT-130-A20、FEAT-130-A23、FEAT-130-A31、FEAT-130-A43、FEAT-130-A49、FEAT-130-A50。选择依据是接入主路径、关键拒绝边界及失败收束；冒烟通过不代表完整验收。
4. 核心阶段为 §5 中除材料核对和故障扩展组外的全部 SIT 行；故障扩展组见下文。全量集合为 §5 的 68 个场景 ID，包含全部必需变体与材料检查。阶段只决定顺序，不改变 MUST 放行要求。
5. 所有场景的应用就绪观察上限 120 秒；普通正向、负向业务观察上限 120 秒，轮询间隔 100—500 毫秒。特定产品超时门限优先，不能被测试看门狗延长。未触发目标行为按 conditional_not_triggered 处理；负向必须同时取得触发/拒绝证据与业务零次证据。故障宿主的专项观察与恢复上限见 §6。
6. 每轮生成独立 runId、会话、调用标识和唯一标记；业务服务、MCP、模型代理日志按 runId 隔离。计数以请求到达业务边界为准，忽略就绪探测。归档脱敏证据后清空该 runId 的计数、标记和临时数据，再开始下一轮。
7. 证据逐场景包含输入/资产摘要及哈希、有效配置、关联 ID、外部调用计数、公开结果、所需日志及时间线。Provider 超时快照记录键、值、单位、来源和实际请求上限；L2 中 max(T,30 秒) 仅为引用实现的版本事实，交付或依赖升级后重新核对；比较运行结果以快照为准，不能仅记录“默认配置”。
8. 清理顺序：结束本次会话及应用、关闭本次沙箱会话和受控服务、确认测试进程与端口退出、归档证据、删除本轮临时数据。仅操作本轮拥有的资源，不关闭共享服务；故障组由宿主外部看门狗兜底清理。运行结果分为 PASS、FAIL、ERROR 和 INCONCLUSIVE；只有全部判据满足才记 PASS，前置失败或目标未触发单独记录，不能推断产品通过。

故障扩展组：FEAT-130-A43—FEAT-130-A47、FEAT-130-A53、FEAT-130-A65、FEAT-130-A68。FEAT-130-A67 为材料核对。平台覆盖按交付声明逐项执行；Windows JVM＋Windows Python、Linux JVM＋Linux Python 分别证明本地行为，Windows JVM 调用 WSL 沙箱只证明沙箱路径，不能代替 Linux 本地执行。

工作量按执行单元估算：总单元数为每行实际输入变体数×适用部署/平台数之和，材料项单独计 1。运行前列出展开清单；单单元排期上界按“120 秒就绪＋该场景观察窗＋清理时间”估算，跨平台和隔离故障组串行。这里是计划上界，不是已测耗时或性能承诺。

运行场景集中在 Feat130MoaSkillTest.java 一个主文件，按宿主配置以 @Nested 分组，各组保持独立生命周期。共享启动和取证复用 MoaSkillAcceptanceFixture；测试业务代码、扩展 Provider 与资产统一位于 src/test/resources/testdata/integration/feat129_130。build-host.py 在本仓 target 中构建未经修改的原 Demo 和外置测试扩展，测试启动时加载扩展 JAR，不修改原 Demo 或 MOA 核心。精确运行选择器使用 Feat130MoaSkillTest*#方法名，以匹配内部组而只执行指定场景。实现采用现有 deepagent 包、BaseManagedStackTest 与 SutStack 生命周期。场景 ID 与 Allure Story、JUnit tag 和方法一一对应，参数化变体逐项记录。就绪上限、用例观察上限与产品超时分别管理；启动失败不计业务断言通过。真实模型凭据仅运行时注入。

按 [宿主构建说明](../../src/test/resources/testdata/integration/feat129_130/README.md#构建与抽测) 准备制品和 Maven 仓后，从验收仓根目录执行指定用例：

```bash
mvn -Dmaven.repo.local="${SUT_M2_REPO:-$HOME/.m2/repository}" -Dtest.env=openjiuwen \
    '-Dtest=Feat130MoaSkillTest*#a02DisabledSandboxUsesLocalWithDormantServers' test
```

依据实际实现和执行证据维护覆盖记录；未实现、前置失败、未触发、已执行通过分别记录。某场景任一必需变体缺少证据，不将整个场景记为通过。只重跑本轮改动影响的方法，保留未受影响的既有证据。

---
feature_id: FEAT-003
test_type: deepagent
scope: FEAT-003 Python 特性验收
deployable_units: [agent-core, agent-runtime-ext-python, single-report-agent-python-demo]
sut: 真实 Python DeepAgent 经 Runtime FEAT-003-A2A 的单机、集群和插件接入
features: [FEAT-003]
updated: 2026-11-18
---

# FEAT-003 智能体任务状态缓存：Python 测试设计

## 1. 测试目标

以 Feature 为验收依据、Python L2 补充细节，验证当前本地版本的缓存接入、状态恢复、生命周期、错误语义和客户适配能力。
使用真实 DeepAgent；确定性模型仅提供步骤选择，Core 和 Runtime 不替换。
Task 以公开 FEAT-003-A2A 结果为主证据；Todo/checkpoint 宿主接线标为 spi-integration。
没有业务调用点的命令标为 contract，独立统计，不能抵扣 Agent 黑盒未覆盖项。

## 2. 范围与非范围

范围追溯（Feature 要求及不冲突的 L2 细节；实现缺口不作为排除依据）：

- 状态恢复/TTL/隔离：FEAT-003-A1–FEAT-003-A14、FEAT-003-E10。
- 拓扑/命名配置/兼容：FEAT-003-B1–FEAT-003-B15。
- 实现选型/生命周期：FEAT-003-C1–FEAT-003-C12、FEAT-003-E9。
- 二十项端口合同与原子性：FEAT-003-D1–FEAT-003-D17。
- 错误/重试/日志安全：FEAT-003-E1–FEAT-003-E12。
- 交付/部署边界：FEAT-003-F1–FEAT-003-F4。

MUST 包括端口、拓扑、插件失败、无 TTL Todo、原子性、脱敏与生命周期；SHOULD 包括统一 TTL、同源复用与诊断，均保留执行。
正常/失败/取消/等待/运行态分开；幂等创建、重复覆盖、非幂等结果未知分开。
原生 Todo 注入缺口不由宿主适配通过抵扣。Task 不支持多写者 CAS、不保证崩溃逐步精确重放。

非范围：Redis 容灾、Sentinel、租户自动命名空间、热切换、多数据源请求路由、字段级过期、脚本缓存、额外命令。
客户私有组件最终联调需现场环境，内部只验证公开适配能力；Feature 对含 EDPA 路径的全部使用方插件接管要求仍在范围内；L2 §13 记录 Python EDPAgent 直连缺口，现有 Demo 仅验证经统一端口的路径，不能据此宣称完整接管通过。

## 3. 事实来源

| 文档 | 用途 |
|---|---|
| `develop/02-features/FEAT-003-agent-task-state-cache.md`（updated 2026-09-20） | 外部行为、范围与验收要求的权威依据 |
| `develop/03-architecture/L2-Low-Level-Design/agent-runtime/Feat-Func-003b-agent-task-state-cache.md` | 补充 Python 参数、配置、错误与边界；不得覆盖 Feature 要求 |

Feature 为准，Python L2 补充细节；冲突单独登记并提交文档作者处理，不能按实现行为或 L2 偏离判定 Feature 要求通过。
已生成冲突点记录：`FEAT003-特性设计文档&L2文档冲突点.md`。

## 4. 部署拓扑

```text
测试客户端 → HTTP FEAT-003-A2A → 真实 Runtime → 真实 DeepAgent/Core 工具及 checkpoint
                        ↓ 同一缓存端口
               默认单机 / 三节点集群 / 已安装入口点插件
                        ↓
                    专属 Redis
独立命令观察器 / 故障代理 → 记录次数、过期参数、连接恢复，不生成成功结果
```

每次运行唯一 context/task/project 和工作目录；重启更换空目录。Redis 不与其他任务共享测试键。
观察器仅作为诊断或端口合同证据，不将内部键格式当稳定契约。过期主要看 FEAT-003-A2A 失效与恢复失败，
默认秒数和无 TTL 另通过独立 Redis 只读观察核验，不靠内部序列化推断。

## 5. 测试场景矩阵

| ID | 场景 | 前置条件 | 步骤 | 期望结果 | Fixture |
|---|---|---|---|---|---|
| FEAT-003-A1 | 单机 Task 与 checkpoint 跨进程恢复（L2 §2.1、§5.1、§9.2） | 真实单机；唯一项目；暂停的 Task | 换空目录重启，GetTask，原 taskId/contextId 续接 | 原 Task 可查；不重传项目仍恢复阶段和项目 | spi-integration；见本篇执行策略 |
| FEAT-003-A2 | 集群恢复与拓扑切换（L2 §2.1、§6.1） | 三主节点；沿用同一 Agent 代码 | 仅改拓扑配置运行 FEAT-003-A1 旅程 | 相同恢复语义；database 非零不失败；有 ignored 提示 | spi-integration；见本篇执行策略 |
| FEAT-003-A3 | Todo 连续变更自治持久化（L2 §5.3） | redis-host Todo；多阶段真实 DeepAgent | 创建后逐阶段修改，重启后读实际 Todo | 各次修改可恢复；不从聊天推测；无文件依赖 | spi-integration；见本篇执行策略 |
| FEAT-003-A4 | 同 context 不同 Task 的 Todo 隔离（L2 §5.3） | 同一会话顺序执行两个不同项目，各有不同 taskId | 完成两个 Task，再经宿主公开 Todo 接缝分别读取 | 各 Task 保持自己的 Todo，第二个不覆盖第一个 | spi-integration；见本篇执行策略 |
| FEAT-003-A5 | 不同 context checkpoint 隔离（L2 §2.1、§5.2） | 两个不同 context 和项目 | 交错暂停、重启、续接 | 各会话恢复自己的项目和阶段 | spi-integration；见本篇执行策略 |
| FEAT-003-A6 | Task 与 checkpoint 到期（L2 §2.1、§5.1） | 统一短 TTL；暂停 Task | 等待最后写入 TTL 后查询并尝试恢复 | Task 不存在；checkpoint 不能恢复旧阶段 | spi-integration；见本篇执行策略 |
| FEAT-003-A7 | 重复写入刷新 TTL（L2 §4.2.3） | 短 TTL；多次暂停 | 在原到期前续接并再次暂停，跨原到期查询 | 最新 Task/状态仍有效；最后写入后到期 | spi-integration；见本篇执行策略 |
| FEAT-003-A8 | Todo 不随 Task TTL 过期（L2 §5.3） | 短 Task TTL；实际 Todo 已变更 | 待 Task 到期，用同 Task 工具存储入口读取 Todo | Todo 原值仍可读；不自动设置/刷新过期 | spi-integration；见本篇执行策略 |
| FEAT-003-A9 | 完成状态缓存（L2 §5.1） | 真实 Agent 完成请求 | 重启 GetTask | COMPLETED 和结果一致且最终过期 | blackbox；见本篇执行策略 |
| FEAT-003-A10 | 失败状态缓存（L2 §5.1） | 真实 Agent 受控失败 | 重启 GetTask | FAILED 保留且最终过期 | blackbox；见本篇执行策略 |
| FEAT-003-A11 | 取消状态缓存（L2 §5.1） | 真实 Agent 可控长任务 | CancelTask 后重启 GetTask | 已落定的 CANCELED 保留且最终过期 | blackbox；见本篇执行策略 |
| FEAT-003-A12 | 运行态读取（L2 §5.1） | 真实 Agent 受控等待 | 异步发送并 GetTask | 实际 WORKING 可查；无状态伪造 | blackbox；见本篇执行策略 |
| FEAT-003-A13 | 流式请求的状态恢复（Feature 级补充；FEAT-001 §1 的 FEAT-003-A2A/SSE 缓存恢复入口） | 真实 Agent SSE 暂停 | 流式发送，重启同 Task 续接 | 恢复与非流式一致；旧项目保留；不据此宣称 SSE 重放或断点投递能力 | spi-integration；FEAT-003 缓存恢复在流式入口下的补充验证 |
| FEAT-003-A14 | 原生 Todo 注入链路（Feature §2、§4.2；L2 §5.3、§13） | 原生 Todo；不安装宿主覆盖 | 创建/修改，空目录重启同 Task 恢复 | 必须从注入存储恢复；已执行但未恢复记 FAIL；无法执行记阻塞并列出解锁条件；known-gap 仅作缺口分类，不算通过，不由 FEAT-003-A3 抵扣 | blackbox；见附录 A |
| FEAT-003-B1 | 无缓存配置内存基线（L2 §4.1） | 无 middleware/REDIS_HOST；安装会抛错的插件 | 启动真实 Agent 执行并重启查询 | 执行正常；不发现插件、不连 Redis；重启数据不保留 | blackbox；见本篇执行策略 |
| FEAT-003-B2 | 省略 type 单机兼容（L2 §6.2） | 命名端点有 host/port 无 type | 真实 Agent 运行及重启查询 | 按单机工作并保留 Task | blackbox；见本篇执行策略 |
| FEAT-003-B3 | 命名连接选择（L2 §6.2） | 两个命名端点；redis-ref 指非默认 | 执行真实 Agent；切换库查询 | 只选引用端点；业务状态不写入另一端点 | blackbox；见本篇执行策略 |
| FEAT-003-B4 | 未知 type 失败（L2 §4.1、§8） | 错误 type | 启动 | 启动失败，指出支持值；不回退 | blackbox；见本篇执行策略 |
| FEAT-003-B5 | 缺失 host 失败（L2 §4.1、§6.2） | 缺失/空白 host 变体 | 启动 | 失败，指出 host；不默认 localhost | blackbox；见本篇执行策略 |
| FEAT-003-B6 | 空集群 nodes 失败（L2 §4.1、§6.2） | cluster 无节点，保留 host/port | 启动 | 失败，指出 nodes；不从 host 推导 | blackbox；见本篇执行策略 |
| FEAT-003-B7 | 不存在 redis-ref 失败（L2 §6.2） | 引用不存在端点 | 启动 | 失败，指出引用；不退回 default | blackbox；见本篇执行策略 |
| FEAT-003-B8 | 旧扁平 YAML 兼容（L2 §6.2） | endpoint_type/standalone 扁平配置 | 运行 Agent 并重启查询 | 与命名配置相同语义 | blackbox；见本篇执行策略 |
| FEAT-003-B9 | 旧扁平环境变量兼容（L2 §6.2） | OPENJIUWEN__SERVICE__MIDDLEWARE__* | 运行 Agent 并重启查询 | 环境桥启用正确端点 | blackbox；见本篇执行策略 |
| FEAT-003-B10 | 映射优先于扁平（L2 §6.2） | 映射有效、扁平冲突 | 运行 Agent 并重启查询 | 显式映射键保留，不被扁平覆盖 | blackbox；见本篇执行策略 |
| FEAT-003-B11 | REDIS_* 存量启用及 TTL（L2 §6.2） | 无 middleware，给 REDIS_HOST/PORT/DB/SESSION_TTL | 运行 Agent，跨进程查询及等到过期 | 旧配置端点与 TTL 生效 | blackbox；见本篇执行策略 |
| FEAT-003-B12 | 非空 middleware 完整压过 REDIS_*（L2 §6.2） | 配置与旧环境指向不同端点/TTL | 运行 Agent 查询及到期 | 不逐项混合旧变量 | blackbox；见本篇执行策略 |
| FEAT-003-B13 | 缺 REDIS_HOST 不启用（L2 §6.2） | 仅给旧端口/DB/TTL；非法整数变体 | 运行 Agent，检查诊断和重启查询 | 不建 Redis；非法整数告警并忽略 | blackbox；见本篇执行策略 |
| FEAT-003-B14 | 存量口令保留与判空（L2 §6.2、§12.2） | 专属 Redis；空串以及完全由 U+0020/U+0009/U+000D/U+000A/U+3000 组成的口令使用无口令服务端；其他组按输入原值配置服务端口令 | 通过旧 REDIS_PASSWORD 执行读写及真实 Agent 重启恢复 | 空串及上述 Java isBlank 空白组视为未配；U+00A0、U+2007、U+202F 各自原样保留；U+0085 按 Java isBlank 规则推导的补充边界，也原样保留；非空文本首尾空白不裁剪；认证成功且日志不泄漏口令 | blackbox；公开装配合同补充验证 |
| FEAT-003-B15 | 数据库档显式 false 不被旧环境覆盖（L2 §6.3） | 文件 runtime_db_enabled=false，旧环境 true/sqlite | 运行 Agent 并观察外部存储连接 | 保留纯 Redis；不启用 DB | blackbox；见本篇执行策略 |
| FEAT-003-C1 | 插件替换与卸载回滚（Feature §3、§4.3；L2 §4.1、§11.2） | 安装真实入口点包 | 运行 Agent、重启恢复、移除插件路径后再运行 | 插件接管经统一端口的 Task/checkpoint/宿主 Todo；回滚默认仍正常；Python EDPAgent 及参考宿主自建共享会话存储另需独立证据，不以本行抵扣 | spi-integration；见附录 A |
| FEAT-003-C2 | 宿主注入优先（L2 §4.1） | 已装故障插件，显式有效 store；端点结构无效 | 启动真实 Agent 执行 | 采用宿主对象；不加载插件、不解析无效端点 | spi-integration；见本篇执行策略 |
| FEAT-003-C3 | 插件不依赖配置指名与端点解析（L2 §4.1） | 有效插件自读配置；宿主端点无效且 impl 指名冲突 | 启动真实 Agent 执行 | 仍选发现插件；不按 impl 指名、不解析宿主端点 | spi-integration；见本篇执行策略 |
| FEAT-003-C4 | 多个插件按名称选择（L2 §4.1） | 两个真实入口点；名称及同名 value 排序变体 | 启动真实 Agent | 选排序第一；警告含全部名；不因多个拒绝 | spi-integration；见本篇执行策略 |
| FEAT-003-C5 | 插件加载失败（L2 §4.1、§8） | 入口点模块不可导入 | 启动 | 失败且标识/类型可诊断，不回退 | spi-integration；见本篇执行策略 |
| FEAT-003-C6 | 插件构造失败及脱敏（Feature §2；L2 §4.1、§8、§13） | 构造抛含测试凭据的异常 | 启动并查全部输出 | 失败；记录异常类型与实现标识；不泄漏正文/原因链；类型名是否满足 Feature 失败原因的诊断充分性另行登记，不以脱敏通过抵扣 | spi-integration；见附录 A |
| FEAT-003-C7 | 非法插件形态（L2 §4.1） | 函数、需参类、返回 None 的类变体 | 启动 | 各自失败，不把函数/类本体当实例 | spi-integration；见本篇执行策略 |
| FEAT-003-C8 | 同一次装配只构造一次（L2 §4.1） | 带外部计数的真实插件 | 启动真实 Agent 并执行多阶段 | 一次构造，共用实例；正常关闭一次释放 | spi-integration；见本篇执行策略 |
| FEAT-003-C9 | 同步装配半途失败释放资源（L2 §2.3.1、§13） | 在无运行中事件循环的同步上下文装配；插件构造成功，后续装配失败 | 启动并查外部资源释放记录 | 自建插件资源释放；主失败保留；不外推为立即拆除事件循环时也能完成异步关闭 | spi-integration；异步装配边界见执行策略 |
| FEAT-003-C10 | 未实现新增方法显式失败（L2 §2.3.1、§8） | 继承端口只实现旧面；缺新方法封装组件 | 调用九个新增方法 | NotImplementedError 含命令名；不返回空/伪成功 | contract；见本篇执行策略 |
| FEAT-003-C11 | 直接 client 工厂不发现插件（L2 §4.1） | 真实入口点故障插件已安装；显式 client | 公共工厂构造并操作 | 不发现/替换显式 client | contract；见本篇执行策略 |
| FEAT-003-C12 | 公开端口方法与签名（L2 §2.3.1、§12.1） | 文档闭集清单 | 只检查公开 SPI 方法和签名 | 恰好二十项；set/setex/setnx/hset/sadd/hincrby 的 TTL 必填；无独立 expire | contract；见本篇执行策略 |
| FEAT-003-D1 | 字符串 bytes 往返及覆盖（L2 §2.3.1） | 真实单机/集群/客户桥接 | set/setex/get；覆盖；缺失读取 | 字节保真，覆盖生效，缺失 None | contract；见本篇执行策略 |
| FEAT-003-D2 | 条件创建原子性（L2 §2.3.1） | 真实单机、集群、客户桥接；多个独立客户端同键；自建集群客户端未经预热 | 新建客户端后立即并发 setnx，再次调用 | 唯一成功；已有值不覆盖；TTL 存在 | contract；见本篇执行策略 |
| FEAT-003-D3 | 删除、存在性与条件删除（L2 §2.3.1） | 真实单机、集群、客户桥接；已存字节 | exists/delete；错值和正确值 delete_if_equals | 缺失删除无错；错值保留、匹配才删 | contract；见本篇执行策略 |
| FEAT-003-D4 | 批量读取顺序（L2 §2.3.1） | 真实单机、集群、客户桥接；不同槽键、缺失键、重复键 | mget | 等长且保持位置；缺失 None；集群跨槽正常 | contract；见本篇执行策略 |
| FEAT-003-D5 | 扫描模式匹配（L2 §2.3.1、§4.2） | 真实单机、集群、客户桥接；真实 Redis 多批键 | scan 匹配随机唯一前缀 | 返回全部匹配键，类型为 bytes，不混入其他键 | contract；见本篇执行策略 |
| FEAT-003-D6 | Hash CRUD 与批量删除（L2 §2.3.1、§12.2） | 真实单机、集群、客户桥接；另独立准备含 20000 字段的 Hash | hset 覆盖、hget、hgetall、hdel；一次 hdel 删除 20000 字段，再重复删除 | 三形态返回语义一致；值保持 bytes；批量删除返回 20000、无残留，重复删除返回 0，不触及 Lua unpack 上限 | contract；独立 Redis 数据观察 |
| FEAT-003-D7 | Set CRUD 与 20000 成员（L2 §2.3.1、§12.2） | 真实单机、集群、客户桥接；20000 个唯一成员 | sadd/sismember/srem，重复添加和删缺失 | 三形态准确计数；新增 20000、成员集合完整；重复新增 0；删除 20000 后无残留；删缺失 0 | contract；独立 Redis 数据观察 |
| FEAT-003-D8 | 多客户端原子计数（L2 §2.3.1、§12.1） | 真实单机、集群、客户桥接；多个独立客户端；自建集群客户端未经预热 | 新建客户端后立即并发 N 次 hincrby(+1) | 最终 N；返回值完整；TTL 存在 | contract；见本篇执行策略 |
| FEAT-003-D9 | 单键 eval 状态迁移（L2 §2.3.1） | 真实单机、集群、客户桥接；同一工具状态键由独立准备客户端初始化；参与竞争的自建集群客户端为新建且未经预热 | 新建竞争客户端后立即并发竞争 PENDING→RUNNING；读取返回类型 | 唯一成功；bytes/int/list/None 形态正确；脚本自行 TTL | contract；见本篇执行策略 |
| FEAT-003-D10 | 无效 TTL 不发命令（L2 §2.3.1、§8） | 真实单机、集群、客户桥接；set/setex/setnx/hset/sadd/hincrby；已有数据；外部命令观察器 | 0/负数/布尔/小数/None/超范围/字符串 | ValueError；零写到达；旧值未变 | contract；三形态参数行为；零命令到达的跨形态观察缺口见附录 A |
| FEAT-003-D11 | 空变参与非法 eval 键数（L2 §2.3.1、§8） | 真实单机、集群、客户桥接；外部命令观察器 | hdel/sadd/srem 空参；eval 零/多 key | ValueError；零命令到达 | contract；三形态参数行为；零命令到达的跨形态观察缺口见附录 A |
| FEAT-003-D12 | 写入 TTL 与刷新（L2 §2.3.1、§12.1） | 真实单机、集群、客户桥接；set/setex/setnx/hset/sadd/hincrby；真实 Redis | 不同 TTL 重写；NX 已存在不刷新 | 有效写重设 TTL；NX 条件不满足保持旧值 | contract；见本篇执行策略 |
| FEAT-003-D13 | Todo 不透明字节通道（L2 §5.3、§10.4） | 真实单机、集群、客户桥接；任务级接缝；真实缓存 | 保存非 JSON bytes，再读取/删除；相邻 Task 读取 | 原样字节；不解释/合并；不同 Task 隔离；无 TTL | contract；见本篇执行策略 |
| FEAT-003-D14 | 扫描中途失败不重扫（L2 §2.3.1、§4.2） | 单机外部应答丢失代理；已产出首批键；集群/客户桥接故障观察保留覆盖缺口 | 第二次 SCAN 丢应答 | 上抛异常；仅两次 SCAN 到达，已产出后不重试 | contract |
| FEAT-003-D15 | Hash 非 UTF8 字段拒绝（L2 §2.3.1） | 真实单机、集群、客户桥接；真实 Redis 写入非 UTF8 字段名 | 公开 hgetall | ValueError；不返回部分结果 | contract |
| FEAT-003-D16 | 值与过期同时写入（L2 §2.3.1） | set/setex/setnx/hset/sadd/hincrby；单机外部应答丢失代理；集群/客户桥接故障观察保留覆盖缺口 | 服务端执行后丢弃应答 | 错误上抛；值存在时必有 TTL；只有一次写命令 | contract |
| FEAT-003-D17 | 具名外部治理写入不设过期（Feature §5.1.4；L2 §5.3） | 真实单机、集群和客户桥接；唯一未使用的键 | 直接调用 write_externally_governed 写入非文本 bytes，读取后覆盖再读 | 字节保真、覆盖生效；每次写入后 TTL=-1 | contract；独立 Redis 观察 |
| FEAT-003-E1 | 默认故障不重试（L2 §4.2、§8） | 真实 Redis 前置断连代理；默认策略 | 逐命令发请求并丢应答 | 首次失败上抛；服务端到达仅一次；无伪空值 | contract；见本篇执行策略 |
| FEAT-003-E2 | 显式幂等重试与退避（扩展验证）（L2 §4.2） | max_attempts=3；可恢复代理 | get 前两次断连后恢复；持续故障变体 | 有界重试，封顶退避；耗尽失败且诊断次数正确 | contract；L2 扩展行为验证，不抵扣 Feature 不重试要求 |
| FEAT-003-E3 | hset/sadd/hdel/srem/hincrby/eval 任何配置不重试（L2 §4.2、§8） | max_attempts=3；丢应答代理 | hset/sadd/hdel/srem/hincrby/eval | 各只到达一次；非幂等 outcome_unknown=true | contract；见本篇执行策略 |
| FEAT-003-E4 | 真实 Agent 断连与恢复（L2 §9.2） | 已暂停 Task；专属 Redis 可停止 | 停 Redis 查询/续接，再恢复并重新请求 | 故障显式报错，不伪 missing/完成；同进程后续恢复 | blackbox；见本篇执行策略 |
| FEAT-003-E5 | 状态写失败不推进（L2 §9.2） | 运行中 Task；写拒绝而读可用 | 推进阶段时拒绝写入，随后查询 | 已持久 Task 保持当前态，不伪造新成功 | blackbox；见本篇执行策略 |
| FEAT-003-E6 | OOM 写入拒绝（L2 §4.2、§8） | 独立 Redis noeviction 达到容量限制 | 执行带 TTL 写入 | 原 OOM 错误上抛；一次服务端错误，不自动重试 | contract；见本篇执行策略 |
| FEAT-003-E7 | 口令与键值诊断脱敏（L2 §9.1、§10.2） | 合成凭据/键值；真实单机及集群；Runtime 负责的日志与异常出口 | 触发连接、配置、插件装配/关闭异常及默认/显式重试；集群经外部代理丢应答 | 日志/异常无凭据原文，缓存日志不含键值及集群地址；客户私有组件现场联调按 §12.3 排除 | contract；见本篇执行策略 |
| FEAT-003-E8 | 启动策略日志（Feature §3；L2 §7.2、§9.1） | 单机、集群、入口点插件三配置；已知连接引用、端点、database、timeout | 启动真实 Agent，逐项检查缓存启动诊断，不能以业务日志中的配置转储充数 | endpoint type、连接引用、适配实现标识、timeout 与实际配置一致；单机含 host/port、database；集群含节点数摘要及非零 database 被忽略提示，不输出节点地址；插件须辨识选中的实现及实际连接摘要；不输出口令 | blackbox；字段缺失不得以“摘要明确”判通过 |
| FEAT-003-E9 | 生命周期释放（Feature §2、§3；L2 §2.3.1、§9.2、§13） | 真实连接或可观察插件；宿主已接入并等待关闭钩子；启动失败变体采用同步上下文装配 | 正常关停、启动失败关闭；关闭方法抛错变体 | 正常及装配失败路径释放资源；关闭抛错时记录类型且保留原故障，不宣称抛错资源必已关闭；Demo 接线证据不抵扣其他宿主接线 | spi-integration；异步装配边界见执行策略 |
| FEAT-003-E10 | 默认 TTL 604800（L2 §2.1、§5.1） | 省略 TTL；真实 Agent；外部 Redis 命令观察 | 运行多阶段 | Task/checkpoint 写入 TTL=604800；Todo 无 TTL | spi-integration；见本篇执行策略 |
| FEAT-003-E11 | 错误数据类型拒绝（L2 §4.2、§8） | 字符串键；真实三种适配形态 | 对该键 hset | 原错误上抛；字符串保持，不自动重试 | contract |
| FEAT-003-E12 | 客户适配器关闭失败（L2 §9.2、§13） | 被测版本包含 agent-solution !1159 的关闭异常修复或等价修复；底层关闭方法抛错的客户组件；记录实际提交与源码指纹 | 通过公开端口关闭 | 失败不外抛；诊断不泄漏正文；旧版本结果单列，不作修复后验收通过依据 | contract；版本前提不设固定提交自动门禁 |
| FEAT-003-F1 | 产品指南与最小示例交付（L2 §3.1、§11.2） | 产品文档/示例目录 | 核对指南并安装执行示例 | 接口/直接实现/字节模式/插件回滚/脚本 TTL/客户边界齐全，示例可运行 | contract；见本篇执行策略 |
| FEAT-003-F2 | 跨 runtime 部署隔离（L2 §5.4） | 两个真实宿主用独立 Redis database | 分别创建并互查 Task | 各自可读；互不可见；不宣称自动 namespace | blackbox；见本篇执行策略 |
| FEAT-003-F3 | 在途会话切换处置（L2 §11.2） | 两个数据源及会话路由 fixture | 新会话切新源，旧会话在原宿主完成 | 在途不迁移；新旧会话各自正确结束 | blackbox；见本篇执行策略 |
| FEAT-003-F4 | 单机连接池容量及等待（L2 §9.3；连接池验收口径） | 真实 Redis；默认无重试（max_attempts=1）；外部代理保持 64 条请求占用连接，socket 超时大于池等待 | 发第 65 个请求；分别在 1 秒后释放连接或持续占满 | 第 65 个请求等待且不新增连接；释放后成功；持续占满约 5 秒报存储不可用，计时容差 0.5 秒 | contract；专属 Redis 与外部代理 |

## 6. Test Agent 与 Fixture

| 对象 | 类型 | 设计说明 |
|---|---|---|
| single-report-agent-python-demo | 真实 SUT | scenario 模式固定步骤，真实工具与中断；report 模式真实 LLM 另作业务佐证；本轮以确定性模式为主 |
| Redis 单机/三主节点 | 真实依赖 | 已有 Docker 镜像；专属容器；故障后恢复同进程连接；保留数据卷 |
| 客户插件 | SPI Fixture | 独立安装包；只提供端口实现和构造/关闭外部审计，不代替 Runtime 选型逻辑 |
| 契约驱动器、故障代理 | contract Fixture | 调用 L2 文档化端口；模拟外部断连与应答丢失；直接 Redis 仅作数据和请求计数观察 |
| 原生 Todo 对照 | 真实 SUT | 保留 native 路径，独立报告注入能力，不用宿主实现替代其结论 |

`agent-core` 指 openJiuwen/agent-core 仓的 Python 实现；Runtime 位于 openJiuwen/agent-solution 仓 `common/agent-runtime-ext-python`。本地 Demo 位于该仓 `common/example/single-report-agent-python-demo`，目前未上传，**待测试全部完成后上传 Demo 代码到 agent-solution 仓**；上传前不能宣称其他评审者可从远端获取该载体，交付时补充对应提交或 PR。

Demo 为源码运行，无需 Java 打包。WSL/Linux 中进入 Demo 目录，执行 `bash scripts/setup.sh` 安装依赖，`source scripts/env.sh` 加载本地 Core/Runtime，`bash scripts/redis.sh up` 启动单机依赖（集群使用 `bash scripts/redis.sh cluster`），再以 `DEMO_MODE=scenario DEMO_CONFIG=resources/application-scenario.yml bash scripts/run.sh` 启动。scenario 无需 LLM 密钥；使用公开 FEAT-003-A2A 发送以下输入并观察真实状态：

| 场景输入 | 外部观察 |
|---|---|
| `pause_at` 默认 materials、confirm | Core 中断产生 INPUT_REQUIRED，携原 taskId/contextId 续接 |
| `pause_at: []`、`fail_at: update-1` | 受控异常进入 FAILED |
| `pause_at: []`、`wait_at: plan`、`wait_seconds: 60`，异步发送 | GetTask 可观察 WORKING |
| 上述等待期间调用 CancelTask | 观察最终 CANCELED |

模型替身只固定下一步工具选择，不伪造 FEAT-003-A2A 状态、缓存写入或恢复结果。

## 7. 关键链路断言

- 续接只传补充内容与原 taskId/contextId，不重传 canary、阶段或 Todo；读取必须来自实际后端。
- 缓存故障必须是错误，不是正常 missing/空值/完成；恢复后由调用方重新发起，不补写故障窗口数据。
- 原子计数以 N 次 +1 的数学结果判定，不能以实现行为产生预期；重试次数以外部到达次数判定。
- 同 Task 单写者；不同 Task 同 context 的 Todo 不能共享；checkpoint 按框架会话归属。
- 写后过期与重写刷新分开；Todo 不设 TTL，不随 Task 自动回收。
- 不断言内部键名称、反射私有字段、自然语言逐字结果；插件接管以外部操作记录和实际业务恢复联合证明。
- 诊断脱敏使用合成 canary，不使用真实 LLM key；输出文件不得保存运行凭据。

## 8. 执行策略

Smoke：FEAT-003-A1、FEAT-003-A3、FEAT-003-B2、FEAT-003-C1、FEAT-003-D1。Full suite：本矩阵逐项尝试（FEAT-003-F4 已按用户确认的 64/5 秒解锁）；遇阻塞跳过继续，保留原因和解锁条件。
设计状态 designed-partially-runnable；Agent 与合同驱动已实现，逐项自动化状态以执行台账为准。未执行/补强后待执行仍为 implemented-unverified，不把编译成功写 PASS。
单例超时有界，启动 180 秒、请求 120 秒（长任务单独预算）；等待用轮询。失败分类遵循 design/test-code/artifact/environment/product suspected/product confirmed。
确认产品缺陷在同输入快照、同制品、干净数据下具体失败连续三次；环境失败不机械三重试。
阻塞、疑似问题与已确认缺陷分开，留待用户次日决定。禁止修产品或放宽 Oracle。

实现落点沿用 `cases.integration.deepagent_deepresearch`，新增 `Feat003PythonAgentCacheTest` 与必要的 contract 类；不新增 family/type 标签。
Agent 场景映射 `feat003A1` 等方法、`@Story("FEAT-003-A1: ...")`、`@Tag("story-feat-003-a1")` 与 DisplayName；类使用 integration/openjiuwen/feat-003。
复用 SutStack/PythonProcessLauncher 管理真实 Python 进程。必要的启动包装只转换端口和配置参数，不替换产品逻辑。
源码从本地 checkout 导入；记录全部参与 Python 文件的 SHA256、依赖版本、分支与脏状态，避免将版本号当制品指纹。
Maven 使用共享本地仓，PowerShell test-compile；WSL 通过 skill run-wsl-tests.ps1 执行精确类；不修改 POM/框架/供给脚本。
输入解析脚本只匹配 FEAT-003 文件名而无法匹配 Feat-Func-003b，已保留失败记录；按用户指定路径手动哈希补齐，不改脚本。
skill 的 Java SUT build 计划不用于 Python 源码，不构建/切换无关 Java 产品；Python 编译检查与导入来源校验另存证据。
公开命令的 Python 驱动放在既有 testdata/integration 资源目录；contract 结果独立 pytest XML，不冒充 JUnit/Allure 已覆盖。FEAT-003-D5/FEAT-003-D14 对应正常扫描/中途故障，FEAT-003-D6/FEAT-003-D15 对应 Hash CRUD/编码拒绝，FEAT-003-D12/FEAT-003-D16 对应 TTL 刷新/原子施加，FEAT-003-E6/FEAT-003-E11 对应 OOM/WRONGTYPE，FEAT-003-E12 对应客户关闭异常。Python 组尚不具备 JUnit Story 映射，属于报告集成差异，保留为部分自动化覆盖。
主 Agent 和三个辅助进程共用同一个 Python 环境。可通过 `FEAT003_PYTHON` 指定解释器，建议使用绝对路径。未设置时，优先使用 `DEMO_VENV` 指定的虚拟环境或当前用户的 `~/.venvs/feat003-demo`，找不到可执行文件时从 `PATH` 查找 Python。

默认从验收仓的同级目录查找 `agent-core` 和 `agent-solution` checkout。目录布局不同时，在运行 Maven 的 WSL/Linux 会话中导出 `FEAT003_CORE_ROOT`、`FEAT003_RUNTIME_ROOT` 和 `FEAT003_DEMO_ROOT`，分别指向 Core checkout、Runtime Python 模块和 Demo 目录。Python 合同测试与证据快照复用相同的目录约定。在验收仓根目录执行：

```bash
mvn -Dtest.env=openjiuwen -Dtest=Feat003PythonAgentCacheTest test
```

FEAT-003-C9 的装配失败回收以同步上下文为本方案可执行前提；FEAT-003-E9 正常关停由宿主等待关闭钩子。异步上下文装配的扩展变体须传入并持有 `pending_closes`，捕获装配错误后在原事件循环中等待关闭完成，再退出循环；只让出一次不作为释放完成的证据。该扩展当前未覆盖，不能从同步结果外推。

FEAT-003-D1–FEAT-003-D13、FEAT-003-D15、FEAT-003-D17 的公开命令/参数语义按单机、集群、客户桥接分别记录；客户桥接仅验证公开适配能力，不等于客户私有组件已联调。FEAT-003-D10/FEAT-003-D11 的零命令到达观察以及 FEAT-003-D14/FEAT-003-D16 的故障窗口断言按实际覆盖形态单列，缺少跨形态证据时不得声明全部三形态通过。

## 附录 A. 差异、门禁与待澄清项

| 差异项 | Feature 要求 | L2 差异及验收处理 |
|---|---|---|
| 生命周期等级 | §2 MUST | L2 §2.1 SHOULD；按 MUST，FEAT-003-E9/FEAT-003-E12 等场景保留 |
| 显式重试 | §5.1.2 框架不自动重试 | L2 §13 标偏离；FEAT-003-E2 单列扩展验证，不计入 Feature 符合性通过 |
| EDPA 插件接管 | §3/§4.3 全部使用方接管 | L2 §13 记录 Python EDPAgent 直连缺口；FEAT-003-C1 只提供局部证据；阻塞项，解锁需交付经统一端口接线及独立接管验证 |
| 启动期方法面校验 | §5.1.2 框架不做一致性校验 | L2 §13 记录既有 require 校验相悖；覆盖阻塞项，暂无独立场景；FEAT-003-C10/FEAT-003-C12 不能抵扣。解锁条件：确定可经公开入口区分装配期校验与实际调用失败的输入，补独立场景和证据；仅缺新增方法/多方法的输入通过不足以闭合 |
| 单机连接池 | §5.2 maxTotal=16、maxWait 未设（默认无限等待） | L2 §9.3/§13 为 64/5 秒；FEAT-003-F4 按 2026-11-11 已确认口径执行，作为本次验收例外；Feature 作者待订正，不能据 FEAT-003-F4 通过宣称符合现有 16/无限等待原文 |
| 原生 Todo 注入 | §2/§4.2 MUST 自治持久化 | L2 §2.1/§13 明示注入缺口；FEAT-003-A14 仅恢复成功才通过，失败或阻塞不计通过；解锁需原生注入接线交付并取得恢复证据 |
| 插件失败原因诊断 | §2 失败原因与实现标识，且敏感值不得外泄 | L2 §13 以异常类型名承担原因，不转发正文；FEAT-003-C6 保留脱敏断言；类型名是否满足诊断充分性待 Feature 作者确认，不要求输出含凭据正文 |
| 参考宿主共享会话插件接管 | §3/§4.3 全部使用方接管 | L2 §13 记录 deploy/host_app.py 由环境变量自建共享会话存储、不经装配层；独立于 EDPA 直连缺口；FEAT-003-C1 不抵扣。解锁需宿主接入插件并补独立接管证据 |
| 宿主生命周期接线 | §2/§3 MUST 应用启动初始化、关闭释放 | L2 §13 将释放能力与关停钩子接入分开，后者待宿主完成；FEAT-003-C9/FEAT-003-E9/FEAT-003-E12 仅证明各自前提下的释放，不能证明所有宿主已接线；解锁需指定宿主的正常/失败关闭外部证据 |
| 故障观察跨形态覆盖 | §6 单机/集群等价；L2 §12.2 三形态一致 | FEAT-003-D10/FEAT-003-D11 的零命令到达、FEAT-003-D14 扫描中途失败、FEAT-003-D16 值与 TTL 原子写的故障观察目前限单机；集群/客户桥接保留覆盖缺口，解锁需对应外部故障代理与逐形态断言证据，不以正常命令三形态通过抵扣 |

场景矩阵共 74 行，其中 FEAT-003-E2 属扩展行为验证。各输入边界及独立操作均须取得对应证据；不得以矩阵行数、局部通过或扩展验证通过代替完整 Feature 覆盖结论。

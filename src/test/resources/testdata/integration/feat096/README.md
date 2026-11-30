# FEAT096 测试代码运行说明

本目录包含 138 个设计场景的执行分支与断言。Java 入口位于原 `Feat096CallBatchDemoTest`（136 项）和独立生命周期的 `Feat096StartupTest`（2 项）。**方法覆盖不等于配套实现全部完成**；运行前用源码审计列出每项状态。此说明不记录验收测试结果。

## 编译与静态检查

在 acceptance 根目录执行，均不启动产品测试：

```powershell
$fixture = 'src/test/resources/testdata/integration/feat096'
python "$fixture/audit_implementation.py" --output target/feature-acceptance-testing/feat096-implementation/source-audit.json
python "$fixture/selfcheck.py"
python -m compileall -q $fixture
mvn -s "$fixture/maven-settings.xml" -DskipTests test-compile
```

`source-audit.json` 将每个设计 ID 映射到方法、选择器和缺失依赖。`known-gap` 表示测试主体已有，但某个合同、配置或故障适配器未接通；不能算可立即运行。`implemented-unverified` 只表示已有具体实现，仍须实际执行验证。

`case_requirements.py` 是待接通依赖的台账。不要删除条目来获得全绿审计；接通后须审查实际入口和断言，再移除相应依赖。

源码审计数量以本轮生成的 JSON 为准。已接通适配器在 `case_requirements.py` 中记录；源码审计不读取运行结果，不能替代本轮 138 条逐用例证据。

## 开发修改后的制品

准备对应的产品制品后，从验收仓根目录在 Linux 或 WSL 执行下面的命令。默认查找同级 `agent-solution` 仓的 Demo。checkout 不在同级目录时，在同一会话导出 `FEAT096_DEMO_DIR`。如使用独立 Maven 仓，先设置 `SUT_M2_REPO`，并将 Runtime、RDC、Relay 等配套制品安装到这个仓。

```bash
fixture=src/test/resources/testdata/integration/feat096
export FEAT096_DEMO_DIR="$(realpath "${FEAT096_DEMO_DIR:-../agent-solution/common/example/multi-react-travel-callbatch-demo}")"
export SUT_M2_REPO="$(realpath -m "${SUT_M2_REPO:-$HOME/.m2/repository}")"
mvn -s "$fixture/maven-settings.xml" -f "$FEAT096_DEMO_DIR/pom.xml" \
    -Dmaven.repo.local="$SUT_M2_REPO" -DskipTests install
```

Demo reactor 同时打包 `agent-trip`、`agent-hotel`、`agent-mainplan` 和 `test-driver`。执行前，测试会比对 Demo 的 `target` 和 Maven 仓中对应 JAR 的哈希。`execution.yml` 是从验收仓根目录使用的本地自动化示例，其中 Windows 和 WSL 的 Maven 路径指向同一个仓内目录。使用其他 Maven 仓时需同步调整这两个字段。

## 正式执行

在刚才的 Linux 或 WSL 会话中先运行独立启动类。该类完成清理后，再启动共享拓扑执行业务用例。测试输出位于 `target/feat096-results` 和 `target/surefire-reports`。

LLM 配置、实际用户身份和实际权限管理凭据由进程环境传入。身份成功用例需要 RDC 对该身份做真实判定。负向身份使用 `FEAT096_INVALID_AUTHORIZATION`、`FEAT096_EXPIRED_AUTHORIZATION`，跨租户使用 `FEAT096_OTHER_USER_ID`、`FEAT096_OTHER_AUTHORIZATION`。如需 `RDC_IDENTITY_JAR` 或 `FEAT096_BINDINGS`，使用当前 Linux 或 WSL 会话可访问的路径。

```bash
mvn -s "$fixture/maven-settings.xml" -Dmaven.repo.local="$SUT_M2_REPO" \
    -Dtest.env=openjiuwen -Dtest=Feat096StartupTest test
```

共享拓扑用例复用同一套 Demo、Maven 仓和环境变量。以下示例执行单个方法，并按本轮所有权记录清理：

```bash
(
    set -e
    export DEMO_TEST_CONTROLS=true
    mkdir -p target/feat096-results
    stack="target/feat096-results/stack-$(python3 -c 'import uuid; print(uuid.uuid4())').json"
    trap 'python3 "$fixture/full_stack.py" stop "$FEAT096_DEMO_DIR" "$stack"' EXIT
    python3 "$fixture/full_stack.py" start "$FEAT096_DEMO_DIR" "$stack"
    mvn -s "$fixture/maven-settings.xml" -Dmaven.repo.local="$SUT_M2_REPO" \
        -Dtest.env=openjiuwen '-Dtest=Feat096CallBatchDemoTest#wireToken' test
)
```

完整类执行会保留缺失前置产生的 ERROR，不会跳过并冒充 PASS。也可使用审计中的精确 `Class#method` 选择器执行开发改动的影响集。单个用例有有界超时，原始 JSON 证据及 Allure 附件含方法名、判据、故障窗口和清理状态；不输出无意义进度数字。

运行中Task定位：流式场景按原EXEC的parent/child/correlation精确关联叶子resp_in中的Task/ref，Relay的resp_out仅校验对应身份，不能按叶子source过滤。非流式ACCEPTED可能等待业务完成，使用原叶子/唯一context的task_admitted诊断定位，再通过公开GetTask验证。两者均不重建产品query，query的状态、顺序、Task关联仍独立断言。HTTP观察按受信上下文格式携带原用户/会话/trace/目标Agent，期限取自真实issuer introspection，接收端RDC复核保持启用；上下文与原token只留内存。

64 目标测试通过额外 8 个 JVM 启动 61 个独立 Spring/Runtime 上下文，每个上下文有不同 Agent ID、端口、真实 RDC 注册和权限；要求至少 6 GiB 可用 WSL 内存和空闲的 18200–18260 端口。两个上下文的启动预验证已完成，完整 64 目标结果须查看精确执行证据。双副本测试使用额外一个真实 JVM。配套脚本只停止自己启动的进程、恢复自己修改的配置，不删除 Redis/RocketMQ 数据卷。

## 尚未冻结的合同与配套实现边界

- `querySingle`：正式单调用失败的持久查询仍需以产品 API 证明；当前测试检索原始 Broker 关联，不能用 demo `/observations` 内存结果替代。
- 混合流式、订阅配额和 token 保留边界仍有文档/交付合同待确认；记录实际探测及未满足条件，不伪造输入字段、清理期限或通过结果。
- 原始多目标模式冲突、主体/caller/租户审批绑定使用实际协议字段；跨 caller 场景启动独立 Runtime 并验证自身授权成功。
- 数据库故障仅锁定鉴权用户表并取消实际 SELECT，审计故障仅锁定审计表并取消实际 INSERT；路由服务保持可用，所有锁有界释放。不修改产品记录或 schema。
- 原 token 运行中过期使用 demo 默认关闭的 SDK 提交前闸门及 issuer introspection；永久发送失败使用实际 Broker 有序主题写权限检查并观察真实 NO_PERMISSION 回包；瞬时失败按目标切断原请求转发；清理均恢复原配置。
- Relay 默认可执行制品不包含 Redis 依赖。demo 的 `relay_classpath.py` 复用已构建依赖与原产品 class，`DemoRelayBootstrap` 装配原 `RedisApprovalStore`，以便执行共享审批场景。产品源码和产品 JAR 不修改，依赖哈希保存在 `.run/relay-classpath-*/dependencies.json`。
- 未匹配响应 TTL/死信测试观察实际公共 Buffer SPI 和 Broker 提交位置；SPI 方法被调用不等于死信已持久保存。当前产品 Redis deadLetter 仅日志的事实须与黑盒观察分开记录。
- 多 Relay、嵌套调用、真实终态、callee 三车道、模型与审计输出观察均有具体测试适配实现；只有精确用例执行后才判定结果。

可选 `FEAT096_BINDINGS` 只映射真实管理/观察 HTTP 请求：顶层 `schemaVersion:1`、`values`、`operations`；操作可用 `url`、`method`（GET/POST/PUT/DELETE）、`body`、`headersEnv`、`expectedStatus`。`${name}` 仅按整个 JSON 值替换；URL 变量编码后替换；凭据从环境获取并在保存证据时脱敏。不得通过绑定提供 PASS 标志、编造持久化事实或授权结果。配置操作名称本身不等于实现完成。

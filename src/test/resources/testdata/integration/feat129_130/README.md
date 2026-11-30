# FEAT-129 / FEAT-130 测试入口

场景代码集中在现有 `deepagent_deepresearch` 包中的两个文件：

| 文件 | 场景 | 阅读方式 |
|---|---|---|
| `Feat129MoaSkillTest.java` | 37 个运行场景 | 搜索 `FEAT-129-A编号` 或方法名；A39 为材料检查 |
| `Feat130MoaSkillTest.java` | 67 个运行场景 | 搜索 `FEAT-130-A编号` 或方法名；A67 为材料检查 |

每个文件用 `@Nested` 按启动配置和生命周期分组，组内保留独立场景方法、Story、tag、DisplayName 和参数化变体。合并文件不合并场景或判据；不同宿主配置仍独立启动和清理。共享启动与取证代码仅保留在 `MoaSkillAcceptanceFixture`、`MoaAcceptanceLauncher`、`MoaCleanupFaultLauncher` 中。

## 测试宿主

- `host/extension`：通过公开业务 SPI 接入的 Provider、工具、故障探针、观察器和测试接口。单独构建扩展 JAR，经 Spring Boot PropertiesLauncher 加载。
- `host/business`：测试自有业务服务，包含意图识别、MCP、A2A、付款和计数观察接口。
- `host/moa-agent-resource-demo/assets`：Skill、操作、候选能力和测试配置。
- `host/demo-support`：可控模型端点、实际模型记录代理和手工启动脚本；`host/frontend` 为手工操作页面。
- 本目录的 Python 文件：外部进程、连接和沙箱观察器及故障注入工具，不能代替产品执行逻辑。

原始 `agent-solution/common/agents/moa-agent-demo` 只读。构建脚本将原 Demo 源码复制到 acceptance 的 `target/feat129-130-host/resource` 后构建，所有测试增量在本仓维护；不向原 Demo 或 MOA 核心注入源码修改。

## 构建与抽测

先将对应的 MOA、Core、Runtime 制品安装到同一 Maven 仓。然后从验收仓根目录构建宿主。以下命令适用于有 JDK 21、Maven 和 Python 的 Linux 或 WSL：

```bash
fixture=src/test/resources/testdata/integration/feat129_130
solution_root="${AGENT_SOLUTION_ROOT:-../agent-solution}"
export SUT_M2_REPO="$(realpath -m "${SUT_M2_REPO:-$HOME/.m2/repository}")"
python3 "$fixture/build-host.py" --solution "$solution_root" --repository "$SUT_M2_REPO" \
    --settings "$fixture/host/maven-settings.xml"
```

宿主脚本使用离线 Maven 构建，需要预装制品及构建所需的依赖和插件。Windows 可使用 `host/demo-support/scripts/build.ps1`，通过 `-SolutionRoot` 和 `-MavenRepository` 指定目录。跨 Windows 和 WSL 时，为同一 Maven 仓分别提供各自可访问的路径。宿主制品、扩展 JAR、构建日志和源码/制品哈希记录在 `target/feat129-130-host`。扩展编译使用原 Demo 内嵌依赖。兼容对照需要已经冻结的 pre129 MOA 制品。

在验收仓根目录使用 Maven 执行精确选择器。保留引号以匹配 JUnit 内部组中的指定方法：

```bash
mvn -Dmaven.repo.local="$SUT_M2_REPO" -Dtest.env=openjiuwen \
    '-Dtest=Feat129MoaSkillTest*#a04RailSkipsFunctionAndContinues,Feat130MoaSkillTest*#a02DisabledSandboxUsesLocalWithDormantServers' test
```

Fixture 自动管理模型端点、业务服务、L1/L2、Redis 以及场景需要的 jiuwenbox。真实模型凭据通过运行时环境变量提供。原始结果位于 `target/feature-acceptance-testing/feat129-130/fixtures` 和 `target/surefire-reports`。

FEAT-130 A30 的进程观察器需要 `strace` 和跟踪被测进程的权限。观察器默认从自己的 `PATH` 查找 `strace`，也可在运行 Maven 的会话中通过 `FEAT130_STRACE` 指定绝对路径。WSL 可通过 `PATH` 中的 `wsl.exe` 以当前发行版的 root 身份启动观察器。原生 Linux 可由 root 直接运行，普通用户需能通过 `sudo -n` 启动观察器。

手工启动可从验收仓根目录运行以下命令。示例配置使用宿主构建生成的 JAR：

```bash
python3 "$fixture/host/demo-support/scripts/start_resource.py" \
    --config "$fixture/host/demo-support/config/resource.example.json"
```

两个文件保留全部运行场景，但迁移验收只抽测关键路径。未重跑场景的历史证据与迁移后抽测结果分别记录，不把抽测当作全量验收。

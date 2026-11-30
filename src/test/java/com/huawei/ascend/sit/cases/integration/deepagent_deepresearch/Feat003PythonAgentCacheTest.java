package com.huawei.ascend.sit.cases.integration.deepagent_deepresearch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.huawei.ascend.sit.base.BaseManagedStackTest;
import com.huawei.ascend.sit.config.TestConfig;
import com.huawei.ascend.sit.lifecycle.ManagedSutInstance;
import com.huawei.ascend.sit.lifecycle.SutStack;
import com.huawei.ascend.sit.transport.HttpClients;
import io.qameta.allure.Allure;
import io.qameta.allure.Feature;
import io.qameta.allure.Story;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.io.File;
import java.net.URI;
import java.net.ServerSocket;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** Real Python Agent via public A2A. Core/Runtime implementations are not imported. */
@Tag("integration") @Tag("openjiuwen") @Tag("feat-003")
@Feature("FEAT-003: 智能体任务状态缓存")
@TestMethodOrder(MethodOrderer.MethodName.class)
@Execution(ExecutionMode.SAME_THREAD)
class Feat003PythonAgentCacheTest extends BaseManagedStackTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
    private static final HttpClient HTTP = HttpClients.newHttp1Client();
    private static final String AGENT = "report";
    private static final Path PYTHON_FIXTURES =
            Path.of("src/test/resources/testdata/integration/feat003_python").toAbsolutePath();
    private Path run;
    private Path demo;
    private String pythonExecutable;
    private List<String> pythonPaths;
    private String current = "setup";
    private int wire;
    private Path lastDir;

    @Override protected SutStack.Builder buildStack(TestConfig ignored) {
        try {
            Path solution = Path.of("..", "agent-solution");
            demo = configuredPath("FEAT003_DEMO_ROOT",
                    solution.resolve("common/example/single-report-agent-python-demo"));
            Path core = configuredPath("FEAT003_CORE_ROOT", Path.of("..", "agent-core"));
            Path runtime = configuredPath("FEAT003_RUNTIME_ROOT", solution.resolve("common/agent-runtime-ext-python"));
            pythonExecutable = resolvePythonExecutable();
            pythonPaths = List.of(PYTHON_FIXTURES.toString(), demo.resolve("src").toString(),
                    core.toString(), runtime.toString());
            run = Path.of("target/feature-acceptance-testing/feat003-python/agent-" + UUID.randomUUID()).toAbsolutePath();
            Files.createDirectories(run);
            return builder("baseline", configuration("application-scenario.yml"), Map.of());
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static Path configuredPath(String variable, Path fallback) {
        String value = System.getenv(variable);
        return (value == null || value.isBlank() ? fallback : Path.of(value)).toAbsolutePath().normalize();
    }

    private static String resolvePythonExecutable() {
        String configured = System.getenv("FEAT003_PYTHON");
        if (configured != null && !configured.isBlank()) {
            Path executable = Path.of(configured);
            return executable.getParent() == null ? configured : executable.toAbsolutePath().normalize().toString();
        }
        Path venv = configuredPath("DEMO_VENV", Path.of(System.getProperty("user.home"), ".venvs", "feat003-demo"));
        boolean windows = File.separatorChar == '\\';
        Path executable = venv.resolve(windows ? "Scripts/python.exe" : "bin/python");
        return Files.isRegularFile(executable) && Files.isExecutable(executable)
                ? executable.toString() : (windows ? "python" : "python3");
    }

    @BeforeEach void label(TestInfo info) { current = info.getTestMethod().orElseThrow().getName(); Allure.parameter("evidence", run.toString()); }

    @SuppressWarnings("unchecked")
    private Map<String,Object> configuration(String filename) throws Exception {
        return YAML.readValue(demo.resolve("resources").resolve(filename).toFile(), Map.class);
    }
    @SuppressWarnings("unchecked")
    private Map<String,Object> middleware(Map<String,Object> doc) {
        return (Map<String,Object>) ((Map<String,Object>)((Map<String,Object>)doc.get("openjiuwen")).get("service")).get("middleware");
    }
    @SuppressWarnings("unchecked")
    private Map<String,Object> endpoint(Map<String,Object> doc) {
        return (Map<String,Object>)((Map<String,Object>)middleware(doc).get("redis")).get("default");
    }

    private SutStack.Builder builder(String name, Map<String,Object> doc, Map<String,String> extra) throws Exception {
        Path dir = run.resolve(name + "-" + UUID.randomUUID());
        lastDir = dir;
        Files.createDirectories(dir);
        Path cfg = dir.resolve("application.yml");
        YAML.writeValue(cfg.toFile(), doc);
        String root = demo.toString();
        Map<String,Object> python = new LinkedHashMap<>(Map.of("module", "feat003_host", "cwd", root,
                "pythonpath", String.join(",", pythonPaths),
                "port-env-key", "FEAT003_PORT", "python-bin", pythonExecutable));
        Map<String,String> env = new LinkedHashMap<>(Map.of("FEAT003_CONFIG", cfg.toString(), "FEAT003_WORK_ROOT", dir.toString(),
                "DEMO_MODE", "scenario", "DEMO_CONFIG", cfg.toString(), "PYTHONDONTWRITEBYTECODE", "1",
                "FEAT003_DEMO_ROOT",root,"DEMO_PLUGIN_CONFIG",demo.resolve("resources/application-scenario.yml").toString()));
        env.putAll(extra);
        python.put("env", env);
        TestConfig local = TestConfig.fromMap(Map.of("sut", Map.of("timeout",Map.of("startup-seconds",180),
                "logging",Map.of("dir",dir.resolve("logs").toString()), "agents",Map.of(AGENT,Map.of("python",python)))));
        return SutStack.builder(local).streaming(false).agent(AGENT);
    }

    private JsonNode rpc(SutStack target, String method, Map<String,Object> params) throws Exception {
        String body = JSON.writeValueAsString(Map.of("jsonrpc","2.0","id",UUID.randomUUID().toString(),"method",method,"params",params));
        HttpRequest request = HttpRequest.newBuilder(URI.create(target.baseUrl(AGENT)+"/a2a/"))
                .timeout(Duration.ofSeconds(120)).header("Content-Type","application/json").header("A2A-Version","1.0")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        Files.writeString(run.resolve(current+"-"+(wire++)+".json"), response.body());
        assertThat(response.statusCode()).isEqualTo(200);
        return JSON.readTree(response.body());
    }
    private JsonNode task(JsonNode response) {
        assertThat(response.has("error")).as(response.toString()).isFalse();
        JsonNode r=response.path("result"); return r.has("task") ? r.path("task") : r;
    }
    private JsonNode send(SutStack target, Object input, JsonNode prior, boolean immediate) throws Exception {
        String text = input instanceof String ? (String)input : JSON.writeValueAsString(input);
        Map<String,Object> message = new LinkedHashMap<>(Map.of("messageId",UUID.randomUUID().toString(),"role","ROLE_USER","parts",List.of(Map.of("text",text))));
        if(prior!=null) {message.put("contextId",prior.path("contextId").asText()); if(prior.has("id"))message.put("taskId",prior.path("id").asText());}
        return task(rpc(target,"SendMessage",Map.of("message",message,"configuration",Map.of("returnImmediately",immediate))));
    }
    private JsonNode get(SutStack target, JsonNode prior) throws Exception {return task(rpc(target,"GetTask",Map.of("id",prior.path("id").asText())));}
    private void state(JsonNode task,String expected){assertThat(task.path("status").path("state").asText()).as(task.toString()).isEqualTo("TASK_STATE_"+expected);}
    private String project(){return "PROJECT-"+UUID.randomUUID();}
    private JsonNode start(SutStack target,String project) throws Exception {JsonNode t=send(target,Map.of("project",project,"updates",2),null,false);state(t,"INPUT_REQUIRED");return t;}
    private JsonNode finish(SutStack target,JsonNode first,String project) throws Exception {
        JsonNode second=send(target,"材料补充完成",first,false);state(second,"INPUT_REQUIRED");
        JsonNode last=send(target,"确认",first,false);state(last,"COMPLETED");
        assertThat(last.path("id").asText()).isEqualTo(first.path("id").asText());
        verifySummary(last,project);
        return last;
    }
    private void verifySummary(JsonNode last,String project) throws Exception {
        JsonNode summary=JSON.readTree(last.path("status").path("message").path("parts").get(0).path("text").asText());
        assertThat(summary.path("project").asText()).isEqualTo(project);
        assertThat(summary.path("revision").asInt()).isEqualTo(6);
        for(int n=0;n<6;n++){JsonNode event=summary.path("events").get(n);assertThat(event.path("revision").asInt()).isEqualTo(n+1);assertThat(event.path("todo").path("content").asText()).isEqualTo(project);}
        assertThat(summary.path("events").get(5).path("todo").path("status").asText()).isEqualTo("completed");
    }
    private void restart(SutStack target){target.stop(AGENT);target.start(AGENT);}

    @SuppressWarnings("unchecked")
    private void ttl(Map<String,Object> doc, int seconds){((Map<String,Object>)middleware(doc).get("checkpointer")).put("ttl-seconds",seconds);}
    @SuppressWarnings("unchecked")
    private Map<String,Object> service(Map<String,Object> doc){return (Map<String,Object>)((Map<String,Object>)doc.get("openjiuwen")).get("service");}
    private String logs(Path dir) throws Exception {
        StringBuilder value=new StringBuilder();
        try(var files=Files.walk(dir)){for(Path file:files.filter(p->p.toString().endsWith(".log")).toList())value.append(Files.readString(file));}
        return value.toString();
    }
    private void missing(SutStack s,JsonNode t) throws Exception {JsonNode r=rpc(s,"GetTask",Map.of("id",t.path("id").asText()));assertThat(r.path("error").path("code").asInt()).isEqualTo(-32001);}
    private void expires(SutStack s,JsonNode t,int seconds){await().atMost(Duration.ofSeconds(seconds+10)).pollInterval(Duration.ofMillis(500)).untilAsserted(()->missing(s,t));}
    private void terminalExpiry(String terminal) throws Exception {
        Map<String,Object> doc=configuration("application-scenario.yml");ttl(doc,8);
        try(SutStack s=builder(current+"-expiry",doc,Map.of()).start()) {
            Map<String,Object> input=new LinkedHashMap<>(Map.of("pause_at",List.of()));
            if(terminal.equals("FAILED"))input.put("fail_at","update-1");
            if(terminal.equals("CANCELED")){input.put("wait_at","plan");input.put("wait_seconds",60);}
            JsonNode t=send(s,input,null,terminal.equals("CANCELED"));
            if(terminal.equals("CANCELED")) {
                JsonNode running=t;
                await().atMost(Duration.ofSeconds(5)).untilAsserted(()->state(get(s,running),"WORKING"));
                t=task(rpc(s,"CancelTask",Map.of("id",t.path("id").asText())));
            }
            state(t,terminal);state(get(s,t),terminal);expires(s,t,8);
        }
    }
    private void durable(Map<String,Object> doc,Map<String,String> env) throws Exception {
        try(SutStack s=builder(current,doc,env).start()){JsonNode t=send(s,Map.of("pause_at",List.of()),null,false);state(t,"COMPLETED");restart(s);state(get(s,t),"COMPLETED");}
    }
    private void rejected(Map<String,Object> doc,Map<String,String> env,String diagnostic) throws Exception {
        SutStack.Builder b=builder(current,doc,env);
        assertThatThrownBy(()->{try(SutStack unexpected=b.start()){throw new AssertionError("Invalid configuration started successfully");}}).isInstanceOf(RuntimeException.class);
        assertThat(logs(lastDir)).containsIgnoringCase(diagnostic);
    }
    private Map<String,String> plugins(String... entries) throws Exception {return Map.of("FEAT003_PLUGINS",JSON.writeValueAsString(entries));}

    private ProcessBuilder pythonScript(String script, String... args) {
        List<String> command = new ArrayList<>(List.of(pythonExecutable, PYTHON_FIXTURES.resolve(script).toString()));
        Collections.addAll(command, args);
        ProcessBuilder process = new ProcessBuilder(command);
        process.environment().merge("PYTHONPATH", String.join(File.pathSeparator, pythonPaths),
                (existing, configured) -> existing.isEmpty() ? configured : configured + File.pathSeparator + existing);
        return process;
    }

    private JsonNode observe(String...args) throws Exception {
        Path output=run.resolve(current+"-observe-"+UUID.randomUUID()+".json");
        ProcessBuilder pb=pythonScript("observe.py",args).redirectOutput(output.toFile()).redirectError(run.resolve(current+"-observe-errors.log").toFile());
        Process p=pb.start();try{assertThat(p.waitFor(30,TimeUnit.SECONDS)).isTrue();assertThat(p.exitValue()).isZero();return JSON.readTree(output.toFile());}finally{if(p.isAlive())p.destroyForcibly();}
    }
    private String command(String... args) throws Exception {
        Path output=run.resolve(current+"-command-"+UUID.randomUUID()+".txt");
        Process p=new ProcessBuilder(args).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {assertThat(p.waitFor(30,TimeUnit.SECONDS)).isTrue();assertThat(p.exitValue()).as(Files.readString(output)).isZero();return Files.readString(output).trim();}
        finally {if(p.isAlive())p.destroyForcibly();}
    }
    private final class NetworkProxy implements AutoCloseable {
        final Path control;final Process process;final int port;
        NetworkProxy() throws Exception {control=run.resolve(current+"-proxy-control");Files.writeString(control,"normal");try(ServerSocket socket=new ServerSocket(0)){port=socket.getLocalPort();}
            ProcessBuilder pb=pythonScript("agent_proxy.py",control.toString(),String.valueOf(port));
            Path log=run.resolve(current+"-proxy.log");pb.redirectErrorStream(true).redirectOutput(log.toFile());process=pb.start();
            try{await().atMost(Duration.ofSeconds(15)).until(()->Files.exists(log)&&Files.readString(log).contains("READY"));}catch(RuntimeException e){process.destroyForcibly();throw e;}}
        void mode(String value)throws Exception{Files.writeString(control,value);}
        public void close(){process.destroy();try{if(!process.waitFor(5,TimeUnit.SECONDS))process.destroyForcibly();}catch(InterruptedException e){Thread.currentThread().interrupt();process.destroyForcibly();}}
    }
    private final class CheckpointObserver implements AutoCloseable {
        final Path exchange; final Process process;
        CheckpointObserver(Path config) throws Exception {
            exchange=run.resolve(current+"-checkpoint-observer-"+UUID.randomUUID());Files.createDirectories(exchange);
            ProcessBuilder pb=pythonScript("checkpoint_observer.py",config.toString(),exchange.toString());
            pb.environment().put("PYTHONDONTWRITEBYTECODE","1");
            pb.redirectErrorStream(true).redirectOutput(exchange.resolve("observer.log").toFile());process=pb.start();
            try {await().atMost(Duration.ofSeconds(180)).until(()->Files.exists(exchange.resolve("ready")));}
            catch(RuntimeException e){process.destroyForcibly();throw e;}
        }
        boolean present(String context) throws Exception {
            Path request=exchange.resolve(UUID.randomUUID()+".request");
            Path temporary=request.resolveSibling(request.getFileName()+".writing");Files.writeString(temporary,context);Files.move(temporary,request);
            Path response=request.resolveSibling(request.getFileName().toString().replace(".request",".response"));
            await().atMost(Duration.ofSeconds(15)).until(()->Files.exists(response));
            return JSON.readTree(response.toFile()).path("present").asBoolean();
        }
        public void close() throws Exception {
            Files.writeString(exchange.resolve("stop"),"stop");
            if(!process.waitFor(10,TimeUnit.SECONDS))process.destroyForcibly();
        }
    }

    @Test @Story("FEAT-003-A1: 单机状态恢复") @Tag("story-feat-003-a1") @DisplayName("FEAT-003-A1 单机空目录重启续接")
    void feat003A1() throws Exception {String p=project();JsonNode t=start(stack,p);restart(stack);state(get(stack,t),"INPUT_REQUIRED");finish(stack,t,p);}

    @Test @Story("FEAT-003-A2: 集群状态恢复") @Tag("story-feat-003-a2") @DisplayName("FEAT-003-A2 集群空目录重启续接")
    void feat003A2() throws Exception {try(SutStack s=builder("cluster",configuration("application-scenario-cluster.yml"),Map.of()).start()){String p=project();JsonNode t=start(s,p);restart(s);state(get(s,t),"INPUT_REQUIRED");finish(s,t,p);}}

    @Test @Story("FEAT-003-A3: Todo 连续持久化") @Tag("story-feat-003-a3") @DisplayName("FEAT-003-A3 Todo 每次变更恢复")
    void feat003A3() throws Exception {String p=project();JsonNode t=start(stack,p);JsonNode mid=send(stack,"材料已补充",t,false);state(mid,"INPUT_REQUIRED");restart(stack);JsonNode end=send(stack,"确认",t,false);state(end,"COMPLETED");verifySummary(end,p);}

    @Test @Story("FEAT-003-A4: 同会话 Task 隔离") @Tag("story-feat-003-a4") @DisplayName("FEAT-003-A4 同 context 不同 Task Todo 隔离")
    void feat003A4() throws Exception {String p=project(),q=project();JsonNode first=send(stack,Map.of("project",p,"pause_at",List.of()),null,false);state(first,"COMPLETED");JsonNode ref=JSON.createObjectNode().put("contextId",first.path("contextId").asText());JsonNode second=send(stack,Map.of("project",q,"pause_at",List.of()),ref,false);state(second,"COMPLETED");assertThat(second.path("id").asText()).isNotEqualTo(first.path("id").asText());assertThat(second.path("contextId")).isEqualTo(first.path("contextId"));Path cfg=demo.resolve("resources/application-scenario.yml");assertThat(observe("todo",cfg.toString(),first.path("id").asText()).path("todo").get(0).path("content").asText()).isEqualTo(p);assertThat(observe("todo",cfg.toString(),second.path("id").asText()).path("todo").get(0).path("content").asText()).isEqualTo(q);}

    @Test @Story("FEAT-003-A5: 会话隔离") @Tag("story-feat-003-a5") @DisplayName("FEAT-003-A5 不同 context checkpoint 隔离")
    void feat003A5() throws Exception {String p=project(),q=project();JsonNode a=start(stack,p),b=start(stack,q);restart(stack);finish(stack,b,q);finish(stack,a,p);}

    @Test @Story("FEAT-003-A9: 完成快照") @Tag("story-feat-003-a9") @DisplayName("FEAT-003-A9 完成状态跨进程缓存")
    void feat003A9() throws Exception {JsonNode t=send(stack,Map.of("pause_at",List.of()),null,false);state(t,"COMPLETED");restart(stack);assertThat(get(stack,t)).isEqualTo(t);terminalExpiry("COMPLETED");}

    @Test @Story("FEAT-003-A10: 失败快照") @Tag("story-feat-003-a10") @DisplayName("FEAT-003-A10 失败状态跨进程缓存")
    void feat003A10() throws Exception {JsonNode t=send(stack,Map.of("pause_at",List.of(),"fail_at","update-1"),null,false);state(t,"FAILED");restart(stack);assertThat(get(stack,t)).isEqualTo(t);terminalExpiry("FAILED");}

    @Test @Story("FEAT-003-A11: 取消快照") @Tag("story-feat-003-a11") @DisplayName("FEAT-003-A11 取消状态跨进程缓存")
    void feat003A11() throws Exception {JsonNode t=send(stack,Map.of("pause_at",List.of(),"wait_at","plan","wait_seconds",60),null,true);await().atMost(Duration.ofSeconds(30)).untilAsserted(()->state(get(stack,t),"WORKING"));state(task(rpc(stack,"CancelTask",Map.of("id",t.path("id").asText()))),"CANCELED");restart(stack);state(get(stack,t),"CANCELED");terminalExpiry("CANCELED");}

    @Test @Story("FEAT-003-A12: 运行快照") @Tag("story-feat-003-a12") @DisplayName("FEAT-003-A12 可查询 WORKING")
    void feat003A12() throws Exception {JsonNode t=send(stack,Map.of("pause_at",List.of(),"wait_at","plan","wait_seconds",6),null,true);await().atMost(Duration.ofSeconds(20)).untilAsserted(()->state(get(stack,t),"WORKING"));await().atMost(Duration.ofSeconds(30)).untilAsserted(()->state(get(stack,t),"COMPLETED"));}

    @Test @Story("FEAT-003-A14: 原生 Todo") @Tag("story-feat-003-a14") @DisplayName("FEAT-003-A14 原生 Todo 跨进程恢复")
    void feat003A14() throws Exception {try(SutStack s=builder("native",configuration("application-scenario.yml"),Map.of("DEMO_TODO_BACKEND","native")).start()){String p=project();JsonNode t=start(s,p);restart(s);finish(s,t,p);}}

    @Test @Story("FEAT-003-B2: 缺省拓扑") @Tag("story-feat-003-b2") @DisplayName("FEAT-003-B2 未配 type 单机兼容")
    void feat003B2() throws Exception {Map<String,Object> doc=configuration("application-scenario.yml");endpoint(doc).remove("type");try(SutStack s=builder("no-type",doc,Map.of()).start()){JsonNode t=send(s,Map.of("pause_at",List.of()),null,false);state(t,"COMPLETED");restart(s);state(get(s,t),"COMPLETED");}}

    @Test @Story("FEAT-003-A6: 状态到期") @Tag("story-feat-003-a6") @DisplayName("FEAT-003-A6 暂停状态到期")
    void feat003A6() throws Exception {
        Map<String,Object>d=configuration("application-scenario.yml");ttl(d,8);
        try(SutStack s=builder(current,d,Map.of()).start();CheckpointObserver observer=new CheckpointObserver(lastDir.resolve("application.yml"))) {
            JsonNode t=start(s,project());String context=t.path("contextId").asText();
            assertThat(observer.present(context)).isTrue();expires(s,t,8);
            await().atMost(Duration.ofSeconds(10)).untilAsserted(()->assertThat(observer.present(context)).isFalse());
            Map<String,Object> message=Map.of("messageId",UUID.randomUUID().toString(),"role","ROLE_USER","parts",List.of(Map.of("text","继续")),"taskId",t.path("id").asText(),"contextId",context);
            assertThat(rpc(s,"SendMessage",Map.of("message",message)).has("error")).isTrue();
        }
    }

    @Test @Story("FEAT-003-A7: 写入续期") @Tag("story-feat-003-a7") @DisplayName("FEAT-003-A7 新写入延长 Task TTL")
    void feat003A7() throws Exception {
        Map<String,Object>d=configuration("application-scenario.yml");ttl(d,12);
        try(SutStack s=builder(current,d,Map.of()).start();CheckpointObserver observer=new CheckpointObserver(lastDir.resolve("application.yml"))) {
            JsonNode t=start(s,project());String context=t.path("contextId").asText();long initial=System.nanoTime();
            assertThat(observer.present(context)).isTrue();
            await().atMost(Duration.ofSeconds(9)).until(()->System.nanoTime()-initial>Duration.ofSeconds(6).toNanos());
            state(send(s,"继续",t,false),"INPUT_REQUIRED");
            await().atMost(Duration.ofSeconds(10)).until(()->System.nanoTime()-initial>Duration.ofSeconds(13).toNanos());
            state(get(s,t),"INPUT_REQUIRED");assertThat(observer.present(context)).isTrue();expires(s,t,12);
            await().atMost(Duration.ofSeconds(10)).untilAsserted(()->assertThat(observer.present(context)).isFalse());
        }
    }

    @Test @Story("FEAT-003-B1: 内存基线") @Tag("story-feat-003-b1") @DisplayName("FEAT-003-B1 无缓存不发现插件")
    void feat003B1() throws Exception {try(SutStack s=builder(current,configuration("application-memory.yml"),plugins("bad = fixture_plugin:Broken")).start()){JsonNode t=send(s,Map.of("pause_at",List.of()),null,false);state(t,"COMPLETED");restart(s);missing(s,t);assertThat(Files.exists(lastDir.resolve("plugin-audit.jsonl"))).isFalse();}}

    @Test @Story("FEAT-003-B3: 连接引用") @Tag("story-feat-003-b3") @DisplayName("FEAT-003-B3 选择非默认命名端点")
    @SuppressWarnings("unchecked") void feat003B3() throws Exception {
        Map<String,Object>d=configuration("application-scenario.yml");
        Map<String,Object> chosen=new LinkedHashMap<>(endpoint(d));
        endpoint(d).put("database",13);
        ((Map<String,Object>)middleware(d).get("redis")).put("chosen",chosen);
        ((Map<String,Object>)middleware(d).get("checkpointer")).put("redis-ref","chosen");
        Set<String> before=new HashSet<>();observe("ttl","13").path("entries").fieldNames().forEachRemaining(before::add);
        JsonNode t;
        try(SutStack s=builder(current,d,Map.of()).start()) {
            t=send(s,Map.of("pause_at",List.of()),null,false);state(t,"COMPLETED");
            restart(s);state(get(s,t),"COMPLETED");
        }
        Set<String> added=new HashSet<>();observe("ttl","13").path("entries").fieldNames().forEachRemaining(added::add);
        added.removeAll(before);assertThat(added).as("Unselected database must receive no new keys").isEmpty();
        Map<String,Object> other=configuration("application-scenario.yml");endpoint(other).put("database",13);
        try(SutStack s=builder(current+"-unselected",other,Map.of()).start()){missing(s,t);}
    }

    @Test @Story("FEAT-003-B4: 未知拓扑") @Tag("story-feat-003-b4") @DisplayName("FEAT-003-B4 未知 type 启动失败")
    void feat003B4() throws Exception {Map<String,Object>d=configuration("application-scenario.yml");endpoint(d).put("type","invalid-type");rejected(d,Map.of(),"invalid-type");}
    @Test @Story("FEAT-003-B5: 缺少主机") @Tag("story-feat-003-b5") @DisplayName("FEAT-003-B5 host 缺失或空白失败")
    void feat003B5() throws Exception {for(String host:List.of("absent","   ")){Map<String,Object>d=configuration("application-scenario.yml");if(host.equals("absent"))endpoint(d).remove("host");else endpoint(d).put("host",host);rejected(d,Map.of(),"host");}}
    @Test @Story("FEAT-003-B6: 缺少集群节点") @Tag("story-feat-003-b6") @DisplayName("FEAT-003-B6 空 nodes 不从 host 推导")
    void feat003B6() throws Exception {Map<String,Object>d=configuration("application-scenario.yml");endpoint(d).put("type","cluster");endpoint(d).put("nodes",List.of());rejected(d,Map.of(),"nodes");}
    @Test @Story("FEAT-003-B7: 无效引用") @Tag("story-feat-003-b7") @DisplayName("FEAT-003-B7 无效 redis-ref 失败")
    @SuppressWarnings("unchecked") void feat003B7() throws Exception {Map<String,Object>d=configuration("application-scenario.yml");((Map<String,Object>)middleware(d).get("checkpointer")).put("redis-ref","missing-endpoint");rejected(d,Map.of(),"missing-endpoint");}
    @Test @Story("FEAT-003-B8: 扁平 YAML") @Tag("story-feat-003-b8") @DisplayName("FEAT-003-B8 旧扁平 YAML 生效")
    void feat003B8() throws Exception {Map<String,Object>d=configuration("application-scenario.yml");service(d).put("middleware",new LinkedHashMap<>(Map.of("endpoint_type","standalone","standalone",Map.of("host","127.0.0.1","port",16383),"checkpointer",Map.of("ttl-seconds",300))));durable(d,Map.of());}
    @Test @Story("FEAT-003-B9: 扁平环境变量") @Tag("story-feat-003-b9") @DisplayName("FEAT-003-B9 旧环境变量映射")
    void feat003B9() throws Exception {Map<String,Object>d=configuration("application-memory.yml");durable(d,Map.of("FEAT003_RUNTIME_ENV",JSON.writeValueAsString(Map.of("OPENJIUWEN__SERVICE__MIDDLEWARE__ENDPOINT_TYPE","standalone","OPENJIUWEN__SERVICE__MIDDLEWARE__STANDALONE__HOST","127.0.0.1","OPENJIUWEN__SERVICE__MIDDLEWARE__STANDALONE__PORT","16383"))));}
    @Test @Story("FEAT-003-B10: 映射优先") @Tag("story-feat-003-b10") @DisplayName("FEAT-003-B10 命名映射不被扁平覆盖")
    void feat003B10() throws Exception {Map<String,Object>d=configuration("application-scenario.yml");middleware(d).put("endpoint_type","invalid");middleware(d).put("standalone",Map.of("host","127.0.0.1","port",1));durable(d,Map.of());}
    @Test @Story("FEAT-003-B11: REDIS 环境兼容") @Tag("story-feat-003-b11") @DisplayName("FEAT-003-B11 存量配置及 TTL")
    void feat003B11() throws Exception {
        durable(configuration("application-memory.yml"),Map.of("FEAT003_RUNTIME_ENV",JSON.writeValueAsString(Map.of("REDIS_HOST","127.0.0.1","REDIS_PORT","16383","REDIS_DB","12","REDIS_SESSION_TTL","300"))));
        try(SutStack s=builder(current,configuration("application-memory.yml"),Map.of("FEAT003_RUNTIME_ENV",JSON.writeValueAsString(Map.of("REDIS_HOST","127.0.0.1","REDIS_PORT","16383","REDIS_DB","12","REDIS_SESSION_TTL","5")))).start()){JsonNode t=send(s,Map.of("pause_at",List.of()),null,false);state(t,"COMPLETED");state(get(s,t),"COMPLETED");expires(s,t,5);}
    }
    @Test @Story("FEAT-003-B12: 新配置优先") @Tag("story-feat-003-b12") @DisplayName("FEAT-003-B12 middleware 整体压过旧环境")
    void feat003B12() throws Exception {durable(configuration("application-scenario.yml"),Map.of("FEAT003_RUNTIME_ENV",JSON.writeValueAsString(Map.of("REDIS_HOST","127.0.0.1","REDIS_PORT","1","REDIS_SESSION_TTL","1"))));}
    @Test @Story("FEAT-003-B13: 缺少旧 host") @Tag("story-feat-003-b13") @DisplayName("FEAT-003-B13 无 REDIS_HOST 不启用")
    void feat003B13() throws Exception {try(SutStack s=builder(current,configuration("application-memory.yml"),Map.of("FEAT003_RUNTIME_ENV",JSON.writeValueAsString(Map.of("REDIS_PORT","invalid","REDIS_DB","invalid","REDIS_SESSION_TTL","invalid")))).start()){JsonNode t=send(s,Map.of("pause_at",List.of()),null,false);state(t,"COMPLETED");restart(s);missing(s,t);assertThat(logs(lastDir)).contains("REDIS_PORT","REDIS_DB","REDIS_SESSION_TTL");}}
    @Test @Story("FEAT-003-B14: 存量口令空白") @Tag("story-feat-003-b14") @DisplayName("FEAT-003-B14 真实 Agent 口令保留与判空边界")
    void feat003B14() throws Exception {
        for (String password : List.of("  feat003-synthetic-password  ", "", " \t\r\n\u3000", "\u00a0", "\u2007", "\u202f", "\u0085")) {
            passwordBoundary(password);
        }
    }

    private void passwordBoundary(String password) throws Exception {
        String container="feat003-password-"+UUID.randomUUID().toString().substring(0,8);
        boolean requiresAuth=!password.isBlank();
        boolean created=false;
        try {
            command("docker","run","-d","--name",container,"-p","127.0.0.1::6379","redis:7-alpine","redis-server","--save","","--appendonly","no","--requirepass",requiresAuth ? password : "");
            created=true;
            String address=command("docker","port",container,"6379/tcp");
            String port=address.substring(address.lastIndexOf(':')+1);
            if(requiresAuth)command("docker","exec",container,"redis-cli","-a",password,"--no-auth-warning","PING");
            else command("docker","exec",container,"redis-cli","PING");
            Map<String,String> env=Map.of("FEAT003_RUNTIME_ENV",JSON.writeValueAsString(Map.of("REDIS_HOST","127.0.0.1","REDIS_PORT",port,"REDIS_PASSWORD",password)));
            durable(configuration("application-memory.yml"),env);
            if(requiresAuth)assertThat(logs(lastDir)).doesNotContain(password);
            if(!password.strip().isEmpty())assertThat(logs(lastDir)).doesNotContain(password.strip());
        } finally {if(created)command("docker","rm","-f",container);}
    }
    @Test @Story("FEAT-003-B15: DB false 优先") @Tag("story-feat-003-b15") @DisplayName("FEAT-003-B15 显式 false 不启用数据库")
    void feat003B15() throws Exception {Map<String,Object>d=configuration("application-scenario.yml");service(d).put("runtime_db",Map.of("runtime_db_enabled",false));durable(d,Map.of("FEAT003_RUNTIME_ENV",JSON.writeValueAsString(Map.of("RUNTIME_DB_ENABLED","true","RUNTIME_DB_TYPE","sqlite","RUNTIME_DB_SQLITE_PATH","/nonexistent-feat003/db.sqlite"))));}

    @Test @Story("FEAT-003-C1: 插件替换回滚") @Tag("story-feat-003-c1") @DisplayName("FEAT-003-C1 插件真实 Agent 恢复与回滚")
    void feat003C1() throws Exception {try(SutStack s=builder(current,configuration("application-scenario.yml"),plugins("demo = fixture_plugin:Store")).start()){String p=project();JsonNode t=start(s,p);restart(s);finish(s,t,p);}assertThat(logs(lastDir)).contains("DemoRedisStore operation=write_externally_governed");durable(configuration("application-scenario.yml"),Map.of());}
    @Test @Story("FEAT-003-C2: 宿主优先") @Tag("story-feat-003-c2") @DisplayName("FEAT-003-C2 宿主注入跳过坏插件和端点")
    void feat003C2() throws Exception {Map<String,Object>d=configuration("application-scenario.yml");endpoint(d).put("type","invalid");Map<String,String>env=new HashMap<>(plugins("bad = fixture_plugin:Broken"));env.put("FEAT003_STORE_FACTORY","fixture_plugin:host_store");durable(d,env);assertThat(Files.readString(lastDir.resolve("plugin-audit.jsonl"))).doesNotContain("broken-constructor");}
    @Test @Story("FEAT-003-C3: 插件独立配置") @Tag("story-feat-003-c3") @DisplayName("FEAT-003-C3 插件不解析默认端点")
    void feat003C3() throws Exception {Map<String,Object>d=configuration("application-scenario.yml");endpoint(d).put("type","invalid");service(d).put("extensions",Map.of("redis_client",Map.of("impl","nonexistent")));durable(d,plugins("demo = fixture_plugin:Store"));}
    @Test @Story("FEAT-003-C4: 多插件排序") @Tag("story-feat-003-c4") @DisplayName("FEAT-003-C4 多插件按名称选择")
    void feat003C4() throws Exception {
        durable(configuration("application-scenario.yml"),plugins("z-last = fixture_plugin:Broken","a-first = fixture_plugin:Store"));
        assertThat(logs(lastDir)).contains("a-first","z-last");
        assertThat(Files.readString(lastDir.resolve("plugin-audit.jsonl"))).doesNotContain("broken-constructor");
        try(SutStack s=builder(current+"-same-name",configuration("application-scenario.yml"),plugins("same = fixture_plugin:Store","same = fixture_plugin:Other")).start()) {
            state(send(s,Map.of("pause_at",List.of()),null,false),"COMPLETED");
        }
        String audit=Files.readString(lastDir.resolve("plugin-audit.jsonl"));
        assertThat(audit).contains("Other").doesNotContain("\"implementation\": \"Store\"");
        assertThat(logs(lastDir)).contains("same");
    }

    @Test @Story("FEAT-003-E9: 宿主关停释放") @Tag("story-feat-003-e9") @DisplayName("FEAT-003-E9 关闭异常不打断宿主关停")
    void feat003E9() throws Exception {
        try(SutStack s=builder(current,configuration("application-scenario.yml"),plugins("close-error = fixture_plugin:CloseError")).start()) {
            state(send(s,Map.of("pause_at",List.of()),null,false),"COMPLETED");
        }
        String audit=Files.readString(lastDir.resolve("plugin-audit.jsonl"));
        assertThat(audit.lines().filter(v->v.contains("\"event\": \"close\"")).count()).isEqualTo(1);
        assertThat(logs(lastDir)).contains("cache close failed: RuntimeError","Application shutdown complete").doesNotContain("CLOSE-SECRET-CANARY");
    }
    @Test @Story("FEAT-003-C5: 插件加载失败") @Tag("story-feat-003-c5") @DisplayName("FEAT-003-C5 无法加载插件时失败")
    void feat003C5() throws Exception {rejected(configuration("application-scenario.yml"),plugins("missing = feat003_absent_module:Store"),"missing");}
    @Test @Story("FEAT-003-C6: 插件构造脱敏") @Tag("story-feat-003-c6") @DisplayName("FEAT-003-C6 构造失败不泄漏正文")
    void feat003C6() throws Exception {rejected(configuration("application-scenario.yml"),plugins("broken = fixture_plugin:Broken"),"RuntimeError");assertThat(logs(lastDir)).doesNotContain("FEAT003-SECRET-CANARY","fixture-password");}
    @Test @Story("FEAT-003-C7: 非法插件形态") @Tag("story-feat-003-c7") @DisplayName("FEAT-003-C7 函数需参空实例均失败")
    void feat003C7() throws Exception {for(String type:List.of("function_provider","NeedsArgument","Empty"))rejected(configuration("application-scenario.yml"),plugins("invalid = fixture_plugin:"+type),"invalid");}
    @Test @Story("FEAT-003-C8: 单次构造") @Tag("story-feat-003-c8") @DisplayName("FEAT-003-C8 多阶段共用一个插件实例")
    void feat003C8() throws Exception {try(SutStack s=builder(current,configuration("application-scenario.yml"),plugins("demo = fixture_plugin:Store")).start()){String p=project();finish(s,start(s,p),p);}String audit=Files.readString(lastDir.resolve("plugin-audit.jsonl"));assertThat(audit.lines().filter(v->v.contains("construct")).count()).isEqualTo(1);assertThat(audit.lines().filter(v->v.contains("close")).count()).isEqualTo(1);}
    @Test @Story("FEAT-003-C9: 失败释放") @Tag("story-feat-003-c9") @DisplayName("FEAT-003-C9 装配失败释放已构造插件")
    void feat003C9() throws Exception {Map<String,Object>d=configuration("application-scenario.yml");service(d).put("runtime_db",Map.of("runtime_db_enabled",true,"runtime_db_type","invalid"));rejected(d,plugins("demo = fixture_plugin:Store"),"invalid");String audit=Files.readString(lastDir.resolve("plugin-audit.jsonl"));assertThat(audit).contains("construct","close");}

    @Test @Story("FEAT-003-F2: 部署库隔离") @Tag("story-feat-003-f2") @DisplayName("FEAT-003-F2 不同数据库的 Task 不互见")
    void feat003F2() throws Exception {Map<String,Object>d=configuration("application-scenario.yml");endpoint(d).put("database",9);try(SutStack s=builder(current,d,Map.of()).start()){JsonNode a=start(stack,project()),b=start(s,project());missing(stack,b);missing(s,a);state(get(stack,a),"INPUT_REQUIRED");state(get(s,b),"INPUT_REQUIRED");}}
    @Test @Story("FEAT-003-F3: 在途会话路由") @Tag("story-feat-003-f3") @DisplayName("FEAT-003-F3 新旧会话分源完成")
    void feat003F3() throws Exception {Map<String,Object>d=configuration("application-scenario.yml");endpoint(d).put("database",10);String p=project();JsonNode old=start(stack,p);try(SutStack s=builder(current,d,Map.of()).start()){String q=project();JsonNode fresh=start(s,q);finish(s,fresh,q);finish(stack,old,p);missing(s,old);missing(stack,fresh);}}

    @Test @Story("FEAT-003-A8: Todo 不过期") @Tag("story-feat-003-a8") @DisplayName("FEAT-003-A8 Task 到期后 Todo 仍可读取")
    void feat003A8() throws Exception {Map<String,Object>d=configuration("application-scenario.yml");ttl(d,5);try(SutStack s=builder(current,d,Map.of()).start()){String p=project();JsonNode t=start(s,p);Path cfg=lastDir.resolve("application.yml");expires(s,t,5);JsonNode todo=observe("todo",cfg.toString(),t.path("id").asText()).path("todo");assertThat(todo.get(0).path("content").asText()).isEqualTo(p);}}
    @Test @Story("FEAT-003-A13: SSE 恢复") @Tag("story-feat-003-a13") @DisplayName("FEAT-003-A13 流式暂停后重启续接")
    void feat003A13() throws Exception {String p=project();
        Map<String,Object> message=Map.of("messageId",UUID.randomUUID().toString(),"role","ROLE_USER","parts",List.of(Map.of("text",JSON.writeValueAsString(Map.of("project",p)))));
        String body=JSON.writeValueAsString(Map.of("jsonrpc","2.0","id",UUID.randomUUID().toString(),"method","SendStreamingMessage","params",Map.of("message",message)));
        HttpResponse<String> response=HTTP.send(HttpRequest.newBuilder(URI.create(stack.baseUrl(AGENT)+"/a2a/")).timeout(Duration.ofSeconds(120)).header("Content-Type","application/json").header("A2A-Version","1.0").POST(HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());Files.writeString(run.resolve(current+".sse"),response.body());assertThat(response.statusCode()).isEqualTo(200);assertThat(response.body()).contains("TASK_STATE_INPUT_REQUIRED");
        String taskId=null,contextId=null;for(String line:response.body().split("\n")){if(line.startsWith("data:")){JsonNode result=JSON.readTree(line.substring(5).trim()).path("result");JsonNode t=result.path("task");if(t.has("id")){taskId=t.path("id").asText();contextId=t.path("contextId").asText();}}}assertThat(taskId).isNotBlank();JsonNode ref=JSON.createObjectNode().put("id",taskId).put("contextId",contextId);restart(stack);finish(stack,ref,p);}
    @Test @Story("FEAT-003-E4: 缓存中断恢复") @Tag("story-feat-003-e4") @DisplayName("FEAT-003-E4 故障显式失败后同进程恢复")
    void feat003E4() throws Exception {try(NetworkProxy proxy=new NetworkProxy()){Map<String,Object>d=configuration("application-scenario.yml");endpoint(d).put("port",proxy.port);try(SutStack s=builder(current,d,Map.of()).start()){String p=project();JsonNode t=start(s,p);proxy.mode("down");JsonNode r=rpc(s,"GetTask",Map.of("id",t.path("id").asText()));assertThat(r.has("error")).isTrue();assertThat(r.path("error").path("code").asInt()).isNotEqualTo(-32001);proxy.mode("normal");state(get(s,t),"INPUT_REQUIRED");finish(s,t,p);}}}
    @Test @Story("FEAT-003-E5: 写拒绝不推进") @Tag("story-feat-003-e5") @DisplayName("FEAT-003-E5 持久化失败不伪造完成")
    void feat003E5() throws Exception {try(NetworkProxy proxy=new NetworkProxy()){Map<String,Object>d=configuration("application-scenario.yml");endpoint(d).put("port",proxy.port);try(SutStack s=builder(current,d,Map.of()).start()){JsonNode t=start(s,project());proxy.mode("readonly");Map<String,Object>message=Map.of("messageId",UUID.randomUUID().toString(),"role","ROLE_USER","parts",List.of(Map.of("text","继续")),"taskId",t.path("id").asText(),"contextId",t.path("contextId").asText());JsonNode r=rpc(s,"SendMessage",Map.of("message",message,"configuration",Map.of("returnImmediately",false)));assertThat(r.has("error")).isTrue();state(get(s,t),"INPUT_REQUIRED");proxy.mode("normal");}}}
    @Test @Story("FEAT-003-E8: 策略日志") @Tag("story-feat-003-e8") @DisplayName("FEAT-003-E8 三种实现的启动诊断")
    void feat003E8() throws Exception {
        org.assertj.core.api.SoftAssertions checks = new org.assertj.core.api.SoftAssertions();
        for(String topology:List.of("standalone","cluster","plugin")) {
            Map<String,Object> d=configuration(topology.equals("cluster")?"application-scenario-cluster.yml":"application-scenario.yml");
            try(SutStack s=builder(current+"-"+topology,d,topology.equals("plugin")?plugins("demo = fixture_plugin:Store"):Map.of()).start()) {
                // Check diagnostic records, not incidental configuration dumps in business logs.
                String diagnostic=logs(lastDir).lines().filter(line ->
                        line.contains("状态缓存按配置装配") || line.contains("RuntimeRedisClient 装配")
                        || line.contains("被忽略") || line.contains("RuntimeRedisClient 采用入口点发现的实现"))
                        .collect(java.util.stream.Collectors.joining("\n"));
                checks.assertThat(diagnostic).as(topology+" connection reference/timeout")
                        .contains("redis-ref=default","timeout_ms=3000");
                if(topology.equals("cluster")) {
                    checks.assertThat(diagnostic).as("cluster endpoint/implementation/database")
                            .contains("endpoint_type=cluster","ClusterRuntimeRedisClient","节点数=3","database=5","被忽略")
                            .doesNotContain("127.0.0.1:17301","127.0.0.1:17302","127.0.0.1:17303");
                } else {
                    checks.assertThat(diagnostic).as(topology+" endpoint/address/database")
                            .contains("endpoint_type=standalone","host=127.0.0.1","port=16383","db=0");
                    if(topology.equals("plugin")) checks.assertThat(diagnostic).as("selected plugin")
                            .contains("采用入口点发现的实现：Store","实现标识：demo");
                    else checks.assertThat(diagnostic).as("selected standalone implementation").contains("StandaloneRuntimeRedisClient");
                }
            }
        }
        checks.assertAll();
    }
    @Test @Story("FEAT-003-E10: 默认 TTL") @Tag("story-feat-003-e10") @DisplayName("FEAT-003-E10 默认 TTL 和 Todo 无过期")
    @SuppressWarnings("unchecked") void feat003E10() throws Exception {
        Map<String,Object>d=configuration("application-scenario.yml");((Map<String,Object>)middleware(d).get("checkpointer")).remove("ttl-seconds");endpoint(d).put("database",11);
        try(SutStack s=builder(current,d,Map.of()).start()) {
            JsonNode before=observe("ttl","11").path("entries");start(s,project());
            JsonNode after=observe("ttl","11").path("entries");boolean immortal=false,expiring=false;int created=0;
            var fields=after.fields();while(fields.hasNext()) {
                var entry=fields.next();if(before.has(entry.getKey()))continue;created++;int n=entry.getValue().asInt();
                if(n==-1)immortal=true;else{expiring=true;assertThat(n).isBetween(604770,604800);}
            }
            assertThat(created).isGreaterThanOrEqualTo(3);assertThat(immortal&&expiring).isTrue();
        }
    }
}

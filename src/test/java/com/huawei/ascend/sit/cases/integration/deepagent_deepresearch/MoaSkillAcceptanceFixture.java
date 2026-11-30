package com.huawei.ascend.sit.cases.integration.deepagent_deepresearch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.ascend.sit.config.TestConfig;
import com.huawei.ascend.sit.lifecycle.AgentConfig;
import com.huawei.ascend.sit.lifecycle.SutStack;
import com.huawei.ascend.sit.transport.HttpClients;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Only public application endpoints and external model/business evidence are inspected. */
final class MoaSkillAcceptanceFixture implements AutoCloseable {
    static final ObjectMapper JSON = new ObjectMapper();
    final Path demo = Path.of(System.getenv().getOrDefault("MOA_ACCEPTANCE_DEMO_ROOT",
            "src/test/resources/testdata/integration/feat129_130/host")).toAbsolutePath();
    final Path evidence;
    final HttpClient http = HttpClients.newHttp1Client();
    final GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);
    final String token = "synthetic-" + UUID.randomUUID();
    Process model;
    Process processObserver;
    Process sandboxProxy;
    Integer sandboxProxyDelay;
    int sandboxProxyPort;
    int modelPort;
    SutStack services;
    SutStack agents;
    GenericContainer<?> sandbox;
    int sandboxPort;
    long sandboxHostPid;
    String mode="local";
    boolean realModel;
    String agentClassifier;
    com.huawei.ascend.sit.lifecycle.SutLauncher agentLauncher;
    final Map<String,String> overrides=new LinkedHashMap<>();
    final Map<String,String> agentEnvironment=new LinkedHashMap<>();

    MoaSkillAcceptanceFixture(String label) throws Exception {
        evidence = Path.of("target/feature-acceptance-testing/feat129-130/fixtures", label + "-" + UUID.randomUUID()).toAbsolutePath();
        Files.createDirectories(evidence);
    }

    List<JsonNode> completions(String executionId)throws Exception {
        var events=new ArrayList<JsonNode>();
        for(String line:Files.readAllLines(evidence.resolve("sut/l1/stdout.log"))) {
            int at=line.indexOf("ACCEPTANCE_COMPLETION ");if(at<0)continue;
            var event=JSON.readTree(line.substring(at+"ACCEPTANCE_COMPLETION ".length()));
            if(event.path("execution_id").asText().equals(executionId))events.add(event);
        }
        JSON.writerWithDefaultPrettyPrinter().writeValue(evidence.resolve("completion-"+executionId+".json").toFile(),events);
        return events;
    }

    void assertNoSuccessfulCompletion(String run,String operation)throws Exception {
        var scripts=get(services.baseUrl("mock")+"/acceptance/scripts/events/"+run,false).path("events");
        assertThat(scripts.size()).isPositive();String executionId=scripts.get(scripts.size()-1).path("execution_id").asText();
        assertThat(executionId).isNotBlank();var events=completions(executionId);
        assertThat(events).anySatisfy(e->{assertThat(e.path("operation").asText()).isEqualTo(operation);assertThat(e.path("status").asText()).isEqualTo("FAILED");});
        assertThat(events).noneSatisfy(e->{assertThat(e.path("operation").asText()).isEqualTo(operation);assertThat(e.path("status").asText()).isEqualTo("SUCCEEDED");});
    }

    void start() throws Exception {
        try {
            redis.start();
            if(mode.equals("sandbox")) {
                sandbox=new GenericContainer<>(DockerImageName.parse("jiuwenbox:latest")).withPrivilegedMode(true).withExposedPorts(8321)
                        .withCreateContainerCmdModifier(cmd->cmd.getHostConfig().withBinds(new com.github.dockerjava.api.model.Bind(
                                "/proc",new com.github.dockerjava.api.model.Volume("/host-proc"),com.github.dockerjava.api.model.AccessMode.ro)))
                        .withExtraHost("host.docker.internal","host-gateway");
            }
            try (ServerSocket socket = new ServerSocket(0)) { modelPort = socket.getLocalPort(); }
            ProcessBuilder pb = new ProcessBuilder("python3", demo.resolve("demo-support/scripts/"+(realModel?"real_model_endpoint.py":"model_endpoint.py")).toString(),
                    "--port", "" + modelPort, "--logs", evidence.resolve("model").toString());
            if(realModel) {
                for(String required:List.of("LLM_API_KEY","LLM_API_BASE","LLM_MODEL"))
                    if(System.getenv(required)==null || System.getenv(required).isBlank())throw new IllegalStateException("Missing runtime variable: "+required);
                pb.environment().put("REAL_MODEL_KEY",System.getenv("LLM_API_KEY"));
                pb.environment().put("REAL_MODEL_BASE",System.getenv("LLM_API_BASE"));
                pb.environment().put("REAL_MODEL_NAME",System.getenv("LLM_MODEL"));
            }
            pb.environment().put("LLM_API_KEY", "synthetic-model-key");
            pb.environment().put("ACCEPTANCE_MODEL_CONTROL_TOKEN", token);
            model = pb.redirectErrorStream(true).redirectOutput(evidence.resolve("model.log").toFile()).start();
            await().atMost(Duration.ofSeconds(15)).ignoreExceptions().until(() -> get(modelUrl()+"/health", false).path("status").asText().equals("UP"));
            services = SutStack.builder(configuration("mock")).agent("mock", a -> a.readyMode(AgentConfig.ReadyMode.TCP)
                    .env("RESOURCE_INTENT_TOKEN", token).env("RESOURCE_MCP_TOKEN", token)
                    .property("moa.demo.mock.business", "RESOURCE").property("moa.demo.mock.intent.enabled", "true")
                    .property("moa.demo.mock.resource.diagnostics", "true").property("moa.acceptance.tools.enabled", "true")
                    .property("moa.demo.mock.mcp.enabled", "true").property("server.address","0.0.0.0")).start();
            ready(services.baseUrl("mock") + "/a2a/mock/health");
            processObserver=new ProcessBuilder("python3",Path.of("src/test/resources/testdata/integration/feat129_130/process_observer.py").toAbsolutePath().toString(),
                    "--business-port",""+services.port("mock"),"--output",evidence.resolve("processes.jsonl").toString())
                    .redirectErrorStream(true).redirectOutput(evidence.resolve("process-observer.log").toFile()).start();
            if(sandbox!=null) {
                sandbox.start();
                // The existing WSL jiuwenbox image requires its packaged policy at the runtime path.
                // Host here means the container network namespace, not Docker host networking.
                var bootstrap=sandbox.execInContainer("python3","-c", """
                        import pathlib, yaml
                        source=pathlib.Path('/app/configs/default-policy.yaml')
                        policy=yaml.safe_load(source.read_text())
                        policy.setdefault('network', {})['mode']='host'
                        target=pathlib.Path('/usr/local/lib/python3.11/configs/default-policy.yaml')
                        target.parent.mkdir(parents=True,exist_ok=True)
                        target.write_text(yaml.safe_dump(policy))
                        print(target.read_text())
                        """);
                assertThat(bootstrap.getExitCode()).as(bootstrap.getStderr()).isZero();
                Files.writeString(evidence.resolve("sandbox-policy.yml"),bootstrap.getStdout());
                sandbox.getDockerClient().restartContainerCmd(sandbox.getContainerId()).exec();
                // Docker may allocate a new random host port on restart; GenericContainer caches the old inspect.
                sandboxPort=Integer.parseInt(sandbox.getDockerClient().inspectContainerCmd(sandbox.getContainerId()).exec()
                        .getNetworkSettings().getPorts().getBindings().get(new com.github.dockerjava.api.model.ExposedPort(8321))[0].getHostPortSpec());
                sandboxHostPid=sandbox.getDockerClient().inspectContainerCmd(sandbox.getContainerId()).exec().getState().getPidLong();
                await().atMost(Duration.ofSeconds(30)).ignoreExceptions().until(()-> {
                    var response=http.send(HttpRequest.newBuilder(URI.create("http://"+sandbox.getHost()+":"+sandboxPort+"/health"))
                            .timeout(Duration.ofSeconds(2)).GET().build(),HttpResponse.BodyHandlers.ofString());
                    return response.statusCode()==200;
                });
                sandbox.copyFileToContainer(org.testcontainers.utility.MountableFile.forHostPath(Path.of("src/test/resources/testdata/integration/feat129_130/process_observer.py").toAbsolutePath()),"/tmp/process_observer.py");
                var observer=sandbox.execInContainer("sh","-c","nohup python3 /tmp/process_observer.py --proc-root /host-proc --business-port "+services.port("mock")+" --output /tmp/acceptance-processes.jsonl >/tmp/acceptance-observer.log 2>&1 </dev/null &");
                assertThat(observer.getExitCode()).isZero();
                Files.writeString(evidence.resolve("sandbox-identity.json"),JSON.writeValueAsString(Map.of("container",sandbox.getContainerId(),"hostPid",sandboxHostPid,"image",sandbox.getDockerImageName(),"imageId",sandbox.getContainerInfo().getImageId())));
                if(sandboxProxyDelay!=null) {
                    try(ServerSocket socket=new ServerSocket(0)){sandboxProxyPort=socket.getLocalPort();}
                    sandboxProxy=new ProcessBuilder("python3",Path.of("src/test/resources/testdata/integration/feat129_130/sandbox_proxy.py").toAbsolutePath().toString(),
                            "--port",""+sandboxProxyPort,"--upstream","http://"+sandbox.getHost()+":"+sandboxPort,
                            "--delay",""+sandboxProxyDelay,"--evidence",evidence.resolve("sandbox-proxy.jsonl").toString())
                            .redirectErrorStream(true).redirectOutput(evidence.resolve("sandbox-proxy.log").toFile()).start();
                    await().atMost(Duration.ofSeconds(15)).ignoreExceptions().until(()->get("http://127.0.0.1:"+sandboxProxyPort+"/proxy-health",false).path("status").asText().equals("UP"));
                }
            }
            var agentBuilder = agentStack("l2", "l1");
            if(agentLauncher!=null)agentBuilder.launcher(agentLauncher);
            agents = agentBuilder
                    .agent("l2", a -> configure(a, "l2"))
                    .agent("l1", a -> {
                        configure(a, "l1");
                        a.downstream("l2", "openjiuwen.service.a2a.remote-agents[1].url")
                                .property("openjiuwen.service.a2a.remote-agents[1].name", "moa-resource-l2")
                                .property("spring.config.additional-location", demo.resolve("moa-agent-resource-demo/assets/acceptance/config/"+mode+".yml").toUri().toString());
                        overrides.forEach(a::property);
                        agentEnvironment.forEach(a::env);
                    }).start();
            ready(agents.baseUrl("l2") + "/actuator/health/readiness");
            ready(agents.baseUrl("l1") + "/actuator/health/readiness");
        } catch (Exception e) { close(); throw e; }
    }

    SutStack.Builder agentStack(String... names) {
        TestConfig settings = configuration(names);
        return SutStack.builder(settings).launcher(new MoaAcceptanceLauncher(settings));
    }

    TestConfig configuration(String... names) {
        Map<String,Object> defs = new LinkedHashMap<>();
        for (String name : names) {
            var definition=new LinkedHashMap<String,Object>(Map.of("group","com.moaagent","artifact",name.equals("mock")?"moa-feat129-130-business-mock":"moa-agent-resource-demo","version","0.1.4"));
            if(agentClassifier!=null&&!name.equals("mock"))definition.put("classifier",agentClassifier);
            defs.put(name,definition);
        }
        String repo = MoaAcceptanceLauncher.defaultMavenRepository();
        return TestConfig.fromMap(Map.of("sut", Map.of("m2", Map.of("repo",repo),
                "timeout", Map.of("startup-seconds",180), "logging", Map.of("dir",evidence.resolve("sut").toString()), "agents", defs)));
    }

    void configure(SutStack.AgentBuilder a, String role) {
        Path assets = demo.resolve("moa-agent-resource-demo/assets");
        String mock = services.baseUrl("mock");
        a.profile(role).readyMode(AgentConfig.ReadyMode.TCP)
                .env("RESOURCE_INTENT_TOKEN",token).env("RESOURCE_MCP_TOKEN",token).env("RESOURCE_MCP_APP","resource-demo")
                .env("RESOURCE_INTENT_URL",mock).env("RESOURCE_MCP_URL",mock+"/mcp/streamable")
                .env("ACCEPTANCE_EVIDENCE_URL",(sandbox==null?mock:"http://host.docker.internal:"+services.port("mock"))+"/acceptance/scripts/events")
                .env("RESOURCE_SANDBOX_URL",sandboxProxy!=null?"http://127.0.0.1:"+sandboxProxyPort:sandbox==null?"http://127.0.0.1:8321":"http://"+sandbox.getHost()+":"+sandboxPort)
                .env("MOA_DEMO_CONFIG_ROOT", assets.resolve("resource/config").toString())
                .env("MOA_DEMO_ASSET_ROOT", assets.resolve("resource/skills").toString())
                .env("MOA_DEMO_LEAD_OUT_ROOT", assets.resolve("resource/lead-out-skills").toString())
                .env("MOA_ACCEPTANCE_ASSET_ROOT",assets.resolve("acceptance").toString())
                .env("DEMO_REDIS_HOST",redis.getHost()).env("DEMO_REDIS_PORT",""+redis.getMappedPort(6379))
                .env("DEMO_REDIS_DATABASE","0").env("LLM_API_KEY","synthetic-model-key")
                .env("LLM_API_BASE",modelUrl()+"/v1").env("LLM_MODEL","controlled-moa").env("LLM_PROVIDER","OpenAI")
                .property("openjiuwen.service.llm.api-base",modelUrl()+"/v1")
                .property("openjiuwen.service.llm.model-name","controlled-moa")
                .property("openjiuwen.service.llm.provider","OpenAI")
                .property("openjiuwen.service.llm.api-key","synthetic-model-key")
                .property("openjiuwen.service.a2a.remote-agents[0].name","mock-resource")
                .property("openjiuwen.service.a2a.remote-agents[0].url",mock+"/a2a/mock")
                .property("openjiuwen.service.a2a.remote-agents[0].streaming","true")
                .property("moa.orchestration.workspace",evidence.resolve(role+"/main").toString())
                .property("moa.skill-agent.workspace",evidence.resolve(role+"/skill").toString());
        if(role.equals("l1")) a.property("moa.skill-agent.definitions.acceptance-tools-skill.workspace",evidence.resolve(role+"/tools").toString())
                .property("moa.skill-agent.definitions.acceptance-scripts-skill.workspace",evidence.resolve(role+"/scripts").toString());
    }

    String modelUrl() { return "http://127.0.0.1:"+modelPort; }
    void ready(String url) { await().atMost(Duration.ofSeconds(90)).ignoreExceptions().until(() -> {
        JsonNode state = get(url,false); return state.path("ready").asBoolean() || state.path("status").asText().equals("UP");
    }); }
    JsonNode get(String url, boolean control) throws Exception {
        var req=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5))
                .header(control?"X-Control-Token":"token",token).GET().build();
        var response=http.send(req,HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(url+": "+response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }
    JsonNode post(String url,Object body) throws Exception {
        var req=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(130)).header("token",token)
                .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build();
        var response=http.send(req,HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }
    void script(String run, List<Map<String,Object>> steps) throws Exception {
        var request=HttpRequest.newBuilder(URI.create(modelUrl()+"/control/runs/"+run))
                .header("X-Control-Token",token).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("steps",steps)))).build();
        var response=http.send(request,HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    }
    static Map<String,Object> call(String run, String name, Object args, String id) throws Exception {
        return Map.of("match",Map.of("messages_contain",List.of("RUN_ID="+run+";")),"message",Map.of("role","assistant","content","",
                "tool_calls",List.of(Map.of("id",id,"type","function","function",Map.of("name",name,"arguments",JSON.writeValueAsString(args))))));
    }
    static Map<String,Object> answer(String run, String text) {
        return Map.of("match",Map.of("messages_contain",List.of("RUN_ID="+run+";")),"message",Map.of("role","assistant","content",text));
    }

    List<JsonNode> send(String run, String query) throws Exception {
        return send(run,query,UUID.randomUUID().toString(),null);
    }
    List<JsonNode> send(String run,String query,String context,String task) throws Exception {
        return send(run,query,context,task,Map.of());
    }
    List<JsonNode> send(String run,String query,String context,String task,Map<String,Object> metadata) throws Exception {
        String id=UUID.randomUUID().toString();
        Map<String,Object> message=new LinkedHashMap<>(Map.of("messageId",UUID.randomUUID().toString(),"contextId",context,"role","ROLE_USER","parts",List.of(Map.of("text",query))));
        if(task!=null)message.put("taskId",task);
        var params=new LinkedHashMap<String,Object>();params.put("message",message);
        if(!metadata.isEmpty())params.put("metadata",metadata);
        String body=JSON.writeValueAsString(Map.of("jsonrpc","2.0","id",id,"method","SendStreamingMessage","params",params));
        Files.writeString(evidence.resolve(run+"-request.json"),body);
        var req=HttpRequest.newBuilder(URI.create(agents.baseUrl("l1")+"/a2a")).timeout(Duration.ofSeconds(180))
                .header("Content-Type","application/json").header("Accept","text/event-stream, application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        var response=http.send(req,HttpResponse.BodyHandlers.ofString());
        Files.writeString(evidence.resolve(run+"-response.sse"),response.body());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        List<JsonNode> frames=new ArrayList<>();
        if(response.body().stripLeading().startsWith("{")) frames.add(JSON.readTree(response.body()));
        else for(String frame:response.body().replace("\r", "").split("\n\n")) {
            String data=frame.lines().filter(s->s.startsWith("data:")).map(s->s.substring(5).stripLeading()).reduce((a,b)->a+"\n"+b).orElse("");
            if(!data.isBlank())frames.add(JSON.readTree(data));
        }
        assertThat(frames).isNotEmpty();
        for(JsonNode frame:frames) { assertThat(frame.path("id").asText()).isEqualTo(id); assertThat(frame.has("error")).as(frame.toString()).isFalse(); }
        return frames;
    }
    JsonNode modelEvidence(String run) throws Exception {
        JsonNode state=get(modelUrl()+"/control/runs/"+run,true);
        JSON.writerWithDefaultPrettyPrinter().writeValue(evidence.resolve(run+"-model.json").toFile(),state);
        return state;
    }
    JsonNode business(String run) throws Exception {
        JsonNode state=get(services.baseUrl("mock")+"/acceptance/tools/records/"+run,false);
        JSON.writerWithDefaultPrettyPrinter().writeValue(evidence.resolve(run+"-business.json").toFile(),state);
        return state;
    }
    List<JsonNode> processes(String run)throws Exception {
        List<JsonNode> result=new ArrayList<>();
        String raw=sandbox==null?Files.readString(evidence.resolve("processes.jsonl")):sandbox.execInContainer("cat","/tmp/acceptance-processes.jsonl").getStdout();
        if(sandbox!=null)Files.writeString(evidence.resolve("sandbox-processes.jsonl"),raw);
        for(String line:raw.lines().toList()) {
            if(line.isBlank())continue;var entry=JSON.readTree(line);
            if(entry.path("run_id").asText().equals(run))result.add(entry);
        }
        return result;
    }
    static List<JsonNode> nativeResults(List<JsonNode> frames) throws Exception {
        List<JsonNode> results=new ArrayList<>();
        for(JsonNode frame:frames) {
            JsonNode r=frame.path("result"); List<JsonNode> artifacts=new ArrayList<>();
            if(r.path("artifactUpdate").has("artifact"))artifacts.add(r.path("artifactUpdate").path("artifact"));
            r.path("task").path("artifacts").forEach(artifacts::add);
            for(JsonNode artifact:artifacts)for(JsonNode part:artifact.path("parts")) {
                JsonNode data=part.path("data"), ev=data.path("payload");
                if(!data.path("type").asText().equals("custom") || !ev.path("formal").asBoolean())continue;
                if(!ev.path("moa.semanticType").asText(ev.path("event").asText()).equals("todo_end"))continue;
                JsonNode raw=ev.path("data").path("result");
                JsonNode value=raw.isTextual()?JSON.readTree(raw.asText()):raw;
                if(value!=null && value.path("protocol").asText().equals("native_skill_v1"))results.add(value);
            }
        }
        return results;
    }
    public void close() {
        try { if(agents!=null)agents.close(); } finally {
            try { if(services!=null)services.close(); } finally {
                if(model!=null) { model.destroy(); try { if(!model.waitFor(5,TimeUnit.SECONDS))model.destroyForcibly(); } catch(InterruptedException e){Thread.currentThread().interrupt();} }
                if(processObserver!=null){processObserver.destroy();try{if(!processObserver.waitFor(5,TimeUnit.SECONDS))processObserver.destroyForcibly();}catch(InterruptedException e){Thread.currentThread().interrupt();}}
                if(sandboxProxy!=null){sandboxProxy.destroy();try{if(!sandboxProxy.waitFor(5,TimeUnit.SECONDS))sandboxProxy.destroyForcibly();}catch(InterruptedException e){Thread.currentThread().interrupt();}}
                redis.stop();
                if(sandbox!=null){try{Files.writeString(evidence.resolve("sandbox.log"),sandbox.getLogs());}catch(java.io.IOException e){throw new IllegalStateException(e);}finally{sandbox.stop();}}
            }
        }
    }
}

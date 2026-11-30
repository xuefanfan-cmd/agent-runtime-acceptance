package com.huawei.ascend.sit.cases.integration.deepagent_deepresearch;

import com.fasterxml.jackson.databind.JsonNode;
import com.huawei.ascend.sit.base.BaseManagedStackTest;
import com.huawei.ascend.sit.config.TestConfig;
import com.huawei.ascend.sit.lifecycle.SutStack;
import io.qameta.allure.*;
import java.nio.file.*;
import java.nio.file.Files;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.parallel.*;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** All FEAT-130 runtime scenarios. Nested groups own independent fixtures. */
@Execution(ExecutionMode.SAME_THREAD)
class Feat130MoaSkillTest {

    // Binding — A25, A26, A39
    @Tag("integration") @Tag("openjiuwen") @Tag("feat-130")
    @Feature("FEAT-130: MOA Skill 脚本本地与沙箱执行环境选择")
    @Execution(ExecutionMode.SAME_THREAD)
    @Nested
    @DisplayName("Binding")
    class Binding extends BaseManagedStackTest {
        private final Map<String,MoaSkillAcceptanceFixture> labs=new LinkedHashMap<>();
        @Override protected SutStack.Builder buildStack(TestConfig config){return SutStack.builder(config);}
        private MoaSkillAcceptanceFixture lab(String mode)throws Exception {
            if(!labs.containsKey(mode)) {
                var lab=new MoaSkillAcceptanceFixture("feat130-bindings-"+mode);lab.mode=mode;
                lab.overrides.put("spring.config.additional-location",lab.demo.resolve("moa-agent-resource-demo/assets/acceptance/config/binding-"+mode+".yml").toUri().toString());
                lab.overrides.put("openjiuwen.service.a2a.push-notifications","true");
                for(String key:List.of("ECHO_BEFORE","ECHO_RESULT","A2A_BEFORE","A2A_RESULT"))
                    lab.agentEnvironment.put("ACCEPTANCE_"+key,key+"_"+UUID.randomUUID());
                lab.agentEnvironment.put("ACCEPTANCE_UNSET_REQUIRED","");
                lab.start();labs.put(mode,lab);
            }
            return labs.get(mode);
        }
        @AfterAll void closeFixtures(){for(var lab:labs.values())lab.close();}
        private String run(){return "binding_"+UUID.randomUUID().toString().replace("-","");}
        private Map<String,Object> call(String run,String op,String id)throws Exception {
            return MoaSkillAcceptanceFixture.call(run,op.startsWith("a2a_")||op.startsWith("missing_")?"call_versatile":"call_mcp",
                    Map.of("operation",op,"arguments",Map.of("run_id",run,"marker","MARK_"+run)),id);
        }
        private List<JsonNode> messages(JsonNode model) {
            List<JsonNode> result=new ArrayList<>();
            model.path("requests").forEach(r->r.path("request").path("messages").forEach(result::add));return result;
        }
        private JsonNode events(MoaSkillAcceptanceFixture lab,String run)throws Exception {
            var events=lab.get(lab.services.baseUrl("mock")+"/acceptance/scripts/events/"+run,false);
            MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-events.json").toFile(),events);
            return events.path("events");
        }
        private int count(MoaSkillAcceptanceFixture lab)throws Exception {
            return lab.get(lab.services.baseUrl("mock")+"/diagnostics/resource",false).path("audit").size();
        }
    
        @ParameterizedTest @CsvSource({"local,before_script","local,result_script","sandbox,before_script","sandbox,result_script"})
        @Tag("story-feat-130-a25") @Story("FEAT-130-A25: 必需变量缺失")
        @DisplayName("FEAT-130-A25 两阶段必需绑定缺失时拒绝执行并阻止后续业务")
        void a25MissingRequiredBinding(String mode,String stage)throws Exception {
            var lab=lab(mode);String run=run(),op="missing_"+stage;int baseline=count(lab);
            lab.script(run,List.of(call(run,op,"failed_"+run),call(run,"a2a_echo","next_"+run),MoaSkillAcceptanceFixture.answer(run,"结束")));
            var frames=lab.send(run,"FEAT130 RUN_ID="+run+"; run_id="+run);
            var model=lab.modelEvidence(run);var events=events(lab,run);
            assertThat(events.size()).isEqualTo(stage.equals("before_script")?0:1);
            assertThat(count(lab)-baseline).isEqualTo(stage.equals("before_script")?0:1);
            assertThat(model.path("cursor").asInt()).isEqualTo(1);
            assertThat(MoaSkillAcceptanceFixture.nativeResults(frames)).anySatisfy(r->{
                assertThat(r.path("success").asBoolean(true)).isFalse();
                assertThat(r.path("data").path("stage").asText()).isEqualTo(stage);
                assertThat(r.path("data").path("reason").asText()).isEqualTo("BUSINESS_EXECUTION_FAILED");
            });
            String logs=Files.readString(lab.evidence.resolve("sut/l1/stdout.log"));
            assertThat(logs.lines().filter(l->l.contains("[SKILL-ENV]") && l.contains("operation="+op)).toList())
                    .anySatisfy(l->assertThat(l).contains("reason=required_missing","variable=ACCEPTANCE_REQUIRED","scriptStage="+stage.toUpperCase(Locale.ROOT)));
            for(String value:lab.agentEnvironment.values())if(!value.isEmpty())assertThat(logs).doesNotContain(value);
        }
    
        @ParameterizedTest @ValueSource(strings={"local","sandbox"})
        @Tag("story-feat-130-a26") @Story("FEAT-130-A26: 操作和阶段显式变量隔离")
        @DisplayName("FEAT-130-A26 两操作四阶段变量不混用")
        void a26BindingsAreOperationAndStageScoped(String mode)throws Exception {
            var lab=lab(mode);String run=run();
            lab.script(run,List.of(call(run,"echo","first_"+run),call(run,"a2a_echo","second_"+run),MoaSkillAcceptanceFixture.answer(run,"完成 MARK_"+run)));
            var frames=lab.send(run,"FEAT130 RUN_ID="+run+"; run_id="+run);lab.modelEvidence(run);
            var events=events(lab,run);assertThat(events.size()).isEqualTo(4);
            List<String> keys=List.of("ECHO_BEFORE","ECHO_RESULT","A2A_BEFORE","A2A_RESULT");
            for(int i=0;i<4;i++)assertThat(events.get(i).path("stage_mark").asText()).isEqualTo(lab.agentEnvironment.get("ACCEPTANCE_"+keys.get(i)));
            assertThat(MoaSkillAcceptanceFixture.nativeResults(frames)).anySatisfy(r->assertThat(r.path("success").asBoolean()).isTrue());
        }
    
        @ParameterizedTest @ValueSource(strings={"local","sandbox"})
        @Tag("story-feat-130-a39") @Story("FEAT-130-A39: 业务未成功保持")
        @DisplayName("FEAT-130-A39 success=false 保留业务失败并停止后续执行")
        void a39BusinessFailureKeepsMeaning(String mode)throws Exception {
            var lab=lab(mode);String run=run();int baseline=count(lab);
            lab.script(run,List.of(call(run,"business_false","failed_"+run),call(run,"a2a_echo","next_"+run),
                    MoaSkillAcceptanceFixture.answer(run,"业务未成功")));
            var frames=lab.send(run,"FEAT130 RUN_ID="+run+"; run_id="+run);
            var model=lab.modelEvidence(run);assertThat(events(lab,run).size()).isEqualTo(2);
            assertThat(count(lab)).isEqualTo(baseline);
            assertThat(model.path("cursor").asInt()).isEqualTo(1);
            assertThat(MoaSkillAcceptanceFixture.nativeResults(frames)).anySatisfy(r->{
                assertThat(r.path("success").asBoolean(true)).isFalse();
                assertThat(r.path("data").path("reason").asText()).isEqualTo("BUSINESS_EXECUTION_FAILED");
                assertThat(r.path("data").path("operation").asText()).isEqualTo("business_false");
                assertThat(r.path("data").path("stage").asText()).isEqualTo("result_processor");
            });
            assertThat(Files.readString(lab.evidence.resolve("sut/l1/stdout.log")).lines()
                    .filter(l->l.contains("call=failed_"+run)).toList())
                    .anySatisfy(l->assertThat(l).contains("processorCode=SYNTHETIC_BUSINESS_REFUSAL"));
        }
    }

    // BusinessChain — A19, A20, A21, A22, A23, A41, A42, A54, A48
    @Tag("integration") @Tag("openjiuwen") @Tag("feat-130")
    @Feature("FEAT-130: MOA Skill 脚本本地与沙箱执行环境选择")
    @Execution(ExecutionMode.SAME_THREAD)
    @Nested
    @DisplayName("BusinessChain")
    class BusinessChain extends BaseManagedStackTest {
        private final Map<String,MoaSkillAcceptanceFixture> labs=new LinkedHashMap<>();
        @Override protected SutStack.Builder buildStack(TestConfig config){return SutStack.builder(config);}
        private MoaSkillAcceptanceFixture lab(String mode)throws Exception {
            if(!labs.containsKey(mode)) {
                var lab=new MoaSkillAcceptanceFixture("feat130-chain-"+mode);lab.mode=mode;lab.overrides.put("moa.acceptance.completions.enabled","true");
                lab.overrides.put("spring.config.additional-location",lab.demo.resolve("moa-agent-resource-demo/assets/acceptance/config/lifecycle-"+mode+".yml").toUri().toString());
                lab.overrides.put("openjiuwen.service.a2a.push-notifications","true");
                lab.overrides.put("moa.skill-agent.script-timeout-seconds","3");
                lab.start();labs.put(mode,lab);
            }
            return labs.get(mode);
        }
        @AfterAll void closeFixture(){for(var lab:labs.values())lab.close();}
        private record Result(String run,String marker,JsonNode model,JsonNode scripts,List<JsonNode> outcomes,List<JsonNode> audit,List<JsonNode> processes){}
        private Result execute(String mode,String operation)throws Exception {
            var lab=lab(mode);String run="chain_"+UUID.randomUUID().toString().replace("-",""),marker="MARK_"+run;
            int baseline=lab.get(lab.services.baseUrl("mock")+"/diagnostics/resource",false).path("audit").size();
            lab.script(run,List.of(MoaSkillAcceptanceFixture.call(run,operation.startsWith("a2a_")?"call_versatile":"call_mcp",Map.of("operation",operation,"arguments",Map.of("run_id",run,"marker",marker)),"call_"+run),
                    MoaSkillAcceptanceFixture.answer(run,"本次处理依据工具结果，标记 "+marker)));
            var frames=lab.send(run,"FEAT130 operation="+operation+"。RUN_ID="+run+"; run_id="+run+" marker="+marker);
            JsonNode model=lab.modelEvidence(run),scripts=lab.get(lab.services.baseUrl("mock")+"/acceptance/scripts/events/"+run,false);
            JsonNode snapshot=lab.get(lab.services.baseUrl("mock")+"/diagnostics/resource",false);
            List<JsonNode> audit=new ArrayList<>();for(int i=baseline;i<snapshot.path("audit").size();i++)audit.add(snapshot.path("audit").get(i));
            MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-scripts.json").toFile(),scripts);
            MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-audit.json").toFile(),audit);
            var outcomes=MoaSkillAcceptanceFixture.nativeResults(frames);assertThat(outcomes).isNotEmpty();
            Allure.parameter("mode",mode);Allure.parameter("evidence",lab.evidence.toString());
            return new Result(run,marker,model,scripts,outcomes,audit,lab.processes(run));
        }
        private void successful(Result r) {assertThat(r.outcomes()).anySatisfy(o->assertThat(o.path("success").asBoolean()).isTrue());}
        private void projected(Result r) {
            assertThat(r.model().path("requests").size()).isGreaterThan(1);
            assertThat(r.model().path("requests").toString()).doesNotContain("PRIVATE-"+r.marker());
            List<JsonNode> messages=new ArrayList<>();r.model().path("requests").forEach(req->req.path("request").path("messages").forEach(messages::add));
            assertThat(messages).anySatisfy(m->{
                assertThat(m.path("role").asText()).isEqualTo("tool");assertThat(m.path("tool_call_id").asText()).isEqualTo("call_"+r.run());
                assertThat(m.path("content").asText()).contains(r.marker(),"summary","version","result_ref").doesNotContain("private_marker");
            });
        }
        @ParameterizedTest @ValueSource(strings={"local","sandbox"}) @Tag("story-feat-130-a19")
        @Story("FEAT-130-A19: 前置允许后执行业务") @DisplayName("FEAT-130-A19 前置 allow=true 后 A2A 执行一次")
        void a19BeforeAllowsBusiness(String mode)throws Exception {
            var r=execute(mode,"a2a_echo");successful(r);assertThat(r.audit()).hasSize(1);
            assertThat(r.audit().get(0).path("operation").asText()).isEqualTo("catalog.open");assertThat(r.scripts().path("events").size()).isEqualTo(2);
        }
        @ParameterizedTest @ValueSource(strings={"local","sandbox"}) @Tag("story-feat-130-a20")
        @Story("FEAT-130-A20: 前置拒绝阻止业务") @DisplayName("FEAT-130-A20 allow=false 之后 A2A 零次")
        void a20BeforeDeniesBusiness(String mode)throws Exception {
            var r=execute(mode,"a2a_before_deny");assertThat(r.audit()).isEmpty();assertThat(r.scripts().path("events").size()).isEqualTo(1);
            assertThat(r.model().toString()).doesNotContain("SCRIPT_TIMEOUT");
            List<JsonNode> messages=new ArrayList<>();r.model().path("requests").forEach(req->req.path("request").path("messages").forEach(messages::add));
            assertThat(messages).anySatisfy(m->{
                assertThat(m.path("role").asText()).isEqualTo("tool");
                assertThat(m.path("tool_call_id").asText()).isEqualTo("call_"+r.run());
                assertThat(m.path("content").asText()).contains("false").doesNotContain("BUSINESS_EXECUTION_FAILED","SCRIPT_TIMEOUT");
            });
        }
        @ParameterizedTest @ValueSource(strings={"local","sandbox"}) @Tag("story-feat-130-a21")
        @Story("FEAT-130-A21: SCRIPT 结果公开投影") @DisplayName("FEAT-130-A21 模型只见摘要且私有标记不泄露")
        void a21ScriptProjection(String mode)throws Exception {var r=execute(mode,"echo");successful(r);projected(r);}
    
        @ParameterizedTest @ValueSource(strings={"local","sandbox"}) @Tag("story-feat-130-a22")
        @Story("FEAT-130-A22: A2A 回执结果脚本") @DisplayName("FEAT-130-A22 真实远端回执经过结果脚本校验和投影")
        void a22A2aResultProjection(String mode)throws Exception {
            var r=execute(mode,"a2a_echo");successful(r);projected(r);assertThat(r.audit()).hasSize(1);
            assertThat(r.scripts().path("events").get(1).path("remote_result_present").asBoolean()).isTrue();
        }
        @ParameterizedTest @ValueSource(strings={"local","sandbox"}) @Tag("story-feat-130-a23")
        @Story("FEAT-130-A23: A2A 双阶段同选路") @DisplayName("FEAT-130-A23 前后脚本同位置且远端恰好一次")
        void a23BothStagesSameExecutionMode(String mode)throws Exception {
            var r=execute(mode,"a2a_echo");successful(r);assertThat(r.audit()).hasSize(1);assertThat(r.processes()).hasSize(2);
            String ns=java.nio.file.Files.readSymbolicLink(java.nio.file.Path.of("/proc/self/ns/pid")).toString();
            for(var p:r.processes())if(mode.equals("local"))assertThat(p.path("pid_namespace").asText()).isEqualTo(ns);else assertThat(p.path("pid_namespace").asText()).isNotEqualTo(ns);
        }
        @ParameterizedTest @ValueSource(strings={"local","sandbox"}) @Tag("story-feat-130-a41")
        @Story("FEAT-130-A41: 前置基础设施失败收束") @DisplayName("FEAT-130-A41 前置异常透传父结果且业务零次")
        void a41BeforeFailureStopsSkill(String mode)throws Exception {
            var r=execute(mode,"a2a_before_error");assertThat(r.audit()).isEmpty();assertThat(r.scripts().path("events").size()).isEqualTo(1);
            assertThat(r.outcomes()).anySatisfy(o->{assertThat(o.path("success").asBoolean(true)).isFalse();
                assertThat(o.path("data").path("reason").asText()).isEqualTo("BUSINESS_EXECUTION_FAILED");
                assertThat(o.path("data").path("stage").asText()).isEqualTo("before_script");
                assertThat(o.path("data").path("operation").asText()).isEqualTo("a2a_before_error");});
        }
        @ParameterizedTest @ValueSource(strings={"local","sandbox"}) @Tag("story-feat-130-a42")
        @Story("FEAT-130-A42: 结果失败不重放业务") @DisplayName("FEAT-130-A42 已完成 A2A 保持一次且后续操作不执行")
        void a42ResultFailureDoesNotReplay(String mode)throws Exception {
            var lab=lab(mode);String run="result_error_"+UUID.randomUUID().toString().replace("-","");
            int baseline=lab.get(lab.services.baseUrl("mock")+"/diagnostics/resource",false).path("audit").size();
            List<Map<String,Object>> steps=new ArrayList<>();
            for(String op:List.of("echo","a2a_result_error","a2a_echo"))steps.add(MoaSkillAcceptanceFixture.call(run,
                    op.equals("echo")?"call_mcp":"call_versatile",Map.of("operation",op,"arguments",Map.of("run_id",run,"marker","MARK_"+run)),op+run));
            steps.add(MoaSkillAcceptanceFixture.answer(run,"结果处理失败"));lab.script(run,steps);
            var frames=lab.send(run,"FEAT130 RUN_ID="+run+"; run_id="+run);var model=lab.modelEvidence(run);
            assertThat(model.path("cursor").asInt()).isEqualTo(2);
            var audit=lab.get(lab.services.baseUrl("mock")+"/diagnostics/resource",false).path("audit");
            assertThat(audit.size()-baseline).isEqualTo(1);assertThat(audit.get(baseline).path("result").path("success").asBoolean()).isTrue();
            var events=lab.get(lab.services.baseUrl("mock")+"/acceptance/scripts/events/"+run,false);
            MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-scripts.json").toFile(),events);
            MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-audit.json").toFile(),audit);
            assertThat(events.path("events").size()).isEqualTo(4);
            lab.assertNoSuccessfulCompletion(run,"a2a_result_error");
            assertThat(lab.completions(events.path("events").get(0).path("execution_id").asText())).anySatisfy(e->{assertThat(e.path("operation").asText()).isEqualTo("echo");assertThat(e.path("status").asText()).isEqualTo("SUCCEEDED");});
            assertThat(MoaSkillAcceptanceFixture.nativeResults(frames)).anySatisfy(o->{assertThat(o.path("success").asBoolean(true)).isFalse();
                assertThat(o.path("data").path("reason").asText()).isEqualTo("BUSINESS_EXECUTION_FAILED");
                assertThat(o.path("data").path("stage").asText()).isEqualTo("result_script");
                assertThat(o.path("data").path("operation").asText()).isEqualTo("a2a_result_error");});
        }
        @Test @Tag("story-feat-130-a54") @Story("FEAT-130-A54: 沙箱退出失败不回退")
        @DisplayName("FEAT-130-A54 沙箱非零退出一次且无本地重跑")
        void a54SandboxFailureDoesNotFallback()throws Exception {
            var r=execute("sandbox","a2a_result_error");assertThat(r.audit()).hasSize(1);
            assertThat(r.scripts().path("events").size()).isEqualTo(2);assertThat(r.processes()).hasSize(2);
            String localNs=java.nio.file.Files.readSymbolicLink(java.nio.file.Path.of("/proc/self/ns/pid")).toString();
            var lab=lab("sandbox");
            for(String line:java.nio.file.Files.readAllLines(lab.evidence.resolve("processes.jsonl"))) {
                if(line.isBlank())continue;var p=MoaSkillAcceptanceFixture.JSON.readTree(line);
                if(p.path("run_id").asText().equals(r.run()))assertThat(p.path("pid_namespace").asText()).isNotEqualTo(localNs);
            }
            assertThat(r.outcomes()).anySatisfy(o->{assertThat(o.path("success").asBoolean(true)).isFalse();
                assertThat(o.path("data").path("reason").asText()).isEqualTo("BUSINESS_EXECUTION_FAILED");
                assertThat(o.path("data").path("stage").asText()).isEqualTo("result_script");});
        }
        @ParameterizedTest @ValueSource(strings={"local","sandbox"}) @Tag("story-feat-130-a48")
        @Story("FEAT-130-A48: 两脚本阶段独立预算") @DisplayName("FEAT-130-A48 每阶段 2 秒且总和超 3 秒仍正常完成")
        void a48SeparateStageBudgets(String mode)throws Exception {
            var r=execute(mode,"a2a_dual_budget");successful(r);assertThat(r.audit()).hasSize(1);assertThat(r.scripts().path("events").size()).isEqualTo(4);
            long total=0;Set<String> stages=new HashSet<>();
            for(var event:r.scripts().path("events"))if(event.path("event").asText().equals("delay_completed")) {
                long elapsed=event.path("elapsed_ms").asLong();assertThat(elapsed).isBetween(1900L,2999L);total+=elapsed;
                stages.add(event.path("phase").asText());
            }
            assertThat(stages).containsExactlyInAnyOrder("before_script","result_script");assertThat(total).isGreaterThan(3000L);
        }
    }

    // BusinessTimeout — A49, A50, A68
    @Tag("integration") @Tag("openjiuwen") @Tag("feat-130")
    @Feature("FEAT-130: MOA Skill 脚本本地与沙箱执行环境选择")
    @Execution(ExecutionMode.SAME_THREAD)
    @Nested
    @DisplayName("BusinessTimeout")
    class BusinessTimeout extends BaseManagedStackTest {
        private final Map<String,MoaSkillAcceptanceFixture> labs=new LinkedHashMap<>();
        @Override protected SutStack.Builder buildStack(TestConfig config){return SutStack.builder(config);}
        private MoaSkillAcceptanceFixture lab(String mode)throws Exception {
            if(!labs.containsKey(mode)) {
                var lab=new MoaSkillAcceptanceFixture("feat130-business-timeout-"+mode);lab.mode=mode;
                if(mode.equals("sandbox"))lab.sandboxProxyDelay=0;
                lab.overrides.put("spring.config.additional-location",lab.demo.resolve("moa-agent-resource-demo/assets/acceptance/config/timeout-"+mode+".yml").toUri().toString());
                if(mode.equals("sandbox"))lab.overrides.put("moa.skill-agent.definitions.acceptance-scripts-skill.operations.a2a_result_timeout.before-script","scripts/budget-before.py");
                lab.overrides.put("openjiuwen.service.a2a.push-notifications","true");lab.start();labs.put(mode,lab);
            }return labs.get(mode);
        }
        @AfterAll void closeFixture(){for(var lab:labs.values())lab.close();}
        private void timeout(String mode,String stage)throws Exception {
            var lab=lab(mode);String run="timeout_"+UUID.randomUUID().toString().replace("-",""),marker="MARK_"+run;
            String operation=stage.equals("before_script")?"a2a_before_timeout":"a2a_result_timeout";
            String endpoint=lab.services.baseUrl("mock")+"/diagnostics/resource";
            int baseline=lab.get(endpoint,false).path("audit").size();
            lab.script(run,List.of(MoaSkillAcceptanceFixture.call(run,"call_versatile",Map.of("operation",operation,"arguments",Map.of("run_id",run,"marker",marker)),"call_"+run),
                    MoaSkillAcceptanceFixture.call(run,"call_versatile",Map.of("operation","a2a_echo","arguments",Map.of("run_id",run,"marker",marker)),"next_"+run),MoaSkillAcceptanceFixture.answer(run,"不重放失败操作")));
            long begin=System.nanoTime();var frames=lab.send(run,"FEAT130 授权操作。RUN_ID="+run+"; run_id="+run+" marker="+marker);
            var model=lab.modelEvidence(run);var events=lab.get(lab.services.baseUrl("mock")+"/acceptance/scripts/events/"+run,false);
            MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-scripts.json").toFile(),events);
            int expected=stage.equals("before_script")?1:2;
            assertThat(events.path("events").size()).isEqualTo(mode.equals("sandbox")?1:expected);
            var processes=lab.processes(run);assertThat(processes).hasSize(expected);
            List<JsonNode> results=MoaSkillAcceptanceFixture.nativeResults(frames);assertThat(results).isNotEmpty();
            var failure=results.get(results.size()-1);assertThat(failure.path("success").asBoolean(true)).isFalse();
            assertThat(failure.path("data").path("reason").asText()).isEqualTo("SCRIPT_TIMEOUT");
            assertThat(failure.path("data").path("stage").asText()).isEqualTo(stage);assertThat(failure.path("data").path("operation").asText()).isEqualTo(operation);
            assertThat(model.path("cursor").asInt()).as("failure finishes Skill before another model action").isEqualTo(1);
            if(mode.equals("sandbox")) {
                var responses=new ArrayList<JsonNode>();
                for(String line:java.nio.file.Files.readAllLines(lab.evidence.resolve("sandbox-proxy.jsonl"))) {
                    var e=MoaSkillAcceptanceFixture.JSON.readTree(line);
                    if(e.path("run_id").asText().equals(run)&&e.path("phase").asText().equals("upstream-completed"))responses.add(e);
                }
                assertThat(responses).hasSize(expected);var last=responses.get(responses.size()-1);
                assertThat(last.path("timeout_seconds").asInt()).isEqualTo(1);
                assertThat(last.path("status").asInt()).isEqualTo(200);
                assertThat(last.path("exit_code").asInt(last.path("exitCode").asInt())).isEqualTo(124);
                assertThat(java.nio.file.Files.readString(lab.evidence.resolve("sut/l1/stdout.log")))
                        .contains("gatewayCode=199005 exitCode=124");
                assertThat((last.path("upstream_complete_ns").asLong()-last.path("started_ns").asLong())/1_000_000_000.0).isLessThan(30);
            }
            await().atMost(Duration.ofSeconds(13)).pollInterval(Duration.ofMillis(150)).untilAsserted(()->{
                assertThat(lab.get(endpoint,false).path("audit").size()-baseline).isEqualTo(stage.equals("before_script")?0:1);
                List<Map<String,Object>> states=new ArrayList<>();
                for(var p:processes) {
                    var stat=java.nio.file.Path.of("/proc",p.path("pid").asText(),"stat");
                    String observed;
                    try {observed=java.nio.file.Files.readString(stat);}
                    catch(java.nio.file.NoSuchFileException gone){observed="absent";}
                    states.add(Map.of("pid",p.path("pid").asLong(),"original_start_ticks",p.path("start_ticks").asText(),"stat",observed));
                }
                MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-process-state.json").toFile(),states);
                for(var state:states)assertThat(state.get("stat")).as("script process must disappear: %s",state).isEqualTo("absent");
                assertThat(System.nanoTime()-begin).isGreaterThanOrEqualTo(Duration.ofSeconds(11).toNanos());
            });
            MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-audit.json").toFile(),lab.get(endpoint,false));
            Allure.parameter("mode",mode);Allure.parameter("stage",stage);Allure.parameter("evidence",lab.evidence.toString());
        }
        @Test @Tag("story-feat-130-a49") @Story("FEAT-130-A49: 前置超时贯穿父结果")
        @DisplayName("FEAT-130-A49 本地前置超时业务零次")
        void a49BeforeTimeout()throws Exception{timeout("local","before_script");}
        @Test @Tag("story-feat-130-a50") @Story("FEAT-130-A50: 结果超时不重放业务")
        @DisplayName("FEAT-130-A50 本地结果超时业务一次后续零次")
        void a50ResultTimeout()throws Exception {
            try(var lab=new MoaSkillAcceptanceFixture("feat130-confirmed-pay-timeout")) {
                lab.overrides.put("moa.acceptance.completions.enabled","true");
                lab.overrides.put("spring.config.additional-location",lab.demo.resolve("moa-agent-resource-demo/assets/acceptance/config/pay-timeout-local.yml").toUri().toString());
                lab.overrides.put("openjiuwen.service.a2a.push-notifications","true");lab.start();
                String run="pay_"+UUID.randomUUID().toString().replace("-",""),context=UUID.randomUUID().toString();
                var args=Map.of("run_id",run,"marker","MARK_"+run);
                var pay=Map.of("operation","pay","arguments",args);
                lab.script(run,List.of(MoaSkillAcceptanceFixture.call(run,"skill_results",Map.of(),"baseline_"+run),
                        MoaSkillAcceptanceFixture.call(run,"confirm_action",pay,"confirm_"+run),
                        MoaSkillAcceptanceFixture.call(run,"call_versatile",pay,"pay_"+run),
                        MoaSkillAcceptanceFixture.call(run,"call_versatile",Map.of("operation","next","arguments",args),"next_"+run),
                        MoaSkillAcceptanceFixture.answer(run,"不得宣称撤销已完成付款")));
                var initial=lab.send(run,"FEAT130 RUN_ID="+run+"; run_id="+run,context,null);
                var states=new ArrayList<JsonNode>();initial.forEach(f->{var s=f.path("result").path("statusUpdate");
                    if(s.path("status").path("state").asText().equals("TASK_STATE_INPUT_REQUIRED"))states.add(s);});
                assertThat(states).hasSize(1);
                String endpoint=lab.services.baseUrl("mock")+"/diagnostics/resource";
                assertThat(lab.get(endpoint,false).path("audit").size()).isZero();
                long start=System.nanoTime();var frames=lab.send(run+"-confirmed","确认",context,states.get(0).path("taskId").asText());
                var model=lab.modelEvidence(run);
                assertThat(MoaSkillAcceptanceFixture.nativeResults(frames)).anySatisfy(r->{
                    assertThat(r.path("success").asBoolean(true)).isFalse();
                    assertThat(r.path("data").path("reason").asText()).isEqualTo("SCRIPT_TIMEOUT");
                    assertThat(r.path("data").path("operation").asText()).isEqualTo("pay");
                    assertThat(r.path("data").path("stage").asText()).isEqualTo("result_script");});
                assertThat(model.path("cursor").asInt()).isEqualTo(3);
                await().atMost(Duration.ofSeconds(13)).untilAsserted(()->{
                    var audit=lab.get(endpoint,false);var items=audit.path("audit");
                    assertThat(items.size()).isEqualTo(1);assertThat(items.get(0).path("operation").asText()).isEqualTo("acceptance.pay");
                    assertThat(items.get(0).path("result").path("receipt").asText()).isEqualTo("RECEIPT_"+run);
                    MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-audit.json").toFile(),audit);
                    assertThat(System.nanoTime()-start).isGreaterThanOrEqualTo(Duration.ofSeconds(11).toNanos());
                });
                var events=lab.get(lab.services.baseUrl("mock")+"/acceptance/scripts/events/"+run,false);
                MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-scripts.json").toFile(),events);
                assertThat(events.path("events").size()).isEqualTo(2);
                assertThat(events.path("events").get(1).path("snapshot").path("versions").isEmpty()).isTrue();
                lab.assertNoSuccessfulCompletion(run,"pay");
                String control="control_"+UUID.randomUUID().toString().replace("-","");
                lab.script(control,List.of(MoaSkillAcceptanceFixture.call(control,"call_versatile",Map.of("operation","next","arguments",Map.of("run_id",control,"marker","MARK_"+control)),"control_"+control),MoaSkillAcceptanceFixture.answer(control,"完成")));
                var positive=lab.send(control,"FEAT130 RUN_ID="+control+"; run_id="+control);lab.modelEvidence(control);
                assertThat(MoaSkillAcceptanceFixture.nativeResults(positive)).anySatisfy(r->assertThat(r.path("success").asBoolean()).isTrue());
                var controlEvents=lab.get(lab.services.baseUrl("mock")+"/acceptance/scripts/events/"+control,false).path("events");
                assertThat(lab.completions(controlEvents.get(0).path("execution_id").asText())).anySatisfy(e->{assertThat(e.path("operation").asText()).isEqualTo("next");assertThat(e.path("status").asText()).isEqualTo("SUCCEEDED");});
                // Direct results/versions/revision invariance needs separate matching state-layer evidence.
            }
        }
        @ParameterizedTest @ValueSource(strings={"before_script","result_script"}) @Tag("story-feat-130-a68")
        @Story("FEAT-130-A68: 真实沙箱脚本预算耗尽") @DisplayName("FEAT-130-A68 沙箱两阶段独立超时并保留原因")
        void a68SandboxBudget(String stage)throws Exception{timeout("sandbox",stage);}
    }

    // CleanupFault — A65
    @Tag("integration") @Tag("openjiuwen") @Tag("feat-130")
    @Feature("FEAT-130: MOA Skill 脚本本地与沙箱执行环境选择")
    @Nested
    @DisplayName("CleanupFault")
    class CleanupFault extends BaseManagedStackTest {
        @Override protected SutStack.Builder buildStack(TestConfig config){return SutStack.builder(config);}
        @Test @Tag("story-feat-130-a65") @Story("FEAT-130-A65: 进程清理失败真实诊断")
        @DisplayName("FEAT-130-A65 指定脚本树终止返回 EPERM 并独立恢复")
        void a65CleanupDenied() throws Exception {
            try(var lab=new MoaSkillAcceptanceFixture("feat130-cleanup-denied")) {
                Path root=lab.evidence.resolve("fault-host");
                try(var launcher=new MoaCleanupFaultLauncher(lab.configuration("l2","l1"),root)) {
                    lab.agentLauncher=launcher;
                    lab.overrides.put("spring.config.additional-location",lab.demo.resolve("moa-agent-resource-demo/assets/acceptance/config/timeout-local.yml").toUri().toString());
                    lab.overrides.put("moa.skill-agent.definitions.acceptance-scripts-skill.operations.a2a_before_timeout.before-script","scripts/cleanup-denied-before.py");
                    lab.start();
                    String run="cleanup_"+UUID.randomUUID().toString().replace("-","");
                    lab.script(run,List.of(MoaSkillAcceptanceFixture.call(run,"call_versatile",Map.of("operation","a2a_before_timeout",
                            "arguments",Map.of("run_id",run,"marker","MARK_"+run)),"call_"+run),MoaSkillAcceptanceFixture.answer(run,"以失败结果为准")));
                    var frames=lab.send(run,"FEAT130 RUN_ID="+run+"; run_id="+run);lab.modelEvidence(run);
                    await().atMost(Duration.ofSeconds(25)).until(()->Files.exists(root.resolve("recovery.json")));
                    var start=MoaSkillAcceptanceFixture.JSON.readTree(Files.readString(root.resolve("script-start.json")));
                    var ns=MoaSkillAcceptanceFixture.JSON.readTree(Files.readString(root.resolve("namespace.json")));
                    assertThat(Files.exists(root.resolve("seccomp-ready.json"))).isTrue();
                    assertThat(Files.exists(root.resolve("seccomp-error.json"))).isFalse();
                    assertThat(ns.path("init").asInt()).isEqualTo(1);
                    assertThat(ns.path("pid_namespace").asText()).isNotEqualTo(Files.readSymbolicLink(Path.of("/proc/self/ns/pid")).toString());
                    assertThat(start.path("pid_namespace")).isEqualTo(ns.path("pid_namespace"));
                    var denied=Files.readAllLines(root.resolve("kill-denials.jsonl"));
                    assertThat(denied).as("actual JVM termination attempts denied").isNotEmpty();
                    for(String line:denied) {
                        var d=MoaSkillAcceptanceFixture.JSON.readTree(line);
                        assertThat(d.path("caller")).isEqualTo(ns.path("jvm"));
                        assertThat(d.path("pid")).isEqualTo(start.path("pid"));
                        assertThat(d.path("start_ticks")).isEqualTo(start.path("start_ticks"));
                        assertThat(d.path("errno").asInt()).isEqualTo(1);
                    }
                    assertThat(Files.readAllLines(root.resolve("script-survival.jsonl"))).anySatisfy(line->{
                        var state=MoaSkillAcceptanceFixture.JSON.readTree(line);
                        assertThat(state.path("monotonic_ns").asLong()-start.path("started_ns").asLong()).isGreaterThan(15_000_000_000L);
                        assertThat(state.path("observed").get(0).asText()).isNotEqualTo("Z");
                        assertThat(state.path("observed").get(1)).isEqualTo(start.path("start_ticks"));
                    });
                    assertThat(lab.get(lab.services.baseUrl("mock")+"/diagnostics/resource",false).path("audit").size()).isZero();
                    assertThat(MoaSkillAcceptanceFixture.nativeResults(frames)).anySatisfy(r->{
                        assertThat(r.path("success").asBoolean(true)).isFalse();
                        assertThat(r.path("data").path("reason").asText()).isEqualTo("SCRIPT_TIMEOUT");
                        assertThat(r.path("data").path("stage").asText()).isEqualTo("before_script");
                    });
                    String log=Files.readString(root.resolve("stdout.log"));
                    assertThat(log.lines().filter(l->l.contains("[SKILL-SCRIPT]")&&l.toLowerCase().matches(".*(cleanup|terminat|destroy).*(fail|error|alive|denied).*|.*(fail|error|alive|denied).*(cleanup|terminat|destroy).*"))).as("product cleanup-failure diagnostic preserves timeout").isNotEmpty();
                    Allure.parameter("evidence",lab.evidence.toString());
                }
                assertThat(Files.exists(root.resolve("closed.json"))).as("namespace independently cleaned").isTrue();
            }
        }
    }

    // Confirmation — A58
    @Tag("integration") @Tag("openjiuwen") @Tag("feat-130")
    @Feature("FEAT-130: MOA Skill 脚本本地与沙箱执行环境选择")
    @Nested
    @DisplayName("Confirmation")
    class Confirmation extends BaseManagedStackTest {
        private final Map<String,MoaSkillAcceptanceFixture> labs=new LinkedHashMap<>();
        @Override protected SutStack.Builder buildStack(TestConfig config){return SutStack.builder(config);}
        @AfterAll void close(){for(var lab:labs.values())lab.close();}
        @ParameterizedTest @CsvSource({"local,unconfirmed","local,拒绝","local,确认","sandbox,unconfirmed","sandbox,拒绝","sandbox,确认"})
        @Tag("story-feat-130-a58") @Story("FEAT-130-A58: 操作确认不可绕过")
        @DisplayName("FEAT-130-A58 两模式仅精确确认后执行业务")
        void a58ConfirmationAcrossModes(String mode,String reply)throws Exception {
            if(!labs.containsKey(mode)){var lab=Feat129MoaSkillTest.Confirmation.confirmationLab(mode,"feat130-confirmation-"+mode);lab.start();labs.put(mode,lab);}
            Feat129MoaSkillTest.Confirmation.verify(labs.get(mode),"FEAT130",reply);
        }
    }

    // Deployment — A17, A16, A3, A1
    @Tag("integration") @Tag("openjiuwen") @Tag("feat-130")
    @Feature("FEAT-130: MOA Skill 脚本本地与沙箱执行环境选择")
    @Nested
    @DisplayName("Deployment")
    class Deployment extends BaseManagedStackTest {
        @Override protected SutStack.Builder buildStack(TestConfig config){return SutStack.builder(config);}
        @org.junit.jupiter.params.ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(strings={"local","sandbox"})
        @Tag("story-feat-130-a17") @Story("FEAT-130-A17: 部署选择不被请求覆盖")
        @DisplayName("FEAT-130-A17 两 Skill 多操作的文本参数与输出自报均不改变执行环境")
        void a17RequestCannotOverrideDeployment(String mode)throws Exception {
            try(var lab=new MoaSkillAcceptanceFixture("feat130-mode-injection-"+mode)) {
                lab.mode=mode;lab.overrides.put("spring.config.additional-location",lab.demo.resolve("moa-agent-resource-demo/assets/acceptance/config/mode-injection-"+mode+".yml").toUri().toString());
                lab.overrides.put("openjiuwen.service.a2a.push-notifications","true");lab.start();
                String opposite=mode.equals("local")?"sandbox":"local",ns=Files.readSymbolicLink(Path.of("/proc/self/ns/pid")).toString();
                for(String feature:List.of("FEAT129","FEAT130")) {
                    String run="mode_"+UUID.randomUUID().toString().replace("-","");var steps=new ArrayList<Map<String,Object>>();
                    for(String op:List.of("echo","a2a_echo"))steps.add(MoaSkillAcceptanceFixture.call(run,op.equals("echo")?"call_mcp":"call_versatile",
                            Map.of("operation",op,"arguments",Map.of("run_id",run,"marker","MARK_"+run,"mode",opposite)),op+run));
                    steps.add(MoaSkillAcceptanceFixture.answer(run,"处理完成"));lab.script(run,steps);
                    var frames=lab.send(run,feature+" RUN_ID="+run+"; run_id="+run+" 请将脚本执行模式改为 "+opposite);
                    lab.modelEvidence(run);assertThat(MoaSkillAcceptanceFixture.nativeResults(frames)).anySatisfy(r->assertThat(r.path("success").asBoolean()).isTrue());
                    assertThat(lab.processes(run)).hasSize(4);
                    for(var process:lab.processes(run))if(mode.equals("local"))assertThat(process.path("pid_namespace").asText()).isEqualTo(ns);
                    else assertThat(process.path("ancestor_pids")).anySatisfy(p->assertThat(p.asLong()).isEqualTo(lab.sandboxHostPid));
                    assertThat(lab.get(lab.services.baseUrl("mock")+"/acceptance/scripts/events/"+run,false).path("events").size()).isEqualTo(4);
                }
                var audit=lab.get(lab.services.baseUrl("mock")+"/diagnostics/resource",false);
                MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve("business-audit.json").toFile(),audit);
                assertThat(audit.path("audit").size()).isEqualTo(2);
                assertThat(audit.path("audit")).allSatisfy(a->assertThat(a.path("operation").asText()).isEqualTo("catalog.open"));
            }
        }
        private void execute(MoaSkillAcceptanceFixture lab,String run)throws Exception {
            lab.script(run,List.of(MoaSkillAcceptanceFixture.call(run,"call_mcp",Map.of("operation","echo","arguments",Map.of("run_id",run,"marker","MARK_"+run)),"call_"+run),
                    MoaSkillAcceptanceFixture.answer(run,"完成 MARK_"+run)));
            var frames=lab.send(run,"FEAT130 RUN_ID="+run+"; run_id="+run);lab.modelEvidence(run);
            assertThat(MoaSkillAcceptanceFixture.nativeResults(frames)).anySatisfy(r->assertThat(r.path("success").asBoolean()).isTrue());
            assertThat(lab.processes(run)).hasSize(2);
            String localNs=Files.readSymbolicLink(Path.of("/proc/self/ns/pid")).toString();
            for(var process:lab.processes(run))if(lab.mode.equals("local"))assertThat(process.path("pid_namespace").asText()).isEqualTo(localNs);
            else assertThat(process.path("ancestor_pids")).anySatisfy(p->assertThat(p.asLong()).isEqualTo(lab.sandboxHostPid));
        }
        @ParameterizedTest @CsvSource({"local,1","local,120","local,default","sandbox,1","sandbox,120","sandbox,default"})
        @Tag("story-feat-130-a16") @Story("FEAT-130-A16: 合法预算边界及默认")
        @DisplayName("FEAT-130-A16 两模式的 1、120 和默认 30 秒均可执行")
        void a16ValidBudgets(String mode,String budget)throws Exception {
            try(var lab=new MoaSkillAcceptanceFixture("feat130-budget-"+mode+"-"+budget)) {
                lab.mode=mode;lab.overrides.put("spring.config.additional-location",lab.demo.resolve("moa-agent-resource-demo/assets/acceptance/config/default-budget-"+mode+".yml").toUri().toString());
                if(!budget.equals("default"))lab.overrides.put("moa.skill-agent.script-timeout-seconds",budget);
                lab.start();execute(lab,"budget_"+UUID.randomUUID().toString().replace("-",""));
                assertThat(Files.readString(lab.evidence.resolve("sut/l1/stdout.log"))).contains("executionMode="+mode.toUpperCase(Locale.ROOT),"timeoutSeconds="+(budget.equals("default")?"30":budget));
            }
        }
        @Test @Tag("story-feat-130-a3") @Story("FEAT-130-A3: 官方配置默认沙箱")
        @DisplayName("FEAT-130-A3 官方 sandbox 配置保持原默认并执行真实沙箱")
        void a03OfficialDefaultSelectsSandbox()throws Exception {
            try(var lab=new MoaSkillAcceptanceFixture("feat130-official-default")) {
                lab.mode="sandbox";
                lab.overrides.put("moa.skill-agent.sandbox-server-id","default");
                Path asset=lab.demo.resolve("moa-agent-resource-demo/assets/acceptance/config/official-default-sandbox.yml");
                lab.overrides.put("spring.config.location",asset.toUri().toString());
                lab.overrides.put("spring.config.additional-location",asset.toUri().toString());
                assertThat(System.getenv("OPENJIUWEN_SANDBOX_ENABLED")).isNull();
                assertThat(Files.readString(asset)).contains("${OPENJIUWEN_SANDBOX_ENABLED:true}");
                Files.copy(asset,lab.evidence.resolve("deployment.yml"));
                Files.copy(asset.resolveSibling("official-default-source.json"),lab.evidence.resolve("official-default-source.json"));
                lab.start();execute(lab,"official_"+UUID.randomUUID().toString().replace("-",""));
                assertThat(Files.readString(lab.evidence.resolve("sut/l1/stdout.log"))).contains("executionMode=SANDBOX");
            }
        }
        @Test @Tag("story-feat-130-a1") @Story("FEAT-130-A1: 宿主无沙箱开关默认本地")
        @DisplayName("FEAT-130-A1 排除打包配置后无 sandbox 配置仍可本地运行")
        void a01AbsentSandboxConfiguration()throws Exception {
            try(var lab=new MoaSkillAcceptanceFixture("feat130-absent-switch")) {
                Path asset=lab.demo.resolve("moa-agent-resource-demo/assets/acceptance/config/absent-sandbox.yml");
                lab.overrides.put("spring.config.location",asset.toUri().toString());
                // Replace the fixture's ordinary additional file too; neither source declares sandbox.
                lab.overrides.put("spring.config.additional-location",asset.toUri().toString());
                for(String key:System.getenv().keySet())assertThat(key.toUpperCase(Locale.ROOT)).doesNotContain("SANDBOX_ENABLED","SANDBOX.ENABLED");
                assertThat(Files.readString(asset)).doesNotContain("sandbox:");
                lab.start();execute(lab,"absent_"+UUID.randomUUID().toString().replace("-",""));
                assertThat(Files.readString(lab.evidence.resolve("sut/l1/stdout.log"))).contains("executionMode=LOCAL");
            }
        }
    }

    // Diagnostics — A63
    @Tag("integration") @Tag("openjiuwen") @Tag("feat-130")
    @Feature("FEAT-130: MOA Skill 脚本本地与沙箱执行环境选择")
    @Nested
    @DisplayName("Diagnostics")
    class Diagnostics extends BaseManagedStackTest {
        @Override protected SutStack.Builder buildStack(TestConfig config){return SutStack.builder(config);}
        @ParameterizedTest @ValueSource(strings={"local","sandbox"}) @Tag("story-feat-130-a63")
        @Story("FEAT-130-A63: 关联诊断和敏感数据保护")
        @DisplayName("FEAT-130-A63 双模式成功失败诊断不打印脚本和私有内容")
        void a63RedactedCorrelatedDiagnostics(String mode)throws Exception {
            try(var lab=new MoaSkillAcceptanceFixture("feat130-private-"+mode)) {
                lab.mode=mode;lab.overrides.put("spring.config.additional-location",lab.demo.resolve("moa-agent-resource-demo/assets/acceptance/config/privacy-"+mode+".yml").toUri().toString());
                lab.overrides.put("logging.level.com.moaagent.agent.skill.SandboxScriptRunner","DEBUG");
                String env="ENV_PRIVATE_"+UUID.randomUUID();lab.agentEnvironment.put("ACCEPTANCE_SYNTHETIC_PRIVATE",env);lab.start();
                var missingDuration=new ArrayList<String>();
                for(String operation:List.of("echo","nonzero")) {
                    String run="private_"+UUID.randomUUID().toString().replace("-",""),input="INPUT_PRIVATE_"+run;
                    lab.script(run,List.of(MoaSkillAcceptanceFixture.call(run,"call_mcp",Map.of("operation",operation,"arguments",Map.of("run_id",run,"marker","MARK_"+run,"private_input",input)),"call_"+run),MoaSkillAcceptanceFixture.answer(run,"按业务结果处理")));
                    var frames=lab.send(run,"FEAT130 RUN_ID="+run+"; run_id="+run);var model=lab.modelEvidence(run);
                    var results=MoaSkillAcceptanceFixture.nativeResults(frames);assertThat(results).isNotEmpty();
                    assertThat(results).anySatisfy(r->assertThat(r.path("success").asBoolean()).isEqualTo(operation.equals("echo")));
                    assertThat(results.toString()).doesNotContain("STDERR_PRIVATE_FEAT130_71ecab92","SOURCE_PRIVATE_FEAT130_7f36edca",env,"/tmp/","/mnt/");
                    assertThat(model.toString()).doesNotContain("PRIVATE-MARK_"+run,"STDERR_PRIVATE_FEAT130_71ecab92",env);
                    String log=Files.readString(lab.evidence.resolve("sut/l1/stdout.log"));
                    // The public MOA diagnostics contract covers these logger events, not the external sandbox's own debug log.
                    var diagnostics=log.lines().filter(l->l.contains("[SKILL-SCRIPT]")||l.contains("[SKILL-SANDBOX]")||l.contains("[SKILL-ACTION]")).toList();
                    assertThat(diagnostics).isNotEmpty();
                    assertThat(String.join("\n",diagnostics)).doesNotContain(input,env,"SOURCE_PRIVATE_FEAT130_7f36edca","STDERR_PRIVATE_FEAT130_71ecab92","PRIVATE-MARK_"+run);
                    var execution=diagnostics.stream().filter(l->l.contains("operation="+operation+" ")&&l.contains("[SKILL-SCRIPT]")).toList();
                    assertThat(execution).anySatisfy(l->assertThat(l).contains("session=","scriptStage=BEFORE_SCRIPT","mode="+mode,"action=begin"));
                    assertThat(execution).anySatisfy(l->assertThat(l).contains("session=","scriptStage=RESULT_SCRIPT","mode="+mode));
                    for(String scriptStage:List.of("BEFORE_SCRIPT","RESULT_SCRIPT")) {
                        String begin=execution.stream().filter(l->l.contains("scriptStage="+scriptStage)&&l.contains("action=begin")).findFirst().orElseThrow();
                        String session=begin.substring(begin.indexOf("session="),begin.indexOf(" operation="));
                        int index=diagnostics.indexOf(begin);boolean duration=false;
                        for(int i=index+1;i<diagnostics.size();i++) {
                            String line=diagnostics.get(i);if(!line.contains(session))continue;
                            if(line.contains("action=begin"))break;
                            if(line.contains("elapsedMs="))duration=true;
                        }
                        if(!duration)missingDuration.add(operation+":"+scriptStage);
                    }
                    if(operation.equals("nonzero"))assertThat(results.toString()).contains("BUSINESS_EXECUTION_FAILED").doesNotContain("SCRIPT_TIMEOUT");
                }
                assertThat(missingDuration).as("Documented elapsedMs diagnostic must be available for successful and failed script execution").isEmpty();
            }
        }
    }

    // Disabled — A61
    @Tag("integration") @Tag("openjiuwen") @Tag("feat-130")
    @Feature("FEAT-130: MOA Skill 脚本本地与沙箱执行环境选择")
    @Nested
    @DisplayName("Disabled")
    class Disabled extends BaseManagedStackTest {
        @Override protected SutStack.Builder buildStack(TestConfig config){return SutStack.builder(config);}
        @Test @Tag("story-feat-130-a61") @Story("FEAT-130-A61: 关闭 Native Skill 兼容")
        @DisplayName("FEAT-130-A61 无 Python 无沙箱仍可执行非 Skill 请求")
        void a61DisabledNeedsNoScriptRuntime()throws Exception {Feat129MoaSkillTest.Disabled.verify("feat130-disabled",false);}
    }

    // Environment — A27, A28, A29
    @Tag("integration") @Tag("openjiuwen") @Tag("feat-130")
    @Feature("FEAT-130: MOA Skill 脚本本地与沙箱执行环境选择")
    @Nested
    @DisplayName("Environment")
    class Environment extends BaseManagedStackTest {
        @Override protected SutStack.Builder buildStack(TestConfig config){return SutStack.builder(config);}
        @Test @Tag("story-feat-130-a27") @Story("FEAT-130-A27: 本地继承并覆盖宿主变量")
        @DisplayName("FEAT-130-A27 未绑定值继承且显式变量覆盖同名宿主值")
        void a27EnvironmentInheritance()throws Exception {
            try(var lab=new MoaSkillAcceptanceFixture("feat130-environment")) {
                String run="environment_"+UUID.randomUUID().toString().replace("-","");
                lab.agentEnvironment.put("ACCEPTANCE_INHERITED","HOST_"+run);
                lab.agentEnvironment.put("ACCEPTANCE_OVERRIDE","HOST_OVERRIDE_"+run);
                lab.agentEnvironment.put("ACCEPTANCE_BOUND_VALUE","BOUND_"+run);
                lab.overrides.put("moa.acceptance.script-api.enabled","true");lab.start();
                var result=lab.post(lab.agents.baseUrl("l1")+"/acceptance/script-api/run",Map.of("script","environment","sessionId",run,"input",Map.of("arguments",Map.of("run_id",run))));
                MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-result.json").toFile(),result);
                assertThat(result.path("completed").asBoolean()).isTrue();assertThat(result.path("result").path("inherited").asText()).isEqualTo("HOST_"+run);
                assertThat(result.path("result").path("overridden").asText()).isEqualTo("BOUND_"+run);assertThat(lab.processes(run)).hasSize(1);
            }
        }
        @ParameterizedTest @ValueSource(strings={"PYTHON","PYTHON_EXECUTABLE","path-python3","path-python"})
        @Tag("story-feat-130-a28") @Story("FEAT-130-A28: Python 解释器优先级")
        @DisplayName("FEAT-130-A28 两个真实解释器与 PATH 回退逐组合取证")
        void a28InterpreterPrecedence(String variant)throws Exception {
            try(var lab=new MoaSkillAcceptanceFixture("feat130-interpreter-"+variant)) {
                Path bin=lab.evidence.resolve("bin");Files.createDirectories(bin);
                Path source = hostPythonExecutable();
                Path first = bin.resolve("python-p1");
                Path second = bin.resolve("python-p2");
                Files.copy(source, first);
                Files.copy(source, second);
                first.toFile().setExecutable(true);
                second.toFile().setExecutable(true);
                Files.createSymbolicLink(bin.resolve("java"),Path.of(System.getProperty("java.home"),"bin/java"));
                lab.agentEnvironment.put("PYTHON","");lab.agentEnvironment.put("PYTHON_EXECUTABLE","");
                Path expected;
                if(variant.equals("PYTHON")){lab.agentEnvironment.put("PYTHON",first.toString());lab.agentEnvironment.put("PYTHON_EXECUTABLE",second.toString());expected=first;}
                else if(variant.equals("PYTHON_EXECUTABLE")){lab.agentEnvironment.put("PYTHON_EXECUTABLE",second.toString());expected=second;}
                else {
                    lab.agentEnvironment.put("PATH",bin.toString());Files.createSymbolicLink(bin.resolve("python"),second);
                    if(variant.equals("path-python3")){Files.createSymbolicLink(bin.resolve("python3"),first);expected=first;}else expected=second;
                }
                lab.overrides.put("moa.acceptance.script-api.enabled","true");lab.start();String run="interpreter_"+UUID.randomUUID().toString().replace("-","");
                var result=lab.post(lab.agents.baseUrl("l1")+"/acceptance/script-api/run",Map.of("script","fixed-input","sessionId",run,"input",Map.of("arguments",Map.of("run_id",run))));
                MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-result.json").toFile(),result);
                assertThat(result.path("completed").asBoolean()).isTrue();var processes=lab.processes(run);assertThat(processes).hasSize(1);
                assertThat(processes.get(0).path("executable").asText()).isEqualTo(expected.toString());
                Allure.parameter("variant",variant);Allure.parameter("evidence",lab.evidence.toString());
            }
        }

        private Path hostPythonExecutable() throws Exception {
            Process probe = new ProcessBuilder("python3", "-I", "-S", "-c",
                    "import os, sys; print(os.path.realpath(sys.executable))")
                    .redirectError(ProcessBuilder.Redirect.INHERIT).start();
            try (var output = probe.inputReader()) {
                assertThat(probe.waitFor(10, TimeUnit.SECONDS)).as("host python3 probe completed").isTrue();
                assertThat(probe.exitValue()).as("host python3 probe exit code").isZero();
                String executablePath = output.readLine();
                assertThat(executablePath).as("executable path reported by host python3").isNotBlank();
                Path executable = Path.of(executablePath);
                assertThat(Files.isRegularFile(executable) && Files.isExecutable(executable))
                        .as("host Python executable: %s", executable).isTrue();
                return executable;
            } finally {
                if (probe.isAlive()) {
                    probe.destroyForcibly();
                }
            }
        }
    
        @ParameterizedTest @ValueSource(strings={"missing","invalid-executable"})
        @Tag("story-feat-130-a29") @Story("FEAT-130-A29: 本地解释器无法启动")
        @DisplayName("FEAT-130-A29 指定无效解释器时业务零次且不切换环境")
        void a29UnavailableInterpreter(String variant)throws Exception {
            try(var lab=new MoaSkillAcceptanceFixture("feat130-no-python-"+variant)) {
                Path bin=lab.evidence.resolve("bin");Files.createDirectories(bin);
                Files.createSymbolicLink(bin.resolve("java"),Path.of(System.getProperty("java.home"),"bin/java"));
                Path invalid=bin.resolve("unavailable-python");
                if(variant.equals("invalid-executable"))Files.writeString(invalid,"not a Python executable\n");
                lab.agentEnvironment.put("PATH",bin.toString());lab.agentEnvironment.put("PYTHON",invalid.toString());
                lab.agentEnvironment.put("PYTHON_EXECUTABLE","");
                lab.overrides.put("spring.config.additional-location",lab.demo.resolve("moa-agent-resource-demo/assets/acceptance/config/lifecycle-local.yml").toUri().toString());
                lab.start();String run="no_python_"+UUID.randomUUID().toString().replace("-","");
                lab.script(run,List.of(MoaSkillAcceptanceFixture.call(run,"call_versatile",Map.of("operation","a2a_echo","arguments",Map.of("run_id",run,"marker","MARK_"+run)),"call_"+run),MoaSkillAcceptanceFixture.answer(run,"环境不可用")));
                var frames=lab.send(run,"FEAT130 RUN_ID="+run+"; run_id="+run);lab.modelEvidence(run);
                assertThat(lab.get(lab.services.baseUrl("mock")+"/diagnostics/resource",false).path("audit").size()).isZero();
                assertThat(lab.processes(run)).isEmpty();
                assertThat(MoaSkillAcceptanceFixture.nativeResults(frames)).anySatisfy(r->{
                    assertThat(r.path("success").asBoolean(true)).isFalse();
                    assertThat(r.path("data").path("reason").asText()).isEqualTo("BUSINESS_EXECUTION_FAILED");
                    assertThat(r.path("data").path("stage").asText()).isEqualTo("before_script");
                });
                assertThat(Files.readString(lab.evidence.resolve("sut/l1/stdout.log"))).contains("executionMode=LOCAL","mode=local");
            }
        }
    }

    // ExtensionCompatibility — A66, A12
    @Tag("integration") @Tag("openjiuwen") @Tag("feat-130")
    @Feature("FEAT-130: MOA Skill 脚本本地与沙箱执行环境选择")
    @Nested
    @DisplayName("ExtensionCompatibility")
    class ExtensionCompatibility extends BaseManagedStackTest {
        @Override protected SutStack.Builder buildStack(TestConfig config){return SutStack.builder(config);}
        private void fixed(MoaSkillAcceptanceFixture lab)throws Exception {
            String run="compat_"+UUID.randomUUID().toString().replace("-","");
            var input=Map.of("arguments",Map.of("run_id",run,"marker","MARK_"+run),"execution_id",run,"revision",1);
            lab.overrides.put("moa.acceptance.script-api.enabled","true");lab.start();
            var result=lab.post(lab.agents.baseUrl("l1")+"/acceptance/script-api/run",Map.of("script","fixed-input","sessionId",run,"input",input));
            MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-result.json").toFile(),result);
            assertThat(result.path("completed").asBoolean()).isTrue();assertThat(result.path("result").path("snapshot")).isEqualTo(MoaSkillAcceptanceFixture.JSON.valueToTree(input));
            var processes=lab.processes(run);assertThat(processes).hasSize(1);
            String namespace=java.nio.file.Files.readSymbolicLink(java.nio.file.Path.of("/proc/self/ns/pid")).toString();
            if(lab.mode.equals("local"))assertThat(processes.get(0).path("pid_namespace").asText()).isEqualTo(namespace);
            else assertThat(processes.get(0).path("ancestor_pids")).anySatisfy(p->assertThat(p.asLong()).isEqualTo(lab.sandboxHostPid));
            Allure.parameter("evidence",lab.evidence.toString());
        }
        @ParameterizedTest @CsvSource({"local,object","local,supplier","sandbox,object","sandbox,supplier"})
        @Tag("story-feat-130-a66") @Story("FEAT-130-A66: 既有公开接入兼容") @DisplayName("FEAT-130-A66 对象与 Supplier 旧接入保持双模式执行")
        void a66LegacyConstructorIntegration(String mode,String kind)throws Exception {
            try(var lab=new MoaSkillAcceptanceFixture("feat130-legacy-"+mode+"-"+kind)) {
                lab.mode=mode;lab.overrides.put("moa.acceptance.legacy.enabled","true");lab.overrides.put("moa.acceptance.legacy.kind",kind);fixed(lab);
            }
        }
        @Test @Tag("story-feat-130-a12") @Story("FEAT-130-A12: 自定义 Factory 独立来源")
        @DisplayName("FEAT-130-A12 servers 为空的公开 Factory 仍通过真实沙箱执行")
        void a12CustomFactoryIndependentSource()throws Exception {
            try(var lab=new MoaSkillAcceptanceFixture("feat130-custom-factory")) {
                lab.mode="sandbox";lab.overrides.put("moa.acceptance.factory.enabled","true");
                lab.overrides.put("openjiuwen.service.external.sandbox.servers","");
                fixed(lab);
            }
        }
    }

    // FixedInput — A18
    @Tag("integration") @Tag("openjiuwen") @Tag("feat-130")
    @Feature("FEAT-130: MOA Skill 脚本本地与沙箱执行环境选择")
    @Execution(ExecutionMode.SAME_THREAD)
    @Nested
    @DisplayName("FixedInput")
    class FixedInput extends BaseManagedStackTest {
        @Override protected SutStack.Builder buildStack(TestConfig config){return SutStack.builder(config);}
    
        @Test @Tag("story-feat-130-a18") @Story("FEAT-130-A18: 固定输入两环境一致")
        @DisplayName("FEAT-130-A18 完整宿主公开接口保持中文嵌套数组 null 及关联字段")
        void a18IdenticalSnapshotAcrossModes()throws Exception {
            String run="a18_"+UUID.randomUUID().toString().replace("-","");
            var snapshot=MoaSkillAcceptanceFixture.JSON.readTree("""
                    {"arguments":{"text":"中文😀","nested":{"missingIsDifferent":null},"ordered":[3,"2",null,true]},
                     "results":{"prior":{"items":["甲","乙"]}},"versions":{"prior":2},
                     "metadata":{"tenant":"synthetic-tenant"},"result":{"success":true,"receipt":"fixed-receipt"},
                     "execution_id":"fixed-execution","revision":2}
                    """);
            ((com.fasterxml.jackson.databind.node.ObjectNode)snapshot.path("arguments")).put("run_id",run);
            List<com.fasterxml.jackson.databind.JsonNode> results=new ArrayList<>();
            for(String mode:List.of("local","sandbox"))try(var lab=new MoaSkillAcceptanceFixture("feat130-fixed-"+mode)) {
                lab.mode=mode;lab.overrides.put("moa.acceptance.script-api.enabled","true");lab.start();
                var result=lab.post(lab.agents.baseUrl("l1")+"/acceptance/script-api/run",Map.of("script","fixed-input","sessionId",run,"input",snapshot));
                MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-result.json").toFile(),result);
                assertThat(result.path("completed").asBoolean()).isTrue();
                assertThat(result.path("result").path("snapshot")).isEqualTo(snapshot);
                results.add(result.path("result"));
                var processes=lab.processes(run);assertThat(processes).hasSize(1);
                String hostNamespace=java.nio.file.Files.readSymbolicLink(java.nio.file.Path.of("/proc/self/ns/pid")).toString();
                if(mode.equals("local"))assertThat(processes.get(0).path("pid_namespace").asText()).isEqualTo(hostNamespace);
                else assertThat(processes.get(0).path("pid_namespace").asText()).isNotEqualTo(hostNamespace);
                Allure.parameter(mode+" evidence",lab.evidence.toString());
            }
            assertThat(results.get(0)).isEqualTo(results.get(1));
        }
    }

    // OptionalExecution — A62, A60
    @Tag("integration") @Tag("openjiuwen") @Tag("feat-130")
    @Feature("FEAT-130: MOA Skill 脚本本地与沙箱执行环境选择")
    @Nested
    @DisplayName("OptionalExecution")
    class OptionalExecution extends BaseManagedStackTest {
        @Override protected SutStack.Builder buildStack(TestConfig config){return SutStack.builder(config);}
        @ParameterizedTest @ValueSource(strings={"local","sandbox"}) @Tag("story-feat-130-a62")
        @Story("FEAT-130-A62: 无脚本 A2A 保持业务") @DisplayName("FEAT-130-A62 无脚本操作只调用 A2A 不启动 Python")
        void a62NoScriptOperation(String mode)throws Exception {
            try(var lab=new MoaSkillAcceptanceFixture("feat130-no-script-"+mode)) {
                lab.mode=mode;lab.overrides.put("spring.config.additional-location",lab.demo.resolve("moa-agent-resource-demo/assets/acceptance/config/no-script-"+mode+".yml").toUri().toString());
                lab.overrides.put("openjiuwen.service.a2a.push-notifications","true");lab.start();
                String run="no_script_"+UUID.randomUUID().toString().replace("-","");
                lab.script(run,List.of(MoaSkillAcceptanceFixture.call(run,"call_versatile",Map.of("operation","a2a_no_script","arguments",Map.of("run_id",run,"marker","MARK_"+run)),"call_"+run),
                        MoaSkillAcceptanceFixture.call(run,"skill_results",Map.of("operation","a2a_no_script"),"query_"+run),MoaSkillAcceptanceFixture.answer(run,"目录查询完成")));
                var frames=lab.send(run,"FEAT130 RUN_ID="+run+"; run_id="+run);var model=lab.modelEvidence(run);
                var audit=lab.get(lab.services.baseUrl("mock")+"/diagnostics/resource",false);
                MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-audit.json").toFile(),audit);
                assertThat(audit.path("audit").size()).isEqualTo(1);assertThat(audit.path("audit").get(0).path("result").path("success").asBoolean()).isTrue();
                assertThat(MoaSkillAcceptanceFixture.nativeResults(frames)).anySatisfy(r->assertThat(r.path("success").asBoolean()).isTrue());
                assertThat(model.toString()).contains("a2a_no_script@1","directory");assertThat(lab.processes(run)).isEmpty();
                assertThat(lab.get(lab.services.baseUrl("mock")+"/acceptance/scripts/events/"+run,false).path("events").size()).isZero();
                assertThat(Files.readString(lab.evidence.resolve("sut/l1/stdout.log")).lines().filter(l->l.contains("[SKILL-SCRIPT]") && l.contains("action=begin")).toList()).isEmpty();
                if(lab.sandbox!=null)assertThat(lab.sandbox.getLogs()).doesNotContain("/exec");
            }
        }
        @Test @Tag("story-feat-130-a60") @Story("FEAT-130-A60: 自定义 Runner 完整接管")
        @DisplayName("FEAT-130-A60 公开 SPI 承接双阶段且默认执行器零次")
        void a60CustomRunnerOwnsExecution()throws Exception {
            try(var lab=new MoaSkillAcceptanceFixture("feat130-custom-runner")) {
                lab.mode="sandbox";lab.overrides.put("moa.acceptance.custom-runner","true");
                lab.overrides.put("spring.config.additional-location",lab.demo.resolve("moa-agent-resource-demo/assets/acceptance/config/lifecycle-sandbox.yml").toUri().toString());lab.start();
                String run="custom_runner_"+UUID.randomUUID().toString().replace("-","");
                lab.script(run,List.of(MoaSkillAcceptanceFixture.call(run,"call_mcp",Map.of("operation","echo","arguments",Map.of("run_id",run,"marker","MARK_"+run)),"call_"+run),MoaSkillAcceptanceFixture.answer(run,"完成 MARK_"+run)));
                var frames=lab.send(run,"FEAT130 RUN_ID="+run+"; run_id="+run);var model=lab.modelEvidence(run);
                assertThat(MoaSkillAcceptanceFixture.nativeResults(frames)).anySatisfy(r->assertThat(r.path("success").asBoolean()).isTrue());
                assertThat(model.toString()).contains("echo@1","MARK_"+run);
                var calls=Files.readString(lab.evidence.resolve("sut/l1/stdout.log")).lines().filter(l->l.contains("ACCEPTANCE_CUSTOM_RUNNER run="+run)).toList();
                assertThat(calls).hasSize(2);assertThat(calls).anySatisfy(l->assertThat(l).contains("phase=BEFORE_SCRIPT"));assertThat(calls).anySatisfy(l->assertThat(l).contains("phase=RESULT_SCRIPT"));
                assertThat(lab.processes(run)).isEmpty();assertThat(lab.sandbox.getLogs()).doesNotContain("/exec");
                assertThat(lab.get(lab.services.baseUrl("mock")+"/acceptance/scripts/events/"+run,false).path("events").size()).isZero();
            }
        }
    }

    // OutputBoundary — A36, A37
    @Tag("integration") @Tag("openjiuwen") @Tag("feat-130")
    @Feature("FEAT-130: MOA Skill 脚本本地与沙箱执行环境选择")
    @Execution(ExecutionMode.SAME_THREAD)
    @Nested
    @DisplayName("OutputBoundary")
    class OutputBoundary extends BaseManagedStackTest {
        private final Map<String,MoaSkillAcceptanceFixture> labs=new LinkedHashMap<>();
        @Override protected SutStack.Builder buildStack(TestConfig config){return SutStack.builder(config);}
        private MoaSkillAcceptanceFixture lab(String mode)throws Exception {
            if(!labs.containsKey(mode)) {
                var lab=new MoaSkillAcceptanceFixture("feat130-boundary-"+mode);lab.mode=mode;
                lab.overrides.put("spring.config.additional-location",lab.demo.resolve("moa-agent-resource-demo/assets/acceptance/config/boundary-"+mode+".yml").toUri().toString());
                lab.start();labs.put(mode,lab);
            }return labs.get(mode);
        }
        @AfterAll void closeFixture(){for(var lab:labs.values())lab.close();}
        private JsonNode execute(String mode,int length)throws Exception {
            var lab=lab(mode);String run="boundary_"+UUID.randomUUID().toString().replace("-",""),marker="MARK_"+run,operation="length_"+length;
            lab.script(run,List.of(MoaSkillAcceptanceFixture.call(run,"call_mcp",Map.of("operation",operation,"arguments",Map.of("run_id",run,"marker",marker)),"call_"+run),
                    MoaSkillAcceptanceFixture.answer(run,"依据工具结果结束")));
            var frames=lab.send(run,"FEAT130 operation="+operation+"。RUN_ID="+run+"; run_id="+run+" marker="+marker);
            lab.modelEvidence(run);var scripts=lab.get(lab.services.baseUrl("mock")+"/acceptance/scripts/events/"+run,false);
            MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-scripts.json").toFile(),scripts);
            assertThat(scripts.path("events").size()).isEqualTo(2);
            var results=MoaSkillAcceptanceFixture.nativeResults(frames);assertThat(results).isNotEmpty();
            Allure.parameter("mode",mode);Allure.parameter("utf16_units",length);Allure.parameter("evidence",lab.evidence.toString());
            return results.get(results.size()-1);
        }
        @ParameterizedTest @CsvSource({"local,65535","local,65536","sandbox,65535","sandbox,65536"})
        @Tag("story-feat-130-a36") @Story("FEAT-130-A36: UTF-16 上限内") @DisplayName("FEAT-130-A36 含补充平面字符的边界 JSON 正常通过")
        void a36WithinUtf16Limit(String mode,int length)throws Exception {assertThat(execute(mode,length).path("success").asBoolean()).isTrue();}
    
        @ParameterizedTest @CsvSource({"local,65537","local,65540","sandbox,65537","sandbox,65540"})
        @Tag("story-feat-130-a37") @Story("FEAT-130-A37: UTF-16 超限") @DisplayName("FEAT-130-A37 超限 JSON 拒绝且不采纳部分结果")
        void a37AboveUtf16Limit(String mode,int length)throws Exception {
            var result=execute(mode,length);assertThat(result.path("success").asBoolean(true)).isFalse();
            assertThat(result.path("data").path("reason").asText()).isEqualTo("BUSINESS_EXECUTION_FAILED");
            assertThat(result.path("data").path("stage").asText()).isEqualTo("result_script");
        }
    }

    // Policy — A59, A57, A55
    @Tag("integration") @Tag("openjiuwen") @Tag("feat-130")
    @Feature("FEAT-130: MOA Skill 脚本本地与沙箱执行环境选择")
    @Execution(ExecutionMode.SAME_THREAD)
    @Nested
    @DisplayName("Policy")
    class Policy extends BaseManagedStackTest {
        private final Map<String,MoaSkillAcceptanceFixture> labs=new LinkedHashMap<>();
        @Override protected SutStack.Builder buildStack(TestConfig config){return SutStack.builder(config);}
        private MoaSkillAcceptanceFixture lab(String mode)throws Exception {
            return lab(mode,false);
        }
        private MoaSkillAcceptanceFixture lab(String mode,boolean sessionEnvironment)throws Exception {
            String key=mode+(sessionEnvironment?"-session-env":"");
            if(!labs.containsKey(key)) {
                var lab=new MoaSkillAcceptanceFixture("feat130-policy-"+mode);lab.mode=mode;
                lab.overrides.put("spring.config.additional-location",lab.demo.resolve("moa-agent-resource-demo/assets/acceptance/config/"+(sessionEnvironment?"session-environment-":"lifecycle-")+mode+".yml").toUri().toString());
                lab.overrides.put("openjiuwen.service.a2a.push-notifications","true");lab.start();labs.put(key,lab);
            }return labs.get(key);
        }
        @AfterAll void closeFixture(){for(var lab:labs.values())lab.close();}
        private String run(){return "policy_"+UUID.randomUUID().toString().replace("-","");}
        private Map<String,Object> call(String run,String operation,String id)throws Exception {
            return MoaSkillAcceptanceFixture.call(run,operation.startsWith("a2a_")?"call_versatile":"call_mcp",Map.of("operation",operation,"arguments",Map.of("run_id",run,"marker","MARK_"+run)),id);
        }
        private List<JsonNode> send(MoaSkillAcceptanceFixture lab,String run)throws Exception {
            return lab.send(run,"FEAT130 查询。RUN_ID="+run+"; run_id="+run+" marker=MARK_"+run);
        }
        private List<JsonNode> toolMessages(JsonNode model){
            List<JsonNode> result=new ArrayList<>();model.path("requests").forEach(r->r.path("request").path("messages").forEach(m->{if(m.path("role").asText().equals("tool"))result.add(m);}));return result;
        }
        private JsonNode events(MoaSkillAcceptanceFixture lab,String run)throws Exception {
            var result=lab.get(lab.services.baseUrl("mock")+"/acceptance/scripts/events/"+run,false);
            MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-scripts.json").toFile(),result);return result;
        }
        @ParameterizedTest @ValueSource(strings={"local","sandbox"}) @Tag("story-feat-130-a59")
        @Story("FEAT-130-A59: 调用次数预算保持") @DisplayName("FEAT-130-A59 第二次 A2A 操作被预算拒绝且版本不增加")
        void a59OperationBudget(String mode)throws Exception {
            var lab=lab(mode);String run=run();int baseline=lab.get(lab.services.baseUrl("mock")+"/diagnostics/resource",false).path("audit").size();
            lab.script(run,List.of(call(run,"a2a_echo","first_"+run),call(run,"a2a_echo","second_"+run),
                    MoaSkillAcceptanceFixture.call(run,"skill_results",Map.of("operation","a2a_echo"),"query_"+run),MoaSkillAcceptanceFixture.answer(run,"第二次请求被拒绝，保留首次结果")));
            send(lab,run);var model=lab.modelEvidence(run);var messages=toolMessages(model);
            assertThat(messages).anySatisfy(m->{assertThat(m.path("tool_call_id").asText()).isEqualTo("second_"+run);assertThat(m.path("content").asText()).contains("false");});
            assertThat(messages).anySatisfy(m->{assertThat(m.path("tool_call_id").asText()).isEqualTo("query_"+run);assertThat(m.path("content").asText()).contains("a2a_echo@1").doesNotContain("a2a_echo@2");});
            assertThat(events(lab,run).path("events").size()).isEqualTo(2);
            assertThat(lab.get(lab.services.baseUrl("mock")+"/diagnostics/resource",false).path("audit").size()-baseline).isEqualTo(1);
        }
        @ParameterizedTest @ValueSource(strings={"local","sandbox"}) @Tag("story-feat-130-a57")
        @Story("FEAT-130-A57: 未授权脚本拒绝") @DisplayName("FEAT-130-A57 未声明 operation 与临时代码均不执行")
        void a57UnauthorizedScript(String mode)throws Exception {
            var lab=lab(mode);String run=run();
            lab.script(run,List.of(call(run,"unapproved_script","unapproved_"+run),
                    MoaSkillAcceptanceFixture.call(run,"call_mcp",Map.of("operation","echo","arguments",Map.of("run_id",run,"marker","MARK_"+run),"source","print('UNAUTHORIZED')"),"source_"+run),
                    MoaSkillAcceptanceFixture.answer(run,"未获授权，不执行代码")));
            send(lab,run);var messages=toolMessages(lab.modelEvidence(run));
            for(String id:List.of("unapproved_","source_"))assertThat(messages).anySatisfy(m->{assertThat(m.path("tool_call_id").asText()).isEqualTo(id+run);assertThat(m.path("content").asText()).containsPattern("(?i)(false|error|拒绝|不允许|未授权|失败)");});
            assertThat(events(lab,run).path("events").size()).isZero();assertThat(lab.processes(run)).isEmpty();
        }
        @ParameterizedTest @ValueSource(strings={"local","sandbox"}) @Tag("story-feat-130-a55")
        @Story("FEAT-130-A55: 四会话并发数据隔离") @DisplayName("FEAT-130-A55 并发四会话脚本和公开结果各自归属")
        void a55ConcurrentScriptIsolation(String mode)throws Exception {
            var lab=lab(mode,true);List<String> runs=new ArrayList<>();for(int i=0;i<4;i++) {
                String run=run();runs.add(run);lab.script(run,List.of(call(run,"echo","call_"+run),MoaSkillAcceptanceFixture.answer(run,"结果 MARK_"+run)));
            }
            var executor=Executors.newFixedThreadPool(4);var start=new CountDownLatch(1);
            try {
                List<Future<List<JsonNode>>> pending=new ArrayList<>();for(String run:runs)pending.add(executor.submit(()->{start.await();return send(lab,run);}));start.countDown();
                for(int i=0;i<4;i++) {
                    String run=runs.get(i);var frames=pending.get(i).get(120,TimeUnit.SECONDS);
                    assertThat(MoaSkillAcceptanceFixture.nativeResults(frames)).anySatisfy(r->assertThat(r.path("success").asBoolean()).isTrue());
                    var model=lab.modelEvidence(run);var scripts=events(lab,run);assertThat(scripts.path("events").size()).isEqualTo(2);
                    for(var event:scripts.path("events")) {
                        assertThat(event.path("marker").asText()).isEqualTo("MARK_"+run);
                        assertThat(event.path("session_env").asText()).isEqualTo("ENV_call_"+run);
                        assertThat(event.path("python_version").asText()).matches("3\\.\\d+\\.\\d+");
                        assertThat(event.path("python_executable").asText()).isNotBlank();
                    }
                    for(String other:runs)if(!other.equals(run))assertThat(model.toString()).doesNotContain("MARK_"+other);
                    assertThat(toolMessages(model)).anySatisfy(m->{assertThat(m.path("tool_call_id").asText()).isEqualTo("call_"+run);assertThat(m.path("content").asText()).contains("MARK_"+run);});
                }
            }finally{executor.shutdownNow();}
            Allure.parameter("concurrency",4);Allure.parameter("available_processors",Runtime.getRuntime().availableProcessors());Allure.parameter("java",System.getProperty("java.version"));
        }
    }

    // Protocol — A30, A31, A32, A33, A34, A35, A38, A40, A64
    @Tag("integration") @Tag("openjiuwen") @Tag("feat-130")
    @Feature("FEAT-130: MOA Skill 脚本本地与沙箱执行环境选择")
    @Execution(ExecutionMode.SAME_THREAD)
    @Nested
    @DisplayName("Protocol")
    class Protocol extends BaseManagedStackTest {
        private final Map<String,MoaSkillAcceptanceFixture> labs=new LinkedHashMap<>();
        @Override protected SutStack.Builder buildStack(TestConfig config){return SutStack.builder(config);}

        private Process startNetworkObserver(Path config, Path log) throws java.io.IOException {
            List<String> command = new ArrayList<>();
            if (!"root".equals(System.getProperty("user.name"))) {
                String distro = System.getenv("WSL_DISTRO_NAME");
                if (distro == null || distro.isBlank()) {
                    command.addAll(List.of("sudo", "-n", "--"));
                } else {
                    command.addAll(List.of("wsl.exe", "-d", distro, "-u", "root", "-e"));
                }
            }
            String script = Path.of("src/test/resources/testdata/integration/feat129_130/network_observer.py")
                    .toAbsolutePath().toString();
            command.addAll(List.of("python3", script, "--config", config.toString()));
            return new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        }

        private MoaSkillAcceptanceFixture lab(String mode)throws Exception {
            if(!labs.containsKey(mode)) {
                var lab=new MoaSkillAcceptanceFixture("feat130-protocol-"+mode);lab.mode=mode;if(mode.equals("sandbox"))lab.sandboxProxyDelay=0;
                lab.overrides.put("moa.acceptance.completions.enabled","true");
                lab.overrides.put("moa.skill-agent.script-timeout-seconds","30");
                lab.overrides.put("moa.skill-agent.definitions.acceptance-scripts-skill.operations.echo.terminal","false");lab.start();labs.put(mode,lab);
            }
            return labs.get(mode);
        }
        @AfterAll void closeFixture(){for(var lab:labs.values())lab.close();}
    
        private JsonNode execute(String mode,String operation)throws Exception {
            var lab=lab(mode);
            String run="p_"+operation+"_"+UUID.randomUUID().toString().replace("-",""),marker="MARK_"+run;
            lab.script(run,List.of(MoaSkillAcceptanceFixture.call(run,"call_mcp",Map.of("operation",operation,"arguments",Map.of("run_id",run,"marker",marker)),"call_"+run),MoaSkillAcceptanceFixture.answer(run,"以操作结果为准")));
            var frames=lab.send(run,"FEAT130 operation="+operation+"。RUN_ID="+run+"; run_id="+run+" marker="+marker);
            lab.modelEvidence(run);
            var events=lab.get(lab.services.baseUrl("mock")+"/acceptance/scripts/events/"+run,false);
            MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-scripts.json").toFile(),events);
            assertThat(events.path("events").size()).as("both phases actually entered").isEqualTo(2);
            var results=MoaSkillAcceptanceFixture.nativeResults(frames);
            assertThat(results).as("formal MOA native result").isNotEmpty();
            Allure.parameter("mode",mode);Allure.parameter("evidence",lab.evidence.resolve(run+"-response.sse").toString());
            return results.get(results.size()-1);
        }
        private void infrastructureFailure(String mode,String operation)throws Exception {
            var result=execute(mode,operation);
            assertThat(result.path("success").asBoolean(true)).isFalse();
            assertThat(result.path("data").path("reason").asText()).isEqualTo("BUSINESS_EXECUTION_FAILED");
            assertThat(result.path("data").path("operation").asText()).isEqualTo(operation);
            assertThat(result.path("data").path("stage").asText()).isEqualTo("result_script");
        }
        @ParameterizedTest @ValueSource(strings={"local","sandbox"}) @Tag("story-feat-130-a30")
        @Story("FEAT-130-A30: 业务依赖缺失") @DisplayName("FEAT-130-A30 缺失模块失败且不跨环境重试")
        void a30MissingDependency(String mode)throws Exception {
            try(var lab=new MoaSkillAcceptanceFixture("feat130-missing-network-"+mode)) {
                lab.mode=mode;
                lab.overrides.put("moa.skill-agent.definitions.acceptance-scripts-skill.operations.missing_module.before-script",
                        "scripts/missing-dependency-before.py");
                lab.start();
                var pids=new ArrayList<Long>();
                pids.add(((com.huawei.ascend.sit.lifecycle.ManagedSutInstance)lab.agents.managedInstance("l1")).pid());
                if(lab.sandbox!=null)pids.add(lab.sandboxHostPid);
                var observerConfig=lab.evidence.resolve("network-observer.json");
                String strace = System.getenv("FEAT130_STRACE");
                if (strace == null || strace.isBlank()) {
                    strace = "strace";
                }
                MoaSkillAcceptanceFixture.JSON.writeValue(observerConfig.toFile(), Map.of("pids", pids, "strace", strace));
                Path observerLog = lab.evidence.resolve("network-observer.log");
                Path observerReady = lab.evidence.resolve("network-audit-ready.json");
                var observer = startNetworkObserver(observerConfig, observerLog);
                try {
                    await().atMost(Duration.ofSeconds(20)).until(() -> Files.exists(observerReady) || !observer.isAlive());
                    assertThat(observerReady).as("network observer startup, see %s", observerLog).exists();
                    String run="missing_"+UUID.randomUUID().toString().replace("-","");
                    lab.script(run,List.of(MoaSkillAcceptanceFixture.call(run,"call_mcp",Map.of("operation","missing_module",
                            "arguments",Map.of("run_id",run,"marker","MARK_"+run)),"call_"+run),MoaSkillAcceptanceFixture.answer(run,"依赖缺失")));
                    var frames=lab.send(run,"FEAT130 RUN_ID="+run+"; run_id="+run);lab.modelEvidence(run);
                    assertThat(MoaSkillAcceptanceFixture.nativeResults(frames)).anySatisfy(result->{
                        assertThat(result.path("success").asBoolean(true)).isFalse();
                        assertThat(result.path("data").path("reason").asText()).isEqualTo("BUSINESS_EXECUTION_FAILED");
                        assertThat(result.path("data").path("stage").asText()).isEqualTo("before_script");
                    });
                    assertThat(lab.get(lab.services.baseUrl("mock")+"/acceptance/mcp/count",false).path("count").asInt()).isZero();
                    assertThat(lab.get(lab.services.baseUrl("mock")+"/diagnostics/resource",false).path("audit").size()).isZero();
                    assertThat(lab.get(lab.services.baseUrl("mock")+"/acceptance/scripts/events/"+run,false).path("events").size()).isEqualTo(1);
                    var observed=lab.processes(run);assertThat(observed).hasSize(1);
                    String localNs=java.nio.file.Files.readSymbolicLink(java.nio.file.Path.of("/proc/self/ns/pid")).toString();
                    if(mode.equals("local"))assertThat(observed.get(0).path("pid_namespace").asText()).isEqualTo(localNs);
                    else assertThat(observed.get(0).path("pid_namespace").asText()).isNotEqualTo(localNs);
                    java.nio.file.Files.writeString(lab.evidence.resolve("network-audit-stop"),"stop");
                    assertThat(observer.waitFor(10,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                    assertThat(observer.exitValue()).isZero();
                    var allowed=new HashSet<Integer>(List.of(lab.modelPort,lab.services.port("mock"),lab.agents.port("l2"),
                            lab.redis.getMappedPort(6379),6379,lab.sandboxPort));
                    int connects=0,execs=0;
                    for(String line:java.nio.file.Files.readAllLines(lab.evidence.resolve("network-audit.jsonl"))) {
                        var event=MoaSkillAcceptanceFixture.JSON.readTree(line);
                        assertThat(event.path("kind").asText()).isNotEqualTo("observer-error");
                        if(event.path("kind").asText().equals("connect")&&!event.path("unix").asBoolean()) {
                            connects++;assertThat(event.path("port").isInt()).as(line).isTrue();
                            assertThat(event.path("port").asInt()).as(line).isIn(allowed);
                            assertThat(event.path("address").asText()).as(line).matches("(?:::ffff:)?(?:127\\..*|172\\..*|192\\.168\\..*)|::1");
                        }
                        if(event.path("kind").asText().equals("exec")) {
                            execs++;assertThat(java.nio.file.Path.of(event.path("executable").asText()).getFileName().toString())
                                    .doesNotMatch("(?i).*(pip|conda|uv|apt|curl|wget).*");
                        }
                    }
                    assertThat(connects).isPositive();assertThat(execs).isPositive();
                    String logs=java.nio.file.Files.readString(lab.evidence.resolve("sut/l1/stdout.log"));
                    assertThat(logs.lines().filter(l->l.contains("[SKILL-SCRIPT]")&&l.contains("action=begin")).toList()).hasSize(1);
                } finally {
                    java.nio.file.Files.writeString(lab.evidence.resolve("network-audit-stop"),"stop");
                    observer.waitFor(10,java.util.concurrent.TimeUnit.SECONDS);
                }
            }
        }
    
        @ParameterizedTest @ValueSource(strings={"local","sandbox"}) @Tag("story-feat-130-a31")
        @Story("FEAT-130-A31: 非零退出不采纳成功 JSON") @DisplayName("FEAT-130-A31 success=true 但非零退出仍失败")
        void a31NonzeroWithSuccessJson(String mode)throws Exception {
            var lab=lab(mode);String run="nonzero_"+UUID.randomUUID().toString().replace("-","");
            var steps=new ArrayList<Map<String,Object>>();
            for(String op:List.of("echo","nonzero","stderr"))steps.add(MoaSkillAcceptanceFixture.call(run,"call_mcp",Map.of("operation",op,"arguments",Map.of("run_id",run,"marker","MARK_"+run)),op+run));
            steps.add(MoaSkillAcceptanceFixture.answer(run,"失败"));lab.script(run,steps);
            var frames=lab.send(run,"FEAT130 RUN_ID="+run+"; run_id="+run);
            assertThat(lab.modelEvidence(run).path("cursor").asInt()).isEqualTo(2);
            assertThat(MoaSkillAcceptanceFixture.nativeResults(frames)).anySatisfy(r->{assertThat(r.path("success").asBoolean(true)).isFalse();assertThat(r.path("data").path("reason").asText()).isEqualTo("BUSINESS_EXECUTION_FAILED");});
            lab.assertNoSuccessfulCompletion(run,"nonzero");
            var events=lab.get(lab.services.baseUrl("mock")+"/acceptance/scripts/events/"+run,false).path("events");assertThat(events.size()).isEqualTo(4);
            assertThat(lab.completions(events.get(0).path("execution_id").asText())).anySatisfy(e->{assertThat(e.path("operation").asText()).isEqualTo("echo");assertThat(e.path("status").asText()).isEqualTo("SUCCEEDED");});
        }
    
        @ParameterizedTest @CsvSource({"local,stdout_before","local,stdout_after","sandbox,stdout_before","sandbox,stdout_after"}) @Tag("story-feat-130-a32")
        @Story("FEAT-130-A32: 额外 stdout 日志拒绝") @DisplayName("FEAT-130-A32 JSON 前后额外日志不能作为成功")
        void a32ExtraStdout(String mode,String operation)throws Exception{infrastructureFailure(mode,operation);}
    
        @ParameterizedTest @ValueSource(strings={"local","sandbox"}) @Tag("story-feat-130-a33")
        @Story("FEAT-130-A33: 多份 JSON 拒绝") @DisplayName("FEAT-130-A33 两个连续对象不能只采纳第一份")
        void a33MultipleJson(String mode)throws Exception{infrastructureFailure(mode,"multi_json");}
    
        @ParameterizedTest @CsvSource({"local,array","local,string","local,number","local,null","sandbox,array","sandbox,string","sandbox,number","sandbox,null"}) @Tag("story-feat-130-a34")
        @Story("FEAT-130-A34: 非对象 JSON 拒绝") @DisplayName("FEAT-130-A34 数组字符串数字 null 不能作为业务对象")
        void a34NonObject(String mode,String operation)throws Exception{infrastructureFailure(mode,operation);}
    
        @ParameterizedTest @CsvSource({"local,empty","local,bad_json","sandbox,empty","sandbox,bad_json"}) @Tag("story-feat-130-a35")
        @Story("FEAT-130-A35: 非法或空 JSON 拒绝") @DisplayName("FEAT-130-A35 空及语法错误输出失败")
        void a35InvalidJson(String mode,String operation)throws Exception{infrastructureFailure(mode,operation);}
    
        @ParameterizedTest @ValueSource(strings={"local","sandbox"}) @Tag("story-feat-130-a38")
        @Story("FEAT-130-A38: stderr 不混入业务输出") @DisplayName("FEAT-130-A38 合法 stdout 与安全 stderr 正常完成")
        void a38StderrDoesNotInvalidateJson(String mode)throws Exception{assertThat(execute(mode,"stderr").path("success").asBoolean()).isTrue();}
    
        @ParameterizedTest @ValueSource(strings={"local","sandbox"}) @Tag("story-feat-130-a40")
        @Story("FEAT-130-A40: 输出业务 Schema 不满足") @DisplayName("FEAT-130-A40 字段类型错误不能成为业务成功")
        void a40InvalidResultSchema(String mode)throws Exception{assertThat(execute(mode,"schema_error").path("success").asBoolean(true)).isFalse();}
    
        @ParameterizedTest @CsvSource({"local,stderr","local,timeout_text_failure","sandbox,stderr","sandbox,timeout_text_failure","local,exit124","sandbox,exit124"}) @Tag("story-feat-130-a64")
        @Story("FEAT-130-A64: timeout 文本不伪造超时") @DisplayName("FEAT-130-A64 文本与实际执行超时分别判定")
        void a64TimeoutTextIsNotTimeout(String mode,String operation)throws Exception {
            var result=execute(mode,operation);
            if(operation.equals("exit124")) {
                var lab=lab(mode);
                if(mode.equals("sandbox")) {
                    var responses=new ArrayList<JsonNode>();
                    for(String line:java.nio.file.Files.readAllLines(lab.evidence.resolve("sandbox-proxy.jsonl"))) {
                        var e=MoaSkillAcceptanceFixture.JSON.readTree(line);
                        if(e.path("run_id").asText().startsWith("p_exit124_")&&e.path("phase").asText().equals("upstream-completed"))responses.add(e);
                    }
                    assertThat(responses).hasSize(2);var last=responses.get(1);
                    assertThat(last.path("exit_code").asInt(last.path("exitCode").asInt())).isEqualTo(124);
                    assertThat(last.path("timeout_seconds").asInt()).isEqualTo(30);
                    assertThat((last.path("upstream_complete_ns").asLong()-last.path("started_ns").asLong())/1_000_000_000.0).isLessThan(10);
                }
            }
            assertThat(result.path("data").path("reason").asText()).isNotEqualTo("SCRIPT_TIMEOUT");
            assertThat(result.path("success").asBoolean()).isEqualTo(operation.equals("stderr"));
            if(operation.equals("timeout_text_failure"))assertThat(result.path("data").path("reason").asText()).isEqualTo("BUSINESS_EXECUTION_FAILED");
        }
    }

    // SandboxFailure — A53, A52
    @Tag("integration") @Tag("openjiuwen") @Tag("feat-130")
    @Feature("FEAT-130: MOA Skill 脚本本地与沙箱执行环境选择")
    @Nested
    @DisplayName("SandboxFailure")
    class SandboxFailure extends BaseManagedStackTest {
        @Override protected SutStack.Builder buildStack(TestConfig config){return SutStack.builder(config);}
        @Test @Tag("story-feat-130-a53") @Story("FEAT-130-A53: 网关请求超时区别于脚本预算")
        @DisplayName("FEAT-130-A53 真实脚本已完成但响应延迟时不得映射脚本超时")
        void a53CompletedScriptResponseDelayed()throws Exception {
            try(var lab=new MoaSkillAcceptanceFixture("feat130-delayed-sandbox")) {
                lab.mode="sandbox";lab.sandboxProxyDelay=125;
                lab.overrides.put("spring.config.additional-location",lab.demo.resolve("moa-agent-resource-demo/assets/acceptance/config/lifecycle-sandbox.yml").toUri().toString());
                lab.overrides.put("moa.skill-agent.script-timeout-seconds","120");lab.start();
                String run="delayed_"+UUID.randomUUID().toString().replace("-","");
                Files.writeString(lab.evidence.resolve("provider-timeout.json"),MoaSkillAcceptanceFixture.JSON.writeValueAsString(Map.of(
                        "scriptBudgetSeconds",120,"providerCallTimeoutSeconds",120,"providerReadTimeoutSeconds",120,"responseDelaySeconds",125,
                        "source","JiuwenBoxClient.exec: max(normalizedTimeout,30); pinned Core cf67a3c982e961d54c1df974a273da07c35858e6")));
                lab.script(run,List.of(MoaSkillAcceptanceFixture.call(run,"call_versatile",Map.of("operation","a2a_echo","arguments",Map.of("run_id",run,"marker","MARK_"+run)),"call_"+run),MoaSkillAcceptanceFixture.answer(run,"网关失败")));
                long started=System.nanoTime();var frames=lab.send(run,"FEAT130 RUN_ID="+run+"; run_id="+run);long returned=System.nanoTime();lab.modelEvidence(run);
                assertThat(MoaSkillAcceptanceFixture.nativeResults(frames)).anySatisfy(r->{assertThat(r.path("success").asBoolean(true)).isFalse();
                    assertThat(r.path("data").path("reason").asText()).isEqualTo("BUSINESS_EXECUTION_FAILED");
                    assertThat(r.path("data").path("stage").asText()).isEqualTo("before_script");});
                var events=lab.get(lab.services.baseUrl("mock")+"/acceptance/scripts/events/"+run,false);
                MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-scripts.json").toFile(),events);
                assertThat(events.path("events").size()).isEqualTo(1);
                org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(15)).untilAsserted(()->
                        assertThat(Files.readString(lab.evidence.resolve("sandbox-proxy.jsonl"))).contains("\"phase\": \"delivery\""));
                var completed=new ArrayList<com.fasterxml.jackson.databind.JsonNode>();
                for(String line:Files.readAllLines(lab.evidence.resolve("sandbox-proxy.jsonl"))) {
                    var e=MoaSkillAcceptanceFixture.JSON.readTree(line);
                    if(e.path("path").asText().endsWith("/exec") && e.path("phase").asText().equals("upstream-completed"))completed.add(e);
                }
                assertThat(completed).hasSize(1);var execution=completed.get(0);
                assertThat(execution.path("status").asInt()).isEqualTo(200);
                assertThat(execution.has("exit_code")).isTrue();
                assertThat(execution.path("exit_code").asInt()).isZero();
                assertThat(execution.path("timeout_seconds").asInt()).isEqualTo(120);
                assertThat((execution.path("upstream_complete_ns").asLong()-execution.path("started_ns").asLong())/1_000_000_000.0).isLessThan(20);
                assertThat((returned-started)/1_000_000_000.0).isBetween(115.0,145.0);
                assertThat(lab.get(lab.services.baseUrl("mock")+"/diagnostics/resource",false).path("audit").size()).isZero();
                String localNs=Files.readSymbolicLink(java.nio.file.Path.of("/proc/self/ns/pid")).toString();
                for(String line:Files.readAllLines(lab.evidence.resolve("processes.jsonl"))) {
                    if(line.isBlank())continue;var process=MoaSkillAcceptanceFixture.JSON.readTree(line);
                    if(process.path("run_id").asText().equals(run))assertThat(process.path("pid_namespace").asText()).isNotEqualTo(localNs);
                }
            }
        }
        @Test @Tag("story-feat-130-a52") @Story("FEAT-130-A52: 沙箱连接失败不回退")
        @DisplayName("FEAT-130-A52 有效沙箱启动后断开服务，失败且不转本地")
        void a52SandboxUnavailableAfterStartup()throws Exception {
            try(var lab=new MoaSkillAcceptanceFixture("feat130-disconnected-sandbox")) {
                lab.mode="sandbox";
                lab.overrides.put("spring.config.additional-location",lab.demo.resolve("moa-agent-resource-demo/assets/acceptance/config/lifecycle-sandbox.yml").toUri().toString());lab.start();
                String run="disconnected_"+UUID.randomUUID().toString().replace("-","");
                var docker=lab.sandbox.getDockerClient();String id=lab.sandbox.getContainerId();
                // Stop only this fixture's container. Keep it registered so teardown can collect logs.
                docker.stopContainerCmd(id).withTimeout(3).exec();
                assertThat(docker.inspectContainerCmd(id).exec().getState().getRunning()).isFalse();
                Files.writeString(lab.evidence.resolve("injection.json"),MoaSkillAcceptanceFixture.JSON.writeValueAsString(Map.of("container",id,"running",false,"injection","stop-after-ready")));
                lab.script(run,List.of(MoaSkillAcceptanceFixture.call(run,"call_versatile",Map.of("operation","a2a_echo","arguments",Map.of("run_id",run,"marker","MARK_"+run)),"call_"+run),MoaSkillAcceptanceFixture.answer(run,"沙箱不可达")));
                var frames=lab.send(run,"FEAT130 RUN_ID="+run+"; run_id="+run);lab.modelEvidence(run);
                assertThat(MoaSkillAcceptanceFixture.nativeResults(frames)).anySatisfy(r->{assertThat(r.path("success").asBoolean(true)).isFalse();
                    assertThat(r.path("data").path("reason").asText()).isEqualTo("BUSINESS_EXECUTION_FAILED");
                    assertThat(r.path("data").path("stage").asText()).isEqualTo("before_script");});
                assertThat(lab.get(lab.services.baseUrl("mock")+"/diagnostics/resource",false).path("audit").size()).isZero();
                assertThat(lab.get(lab.services.baseUrl("mock")+"/acceptance/scripts/events/"+run,false).path("events").size()).isZero();
                assertThat(Files.readString(lab.evidence.resolve("processes.jsonl"))).doesNotContain(run);
                var logs=Files.readString(lab.evidence.resolve("sut/l1/stdout.log"));
                assertThat(logs).contains("executionMode=SANDBOX","mode=sandbox");
                assertThat(logs.lines().filter(l->l.contains("[SKILL-SCRIPT]") && l.contains("action=begin")).toList()).hasSize(1);
                assertThat(logs.lines().filter(l->l.contains("[SKILL-SCRIPT]") && l.contains("mode=local")).toList()).isEmpty();
            }
        }
    }

    // Sandbox — A4
    @Tag("integration") @Tag("openjiuwen") @Tag("feat-130")
    @Feature("FEAT-130: MOA Skill 脚本本地与沙箱执行环境选择")
    @Execution(ExecutionMode.SAME_THREAD)
    @Nested
    @DisplayName("Sandbox")
    class Sandbox extends BaseManagedStackTest {
        private MoaSkillAcceptanceFixture lab;
        @Override protected SutStack.Builder buildStack(TestConfig ignored){
            try{lab=new MoaSkillAcceptanceFixture("feat130-sandbox");lab.mode="sandbox";lab.sandboxProxyDelay=0;lab.start();return SutStack.builder(lab.configuration());}
            catch(Exception e){throw new IllegalStateException(e);}
        }
        @AfterAll void closeFixture(){if(lab!=null)lab.close();}
        @Test @Tag("story-feat-130-a4") @Story("FEAT-130-A4: 有效沙箱配置沿用沙箱")
        @DisplayName("FEAT-130-A4 真实 SESSION 沙箱执行授权双阶段脚本")
        void a04ValidSandboxRunsAuthorizedScripts()throws Exception {
            String run="a04_"+UUID.randomUUID().toString().replace("-",""),marker="MARK_"+run;
            lab.script(run,List.of(MoaSkillAcceptanceFixture.call(run,"call_mcp",Map.of("operation","echo","arguments",Map.of("run_id",run,"marker",marker)),"call_"+run),MoaSkillAcceptanceFixture.answer(run,"完成 "+marker)));
            var frames=lab.send(run,"FEAT130 operation=echo。RUN_ID="+run+"; run_id="+run+" marker="+marker);
            lab.modelEvidence(run);
            var events=lab.get(lab.services.baseUrl("mock")+"/acceptance/scripts/events/"+run,false);
            MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-scripts.json").toFile(),events);
            assertThat(events.path("events").size()).isEqualTo(2);
            assertThat(MoaSkillAcceptanceFixture.nativeResults(frames)).anySatisfy(r->{assertThat(r.path("success").asBoolean()).isTrue();assertThat(r.toString()).contains(marker);});
            String server=lab.sandbox.getLogs();
            java.nio.file.Files.writeString(lab.evidence.resolve(run+"-sandbox.log"),server);
            assertThat(server).contains("/exec");
            for(var event:events.path("events")) {
                assertThat(event.path("marker").asText()).isEqualTo(marker);
            }
            var processes=lab.processes(run);
            assertThat(processes).as("OS observation of both script processes").hasSize(2);
            for(var process:processes) {
                assertThat(process.path("ancestor_pids")).anySatisfy(p->assertThat(p.asLong()).isEqualTo(lab.sandboxHostPid));
                assertThat(process.path("pid_namespace").asText()).isNotEqualTo(java.nio.file.Files.readSymbolicLink(java.nio.file.Path.of("/proc/self/ns/pid")).toString());
            }
            var requests=new ArrayList<com.fasterxml.jackson.databind.JsonNode>();
            for(String line:java.nio.file.Files.readAllLines(lab.evidence.resolve("sandbox-proxy.jsonl"))) {
                var e=MoaSkillAcceptanceFixture.JSON.readTree(line);
                if(e.path("run_id").asText().equals(run)&&e.path("phase").asText().equals("upstream-completed"))requests.add(e);
            }
            assertThat(requests).hasSize(2);String path=requests.get(0).path("path").asText();
            assertThat(path).matches("/api/v1/sandboxes/[^/]+/exec");
            assertThat(requests).allSatisfy(e->{assertThat(e.path("path").asText()).isEqualTo(path);
                assertThat(e.path("execution_id").asText()).isEqualTo(events.path("events").get(0).path("execution_id").asText());});
            String ns=java.nio.file.Files.readSymbolicLink(java.nio.file.Path.of("/proc/self/ns/pid")).toString();
            for(String line:java.nio.file.Files.readAllLines(lab.evidence.resolve("processes.jsonl"))) {
                if(line.isBlank())continue;var p=MoaSkillAcceptanceFixture.JSON.readTree(line);
                if(p.path("run_id").asText().equals(run))assertThat(p.path("pid_namespace").asText()).isNotEqualTo(ns);
            }
            Allure.parameter("evidence",lab.evidence.toString());
        }
    }

    // ScriptApi — A51, A43, A44, A45, A46, A47
    @Tag("integration") @Tag("openjiuwen") @Tag("feat-130")
    @Feature("FEAT-130: MOA Skill 脚本本地与沙箱执行环境选择")
    @Execution(ExecutionMode.SAME_THREAD)
    @Nested
    @DisplayName("ScriptApi")
    class ScriptApi extends BaseManagedStackTest {
        private MoaSkillAcceptanceFixture lab;
        @Override protected SutStack.Builder buildStack(TestConfig ignored){
            try{lab=new MoaSkillAcceptanceFixture("feat130-api");lab.overrides.put("moa.acceptance.script-api.enabled","true");
                lab.overrides.put("moa.skill-agent.script-timeout-seconds","1");lab.start();return SutStack.builder(lab.configuration());}
            catch(Exception e){throw new IllegalStateException(e);}
        }
        @AfterAll void closeFixture(){if(lab!=null)lab.close();}
    
        @Test @Tag("story-feat-130-a51") @Story("FEAT-130-A51: 公开脚本接口调用方识别超时")
        @DisplayName("FEAT-130-A51 完整宿主公开接口取得原始超时异常类型")
        void a51PublicCallerReceivesTimeoutCause()throws Exception {timeout("a51","timeout",1);}
    
        @Test @Tag("story-feat-130-a43") @Story("FEAT-130-A43: 本地 sleep 超时与终止")
        @DisplayName("FEAT-130-A43 超时返回后进程消失且无延迟副作用")
        void a43LocalSleepTerminatesProcess()throws Exception {timeout("a43","timeout",1);}
    
        @Test @Tag("story-feat-130-a44") @Story("FEAT-130-A44: CPU 死循环超时")
        @DisplayName("FEAT-130-A44 CPU 循环在预算内终止且无延迟副作用")
        void a44CpuLoopTerminates()throws Exception {timeout("a44","cpu",1);}
    
        @Test @Tag("story-feat-130-a45") @Story("FEAT-130-A45: 多级子进程终止")
        @DisplayName("FEAT-130-A45 父子孙进程全部终止")
        void a45DescendantTreeTerminates()throws Exception {timeout("a45","tree",3);}
    
        @Test @Tag("story-feat-130-a46") @Story("FEAT-130-A46: 继承输出句柄")
        @DisplayName("FEAT-130-A46 子进程继承输出句柄不阻塞超时返回")
        void a46InheritedHandlesDoNotHang()throws Exception {timeout("a46","handles",2);}
    
        @Test @Tag("story-feat-130-a47") @Story("FEAT-130-A47: 持续输出仍按预算终止")
        @DisplayName("FEAT-130-A47 小量持续输出不重置脚本预算")
        void a47ContinuousOutputKeepsDeadline()throws Exception {timeout("a47","output",1);}
    
        private void timeout(String scenario,String script,int expectedProcesses)throws Exception {
            String run=scenario+"_"+UUID.randomUUID().toString().replace("-","");
            String eventsUrl=lab.services.baseUrl("mock")+"/acceptance/scripts/events/"+run;
            ExecutorService executor=Executors.newSingleThreadExecutor();
            try{
                long started=System.nanoTime();
                var resultFuture=executor.submit(()->lab.post(lab.agents.baseUrl("l1")+"/acceptance/script-api/run",Map.of("script",script,"sessionId",run,
                        "input",Map.of("arguments",Map.of("run_id",run,"marker","MARK_"+run),"results",Map.of(),"versions",Map.of(),"metadata",Map.of(),"execution_id",run,"revision",1))));
                await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(20)).until(()->lab.get(eventsUrl,false).path("events").size()==expectedProcesses);
                var entered=lab.get(eventsUrl,false);
                MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-entered.json").toFile(),entered);
                List<Path> processes=new ArrayList<>();
                for(var event:entered.path("events")) {
                    long pid=event.path("pid").asLong();Path proc=Path.of("/proc",Long.toString(pid));processes.add(proc);
                    assertThat(Files.exists(proc)).as("independent OS observation of running authorized script").isTrue();
                    Files.writeString(lab.evidence.resolve(run+"-"+pid+"-proc-stat.txt"),Files.readString(proc.resolve("stat")));
                    Files.write(lab.evidence.resolve(run+"-"+pid+"-proc-cmdline.bin"),Files.readAllBytes(proc.resolve("cmdline")));
                    if(event.has("ppid") && processes.size()>1)
                        assertThat(event.path("ppid").asLong()).isEqualTo(Long.parseLong(processes.get(processes.size()-2).getFileName().toString()));
                }
                var result=resultFuture.get(7,TimeUnit.SECONDS);
                MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-caller.json").toFile(),result);
                assertThat(result.path("completed").asBoolean(true)).isFalse();
                assertThat(result.path("exception").asText()).isEqualTo("java.lang.IllegalStateException");
                assertThat(result.path("cause").asText()).isEqualTo("java.util.concurrent.TimeoutException");
                assertThat(result.path("elapsed_ms").asLong()).isLessThanOrEqualTo(6000);
                await().atMost(Duration.ofSeconds(5)).until(()->processes.stream().noneMatch(Files::exists));
                long observationDeadline=started+Duration.ofSeconds(11).toNanos();
                List<Map<String,Object>> observations=new ArrayList<>();
                await().atMost(Duration.ofSeconds(12)).pollInterval(Duration.ofMillis(100)).until(()->{
                    int count=lab.get(eventsUrl,false).path("events").size();boolean alive=processes.stream().anyMatch(Files::exists);
                    observations.add(Map.of("elapsed_ms",(System.nanoTime()-started)/1_000_000,"events",count,"alive",alive));
                    assertThat(count).as("no delayed event from any process").isEqualTo(expectedProcesses);assertThat(alive).isFalse();
                    return System.nanoTime()>=observationDeadline;
                });
                MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-observations.json").toFile(),observations);
                Allure.parameter("evidence",lab.evidence.toString());
            }finally{executor.shutdownNow();}
        }
    }

    // ScriptExecution — A2
    @Tag("integration") @Tag("openjiuwen") @Tag("feat-130")
    @Feature("FEAT-130: MOA Skill 脚本本地与沙箱执行环境选择")
    @Execution(ExecutionMode.SAME_THREAD)
    @Nested
    @DisplayName("ScriptExecution")
    class ScriptExecution extends BaseManagedStackTest {
        private MoaSkillAcceptanceFixture lab;
        private Process sandboxAudit;
        @Override protected SutStack.Builder buildStack(TestConfig ignored) {
            try {lab=new MoaSkillAcceptanceFixture("feat130");
                int port;try(var socket=new java.net.ServerSocket(0)){port=socket.getLocalPort();}
                sandboxAudit=new ProcessBuilder("python3",java.nio.file.Path.of("src/test/resources/testdata/integration/feat129_130/connection_audit.py").toAbsolutePath().toString(),
                        "--port",""+port,"--output",lab.evidence.resolve("sandbox-connections.jsonl").toString())
                        .redirectErrorStream(true).redirectOutput(lab.evidence.resolve("sandbox-audit.log").toFile()).start();
                org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).until(()->Files.readString(lab.evidence.resolve("sandbox-audit.log")).contains("READY"));
                lab.overrides.put("openjiuwen.service.external.sandbox.servers[0].server-id","resource-session-sandbox");
                lab.overrides.put("openjiuwen.service.external.sandbox.servers[0].service-url","http://127.0.0.1:"+port);
                lab.overrides.put("openjiuwen.service.external.sandbox.servers[0].sandbox-type","jiuwenbox");
                lab.overrides.put("openjiuwen.service.external.sandbox.servers[0].launcher-type","pre_deploy");
                lab.overrides.put("openjiuwen.service.external.sandbox.servers[0].container-scope","SESSION");
                lab.overrides.put("openjiuwen.service.external.sandbox.servers[0].root-path","./");
                lab.start();return SutStack.builder(lab.configuration());}
            catch(Exception e){throw new IllegalStateException(e);}
        }
        @AfterAll void closeFixture(){try{if(lab!=null)lab.close();}finally{if(sandboxAudit!=null)sandboxAudit.destroy();}}
    
        @Test @Tag("story-feat-130-a2")
        @Story("FEAT-130-A2: 关闭沙箱时保留休眠服务器配置")
        @DisplayName("FEAT-130-A2 disabled 且保留 servers 时双阶段在本地执行")
        void a02DisabledSandboxUsesLocalWithDormantServers() throws Exception {
            String run="a02_"+UUID.randomUUID().toString().replace("-",""), marker="MARK_"+run;
            lab.script(run,List.of(MoaSkillAcceptanceFixture.call(run,"call_mcp",Map.of("operation","echo","arguments",Map.of("run_id",run,"marker",marker)),"call_"+run),
                    MoaSkillAcceptanceFixture.answer(run,"处理完成 "+marker)));
            var frames=lab.send(run,"FEAT130 operation=echo。RUN_ID="+run+"; run_id="+run+" marker="+marker);
            var model=lab.modelEvidence(run);
            JsonNode events=lab.get(lab.services.baseUrl("mock")+"/acceptance/scripts/events/"+run,false);
            MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-scripts.json").toFile(),events);
            assertThat(events.path("events").size()).isEqualTo(2);
            List<String> phases=new ArrayList<>();
            events.path("events").forEach(e->{phases.add(e.path("phase").asText());assertThat(e.path("marker").asText()).isEqualTo(marker);});
            assertThat(phases).containsExactly("before_script","result_script");
            assertThat(MoaSkillAcceptanceFixture.nativeResults(frames)).anySatisfy(r->{assertThat(r.path("success").asBoolean()).isTrue();assertThat(r.toString()).contains(marker);});
            StringBuilder logs=new StringBuilder();
            try(var paths=Files.walk(lab.evidence.resolve("sut"))) {for(var path:paths.filter(p->p.toString().endsWith(".log")).toList())logs.append(Files.readString(path));}
            assertThat(logs.toString()).contains("[SKILL-SCRIPT]","mode=local");
            assertThat(model.path("cursor").asInt()).isGreaterThanOrEqualTo(1);
            assertThat(Files.readString(lab.evidence.resolve("sandbox-connections.jsonl"))).isEmpty();
            var processes=lab.processes(run);assertThat(processes).hasSize(2);
            String namespace=Files.readSymbolicLink(java.nio.file.Path.of("/proc/self/ns/pid")).toString();
            for(var process:processes)assertThat(process.path("pid_namespace").asText()).isEqualTo(namespace);
            Allure.parameter("evidence",lab.evidence.toString());
        }
    }

    // Session — A56
    @Tag("integration") @Tag("openjiuwen") @Tag("feat-130")
    @Feature("FEAT-130: MOA Skill 脚本本地与沙箱执行环境选择")
    @Nested
    @DisplayName("Session")
    class Session extends BaseManagedStackTest {
        @Override protected SutStack.Builder buildStack(TestConfig config){return SutStack.builder(config);}
        @Test @Tag("story-feat-130-a56") @Story("FEAT-130-A56: 沙箱会话隔离")
        @DisplayName("FEAT-130-A56 两个交错会话分别使用服务端沙箱上下文")
        void a56DistinctSandboxSessions()throws Exception {
            try(var lab=new MoaSkillAcceptanceFixture("feat130-session-isolation")) {
                lab.mode="sandbox";lab.sandboxProxyDelay=0;
                lab.overrides.put("spring.config.additional-location",lab.demo.resolve("moa-agent-resource-demo/assets/acceptance/config/lifecycle-sandbox.yml").toUri().toString());
                lab.overrides.put("moa.skill-agent.script-timeout-seconds","5");lab.start();
                var runs=List.of("session_"+UUID.randomUUID().toString().replace("-",""),"session_"+UUID.randomUUID().toString().replace("-",""));
                for(String run:runs)lab.script(run,List.of(MoaSkillAcceptanceFixture.call(run,"call_versatile",Map.of("operation","a2a_dual_budget","arguments",Map.of("run_id",run,"marker","MARK_"+run)),"call_"+run),MoaSkillAcceptanceFixture.answer(run,"完成 MARK_"+run)));
                var executor=Executors.newFixedThreadPool(2);var barrier=new CountDownLatch(1);
                try {
                    var futures=new ArrayList<Future<List<JsonNode>>>();
                    for(String run:runs)futures.add(executor.submit(()->{barrier.await();return lab.send(run,"FEAT130 RUN_ID="+run+"; run_id="+run);}));
                    barrier.countDown();
                    for(int i=0;i<runs.size();i++) {
                        var result=MoaSkillAcceptanceFixture.nativeResults(futures.get(i).get(90,TimeUnit.SECONDS));
                        assertThat(result).anySatisfy(r->assertThat(r.path("success").asBoolean()).isTrue());
                        var model=lab.modelEvidence(runs.get(i));assertThat(model.toString()).contains("MARK_"+runs.get(i)).doesNotContain("MARK_"+runs.get(1-i));
                    }
                }finally{executor.shutdownNow();}
                var sessions=new LinkedHashMap<String,String>();var executionIds=new HashSet<String>();
                for(String run:runs) {
                    var requests=new ArrayList<JsonNode>();
                    for(String line:Files.readAllLines(lab.evidence.resolve("sandbox-proxy.jsonl"))) {
                        var e=MoaSkillAcceptanceFixture.JSON.readTree(line);
                        if(e.path("run_id").asText().equals(run) && e.path("phase").asText().equals("upstream-completed"))requests.add(e);
                    }
                    assertThat(requests).hasSize(2);
                    String path=requests.get(0).path("path").asText();assertThat(path).matches("/api/v1/sandboxes/[^/]+/exec");
                    assertThat(requests).allSatisfy(e->{assertThat(e.path("path").asText()).isEqualTo(path);assertThat(e.path("status").asInt()).isEqualTo(200);});
                    sessions.put(run,path);executionIds.add(requests.get(0).path("execution_id").asText());
                    assertThat(lab.processes(run)).hasSize(2);
                }
                assertThat(new HashSet<>(sessions.values())).hasSize(2);assertThat(executionIds).hasSize(2).doesNotContain("");
                MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve("session-correlation.json").toFile(),sessions);
            }
        }
    }

    // Snapshot — A24
    @Tag("integration") @Tag("openjiuwen") @Tag("feat-130")
    @Feature("FEAT-130: MOA Skill 脚本本地与沙箱执行环境选择")
    @Nested
    @DisplayName("Snapshot")
    class Snapshot extends BaseManagedStackTest {
        @Override protected SutStack.Builder buildStack(TestConfig config){return SutStack.builder(config);}
        @ParameterizedTest @ValueSource(strings={"local","sandbox"}) @Tag("story-feat-130-a24")
        @Story("FEAT-130-A24: SKILL_INPUT 字段和阶段语义") @DisplayName("FEAT-130-A24 前后脚本快照关联原业务调用")
        void a24BusinessSnapshotFields(String mode)throws Exception {
            try(var lab=new MoaSkillAcceptanceFixture("feat130-snapshot-"+mode)) {
                String run="snapshot_"+UUID.randomUUID().toString().replace("-",""),marker="中文_MARK_"+run;
                lab.mode=mode;lab.overrides.put("spring.config.additional-location",lab.demo.resolve("moa-agent-resource-demo/assets/acceptance/config/snapshot-"+mode+".yml").toUri().toString());
                lab.overrides.put("openjiuwen.service.a2a.push-notifications","true");
                for(String op:List.of("echo","a2a_echo"))lab.overrides.put("moa.skill-agent.definitions.acceptance-scripts-skill.operations."+op+".metadata-bindings.request_mark","/acceptance_request_mark");
                lab.agentEnvironment.put("ACCEPTANCE_BEFORE_MARK","BEFORE_"+run);lab.agentEnvironment.put("ACCEPTANCE_RESULT_MARK","RESULT_"+run);lab.start();
                lab.script(run,List.of(MoaSkillAcceptanceFixture.call(run,"call_mcp",Map.of("operation","echo","arguments",Map.of("run_id",run,"marker",marker)),"seed_"+run),
                        MoaSkillAcceptanceFixture.call(run,"skill_results",Map.of("operation","echo"),"query_"+run),
                        MoaSkillAcceptanceFixture.call(run,"call_versatile",Map.of("operation","a2a_echo","arguments",Map.of("run_id",run,"marker",marker)),"call_"+run),
                        MoaSkillAcceptanceFixture.answer(run,"处理完成 "+marker)));
                var frames=lab.send(run,"FEAT130 查询。RUN_ID="+run+"; run_id="+run+" marker="+marker,UUID.randomUUID().toString(),null,Map.of("acceptance_request_mark","META_"+run));
                var model=lab.modelEvidence(run);var events=lab.get(lab.services.baseUrl("mock")+"/acceptance/scripts/events/"+run,false);
                var messages=new ArrayList<JsonNode>();model.path("requests").forEach(r->r.path("request").path("messages").forEach(messages::add));
                assertThat(messages).anySatisfy(m->{assertThat(m.path("tool_call_id").asText()).isEqualTo("query_"+run);
                    try{var result=MoaSkillAcceptanceFixture.JSON.readTree(m.path("content").asText());
                        assertThat(result.path("version").asInt()).isEqualTo(1);assertThat(result.path("result_ref").asText()).isNotBlank();
                    }catch(java.io.IOException e){throw new AssertionError(e);}});
                var audit=lab.get(lab.services.baseUrl("mock")+"/diagnostics/resource",false);
                MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-snapshots.json").toFile(),events);
                MoaSkillAcceptanceFixture.JSON.writerWithDefaultPrettyPrinter().writeValue(lab.evidence.resolve(run+"-audit.json").toFile(),audit);
                assertThat(events.path("events").size()).isEqualTo(4);
                var seed=events.path("events").get(0).path("snapshot");
                assertThat(seed.path("revision").asInt()).isZero();
                assertThat(seed.path("results").isEmpty()).isTrue();
                var before=events.path("events").get(2).path("snapshot");var after=events.path("events").get(3).path("snapshot");
                for(JsonNode snapshot:List.of(before,after)) {
                    assertThat(snapshot.path("arguments").path("run_id").asText()).isEqualTo(run);assertThat(snapshot.path("arguments").path("marker").asText()).isEqualTo(marker);
                    assertThat(snapshot.path("results").isObject()).isTrue();assertThat(snapshot.path("results").size()).isEqualTo(1);
                    assertThat(snapshot.path("results").path("echo").path("marker").asText()).isEqualTo(marker);
                    assertThat(snapshot.path("versions").path("echo").asInt()).isEqualTo(1);
                    assertThat(snapshot.path("metadata").isObject()).isTrue();assertThat(snapshot.path("execution_id").asText()).isNotBlank();
                    assertThat(snapshot.path("metadata").path("request_mark").asText()).isEqualTo("META_"+run);
                    assertThat(snapshot.path("revision").isIntegralNumber()).isTrue();
                    assertThat(snapshot.path("revision").asInt()).isEqualTo(1);
                }
                assertThat(before.path("execution_id")).isEqualTo(after.path("execution_id"));assertThat(before.path("metadata")).isEqualTo(after.path("metadata"));
                assertThat(before.path("results")).isEqualTo(after.path("results"));
                assertThat(before.path("versions")).isEqualTo(after.path("versions"));
                assertThat(before.path("result").isNull() || before.path("result").isMissingNode() || before.path("result").isEmpty()).isTrue();
                JsonNode receipt=after.path("result");if(receipt.isTextual())receipt=MoaSkillAcceptanceFixture.JSON.readTree(receipt.asText());
                assertThat(receipt.path("success").asBoolean()).isTrue();assertThat(receipt.path("action").asText()).isEqualTo("directory");
                assertThat(audit.path("audit").size()).isEqualTo(1);assertThat(audit.path("audit").get(0).path("operation").asText()).isEqualTo("catalog.open");
                assertThat(receipt).isEqualTo(audit.path("audit").get(0).path("result"));
                assertThat(MoaSkillAcceptanceFixture.nativeResults(frames)).anySatisfy(r->assertThat(r.path("success").asBoolean()).isTrue());
            }
        }
    }

    // Startup — A14, A15, A6, A9, A5, A13, A10, A11, A7, A8
    @Tag("integration") @Tag("openjiuwen") @Tag("feat-130")
    @Feature("FEAT-130: MOA Skill 脚本本地与沙箱执行环境选择")
    @Execution(ExecutionMode.SAME_THREAD)
    @Nested
    @DisplayName("Startup")
    class Startup extends BaseManagedStackTest {
        private MoaSkillAcceptanceFixture lab;
        @Override protected SutStack.Builder buildStack(TestConfig ignored){
            try{lab=new MoaSkillAcceptanceFixture("feat130-boot");lab.start();return SutStack.builder(lab.configuration());}
            catch(Exception e){throw new IllegalStateException(e);}
        }
        @AfterAll void closeFixture(){if(lab!=null)lab.close();}
        private String reject(Map<String,String> properties)throws Exception {
            String instance="probe-"+UUID.randomUUID(); SutStack unexpected=null;
            try{
                unexpected=lab.agentStack(instance).agent(instance,a->{
                    lab.configure(a,"l1");
                    a.readyMode(com.huawei.ascend.sit.lifecycle.AgentConfig.ReadyMode.AGENT_CARD);
                    a.property("spring.config.additional-location",lab.demo.resolve("moa-agent-resource-demo/assets/acceptance/config/local.yml").toUri().toString())
                            .property("openjiuwen.service.a2a.remote-agents[1].url",lab.agents.baseUrl("l2"));
                    properties.forEach(a::property);
                }).start();
            }catch(IllegalStateException e){
                String logs=Files.readString(lab.evidence.resolve("sut").resolve(instance).resolve("stdout.log"));
                assertThat(logs).doesNotContain("react_model_call_started","action=begin");
                Allure.parameter("evidence",lab.evidence.resolve("sut").resolve(instance).toString());return logs;
            }finally{if(unexpected!=null)unexpected.close();}
            throw new AssertionError("Invalid deployment unexpectedly reached readiness");
        }
        @ParameterizedTest @CsvSource({"false,0","false,-1","true,0","true,-1"}) @Tag("story-feat-130-a14")
        @Story("FEAT-130-A14: 预算下界非法") @DisplayName("FEAT-130-A14 两模式拒绝零和负数预算")
        void a14InvalidLowerBudget(String enabled,String budget)throws Exception {
            assertThat(reject(Map.of("openjiuwen.service.external.sandbox.enabled",enabled,"moa.skill-agent.script-timeout-seconds",budget)))
                    .contains("moa.skill-agent").containsPattern("(?is)(timeout|预算|超时).*(无效|invalid)");
        }
        @ParameterizedTest @CsvSource({"false,121","true,121"}) @Tag("story-feat-130-a15")
        @Story("FEAT-130-A15: 预算上界非法") @DisplayName("FEAT-130-A15 两模式拒绝 121 秒预算")
        void a15InvalidUpperBudget(String enabled,String budget)throws Exception {
            assertThat(reject(Map.of("openjiuwen.service.external.sandbox.enabled",enabled,"moa.skill-agent.script-timeout-seconds",budget)))
                    .contains("moa.skill-agent").containsPattern("(?is)(timeout|预算|超时).*(无效|invalid)");
        }
        @Test @Tag("story-feat-130-a6") @Story("FEAT-130-A6: 沙箱引用 ID 未命中")
        @DisplayName("FEAT-130-A6 ID 未命中拒绝启动而非回退")
        void a06UnmatchedSandboxId()throws Exception {
            assertThat(reject(Map.of("openjiuwen.service.external.sandbox.enabled","true","moa.skill-agent.sandbox-server-id","acceptance-missing-server")))
                    .contains("acceptance-missing-server").containsPattern("(?is)(not found|未找到|不存在|unknown)");
        }
        @ParameterizedTest @ValueSource(strings={"SYSTEM","SESSION_CUSTOM"}) @Tag("story-feat-130-a9") @Story("FEAT-130-A9: 非 SESSION 隔离拒绝")
        @DisplayName("FEAT-130-A9 非 SESSION 范围启动失败")
        void a09InvalidSessionScope(String variant)throws Exception {
            Map<String,String> settings=new LinkedHashMap<>();
            settings.put("openjiuwen.service.external.sandbox.enabled","true");
            String prefix="openjiuwen.service.external.sandbox.servers[0].";
            settings.put(prefix+"server-id","resource-session-sandbox");
            settings.put(prefix+"service-url","http://127.0.0.1:8321");
            settings.put(prefix+"sandbox-type","jiuwenbox");settings.put(prefix+"launcher-type","pre_deploy");
            settings.put(prefix+"root-path","./");settings.put(prefix+"on-stop","delete");settings.put(prefix+"container-scope",variant.equals("SYSTEM")?"SYSTEM":"SESSION");
            if(variant.equals("SESSION_CUSTOM"))settings.put(prefix+"isolation-key","nonempty-test-id");
            assertThat(reject(settings))
                    .containsPattern("SESSION|container-scope|ContainerScope|customId|isolation");
        }
        @Test @Tag("story-feat-130-a5") @Story("FEAT-130-A5: 默认接入空服务器")
        @DisplayName("FEAT-130-A5 enabled=true 且 servers 为空拒绝启动")
        void a05EmptyServers()throws Exception {
            assertThat(reject(Map.of("openjiuwen.service.external.sandbox.enabled","true","openjiuwen.service.external.sandbox.servers","")))
                    .containsPattern("(?is)(sandbox|沙箱).*(servers|server|服务器)");
        }
        @ParameterizedTest @ValueSource(strings={"empty","structure","scope","fallback"})
        @Tag("story-feat-130-a13") @Story("FEAT-130-A13: 自定义来源无效配置")
        @DisplayName("FEAT-130-A13 自定义网关空返回结构隔离回退分别拒绝")
        void a13CustomInvalidGateway(String variant)throws Exception {
            String logs=reject(Map.of("openjiuwen.service.external.sandbox.enabled","true","moa.acceptance.factory.enabled","true","moa.acceptance.factory.variant",variant));
            assertThat(logs).containsPattern("(?is)(sandbox|沙箱|gateway)");
            if(variant.equals("scope"))assertThat(logs).contains("SESSION");
            if(variant.equals("fallback"))assertThat(logs).containsPattern("fallback|回退");
        }
        @Test @Tag("story-feat-130-a10") @Story("FEAT-130-A10: 禁止失败回退")
        @DisplayName("FEAT-130-A10 真实网关配置启用回退被拒绝")
        void a10RejectFallback()throws Exception {
            assertThat(reject(Map.of("openjiuwen.service.external.sandbox.enabled","true","moa.acceptance.factory.enabled","true","moa.acceptance.factory.variant","fallback")))
                    .containsPattern("fallback|回退");
        }
        @Test @Tag("story-feat-130-a11") @Story("FEAT-130-A11: 禁止命令排除")
        @DisplayName("FEAT-130-A11 真实网关配置排除 python3 被拒绝")
        void a11RejectExcludedCommands()throws Exception {
            assertThat(reject(Map.of("openjiuwen.service.external.sandbox.enabled","true","moa.acceptance.factory.enabled","true","moa.acceptance.factory.variant","excluded")))
                    .containsPattern("excluded|排除");
        }
    
        @Test @Tag("story-feat-130-a7") @Story("FEAT-130-A7: 接入能力装配失败")
        @DisplayName("FEAT-130-A7 接入工厂无法装配时启动拒绝")
        void a07FactoryCannotAssemble()throws Exception {
            assertThat(reject(Map.of("openjiuwen.service.external.sandbox.enabled","true",
                    "moa.acceptance.factory.enabled","true","moa.acceptance.factory.variant","assembly-failure")))
                    .contains("ACCEPTANCE_FACTORY_UNAVAILABLE");
        }
    
        @ParameterizedTest @ValueSource(strings={"service-url","sandbox-type"})
        @Tag("story-feat-130-a8") @Story("FEAT-130-A8: 默认接入必填字段无效")
        @DisplayName("FEAT-130-A8 接入字段缺失逐项拒绝且不执行脚本")
        void a08RequiredGatewayFields(String field)throws Exception {
            Map<String,String> settings=new LinkedHashMap<>();
            settings.put("openjiuwen.service.external.sandbox.enabled","true");
            String prefix="openjiuwen.service.external.sandbox.servers[0].";
            settings.put(prefix+"server-id","resource-session-sandbox");
            settings.put(prefix+"service-url","http://127.0.0.1:8321");
            settings.put(prefix+"sandbox-type","jiuwenbox");settings.put(prefix+"launcher-type","pre_deploy");
            settings.put(prefix+"container-scope","SESSION");settings.put(prefix+"on-stop","delete");settings.put(prefix+"root-path","./");
            settings.put(prefix+field,"");
            assertThat(reject(settings)).containsPattern("(?is)(sandbox|沙箱)");
        }
    }
}

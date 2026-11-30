package com.moaagent.acceptance;

import com.moaagent.agent.rail.MoaAgentRailProvider;
import com.moaagent.runtime.orchestration.MoaRuntimeAutoConfiguration;
import com.moaagent.runtime.skill.NativeSkillConfiguration;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.DeepAgentRail;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Controlled failures in business-owned public lifecycle hooks only. */
@AutoConfiguration(before={NativeSkillConfiguration.class,MoaRuntimeAutoConfiguration.class})
@Profile("l1") @ConditionalOnProperty(name="moa.acceptance.lifecycle.enabled",havingValue="true")
public class AcceptanceLifecycleConfiguration {
    @Bean MoaAgentRailProvider acceptanceLifecycle(
            @Value("${moa.acceptance.lifecycle.variant}") String variant,
            @Value("${RESOURCE_INTENT_URL}") String url,@Value("${RESOURCE_INTENT_TOKEN}") String token) {
        var creates=new AtomicInteger();var initializes=new AtomicInteger();var releases=new AtomicInteger();
        var client=new AcceptanceToolConfiguration.BusinessClient(url,token);
        var releasedId=new java.util.concurrent.atomic.AtomicReference<String>();
        var assemblyId="acceptance-assembly-"+UUID.randomUUID();
        var failAssemblyOnce=new java.util.concurrent.atomic.AtomicBoolean(true);
        return role->{
            if(role!=MoaAgentRailProvider.Role.SKILL)return List.of();
            int generation=creates.incrementAndGet();
            if(variant.equals("assembly")) {
                return List.<AgentRail>of(new AssemblyToolRail(client,assemblyId,generation),
                        new AssemblyBindingFailureRail(failAssemblyOnce));
            }
            String name=variant.equals("generation")?(generation==1?"acceptance_precheck_only":"acceptance_formal_only"):"acceptance_lifecycle_function";
            LoggerFactory.getLogger(getClass()).info("ACCEPTANCE_LIFECYCLE create generation={} tool={} variant={}",generation,name,variant);
            var function=new AcceptanceToolConfiguration.FunctionRail(client,name,true,releasedId.get());
            var hook=new LifecycleHook(variant,generation,initializes,releases,client,name,releasedId);
            return List.<AgentRail>of(function,hook);
        };
    }
    /** Registers through the public tool API; declarations differ on each creation. */
    public static final class AssemblyToolRail extends DeepAgentRail {
        private final com.openjiuwen.core.foundation.tool.Tool tool;
        private final int generation;
        AssemblyToolRail(AcceptanceToolConfiguration.BusinessClient client,String resourceId,int generation) {
            this.generation=generation;
            var card=com.openjiuwen.core.foundation.tool.ToolCard.builder().id(resourceId)
                    .name("acceptance_lifecycle_function").description("Assembly generation "+generation)
                    .inputParams(Map.of("type","object","properties",Map.of(
                            "run_id",Map.of("type","string"),"marker",Map.of("type","string")),
                            "required",List.of("run_id","marker"))).build();
            getToolCards().add(card);
            tool=new com.openjiuwen.core.foundation.tool.function.LocalFunction(card,
                    input->client.invoke(card.getName(),input,"assembly-generation-"+generation));
        }
        @Override public void init(DeepAgent agent) {
            super.init(agent);
            LoggerFactory.getLogger(getClass()).info("ACCEPTANCE_ASSEMBLY attempt generation={} id={} declaration={}",
                    generation,tool.getCard().getId(),tool.getCard().getDescription());
            try { agent.registerHarnessTool(tool); }
            catch(RuntimeException failure) {
                LoggerFactory.getLogger(getClass()).warn("ACCEPTANCE_ASSEMBLY rejected generation={} id={} type={} message={}",
                        generation,tool.getCard().getId(),failure.getClass().getSimpleName(),failure.getMessage());
                throw failure;
            }
            LoggerFactory.getLogger(getClass()).info("ACCEPTANCE_ASSEMBLY registered generation={} id={}",
                    generation,tool.getCard().getId());
        }
        @Override public void uninit(DeepAgent agent) { agent.unregisterHarnessTool(tool);super.uninit(agent); }
    }
    /** Fault at the next public rail binding stage, outside reflective init invocation. */
    public static final class AssemblyBindingFailureRail extends DeepAgentRail {
        private final java.util.concurrent.atomic.AtomicBoolean failOnce;
        AssemblyBindingFailureRail(java.util.concurrent.atomic.AtomicBoolean failOnce) { this.failOnce=failOnce; }
        @Override public void setWorkspace(Object workspace) {
            super.setWorkspace(workspace);
            if(failOnce.compareAndSet(true,false)) {
                LoggerFactory.getLogger(getClass()).warn("SYNTHETIC_FACTORY_BIND_FAILURE phase=rail-context-bind");
                throw new IllegalStateException("SYNTHETIC_FACTORY_BIND_FAILURE");
            }
        }
    }
    public static final class LifecycleHook extends DeepAgentRail {
        private final String variant;
        private final int generation;
        private final AtomicInteger initializes,releases;
        private final AcceptanceToolConfiguration.BusinessClient client;
        private final String name;
        private com.openjiuwen.core.foundation.tool.Tool conflict;
        private final java.util.concurrent.atomic.AtomicReference<String> releasedId;
        private String resourceId;
        LifecycleHook(String variant,int generation,AtomicInteger initializes,AtomicInteger releases,AcceptanceToolConfiguration.BusinessClient client,String name,java.util.concurrent.atomic.AtomicReference<String> releasedId){
            this.variant=variant;this.generation=generation;this.initializes=initializes;this.releases=releases;setPriority(1100);
            this.client=client;this.name=name;this.releasedId=releasedId;
        }
                @Override public void init(DeepAgent agent){
                    super.init(agent);int number=initializes.incrementAndGet();
                    resourceId=agent.getAbilityManager().getTools().get(name).getId();
                    LoggerFactory.getLogger(getClass()).info("ACCEPTANCE_LIFECYCLE resource generation={} id={}",generation,resourceId);
                    LoggerFactory.getLogger(getClass()).info("ACCEPTANCE_LIFECYCLE init number={} generation={}",number,generation);
                    if(variant.equals("binding")&&number==1) {
                        var card=com.openjiuwen.core.foundation.tool.ToolCard.builder().name(name).description("Independent pre-existing binding")
                                .inputParams(Map.of("type","object","properties",Map.of())).build();
                        conflict=new com.openjiuwen.core.foundation.tool.function.LocalFunction(card,input->client.invoke("acceptance_resource_fallback",input,"conflict"));
                        agent.registerHarnessTool(conflict);
                        agent.getAbilityManager().remove(name);
                        agent.getAbilityManager().add(card);
                        LoggerFactory.getLogger(getClass()).info("ACCEPTANCE_LIFECYCLE binding collision tool={}",name);
                    }
                }
                @Override public void uninit(DeepAgent agent){
                    int number=releases.incrementAndGet();
                    releasedId.compareAndSet(null,resourceId);
                    LoggerFactory.getLogger(getClass()).info("ACCEPTANCE_LIFECYCLE release number={} generation={}",number,generation);
                    super.uninit(agent);
                    if(conflict!=null)agent.unregisterHarnessTool(conflict);
                    if(variant.equals("release")&&number==1)throw new IllegalStateException("SYNTHETIC_RELEASE_FAILURE");
                }
    }
}

package com.moaagent.acceptance;

import com.moaagent.agent.rail.*;
import com.moaagent.agent.skill.*;
import com.moaagent.agent.interaction.narration.*;
import com.moaagent.agent.routing.context.DefaultModelContextContributor;
import com.moaagent.runtime.skill.*;
import com.moaagent.runtime.orchestration.*;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.app.config.llm.LlmConfigResolver;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BiFunction;

/** Business-owned delegate uses the documented factory and name checks. */
@AutoConfiguration(before=NativeSkillConfiguration.class)
@Profile("l1") @ConditionalOnProperty(name="moa.acceptance.custom-delegate",havingValue="true")
public class AcceptanceCustomDelegateConfiguration {
    @Bean LocalSkillDelegate acceptanceCustomDelegate(NativeSkillProperties properties,SkillScriptRunner scripts,
            LlmConfigResolver resolver,MoaProperties moa,ObjectProvider<MoaAgentRailProvider> providers,
            @Value("${moa.acceptance.other-agent-without-extension:false}") boolean isolateOther,
            @Value("${openjiuwen.service.agent-id}") String runtimeId)throws java.io.IOException {
        var extensions=providers.orderedStream().toList();
        MoaAgentRails.createExtensions(MoaAgentRailProvider.Role.SKILL,extensions);
        var model=MoaModelFactory.buildModel(MoaModelFactory.resolveLlmConfig(resolver,moa),moa.effectiveLlmHeaders());
        var factories=new LinkedHashMap<String,BiFunction<String,NarrationOutput,DeepAgent>>();
        for(var entry:properties.effectiveDefinitions().entrySet()) {
            var definition=entry.getValue();String id=entry.getKey();
            var assets=new SkillAssets(definition.root(),definition.entry());
            var operations=definition.operations().entrySet().stream().collect(java.util.stream.Collectors.toUnmodifiableMap(
                    Map.Entry::getKey,e->e.getValue().resolveContract(assets)));
            var selected=isolateOther&&id.equals("acceptance-scripts-skill")?List.<MoaAgentRailProvider>of():extensions;
            factories.put(id,(execution,output)->NativeSkillAgent.create(new NativeSkillAgent.Settings(
                    runtimeId+":"+id+"-"+execution,Path.of(definition.workspace(),id,execution).toString(),definition.maxIterations(),moa.prompt("native-skill")),
                    model,assets,operations,new NativeSkillAgent.ExecutionServices(scripts,ProgressNarrationCoordinator.disabled(),output,
                            List.of(),new DefaultModelContextContributor(),selected)));
        }
        org.slf4j.LoggerFactory.getLogger(getClass()).info("ACCEPTANCE_CUSTOM_DELEGATE definitions={} otherWithoutExtension={}",factories.keySet(),isolateOther);
        return new LocalSkillDelegate(factories,ProgressNarrationCoordinator.disabled());
    }
}

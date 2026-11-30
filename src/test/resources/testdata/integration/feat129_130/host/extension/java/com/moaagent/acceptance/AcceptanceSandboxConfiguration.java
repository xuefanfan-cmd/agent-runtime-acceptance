package com.moaagent.acceptance;

import com.moaagent.agent.skill.SandboxScriptRunner;
import com.moaagent.agent.skill.SkillScriptRunner;
import com.moaagent.agent.skill.environment.ScriptEnvironmentProvider;
import com.moaagent.runtime.skill.NativeSkillConfiguration;
import com.openjiuwen.core.sysop.*;
import com.openjiuwen.core.sysop.config.*;
import com.openjiuwen.core.sysop.sandbox.SandboxClient;
import com.openjiuwen.service.adapters.agentcore.external.AgentCoreSandboxClientFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import java.util.*;
import java.util.function.Supplier;

/** Only public business integration APIs; no replacement of default execution internals. */
@AutoConfiguration(before=NativeSkillConfiguration.class,beforeName="com.openjiuwen.service.adapters.agentcore.autoconfigure.AgentCoreAdaptersAutoConfiguration")
@Profile("l1")
public class AcceptanceSandboxConfiguration {
    static SandboxGatewayConfig gateway(String url,String variant) {
        if(variant.equals("empty"))return null;
        return SandboxGatewayConfig.builder().gatewayUrl(url).timeoutSeconds(130)
                .isolation(SandboxIsolationConfig.builder().containerScope(variant.equals("scope")?ContainerScope.SYSTEM:ContainerScope.SESSION).prefix("acceptance-custom").build())
                .launcherConfig(variant.equals("structure")?null:SandboxLauncherConfig.builder().launcherType("pre_deploy").gatewayUrl(url)
                        .baseUrl(url).sandboxType("jiuwenbox").onStop("delete")
                        .extraParams(variant.equals("fallback")?Map.of("fallback_on_failure",true):variant.equals("excluded")?Map.of("excluded_commands",List.of("python3")):Map.of()).build())
                .build();
    }
    @Bean @Primary
    @ConditionalOnProperty(name="moa.acceptance.factory.enabled",havingValue="true")
    AgentCoreSandboxClientFactory acceptanceFactory(@Value("${RESOURCE_SANDBOX_URL}")String url,
            @Value("${moa.acceptance.factory.variant:valid}")String variant) {
        if(variant.equals("assembly-failure"))throw new IllegalStateException("ACCEPTANCE_FACTORY_UNAVAILABLE");
        return new AgentCoreSandboxClientFactory() {
            @Override public SandboxGatewayConfig configFor(String id){return gateway(url,variant);}
            @Override public SandboxClient create(){return create("acceptance-custom");}
            @Override public SandboxClient create(String id){return new SandboxClient(configFor(id));}
        };
    }
    @Bean
    @ConditionalOnProperty(name="moa.acceptance.legacy.enabled",havingValue="true")
    SkillScriptRunner acceptanceLegacyRunner(@Value("${RESOURCE_SANDBOX_URL}")String url,
            @Value("${openjiuwen.service.external.sandbox.enabled:false}")boolean sandbox,
            @Value("${moa.acceptance.legacy.kind:object}")String kind, ScriptEnvironmentProvider environment) {
        Supplier<SysOperation> operation=()->new SysOperation(SysOperationCard.builder().id("acceptance-legacy")
                .mode(sandbox?OperationMode.SANDBOX:OperationMode.LOCAL).gatewayConfig(sandbox?gateway(url,"valid"):null).build());
        return kind.equals("supplier")?new SandboxScriptRunner(operation,2,environment):new SandboxScriptRunner(operation.get(),2,environment);
    }
}

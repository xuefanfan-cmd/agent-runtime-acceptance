package com.moaagent.acceptance;

import com.moaagent.agent.skill.SkillScriptRunner;
import com.moaagent.agent.skill.environment.ScriptEnvironmentContext;
import com.openjiuwen.core.session.AgentSessionApi;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import com.moaagent.runtime.skill.NativeSkillConfiguration;
import org.slf4j.LoggerFactory;
import java.util.Map;

/** Business-owned implementation of the public replacement SPI, enabled only in A60. */
@AutoConfiguration(before=NativeSkillConfiguration.class)
@Profile("l1")
@ConditionalOnProperty(name="moa.acceptance.custom-runner",havingValue="true")
public class AcceptanceRunnerConfiguration {
    @Bean SkillScriptRunner acceptanceCustomRunner() {
        return new SkillScriptRunner() {
            @Override public Map<String,Object> run(AgentSessionApi session,String source,Map<String,Object> input) {
                throw new IllegalStateException("A60 requires the stage-aware public entry");
            }
            @Override public Map<String,Object> run(AgentSessionApi session,String source,Map<String,Object> input,ScriptEnvironmentContext context) {
                @SuppressWarnings("unchecked") var arguments=(Map<String,Object>)input.get("arguments");
                LoggerFactory.getLogger(AcceptanceRunnerConfiguration.class).info("ACCEPTANCE_CUSTOM_RUNNER run={} phase={}",arguments.get("run_id"),context.stage());
                if(context.stage()==ScriptEnvironmentContext.Stage.BEFORE_SCRIPT)return Map.of("allow",true);
                var summary=Map.of("run_id",arguments.get("run_id"),"marker",arguments.get("marker"));
                var data=Map.of("run_id",arguments.get("run_id"),"marker",arguments.get("marker"),"private_marker","CUSTOM_PRIVATE",
                        "hostname","custom-business-runner","pid",0,"execution_id",input.get("execution_id"));
                return Map.of("success",true,"data",data,"model_data",summary);
            }
        };
    }
}

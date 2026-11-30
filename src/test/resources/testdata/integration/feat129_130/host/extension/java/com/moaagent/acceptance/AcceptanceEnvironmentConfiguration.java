package com.moaagent.acceptance;

import com.moaagent.agent.skill.environment.ScriptEnvironmentProvider;
import com.moaagent.runtime.script.ScriptEnvironmentConfiguration;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import java.util.*;

/** Synthetic session binding through the documented business provider SPI. */
@AutoConfiguration(before=ScriptEnvironmentConfiguration.class)
@Profile("l1") @ConditionalOnProperty(name="moa.acceptance.session-environment",havingValue="true")
public class AcceptanceEnvironmentConfiguration {
    @Bean ScriptEnvironmentProvider acceptanceSessionEnvironment(Environment environment) {
        return context->{
            var result=new LinkedHashMap<String,String>();
            context.bindings().forEach((key,binding)->{
                if(key.equals("ACCEPTANCE_SESSION_MARK"))result.put(key,"ENV_"+context.toolCallId());
                else {String value=environment.getProperty(binding.ref());if(value!=null&&!value.isBlank())result.put(key,value);}
            });return result;
        };
    }
}

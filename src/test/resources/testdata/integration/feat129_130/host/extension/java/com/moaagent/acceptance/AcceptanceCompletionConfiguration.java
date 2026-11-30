package com.moaagent.acceptance;

import com.moaagent.agent.execution.OperationCompletionListener;
import com.moaagent.agent.support.Json;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.slf4j.LoggerFactory;
import java.util.Map;

@AutoConfiguration(before=com.moaagent.runtime.skill.NativeSkillConfiguration.class)
@Profile("l1")
@ConditionalOnProperty(name="moa.acceptance.completions.enabled",havingValue="true")
public class AcceptanceCompletionConfiguration {
    @Bean OperationCompletionListener acceptanceCompletionObserver() {
        return (completion,context) -> LoggerFactory.getLogger(getClass()).info("ACCEPTANCE_COMPLETION {}",
                Json.write(Map.of("execution_id",completion.identity().executionId(),
                        "invocation_id",completion.identity().invocationId(),"operation",completion.operation().name(),
                        "source",completion.operation().source().name(),"status",completion.result().status().name())));
    }
}

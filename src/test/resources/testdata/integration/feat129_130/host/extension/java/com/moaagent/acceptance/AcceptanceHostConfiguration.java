package com.moaagent.acceptance;

import com.moaagent.agent.routing.policy.RequestRoutingPolicy;
import com.moaagent.agent.routing.IntentRouter;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

/** Business extension only; the original ResourceSkillConfiguration remains unchanged. */
@AutoConfiguration
@Import(AcceptanceScriptController.class)
public class AcceptanceHostConfiguration {
    @Bean @Primary
    @ConditionalOnProperty(name="moa.acceptance.force-planning", havingValue="true")
    RequestRoutingPolicy acceptancePlanningPolicy() {
        return (request, services) -> IntentRouter.Decision.slow(
                services.analyze().candidates(), "acceptance_parent_child_isolation");
    }
}

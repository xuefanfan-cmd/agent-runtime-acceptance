/* Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved. */
package com.moaagent.acceptance;

import com.moaagent.agent.rail.MoaAgentRailProvider;
import com.moaagent.runtime.orchestration.MoaRuntimeAutoConfiguration;
import com.moaagent.runtime.skill.NativeSkillConfiguration;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;

import java.util.List;
import java.util.Map;
import org.springframework.core.Ordered;

/** Supplies invalid public declarations; all validation is performed by the real MOA. */
@AutoConfiguration(before = {NativeSkillConfiguration.class, MoaRuntimeAutoConfiguration.class})
@Profile("l1")
@ConditionalOnProperty(name = "moa.acceptance.names.enabled", havingValue = "true")
public class AcceptanceNameFixtureConfiguration {
    @Bean
    MoaAgentRailProvider acceptanceNameSourceOne(
            @Value("${moa.acceptance.names.variant:single}") String variant,
            @Value("${moa.acceptance.names.value:acceptance_duplicate}") String name,
            @Value("${moa.acceptance.names.same-description:true}") boolean sameDescription,
            @Value("${moa.acceptance.names.reverse:false}") boolean reverse) {
        return new OrderedProvider(reverse?20:10, role -> {
            if (role != MoaAgentRailProvider.Role.SKILL) return List.of();
            return switch (variant) {
                case "same-rail" -> List.of(new DeclarationRail(name, true, sameDescription));
                case "cross-rail" -> List.of(new DeclarationRail(name, false, true), new DeclarationRail(name, false, true));
                default -> List.of(new DeclarationRail(name, false, true));
            };
        });
    }

    @Bean
    @ConditionalOnProperty(name = "moa.acceptance.names.variant", havingValue = "cross-provider")
    MoaAgentRailProvider acceptanceNameSourceTwo(@Value("${moa.acceptance.names.value:acceptance_duplicate}") String name,
            @Value("${moa.acceptance.names.reverse:false}") boolean reverse) {
        return new OrderedProvider(reverse?10:20, role -> role == MoaAgentRailProvider.Role.SKILL
                ? List.of(new DeclarationRail(name, false, true)) : List.of());
    }

    private record OrderedProvider(int order, MoaAgentRailProvider delegate) implements MoaAgentRailProvider, Ordered {
        @Override public int getOrder(){return order;}
        @Override public List<AgentRail> createRails(Role role){return delegate.createRails(role);}
    }

    static final class DeclarationRail extends AgentRail {
        DeclarationRail(String name, boolean duplicate, boolean sameDescription) {
            getToolCards().add(card(name, "Name fixture"));
            if (duplicate) getToolCards().add(card(name, sameDescription ? "Name fixture" : "Second declaration"));
        }
        private static ToolCard card(String name, String description) {
            return ToolCard.builder().name(name).description(description)
                    .inputParams(Map.of("type", "object", "properties", Map.of())).build();
        }
    }
}

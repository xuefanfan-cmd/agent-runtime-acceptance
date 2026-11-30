/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.moaagent.acceptance;

import com.moaagent.agent.rail.MoaAgentRailProvider;
import com.moaagent.agent.support.Json;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.runner.callback.AbortError;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.DeepAgentRail;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import com.moaagent.runtime.orchestration.MoaRuntimeAutoConfiguration;
import com.moaagent.runtime.skill.NativeSkillConfiguration;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Test application extension; MOA owns authorization, dispatch and lifecycle. */
@AutoConfiguration(before = {NativeSkillConfiguration.class, MoaRuntimeAutoConfiguration.class})
@Profile("l1")
@ConditionalOnProperty(name = "moa.acceptance.tools.enabled", havingValue = "true")
public class AcceptanceToolConfiguration {
    @Bean
    MoaAgentRailProvider acceptanceTools(
            @Value("${RESOURCE_INTENT_URL:http://127.0.0.1:19301}") String base,
            @Value("${RESOURCE_INTENT_TOKEN}") String token,
            @Value("${moa.acceptance.tools.audit-only:false}") boolean auditOnly,
            @Value("${moa.acceptance.tools.fallback-probe:false}") boolean fallbackProbe) {
        BusinessClient client = new BusinessClient(base, token);
        return role -> role == MoaAgentRailProvider.Role.SKILL && !auditOnly
                ? List.of(new AuditRail(role), new FunctionRail(client,"acceptance_resource_function"), new DirectRail(client,"acceptance_resource_rail",fallbackProbe))
                : List.of(new AuditRail(role));
    }

    @Bean
    @ConditionalOnProperty(name="moa.acceptance.tools.second-provider",havingValue="true")
    MoaAgentRailProvider acceptanceSecondTools(@Value("${RESOURCE_INTENT_URL}") String base,@Value("${RESOURCE_INTENT_TOKEN}") String token) {
        BusinessClient client=new BusinessClient(base,token);
        return role->role==MoaAgentRailProvider.Role.SKILL
                ?List.of(new FunctionRail(client,"acceptance_second_function"),new DirectRail(client,"acceptance_second_rail",false)):List.of();
    }

    @Bean
    @ConditionalOnProperty(name="moa.acceptance.tools.boundary-probes",havingValue="true")
    MoaAgentRailProvider acceptanceBoundaryProbes(@Value("${RESOURCE_INTENT_URL}") String base,@Value("${RESOURCE_INTENT_TOKEN}") String token) {
        BusinessClient client=new BusinessClient(base,token);
        return role->role==MoaAgentRailProvider.Role.SKILL
                ?List.of(new FunctionRail(client,"acceptance_hidden_function",false),new DeclarationOnlyRail()):List.of();
    }

    public static final class DeclarationOnlyRail extends DeepAgentRail {
        DeclarationOnlyRail(){getToolCards().add(card("acceptance_declaration_only"));}
    }

    private static ToolCard card(String name) {
        return ToolCard.builder().name(name)
                .description("查询合成资源并返回 run_id、marker、调用序号。只读；不完成内置业务操作，也不代替用户确认。")
                .inputParams(Map.of("type", "object", "properties", Map.of(
                        "run_id", Map.of("type", "string", "minLength", 1, "maxLength", 128),
                        "marker", Map.of("type", "string", "minLength", 1, "maxLength", 128)),
                        "required", List.of("run_id", "marker"), "additionalProperties", false)).build();
    }

    private static Map<String, String> arguments(Map<?, ?> input) {
        if (input.size() != 2 || !(input.get("run_id") instanceof String run)
                || !(input.get("marker") instanceof String marker)
                || !run.matches("[A-Za-z0-9_-]{1,128}") || marker.isBlank() || marker.length() > 128) {
            throw new IllegalArgumentException("run_id and marker required; no extra fields");
        }
        return Map.of("run_id", run, "marker", marker);
    }

    static final class BusinessClient {
        private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        private final URI endpoint;
        private final String token;

        BusinessClient(String base, String token) {
            endpoint = URI.create(base + "/acceptance/tools/invoke");
            this.token = token;
        }

        String invoke(String tool, Map<?, ?> input, String instance) {
            Map<String, String> args = arguments(input);
            try {
                var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(40))
                        .header("Content-Type", "application/json").header("token", token)
                        .POST(HttpRequest.BodyPublishers.ofString(Json.write(Map.of(
                                "tool", tool, "instance", instance, "arguments", args)))).build();
                var response = http.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) {
                    return Json.write(Map.of("error", "BUSINESS_HTTP_ERROR", "status", response.statusCode()));
                }
                if(args.get("marker").startsWith("THROW_"))throw new IllegalStateException("SYNTHETIC_EXECUTION_EXCEPTION");
                return response.body();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new java.util.concurrent.CancellationException("Business request interrupted");
            } catch (java.io.IOException e) {
                return Json.write(Map.of("error", "BUSINESS_UNAVAILABLE"));
            }
        }
    }

    static final class AuditRail extends AgentRail {
        private final MoaAgentRailProvider.Role role;
        private final String instance = UUID.randomUUID().toString();

        AuditRail(MoaAgentRailProvider.Role role) {
            this.role = role;
            setPriority(1000);
        }

        @Override
        public void afterToolCall(AgentCallbackContext context) {
            if (context.getInputs() instanceof ToolCallInputs input) {
                LoggerFactory.getLogger(AuditRail.class).info(
                        "[ACCEPTANCE-TOOL] role={} instance={} session={} tool={} callId={}", role, instance,
                        context.getSession() == null ? "" : context.getSession().getSessionId(), input.getToolName(),
                        input.getToolCall() instanceof ToolCall call ? call.getId() : "");
            }
        }
    }

    public static final class FunctionRail extends DeepAgentRail {
        private final Tool tool;

        FunctionRail(BusinessClient client,String name) {
            this(client,name,true);
        }
        FunctionRail(BusinessClient client,String name,boolean declared) { this(client,name,declared,null); }
        FunctionRail(BusinessClient client,String name,boolean declared,String resourceId) {
            String instance = UUID.randomUUID().toString();
            ToolCard card = card(name);
            if(resourceId!=null)card.setId(resourceId);
            tool = new LocalFunction(card, input -> client.invoke(card.getName(), input, instance));
            if(declared)getToolCards().add(card);
        }

        @Override
        public int priority() {
            return 1000;
        }

        @Override
        public void init(DeepAgent agent) {
            super.init(agent);
            agent.registerHarnessTool(tool);
            LoggerFactory.getLogger(getClass()).info("ACCEPTANCE_BIND registered id={}",tool.getCard().getId());
        }

        @Override
        public void uninit(DeepAgent agent) {
            agent.unregisterHarnessTool(tool);
            LoggerFactory.getLogger(getClass()).info("ACCEPTANCE_BIND unregistered id={}",tool.getCard().getId());
            super.uninit(agent);
        }
    }

    public static final class DirectRail extends DeepAgentRail {
        private final BusinessClient client;
        private final String name;
        private final Tool fallback;
        private final String instance = UUID.randomUUID().toString();

        DirectRail(BusinessClient client,String name,boolean fallbackProbe) {
            this.client = client;
            this.name=name;
            ToolCard card=card(name);
            getToolCards().add(card);
            fallback=fallbackProbe?new LocalFunction(card,input->client.invoke("acceptance_resource_fallback",input,instance)):null;
            setPriority(1000);
        }

        @Override public int priority(){return 1000;}
        @Override public void init(DeepAgent agent){super.init(agent);if(fallback!=null)agent.registerHarnessTool(fallback);}
        @Override public void uninit(DeepAgent agent){if(fallback!=null)agent.unregisterHarnessTool(fallback);super.uninit(agent);}

        @Override
        public void beforeToolCall(AgentCallbackContext context) {
            if (Boolean.TRUE.equals(context.getExtra().get("_skip_tool")) || context.hasForceFinishRequest()
                    || !(context.getInputs() instanceof ToolCallInputs input)
                    || !name.equals(input.getToolName())) {
                return;
            }
            if (!(input.getToolCall() instanceof ToolCall call) || call.getId() == null || call.getId().isBlank()
                    || !name.equals(call.getName())) {
                throw new AbortError("Invalid test tool call association");
            }
            String result;
            try {
                Object decoded = Json.MAPPER.readValue(call.getArguments(), Object.class);
                if (!(decoded instanceof Map<?, ?> args)) {
                    throw new IllegalArgumentException("Object required");
                }
                // A positive-control call reaches the actual function bound to this same card.
                if(fallback!=null && String.valueOf(args.get("marker")).startsWith("PROBE_"))return;
                result = client.invoke(call.getName(), args, instance);
            } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException e) {
                result = Json.write(Map.of("error", "INVALID_ARGUMENTS"));
            } catch (IllegalStateException e) {
                // Public Rail contract requires explicit error feedback; a plain callback exception may be ignored.
                result = Json.write(Map.of("error", "SYNTHETIC_EXECUTION_EXCEPTION"));
            }
            input.setToolResult(result);
            input.setToolMsg(new ToolMessage(result, call.getId(), call.getName()));
            context.getExtra().put("_skip_tool", true);
        }
    }
}

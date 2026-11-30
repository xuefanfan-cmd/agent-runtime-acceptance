/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.demo.mock;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.jackson.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.web.filter.OncePerRequestFilter;

import java.util.List;
import java.util.Map;

/**
 * MCP SDK owns protocol sessions; ResourceJourneyService owns all synthetic business data.
 *
 * @since 2026-01-01
 */
@Configuration(proxyBeanMethods = false)
@Profile("mock")
@ConditionalOnProperty(name = "moa.demo.mock.mcp.enabled", havingValue = "true")
public class MockMcpConfiguration {
    @Bean
    HttpServletStreamableServerTransportProvider resourceMcpTransport(
            @Value("${moa.demo.mock.business:TOURISM}") String business) {
        if (!"RESOURCE".equals(business)) {
            throw new IllegalArgumentException("MCP Mock requires RESOURCE business");
        }
        return HttpServletStreamableServerTransportProvider.builder()
                .jsonMapper(new JacksonMcpJsonMapper(new ObjectMapper())).mcpEndpoint("/mcp/streamable")
                .contextExtractor(request -> McpTransportContext.create(
                                        Map.of("context", request.getHeader("X-Demo-Context")))).build();
    }

    @Bean(destroyMethod = "close")
    McpSyncServer resourceMcpServer(HttpServletStreamableServerTransportProvider transport,
            ResourceJourneyService business, org.springframework.beans.factory.ObjectProvider<AcceptanceToolController> evidence) {
        var schema = new McpSchema.JsonSchema("object", Map.of("catalog_id", Map.of("type", "string"), "kind",
                                Map.of("type", "string", "enum", List.of("compute", "storage"))),
                        List.of("catalog_id", "kind"), false, null, null);
        var tool = McpSchema.Tool.builder().name("filter-resource-catalog").description("按kind筛选三个合成资源条目；仅生成本次目录的提案")
                        .inputSchema(schema).build();
        return McpServer.sync(transport).serverInfo("resource-demo-mock", "1.0")
                .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build()).tool(tool,
                        (exchange, arguments) -> {
                            evidence.ifAvailable(AcceptanceToolController::recordMcpCall);
                            try {
                                if (!arguments.keySet().equals(java.util.Set.of("catalog_id", "kind"))) {
                                    throw new IllegalArgumentException("Invalid catalog filter arguments");
                                }
                                var result = business.propose(String.valueOf(
                                                        exchange.transportContext().get("context")),
                                                String.valueOf(arguments.get("catalog_id")),
                                                String.valueOf(arguments.get("kind")));
                                return new McpSchema.CallToolResult(
                                        new ObjectMapper().writeValueAsString(result), false);
                            } catch (IllegalArgumentException | IllegalStateException e) {
                                return new McpSchema.CallToolResult(
                                        "Resource proposal rejected: " + e.getMessage(), true);
                            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                                return new McpSchema.CallToolResult(
                                        "Resource proposal rejected: " + e.getMessage(), true);
                            }
                        }).tool(McpSchema.Tool.builder().name("next-resource-packages")
                                .description("生成第二批合成资源套餐提案；每个办理上下文最多一次").inputSchema(new McpSchema.JsonSchema(
                                                "object", Map.of("recommendation_id", Map.of("type", "string")),
                                                List.of("recommendation_id"), false, null, null)).build(),
                        (exchange, arguments) -> {
                            evidence.ifAvailable(AcceptanceToolController::recordMcpCall);
                            try {
                                if (!arguments.keySet().equals(java.util.Set.of("recommendation_id"))) {
                                    throw new IllegalArgumentException("Invalid package proposal arguments");
                                }
                                var result = business.proposePackages(String.valueOf(
                                                        exchange.transportContext().get("context")),
                                                String.valueOf(arguments.get("recommendation_id")));
                                return new McpSchema.CallToolResult(
                                        new ObjectMapper().writeValueAsString(result), false);
                            } catch (IllegalArgumentException | IllegalStateException e) {
                                return new McpSchema.CallToolResult("Package proposal rejected", true);
                            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                                return new McpSchema.CallToolResult("Package proposal rejected", true);
                            }
                        }).build();
    }

    @Bean
    ServletRegistrationBean<HttpServletStreamableServerTransportProvider> resourceMcpServlet(
            HttpServletStreamableServerTransportProvider transport, McpSyncServer server) {
        var servlet = new ServletRegistrationBean<>(transport, "/mcp/streamable");
        servlet.setAsyncSupported(true);
        servlet.setName("resourceMcpServlet");
        return servlet;
    }

    @Bean
    FilterRegistrationBean<OncePerRequestFilter> resourceMcpHeaders(
            @Value("${moa.demo.mock.mcp.token:demo-mcp-token}") String token,
            @Value("${moa.demo.mock.mcp.app-name:resource-demo}") String app) {
        var filter = new OncePerRequestFilter() {
                    /**
                     * {@inheritDoc}
                     */
                    @Override
                    protected void doFilterInternal(jakarta.servlet.http.HttpServletRequest request,
                            jakarta.servlet.http.HttpServletResponse response, jakarta.servlet.FilterChain chain)
                            throws jakarta.servlet.ServletException, java.io.IOException {
                        if (!token.equals(request.getHeader("appAccessCheckToken"))
                                || !app.equals(request.getHeader("app_name"))
                                || request.getHeader("X-Demo-Context") == null
                                || request.getHeader("X-Demo-Context").isBlank()) {
                            response.sendError(403, "Synthetic MCP access headers required");
                            return;
                        }
                        chain.doFilter(request, response);
                    }
                };
        var registration = new FilterRegistrationBean<OncePerRequestFilter>(filter);
        registration.addUrlPatterns("/mcp/streamable");
        registration.setOrder(-100);
        registration.setAsyncSupported(true);
        return registration;
    }
}

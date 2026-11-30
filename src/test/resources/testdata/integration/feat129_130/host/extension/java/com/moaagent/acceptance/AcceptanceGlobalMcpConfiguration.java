package com.moaagent.acceptance;

import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.base.Tag;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.boot.ApplicationRunner;
import java.util.Map;

/** Registers a real MCP endpoint with the public GLOBAL resource tag. */
@AutoConfiguration @Profile("l1")
@ConditionalOnProperty(name="moa.acceptance.global-mcp",havingValue="true")
public class AcceptanceGlobalMcpConfiguration {
    @Bean ApplicationRunner acceptanceGlobalMcp(
            @Value("${RESOURCE_MCP_URL}") String url,@Value("${RESOURCE_MCP_TOKEN}") String token) {
        return args->{
            var config=McpServerConfig.builder().serverId("acceptance-global").serverName("acceptance-global")
                    .serverPath(url).clientType("streamable-http").authHeaders(Map.of("appAccessCheckToken",token,"app_name","resource-demo","X-Demo-Context","acceptance-global")).build();
            var results=Runner.resourceMgr().addMcpServer(config,Tag.GLOBAL,null);
            var ids=Runner.resourceMgr().getMcpToolIds("acceptance-global");
            if(ids.stream().noneMatch(id->id.contains("filter-resource-catalog")))
                throw new IllegalStateException("GLOBAL MCP registration did not expose filter-resource-catalog: "+results);
            LoggerFactory.getLogger(getClass()).info("ACCEPTANCE_GLOBAL_MCP registered toolIds={}",ids);
        };
    }
}

/* Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved. */
package com.moaagent.acceptance;

import com.moaagent.agent.skill.SkillScriptRunner;
import com.moaagent.agent.skill.environment.ScriptEnvironmentBinding;
import com.moaagent.agent.skill.environment.ScriptEnvironmentContext;
import com.openjiuwen.core.session.AgentSession;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Full application adapter for the documented Runner API; never constructs a replacement Runner. */
@RestController
@Profile("l1")
@ConditionalOnProperty(name = "moa.acceptance.script-api.enabled", havingValue = "true")
public class AcceptanceScriptController {
    private static final Set<String> SCRIPTS = Set.of("fixed-input", "timeout", "cpu", "tree", "handles", "output", "environment");
    private final SkillScriptRunner runner;
    private final String token;
    private final Path root;

    AcceptanceScriptController(SkillScriptRunner runner, @Value("${RESOURCE_INTENT_TOKEN}") String token,
            @Value("${MOA_ACCEPTANCE_ASSET_ROOT}") String root) {
        this.runner = runner;
        this.token = token;
        this.root = Path.of(root).resolve("api-scripts");
    }

    @PostMapping("/acceptance/script-api/run")
    public Map<String, Object> run(@RequestHeader("token") String supplied, @RequestBody Request request)
            throws java.io.IOException {
        if (!token.equals(supplied)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        if (request == null || !SCRIPTS.contains(request.script()) || request.sessionId() == null
                || !request.sessionId().matches("[A-Za-z0-9_-]{1,128}") || request.input() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        String source = Files.readString(root.resolve(request.script() + ".py"));
        var session = new AgentSession(request.sessionId(), Map.of(), null);
        Map<String,ScriptEnvironmentBinding> bindings=new LinkedHashMap<>();
        bindings.put("ACCEPTANCE_EVIDENCE_URL",new ScriptEnvironmentBinding("ACCEPTANCE_EVIDENCE_URL",true));
        bindings.put("ACCEPTANCE_EVIDENCE_TOKEN",new ScriptEnvironmentBinding("RESOURCE_INTENT_TOKEN",true));
        if(request.script().equals("environment"))bindings.put("ACCEPTANCE_OVERRIDE",new ScriptEnvironmentBinding("ACCEPTANCE_BOUND_VALUE",true));
        var context = new ScriptEnvironmentContext("api_probe", ScriptEnvironmentContext.Stage.RESULT_SCRIPT,bindings);
        long begin = System.nanoTime();
        try {
            Map<String,Object> result = runner.run(session, source, request.input(), context);
            return Map.of("completed",true,"result",result,"elapsed_ms",(System.nanoTime()-begin)/1_000_000);
        } catch (RuntimeException failure) {
            Map<String,Object> error = new LinkedHashMap<>();
            error.put("completed",false);
            error.put("exception",failure.getClass().getName());
            error.put("cause",failure.getCause()==null?"":failure.getCause().getClass().getName());
            error.put("elapsed_ms",(System.nanoTime()-begin)/1_000_000);
            return error;
        }
    }
    public record Request(String script, String sessionId, Map<String,Object> input) { }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.ascend.sit.cases.integration.edpa2_feat128;

import com.huawei.ascend.sit.cases.integration.edpa2_feat128.fixture.Feat128SutHelper;
import com.huawei.ascend.sit.cases.integration.edpa2_session_persistence.fixture.Edpa2AgentHttpClient;
import com.huawei.ascend.sit.cases.integration.edpa2_session_persistence.fixture.Edpa2DemoLauncher;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * 诊断专用（临时，跑完即删）：复现 S18 仲裁 LLM 调用 NoSuchMethodError，
 * 以 DEBUG 级别日志抓取 failureStack 定位缺失方法。
 */
class Feat128DiagLlmStackTest {

    @Test
    void diagArbitrationFailureStack() throws Exception {
        Map<String, String> llm = Feat128SutHelper.requireLlmEnv();
        Feat128SutHelper.assumePrerequisites();
        try (Edpa2DemoLauncher mock = Feat128SutHelper.buildMock(llm, Feat128SutHelper.FAULT_NONE)) {
            mock.start();
            try (Edpa2DemoLauncher l1 = Feat128SutHelper.buildL1(llm, null, Feat128SutHelper.POSTURE_DEV,
                    mock.baseUrl(), null,
                    Map.of("LOGGING_LEVEL_COM_MOAAGENT", "DEBUG",
                            "LOGGING_LEVEL_COM_OPENJIUWEN_CORE", "DEBUG"))) {
                l1.start();
                Edpa2AgentHttpClient client = new Edpa2AgentHttpClient(l1.baseUrl());
                client.sendStreamingMessage(
                        "查询可用容量并预留资源以及compute目录（工单 sit-128-diag-stack）",
                        "sit-128-diag-stack", Feat128SutHelper.INVOKE_TIMEOUT);
                Thread.sleep(3000);
            }
        }
    }
}

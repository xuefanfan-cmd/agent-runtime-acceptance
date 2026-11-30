package com.huawei.ascend.sit.cases.integration.react_travel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.ascend.sit.base.BaseManagedStackTest;
import com.huawei.ascend.sit.config.TestConfig;
import com.huawei.ascend.sit.lifecycle.SutStack;
import io.qameta.allure.Allure;
import io.qameta.allure.Feature;
import io.qameta.allure.Story;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;

/** Real demo fixture-e2e. The external demo lifecycle is owned by the test run. */
@Tag("integration") @Tag("openjiuwen") @Tag("feat-096") @Tag("fixture-e2e")
@Feature("FEAT-096: Event-Bus异步协同支持一对多（智能体组）调用")
@Execution(ExecutionMode.SAME_THREAD)
class Feat096CallBatchDemoTest extends BaseManagedStackTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    static Path demoDirectory() {
        String configured = System.getenv("FEAT096_DEMO_DIR");
        Path demo = configured == null || configured.isBlank()
                ? Path.of("..", "agent-solution", "common", "example", "multi-react-travel-callbatch-demo")
                : Path.of(configured);
        return demo.toAbsolutePath().normalize();
    }

    @Override protected SutStack.Builder buildStack(TestConfig config) {
        return SutStack.builder(config)
                .remoteAgent("mainplan", "http://127.0.0.1:18191")
                .remoteAgent("trip", "http://127.0.0.1:18192")
                .remoteAgent("hotel", "http://127.0.0.1:18193")
                .remoteAgent("hotel-alt", "http://127.0.0.1:18194");
    }

    private void probe(String name) throws Exception {
        probe(name, 120);
    }

    private void probe(String name, int watchdogSeconds) throws Exception {
        probe(name, watchdogSeconds, null);
    }

    private void probe(String name, int watchdogSeconds, String storeFault) throws Exception {
        Path output = Path.of("target/feat096-results", name + "-" + java.util.UUID.randomUUID() + ".json")
                .toAbsolutePath();
        Files.createDirectories(output.getParent());
        Path script = Path.of("src/test/resources/testdata/integration/feat096/probe.py").toAbsolutePath();
        Path demo = demoDirectory();
        ProcessBuilder builder = new ProcessBuilder("python3", script.toString(), demo.toString(), name, output.toString())
                .redirectErrorStream(true).redirectOutput(output.resolveSibling(name + ".log").toFile());
        builder.environment().put("FEAT096_DEMO_DIR", demo.toString());
        if (storeFault != null) builder.environment().put("FEAT096_STORE_FAULT", storeFault);
        Process p = builder.start();
        boolean completed;
        try {
            completed = p.waitFor(watchdogSeconds, TimeUnit.SECONDS);
        } finally {
            if (p.isAlive()) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                p.waitFor(5, TimeUnit.SECONDS);
            }
        }
        String evidence = Files.exists(output) ? Files.readString(output) : null;
        if (evidence != null) Allure.addAttachment(name, "application/json", evidence, ".json");
        if (!completed) throw new IllegalStateException("FEAT096 observation exceeded " + watchdogSeconds
                + " seconds; verify owned fixture cleanup before another test");
        if (p.exitValue() != 0 || evidence == null)
            throw new IllegalStateException("FEAT096 fixture error; inspect " + output);
        JsonNode result = JSON.readTree(evidence);
        Assumptions.assumeFalse("BLOCKED".equals(result.path("status").asText()),
                result.path("blockingReason").asText("FEAT096 contract or observation pending"));
        assertThat(result.path("passed").asBoolean()).as("%s evidence: %s", name, evidence).isTrue();
    }

    @Test @DisplayName("Feat-096 每子独立SSE且流内容不进入Bus")
    @Tag("story-feat-096-stream-independent")
    @Story("FEAT-096.stream.independent: 每子独立SSE")
    void streamIndependent() throws Exception { probe("streamIndependent", 360); }

    @Test @DisplayName("Feat-096 单调用存储失败禁止发送")
    @Tag("story-feat-096-store-directWrite")
    @Story("FEAT-096.store.directWrite: 单调用存储失败禁止发送")
    void storeDirectWrite() throws Exception { probe("storeDirectWrite", 180); }

    @Test @DisplayName("Feat-096 AUTH存储失败禁止发送")
    @Tag("story-feat-096-store-authWrite")
    @Story("FEAT-096.store.authWrite: AUTH存储失败禁止发送")
    void storeAuthWrite() throws Exception { probe("storeAuthWrite", 180); }

    @Test @DisplayName("Feat-096 DIRECT在途保存失败禁止发送")
    @Tag("story-feat-096-store-directPendingWrite")
    @Story("FEAT-096.store.directPendingWrite: DIRECT在途保存失败")
    void storeDirectPendingWrite() throws Exception { probe("storeDirectPendingWrite", 180, "pending"); }

    @Test @DisplayName("Feat-096 AUTH在途保存失败禁止发送")
    @Tag("story-feat-096-store-authPendingWrite")
    @Story("FEAT-096.store.authPendingWrite: AUTH在途保存失败")
    void storeAuthPendingWrite() throws Exception { probe("storeAuthPendingWrite", 180, "pending"); }

    @Test @DisplayName("Feat-096 AOF持久配置下Runtime重启可查询")
    @Tag("story-feat-096-store-redisAof")
    @Story("FEAT-096.store.redisAof: AOF持久配置与Runtime重启")
    void storeRedisAof() throws Exception { probe("storeRedisAof", 480); }

    @Test @DisplayName("Feat-096 RDB持久配置下Runtime重启可查询")
    @Tag("story-feat-096-store-redisRdb")
    @Story("FEAT-096.store.redisRdb: RDB持久配置与Runtime重启")
    void storeRedisRdb() throws Exception { probe("storeRedisRdb", 480); }

    @Test @DisplayName("Feat-096 caller未就绪拒绝调用")
    @Tag("story-feat-096-registry-notReady")
    @Story("FEAT-096.registry.notReady: caller未就绪拒绝")
    void registryNotReady() throws Exception { probe("registryNotReady", 180); }

    @Test @DisplayName("Feat-096 登记失败拒绝调用")
    @Tag("story-feat-096-registry-registrationFailure")
    @Story("FEAT-096.registry.registrationFailure: 登记失败拒绝")
    void registryRegistrationFailure() throws Exception { probe("registryRegistrationFailure", 180); }

    @Test @DisplayName("Feat-096 Relay新判权故障不误停既有SSE")
    @Tag("story-feat-096-stream-rdcFailureAfterStart")
    @Story("FEAT-096.stream.rdcFailureAfterStart: 新判权故障不误停既有SSE")
    void streamRdcFailureAfterStart() throws Exception { probe("streamRdcFailureAfterStart", 300); }

    @Test @DisplayName("Feat-096 同Agent跨任务流引用拒绝")
    @Tag("story-feat-096-stream-crossTask")
    @Story("FEAT-096.stream.crossTask: 跨任务引用拒绝")
    void streamCrossTask() throws Exception { probe("streamCrossTask", 360); }

    @Test @DisplayName("Feat-096 关闭C子流不影响B和D完成")
    @Tag("story-feat-096-stream-closeSibling")
    @Story("FEAT-096.stream.closeSibling: 单子流关闭不影响兄弟")
    void streamCloseSibling() throws Exception { probe("streamCloseSibling", 300); }

    @Test @DisplayName("Feat-096 非法流引用拒绝且不破坏合法订阅")
    @Tag("story-feat-096-stream-invalidRef")
    @Story("FEAT-096.stream.invalidRef: 非法引用拒绝")
    void streamInvalidRef() throws Exception { probe("streamInvalidRef", 300); }

    @Test @DisplayName("Feat-096 空目标拒绝")
    @Tag("story-feat-096-input-empty")
    @Story("FEAT-096.input.empty: 空目标拒绝")
    void inputEmpty() throws Exception { probe("inputEmpty"); }

    @Test @DisplayName("Feat-096 部署限额拒绝")
    @Tag("story-feat-096-input-deploymentLimit")
    @Story("FEAT-096.input.deploymentLimit: 部署限额拒绝")
    void inputDeploymentLimit() throws Exception { probe("inputDeploymentLimit", 360); }

    @Test @DisplayName("Feat-096 部署上限64时拒绝65个目标")
    @Tag("story-feat-096-input-hardLimit")
    @Story("FEAT-096.input.hardLimit: 硬上限65拒绝")
    void inputHardLimit() throws Exception { probe("inputHardLimit", 360); }

    @Test @DisplayName("Feat-096 callOutcome缺失token明确拒绝")
    @Tag("story-feat-096-direct-outcomeMissing")
    @Story("FEAT-096.direct.outcomeMissing: callOutcome缺失token")
    void directOutcomeMissing() throws Exception { probe("directOutcomeMissing", 180); }

    @Test @DisplayName("Feat-096 callBatch单元素缺失token明确拒绝")
    @Tag("story-feat-096-direct-batchOneMissing")
    @Story("FEAT-096.direct.batchOneMissing: callBatch单元素缺失token")
    void directBatchOneMissing() throws Exception { probe("directBatchOneMissing", 180); }

    @Test @DisplayName("Feat-096 重复目标拒绝")
    @Tag("story-feat-096-input-duplicate")
    @Story("FEAT-096.input.duplicate: 重复目标拒绝")
    void inputDuplicate() throws Exception { probe("inputDuplicate"); }

    @Test @DisplayName("Feat-096 非法目标拒绝")
    @Tag("story-feat-096-input-illegal")
    @Story("FEAT-096.input.illegal: 非法目标拒绝")
    void inputIllegal() throws Exception { probe("inputIllegal", 240); }

    @Test @DisplayName("Feat-096 caller到Broker的AUTH原token透传")
    @Tag("story-feat-096-wire-authToken")
    @Story("FEAT-096.wire.authToken: caller到Broker的AUTH原token透传")
    void wireToken() throws Exception { probe("wireToken"); }

    @Test @DisplayName("Feat-096 原始N=2分流边界")
    @Tag("story-feat-096-flow-batchTwo")
    @Story("FEAT-096.flow.batchTwo: 原始N=2分流边界")
    void flowBatchTwo() throws Exception { probe("flowBatchTwo", 300); }

    @Test @DisplayName("Feat-096 Relay接收后原token传至真实RDC")
    @Tag("story-feat-096-wire-relayToken")
    @Story("FEAT-096.wire.relayToken: Relay接收后原token传至真实RDC")
    void wireRelayToken() throws Exception { probe("wireRelayToken", 300); }

    @Test @DisplayName("Feat-096 EXEC原token到callee")
    @Tag("story-feat-096-wire-execToken")
    @Story("FEAT-096.wire.execToken: EXEC原token到callee")
    void wireExecToken() throws Exception { probe("wireExecToken", 300); }

    @Test @DisplayName("Feat-096 响应不按请求模式判权")
    @Tag("story-feat-096-wire-responseCompatible")
    @Story("FEAT-096.wire.responseCompatible: 响应不按请求模式判权")
    void wireResponseCompatible() throws Exception { probe("wireResponseCompatible", 300); }

    @Test @DisplayName("Feat-096 每阶段独立关联且父子稳定")
    @Tag("story-feat-096-wire-authCorrelation")
    @Story("FEAT-096.wire.authCorrelation: 每阶段独立关联且父子稳定")
    void wireAuthCorrelation() throws Exception { probe("wireAuthCorrelation", 300); }

    @Test @DisplayName("Feat-096 查询当前作用域的指定子调用")
    @Tag("story-feat-096-query-child")
    @Story("FEAT-096.query.child: 查询当前作用域的指定子调用")
    void queryChild() throws Exception { probe("queryChild", 300); }

    @Test @DisplayName("Feat-096 真实INPUT_REQUIRED不是成功")
    @Tag("story-feat-096-state-inputRequired")
    @Story("FEAT-096.state.inputRequired: INPUT_REQUIRED不是成功")
    void stateInputRequired() throws Exception { probe("stateInputRequired", 240); }

    @Test @DisplayName("Feat-096 WORKING不是完成")
    @Tag("story-feat-096-state-working")
    @Story("FEAT-096.state.working: WORKING不是完成")
    void stateWorking() throws Exception { probe("stateWorking", 300); }

    @Test @DisplayName("Feat-096 部分失败归集")
    @Tag("story-feat-096-state-partialFailure")
    @Story("FEAT-096.state.partialFailure: 部分失败归集")
    void statePartialFailure() throws Exception { probe("statePartialFailure", 300); }

    @Test @DisplayName("Feat-096 全成功归集")
    @Tag("story-feat-096-state-allSucceeded")
    @Story("FEAT-096.state.allSucceeded: 全成功归集")
    void stateAllSucceeded() throws Exception { probe("stateAllSucceeded", 300); }

    @Test @DisplayName("Feat-096 乱序完成仍按原目标序返回")
    @Tag("story-feat-096-state-arrivalOrder")
    @Story("FEAT-096.state.arrivalOrder: 乱序完成仍按原目标序返回")
    void stateArrivalOrder() throws Exception { probe("stateArrivalOrder", 300); }

    @Test @DisplayName("Feat-096 AUTH未齐时停止确定未发送成员")
    @Tag("story-feat-096-stop-unsent")
    @Story("FEAT-096.stop.unsent: 停止确定未发送")
    void stopUnsent() throws Exception { probe("stopUnsent", 240); }

    @Test @DisplayName("Feat-096 已发送成员不可召回")
    @Tag("story-feat-096-stop-sent")
    @Story("FEAT-096.stop.sent: 已发送成员不可召回")
    void stopSent() throws Exception { probe("stopSent", 300); }

    @Test @DisplayName("Feat-096 多目标RDC不可达")
    @Tag("story-feat-096-auth-rdcDown")
    @Story("FEAT-096.auth.rdcDown: 多目标RDC不可达")
    void authRdcDown() throws Exception { probe("authRdcDown", 180); }

    @Test @DisplayName("Feat-096 多目标RDC不响应")
    @Tag("story-feat-096-auth-rdcTimeout")
    @Story("FEAT-096.auth.rdcTimeout: 多目标RDC不响应")
    void authRdcTimeout() throws Exception { probe("authRdcTimeout", 180); }

    @Test @DisplayName("Feat-096 多目标缺失原token")
    @Tag("story-feat-096-auth-identityMissing")
    @Story("FEAT-096.auth.identityMissing: 多目标缺失原token")
    void authIdentityMissing() throws Exception { probe("authIdentityMissing", 180); }

    @Test @DisplayName("Feat-096 多目标真实身份校验非法")
    @Tag("story-feat-096-auth-identityInvalid")
    @Story("FEAT-096.auth.identityInvalid: 多目标真实身份校验非法")
    void authIdentityInvalid() throws Exception { probe("authIdentityInvalid", 180); }

    @Test @DisplayName("Feat-096 多目标真实身份过期")
    @Tag("story-feat-096-auth-identityExpired")
    @Story("FEAT-096.auth.identityExpired: 多目标真实身份过期")
    void authIdentityExpired() throws Exception { probe("authIdentityExpired", 180); }

    @Test @DisplayName("Feat-096 多目标一个目标无权")
    @Tag("story-feat-096-auth-deny")
    @Story("FEAT-096.auth.deny: 多目标一个目标无权")
    void authDeny() throws Exception { probe("authDeny", 180); }

    @Test @DisplayName("Feat-096 判决未齐时禁止提前EXEC")
    @Tag("story-feat-096-auth-delayedVerdict")
    @Story("FEAT-096.auth.delayedVerdict: 判决未齐时禁止提前EXEC")
    void authDelayedVerdict() throws Exception { probe("authDelayedVerdict", 240); }

    @Test @DisplayName("Feat-096 一个目标判决缺失时整批拒绝")
    @Tag("story-feat-096-auth-missingVerdict")
    @Story("FEAT-096.auth.missingVerdict: 一个目标判决缺失时整批拒绝")
    void authMissingVerdict() throws Exception { probe("authMissingVerdict", 180); }

    @Test @DisplayName("Feat-096 无批准拒绝")
    @Tag("story-feat-096-approval-missing")
    @Story("FEAT-096.approval.missing: 无批准拒绝")
    void approvalMissing() throws Exception { probe("approvalMissing", 300); }

    @Test @DisplayName("Feat-096 跨目标批准挪用拒绝")
    @Tag("story-feat-096-approval-wrongTarget")
    @Story("FEAT-096.approval.wrongTarget: 跨目标批准挪用拒绝")
    void approvalWrongTarget() throws Exception { probe("approvalWrongTarget", 300); }

    @Test @DisplayName("Feat-096 跨父批次批准挪用拒绝")
    @Tag("story-feat-096-approval-wrongParent")
    @Story("FEAT-096.approval.wrongParent: 跨父批次批准挪用拒绝")
    void approvalWrongParent() throws Exception { probe("approvalWrongParent", 300); }

    @Test @DisplayName("Feat-096 批准有效时EXEC不重查RDC")
    @Tag("story-feat-096-approval-rdcDownAfterAllow")
    @Story("FEAT-096.approval.rdcDownAfterAllow: 批准有效时EXEC不重查RDC")
    void approvalRdcDownAfterAllow() throws Exception { probe("approvalRdcDownAfterAllow", 360); }

    @Test @DisplayName("Feat-096 Relay重启后验真实批准")
    @Tag("story-feat-096-approval-relayRestart")
    @Story("FEAT-096.approval.relayRestart: Relay重启后验真实批准")
    void approvalRelayRestart() throws Exception { probe("approvalRelayRestart", 480); }

    @Test @DisplayName("Feat-096 真实心跳健康失效后拒绝且恢复不迟到执行")
    @Tag("story-feat-096-registry-healthLost")
    @Story("FEAT-096.registry.healthLost: 目标健康失效拒绝")
    void registryHealthLost() throws Exception { probe("registryHealthLost", 420); }

    @Test @DisplayName("Feat-096 无候选拒绝")
    @Tag("story-feat-096-registry-noCandidates")
    @Story("FEAT-096.registry.noCandidates: 无候选拒绝")
    void registryNoCandidates() throws Exception { probe("registryNoCandidates", 180); }

    @Test @DisplayName("Feat-096 批准过期拒绝")
    @Tag("story-feat-096-approval-expired")
    @Story("FEAT-096.approval.expired: 批准过期拒绝")
    void approvalExpired() throws Exception { probe("approvalExpired", 420); }

    @Test @DisplayName("Feat-096 AUTH判决保存失败不确认")
    @Tag("story-feat-096-ack-authVerdictSave")
    @Story("FEAT-096.ack.authVerdictSave: AUTH判决保存失败不确认")
    void ackAuthVerdictSave() throws Exception { probe("ackAuthVerdictSave", 240); }

    @Test @DisplayName("Feat-096 未匹配响应缓冲写失败不丢弃")
    @Tag("story-feat-096-buffer-writeFailure")
    @Story("FEAT-096.buffer.writeFailure: 缓冲写失败不丢弃")
    void bufferWriteFailure() throws Exception { probe("bufferWriteFailure", 360); }

    @Test @DisplayName("Feat-096 响应先到后恢复原pending并匹配")
    @Tag("story-feat-096-buffer-matchAfterRestart")
    @Story("FEAT-096.buffer.matchAfterRestart: 响应先到后匹配")
    void bufferMatchAfterRestart() throws Exception { probe("bufferMatchAfterRestart", 360); }

    @Test @DisplayName("Feat-096 AUTH未齐重启恢复原拒绝判决")
    @Tag("story-feat-096-recovery-authPending")
    @Story("FEAT-096.recovery.authPending: AUTH未齐重启")
    void recoveryAuthPending() throws Exception { probe("recoveryAuthPending", 240); }

    @Test @DisplayName("Feat-096 原三目标EXEC无批准后不降级DIRECT")
    @Tag("story-feat-096-wire-noDowngrade")
    @Story("FEAT-096.wire.noDowngrade: 多目标无批准不降级")
    void wireNoDowngrade() throws Exception { probe("wireNoDowngrade", 180); }


    @Test @DisplayName("Feat-096 硬边界64合法（Feature A11）")
    @Tag("story-feat-096-input-max64")
    @Story("FEAT-096.input.max64: 硬边界64合法（Feature A11）")
    void inputMax64() throws Exception { probe("inputMax64", 1000); }

    @Test @DisplayName("Feat-096 混合流式输入拒绝（Feature A18/§4）")
    @Tag("story-feat-096-input-mixedmode")
    @Story("FEAT-096.input.mixedMode: 混合流式输入拒绝（Feature A18/§4）")
    void inputMixedMode() throws Exception { probe("inputMixedMode", 600); }

    @Test @DisplayName("Feat-096 三目标完整成功（Feature A4/A19/§6.1）")
    @Tag("story-feat-096-flow-batchthree")
    @Story("FEAT-096.flow.batchThree: 三目标完整成功（Feature A4/A19/§6.1）")
    void flowBatchThree() throws Exception { probe("flowBatchThree", 600); }

    @Test @DisplayName("Feat-096 callOutcome直接调用成功（Feature A12/A25）")
    @Tag("story-feat-096-direct-outcomeallow")
    @Story("FEAT-096.direct.outcomeAllow: callOutcome直接调用成功（Feature A12/A25）")
    void directOutcomeAllow() throws Exception { probe("directOutcomeAllow", 600); }

    @Test @DisplayName("Feat-096 callOutcome许可拒绝（Feature A12/A25/§6.4）")
    @Tag("story-feat-096-direct-outcomedeny")
    @Story("FEAT-096.direct.outcomeDeny: callOutcome许可拒绝（Feature A12/A25/§6.4）")
    void directOutcomeDeny() throws Exception { probe("directOutcomeDeny", 600); }

    @Test @DisplayName("Feat-096 callOutcome非法token（Feature A12/A25/§6.4）")
    @Tag("story-feat-096-direct-outcomeinvalid")
    @Story("FEAT-096.direct.outcomeInvalid: callOutcome非法token（Feature A12/A25/§6.4）")
    void directOutcomeInvalid() throws Exception { probe("directOutcomeInvalid", 600); }

    @Test @DisplayName("Feat-096 callOutcome过期token（Feature A12/A25/§6.4）")
    @Tag("story-feat-096-direct-outcomeexpired")
    @Story("FEAT-096.direct.outcomeExpired: callOutcome过期token（Feature A12/A25/§6.4）")
    void directOutcomeExpired() throws Exception { probe("directOutcomeExpired", 600); }

    @Test @DisplayName("Feat-096 callOutcomeRDC不可达（Feature A12/A25/§6.4）")
    @Tag("story-feat-096-direct-outcomerdcdown")
    @Story("FEAT-096.direct.outcomeRdcDown: callOutcomeRDC不可达（Feature A12/A25/§6.4）")
    void directOutcomeRdcDown() throws Exception { probe("directOutcomeRdcDown", 600); }

    @Test @DisplayName("Feat-096 callOutcome审计失败（Feature A12/A25/§6.4）")
    @Tag("story-feat-096-direct-outcomeauditdown")
    @Story("FEAT-096.direct.outcomeAuditDown: callOutcome审计失败（Feature A12/A25/§6.4）")
    void directOutcomeAuditDown() throws Exception { probe("directOutcomeAuditDown", 600); }

    @Test @DisplayName("Feat-096 callBatch单元素直接调用成功（Feature A12/A25）")
    @Tag("story-feat-096-direct-batchoneallow")
    @Story("FEAT-096.direct.batchOneAllow: callBatch单元素直接调用成功（Feature A12/A25）")
    void directBatchOneAllow() throws Exception { probe("directBatchOneAllow", 600); }

    @Test @DisplayName("Feat-096 callBatch单元素许可拒绝（Feature A12/A25/§6.4）")
    @Tag("story-feat-096-direct-batchonedeny")
    @Story("FEAT-096.direct.batchOneDeny: callBatch单元素许可拒绝（Feature A12/A25/§6.4）")
    void directBatchOneDeny() throws Exception { probe("directBatchOneDeny", 600); }

    @Test @DisplayName("Feat-096 callBatch单元素非法token（Feature A12/A25/§6.4）")
    @Tag("story-feat-096-direct-batchoneinvalid")
    @Story("FEAT-096.direct.batchOneInvalid: callBatch单元素非法token（Feature A12/A25/§6.4）")
    void directBatchOneInvalid() throws Exception { probe("directBatchOneInvalid", 600); }

    @Test @DisplayName("Feat-096 callBatch单元素过期token（Feature A12/A25/§6.4）")
    @Tag("story-feat-096-direct-batchoneexpired")
    @Story("FEAT-096.direct.batchOneExpired: callBatch单元素过期token（Feature A12/A25/§6.4）")
    void directBatchOneExpired() throws Exception { probe("directBatchOneExpired", 600); }

    @Test @DisplayName("Feat-096 callBatch单元素RDC不可达（Feature A12/A25/§6.4）")
    @Tag("story-feat-096-direct-batchonerdcdown")
    @Story("FEAT-096.direct.batchOneRdcDown: callBatch单元素RDC不可达（Feature A12/A25/§6.4）")
    void directBatchOneRdcDown() throws Exception { probe("directBatchOneRdcDown", 600); }

    @Test @DisplayName("Feat-096 callBatch单元素审计失败（Feature A12/A25/§6.4）")
    @Tag("story-feat-096-direct-batchoneauditdown")
    @Story("FEAT-096.direct.batchOneAuditDown: callBatch单元素审计失败（Feature A12/A25/§6.4）")
    void directBatchOneAuditDown() throws Exception { probe("directBatchOneAuditDown", 600); }

    @Test @DisplayName("Feat-096 全非流式不建SSE（Feature A8）")
    @Tag("story-feat-096-flow-nonstreaming")
    @Story("FEAT-096.flow.nonStreaming: 全非流式不建SSE（Feature A8）")
    void flowNonStreaming() throws Exception { probe("flowNonStreaming", 600); }

    @Test @DisplayName("Feat-096 一个目标不广播副本（Feature A16/§6.2）")
    @Tag("story-feat-096-flow-singlereplica")
    @Story("FEAT-096.flow.singleReplica: 一个目标不广播副本（Feature A16/§6.2）")
    void flowSingleReplica() throws Exception { probe("flowSingleReplica", 600); }

    @Test @DisplayName("Feat-096 多目标RDC数据库故障（Feature A9/A10/A21/§6.4）")
    @Tag("story-feat-096-auth-rdcdatabase")
    @Story("FEAT-096.auth.rdcDatabase: 多目标RDC数据库故障（Feature A9/A10/A21/§6.4）")
    void authRdcDatabase() throws Exception { probe("authRdcDatabase", 600); }

    @Test @DisplayName("Feat-096 多目标身份依赖故障（Feature A9/A10/A21/§6.4）")
    @Tag("story-feat-096-auth-identitydependency")
    @Story("FEAT-096.auth.identityDependency: 多目标身份依赖故障（Feature A9/A10/A21/§6.4）")
    void authIdentityDependency() throws Exception { probe("authIdentityDependency", 600); }

    @Test @DisplayName("Feat-096 多目标可靠审计失败（Feature A9/A10/A21/§6.4）")
    @Tag("story-feat-096-auth-auditfailure")
    @Story("FEAT-096.auth.auditFailure: 多目标可靠审计失败（Feature A9/A10/A21/§6.4）")
    void authAuditFailure() throws Exception { probe("authAuditFailure", 600); }

    @Test @DisplayName("Feat-096 多目标RDC真实400参数拒绝（Feature A9/A10/A21/§6.4）")
    @Tag("story-feat-096-auth-validationerror")
    @Story("FEAT-096.auth.validationError: 多目标RDC真实400参数拒绝（Feature A9/A10/A21/§6.4）")
    void authValidationError() throws Exception { probe("authValidationError", 600); }

    @Test @DisplayName("Feat-096 非实际allow不得批准（Feature A10）")
    @Tag("story-feat-096-auth-bypassed")
    @Story("FEAT-096.auth.bypassed: 非实际allow不得批准（Feature A10）")
    void authBypassed() throws Exception { probe("authBypassed", 600); }

    @Test @DisplayName("Feat-096 新批次实时见撤权（Feature A24）")
    @Tag("story-feat-096-auth-revokenextbatch")
    @Story("FEAT-096.auth.revokeNextBatch: 新批次实时见撤权（Feature A24）")
    void authRevokeNextBatch() throws Exception { probe("authRevokeNextBatch", 600); }

    @Test @DisplayName("Feat-096 新DIRECT实时见撤权（Feature A24）")
    @Tag("story-feat-096-direct-revokenextrequest")
    @Story("FEAT-096.direct.revokeNextRequest: 新DIRECT实时见撤权（Feature A24）")
    void directRevokeNextRequest() throws Exception { probe("directRevokeNextRequest", 600); }

    @Test @DisplayName("Feat-096 跨主体批准挪用拒绝（Feature A20/§6.4）")
    @Tag("story-feat-096-approval-wrongsubject")
    @Story("FEAT-096.approval.wrongSubject: 跨主体批准挪用拒绝（Feature A20/§6.4）")
    void approvalWrongSubject() throws Exception { probe("approvalWrongSubject", 600); }

    @Test @DisplayName("Feat-096 跨租户批准挪用拒绝（Feature A20/§6.4）")
    @Tag("story-feat-096-approval-wrongtenant")
    @Story("FEAT-096.approval.wrongTenant: 跨租户批准挪用拒绝（Feature A20/§6.4）")
    void approvalWrongTenant() throws Exception { probe("approvalWrongTenant", 600); }

    @Test @DisplayName("Feat-096 跨caller批准挪用拒绝（Feature A20/§6.4）")
    @Tag("story-feat-096-approval-wrongcaller")
    @Story("FEAT-096.approval.wrongCaller: 跨caller批准挪用拒绝（Feature A20/§6.4）")
    void approvalWrongCaller() throws Exception { probe("approvalWrongCaller", 600); }

    @Test @DisplayName("Feat-096 批准保存失败不回allow（Feature A20）")
    @Tag("story-feat-096-approval-savefailure")
    @Story("FEAT-096.approval.saveFailure: 批准保存失败不回allow（Feature A20）")
    void approvalSaveFailure() throws Exception { probe("approvalSaveFailure", 600); }

    @Test @DisplayName("Feat-096 多Relay实例共享批准（Feature A20）")
    @Tag("story-feat-096-approval-relayswitch")
    @Story("FEAT-096.approval.relaySwitch: 多Relay实例共享批准（Feature A20）")
    void approvalRelaySwitch() throws Exception { probe("approvalRelaySwitch", 600); }

    @Test @DisplayName("Feat-096 已有批准不承诺实时撤权（Feature A24）")
    @Tag("story-feat-096-approval-revokeafterallow")
    @Story("FEAT-096.approval.revokeAfterAllow: 已有批准不承诺实时撤权（Feature A24）")
    void approvalRevokeAfterAllow() throws Exception { probe("approvalRevokeAfterAllow", 600); }

    @Test @DisplayName("Feat-096 中间caller继续传原token（Feature L2§3.5/A22）")
    @Tag("story-feat-096-wire-nestedtoken")
    @Story("FEAT-096.wire.nestedToken: 中间caller继续传原token（Feature L2§3.5/A22）")
    void wireNestedToken() throws Exception { probe("wireNestedToken", 600); }

    @Test @DisplayName("Feat-096 缺失请求模式拒绝（Feature A22/A26）")
    @Tag("story-feat-096-wire-missingmode")
    @Story("FEAT-096.wire.missingMode: 缺失请求模式拒绝（Feature A22/A26）")
    void wireMissingMode() throws Exception { probe("wireMissingMode", 600); }

    @Test @DisplayName("Feat-096 未知请求模式拒绝（Feature A22/A26）")
    @Tag("story-feat-096-wire-unknownmode")
    @Story("FEAT-096.wire.unknownMode: 未知请求模式拒绝（Feature A22/A26）")
    void wireUnknownMode() throws Exception { probe("wireUnknownMode", 600); }

    @Test @DisplayName("Feat-096 与原批固定模式冲突拒绝（Feature A22/A26）")
    @Tag("story-feat-096-wire-conflictingmode")
    @Story("FEAT-096.wire.conflictingMode: 与原批固定模式冲突拒绝（Feature A22/A26）")
    void wireConflictingMode() throws Exception { probe("wireConflictingMode", 600); }

    @Test @DisplayName("Feat-096 DIRECT携带原始多目标拒绝（Feature A22/A26）")
    @Tag("story-feat-096-wire-directmany")
    @Story("FEAT-096.wire.directMany: DIRECT携带原始多目标拒绝（Feature A22/A26）")
    void wireDirectMany() throws Exception { probe("wireDirectMany", 600); }

    @Test @DisplayName("Feat-096 正文不得覆盖通信关联或身份（Feature §6.2/§8）")
    @Tag("story-feat-096-wire-payloadisolation")
    @Story("FEAT-096.wire.payloadIsolation: 正文不得覆盖通信关联或身份（Feature §6.2/§8）")
    void wirePayloadIsolation() throws Exception { probe("wirePayloadIsolation", 600); }

    @Test @DisplayName("Feat-096 每Invoke执行身份复核（Feature A22/§7.1）")
    @Tag("story-feat-096-callee-verifysuccess")
    @Story("FEAT-096.callee.verifySuccess: 每Invoke执行身份复核（Feature A22/§7.1）")
    void calleeVerifySuccess() throws Exception { probe("calleeVerifySuccess", 600); }

    @Test @DisplayName("Feat-096 callee身份失败不Invoke（Feature A22）")
    @Tag("story-feat-096-callee-verifyfailure")
    @Story("FEAT-096.callee.verifyFailure: callee身份失败不Invoke（Feature A22）")
    void calleeVerifyFailure() throws Exception { probe("calleeVerifyFailure", 600); }

    @Test @DisplayName("Feat-096 callee审计失败不Invoke（Feature A22）")
    @Tag("story-feat-096-callee-auditfailure")
    @Story("FEAT-096.callee.auditFailure: callee审计失败不Invoke（Feature A22）")
    void calleeAuditFailure() throws Exception { probe("calleeAuditFailure", 600); }

    @Test @DisplayName("Feat-096 全部无成功归集（Feature A3/A15/§6.3）")
    @Tag("story-feat-096-state-nosuccess")
    @Story("FEAT-096.state.noSuccess: 全部无成功归集（Feature A3/A15/§6.3）")
    void stateNoSuccess() throws Exception { probe("stateNoSuccess", 600); }

    @Test @DisplayName("Feat-096 跨作用域查询拒绝（Feature A15/§4）")
    @Tag("story-feat-096-query-crossscope")
    @Story("FEAT-096.query.crossScope: 跨作用域查询拒绝（Feature A15/§4）")
    void queryCrossScope() throws Exception { probe("queryCrossScope", 600); }

    @Test @DisplayName("Feat-096 受理后重启原记录可查（Feature A1/A13）")
    @Tag("story-feat-096-store-admissionrestart")
    @Story("FEAT-096.store.admissionRestart: 受理后重启原记录可查（Feature A1/A13）")
    void storeAdmissionRestart() throws Exception { probe("storeAdmissionRestart", 600); }

    @Test @DisplayName("Feat-096 EXEC保存失败（Feature A13/A23/§6.1）")
    @Tag("story-feat-096-store-execwrite")
    @Story("FEAT-096.store.execWrite: EXEC保存失败（Feature A13/A23/§6.1）")
    void storeExecWrite() throws Exception { probe("storeExecWrite", 600); }

    @Test @DisplayName("Feat-096 Redis基础设施故障恢复点（Feature §2/§6.1）")
    @Tag("story-feat-096-store-rediscrashboundary")
    @Story("FEAT-096.store.redisCrashBoundary: Redis基础设施故障恢复点（Feature §2/§6.1）")
    void storeRedisCrashBoundary() throws Exception { probe("storeRedisCrashBoundary", 600); }

    @Test @DisplayName("Feat-096 caller响应保存失败不ACK（Feature A2/§6.1）")
    @Tag("story-feat-096-ack-callersavefailure")
    @Story("FEAT-096.ack.callerSaveFailure: caller响应保存失败不ACK（Feature A2/§6.1）")
    void ackCallerSaveFailure() throws Exception { probe("ackCallerSaveFailure", 600); }

    @Test @DisplayName("Feat-096 callee投影失败不ACK（Feature A2/§6.6）")
    @Tag("story-feat-096-ack-calleesavefailure")
    @Story("FEAT-096.ack.calleeSaveFailure: callee投影失败不ACK（Feature A2/§6.6）")
    void ackCalleeSaveFailure() throws Exception { probe("ackCalleeSaveFailure", 600); }

    @Test @DisplayName("Feat-096 未匹配响应到期可靠死信（Feature A6）")
    @Tag("story-feat-096-buffer-ttldeadletter")
    @Story("FEAT-096.buffer.ttlDeadLetter: 未匹配响应到期可靠死信（Feature A6）")
    void bufferTtlDeadLetter() throws Exception { probe("bufferTtlDeadLetter", 600); }

    @Test @DisplayName("Feat-096 死信转存失败不ACK（Feature A6）")
    @Tag("story-feat-096-buffer-deadletterfailure")
    @Story("FEAT-096.buffer.deadLetterFailure: 死信转存失败不ACK（Feature A6）")
    void bufferDeadLetterFailure() throws Exception { probe("bufferDeadLetterFailure", 600); }

    @Test @DisplayName("Feat-096 获批且EXEC确定未发重启（Feature A5/A14/A23/A26）")
    @Tag("story-feat-096-recovery-approvedunsent")
    @Story("FEAT-096.recovery.approvedUnsent: 获批且EXEC确定未发重启（Feature A5/A14/A23/A26）")
    void recoveryApprovedUnsent() throws Exception { probe("recoveryApprovedUnsent", 600); }

    @Test @DisplayName("Feat-096 批准过期且确定未发重启（Feature A5/A14/A23/A26）")
    @Tag("story-feat-096-recovery-expiredunsent")
    @Story("FEAT-096.recovery.expiredUnsent: 批准过期且确定未发重启（Feature A5/A14/A23/A26）")
    void recoveryExpiredUnsent() throws Exception { probe("recoveryExpiredUnsent", 600); }

    @Test @DisplayName("Feat-096 过期重新AUTH遇撤权（Feature A5/A14/A23/A26）")
    @Tag("story-feat-096-recovery-expireddenied")
    @Story("FEAT-096.recovery.expiredDenied: 过期重新AUTH遇撤权（Feature A5/A14/A23/A26）")
    void recoveryExpiredDenied() throws Exception { probe("recoveryExpiredDenied", 600); }

    @Test @DisplayName("Feat-096 EXEC已发或发送未知重启（Feature A5/A14/A23/A26）")
    @Tag("story-feat-096-recovery-execunknown")
    @Story("FEAT-096.recovery.execUnknown: EXEC已发或发送未知重启（Feature A5/A14/A23/A26）")
    void recoveryExecUnknown() throws Exception { probe("recoveryExecUnknown", 600); }

    @Test @DisplayName("Feat-096 DIRECT确定未发重启（Feature A5/A14/A23/A26）")
    @Tag("story-feat-096-recovery-directunsent")
    @Story("FEAT-096.recovery.directUnsent: DIRECT确定未发重启（Feature A5/A14/A23/A26）")
    void recoveryDirectUnsent() throws Exception { probe("recoveryDirectUnsent", 600); }

    @Test @DisplayName("Feat-096 DIRECT已发未知重启（Feature A5/A14/A23/A26）")
    @Tag("story-feat-096-recovery-directunknown")
    @Story("FEAT-096.recovery.directUnknown: DIRECT已发未知重启（Feature A5/A14/A23/A26）")
    void recoveryDirectUnknown() throws Exception { probe("recoveryDirectUnknown", 600); }

    @Test @DisplayName("Feat-096 在途重启后响应销账（Feature A5/A14/A23/A26）")
    @Tag("story-feat-096-recovery-pendingresult")
    @Story("FEAT-096.recovery.pendingResult: 在途重启后响应销账（Feature A5/A14/A23/A26）")
    void recoveryPendingResult() throws Exception { probe("recoveryPendingResult", 600); }

    @Test @DisplayName("Feat-096 第K条确定未发瞬时失败（Feature A7/A14/§6.5）")
    @Tag("story-feat-096-dispatch-retryable")
    @Story("FEAT-096.dispatch.retryable: 第K条确定未发瞬时失败（Feature A7/A14/§6.5）")
    void dispatchRetryable() throws Exception { probe("dispatchRetryable", 600); }

    @Test @DisplayName("Feat-096 第K条确定永久失败（Feature A7/A14/§6.5）")
    @Tag("story-feat-096-dispatch-permanent")
    @Story("FEAT-096.dispatch.permanent: 第K条确定永久失败（Feature A7/A14/§6.5）")
    void dispatchPermanent() throws Exception { probe("dispatchPermanent", 600); }

    @Test @DisplayName("Feat-096 第K条发送确认丢失（Feature A7/A14/§6.5）")
    @Tag("story-feat-096-dispatch-unknown")
    @Story("FEAT-096.dispatch.unknown: 第K条发送确认丢失（Feature A7/A14/§6.5）")
    void dispatchUnknown() throws Exception { probe("dispatchUnknown", 600); }

    @Test @DisplayName("Feat-096 发送未知成员不可假取消（Feature A17/§4）")
    @Tag("story-feat-096-stop-unknown")
    @Story("FEAT-096.stop.unknown: 发送未知成员不可假取消（Feature A17/§4）")
    void stopUnknown() throws Exception { probe("stopUnknown", 600); }

    @Test @DisplayName("Feat-096 停止与发送竞争（Feature A17/§4）")
    @Tag("story-feat-096-stop-race")
    @Story("FEAT-096.stop.race: 停止与发送竞争（Feature A17/§4）")
    void stopRace() throws Exception { probe("stopRace", 600); }

    @Test @DisplayName("Feat-096 跨作用域停止拒绝（Feature A17）")
    @Tag("story-feat-096-stop-crossscope")
    @Story("FEAT-096.stop.crossScope: 跨作用域停止拒绝（Feature A17）")
    void stopCrossScope() throws Exception { probe("stopCrossScope", 600); }

    @Test @DisplayName("Feat-096 总并发有界（Feature A11）")
    @Tag("story-feat-096-capacity-globalconcurrency")
    @Story("FEAT-096.capacity.globalConcurrency: 总并发有界（Feature A11）")
    void capacityGlobalConcurrency() throws Exception { probe("capacityGlobalConcurrency", 600); }

    @Test @DisplayName("Feat-096 单目标配额有界（Feature A11）")
    @Tag("story-feat-096-capacity-peragentquota")
    @Story("FEAT-096.capacity.perAgentQuota: 单目标配额有界（Feature A11）")
    void capacityPerAgentQuota() throws Exception { probe("capacityPerAgentQuota", 600); }

    @Test @DisplayName("Feat-096 排队到期反馈（Feature A11）")
    @Tag("story-feat-096-capacity-queuetimeout")
    @Story("FEAT-096.capacity.queueTimeout: 排队到期反馈（Feature A11）")
    void capacityQueueTimeout() throws Exception { probe("capacityQueueTimeout", 600); }

    @Test @DisplayName("Feat-096 callee原车道并发保护保持（Feature A11）")
    @Tag("story-feat-096-capacity-calleelanes")
    @Story("FEAT-096.capacity.calleeLanes: callee原车道并发保护保持（Feature A11）")
    void capacityCalleeLanes() throws Exception { probe("capacityCalleeLanes", 600); }

    @Test @DisplayName("Feat-096 SSE EOF不当任务完成（Feature A8）")
    @Tag("story-feat-096-stream-eofnotterminal")
    @Story("FEAT-096.stream.eofNotTerminal: SSE EOF不当任务完成（Feature A8）")
    void streamEofNotTerminal() throws Exception { probe("streamEofNotTerminal", 600); }

    @Test @DisplayName("Feat-096 过期引用拒绝（Feature A8）")
    @Tag("story-feat-096-stream-expiredref")
    @Story("FEAT-096.stream.expiredRef: 过期引用拒绝（Feature A8）")
    void streamExpiredRef() throws Exception { probe("streamExpiredRef", 600); }

    @Test @DisplayName("Feat-096 跨租户引用拒绝（Feature A8）")
    @Tag("story-feat-096-stream-crosstenant")
    @Story("FEAT-096.stream.crossTenant: 跨租户引用拒绝（Feature A8）")
    void streamCrossTenant() throws Exception { probe("streamCrossTenant", 600); }

    @Test @DisplayName("Feat-096 订阅超限拒绝（Feature A8）")
    @Tag("story-feat-096-stream-overquota")
    @Story("FEAT-096.stream.overQuota: 订阅超限拒绝（Feature A8）")
    void streamOverQuota() throws Exception { probe("streamOverQuota", 600); }

    @Test @DisplayName("Feat-096 期限超有效期接纳前拒绝（Feature A24）")
    @Tag("story-feat-096-token-deadlinebudget")
    @Story("FEAT-096.token.deadlineBudget: 期限超有效期接纳前拒绝（Feature A24）")
    void tokenDeadlineBudget() throws Exception { probe("tokenDeadlineBudget", 600); }

    @Test @DisplayName("Feat-096 运行中过期不发新DIRECT（Feature A24）")
    @Tag("story-feat-096-token-expirebeforedirect")
    @Story("FEAT-096.token.expireBeforeDirect: 运行中过期不发新DIRECT（Feature A24）")
    void tokenExpireBeforeDirect() throws Exception { probe("tokenExpireBeforeDirect", 600); }

    @Test @DisplayName("Feat-096 运行中过期不发新EXEC（Feature A24）")
    @Tag("story-feat-096-token-expirebeforeexec")
    @Story("FEAT-096.token.expireBeforeExec: 运行中过期不发新EXEC（Feature A24）")
    void tokenExpireBeforeExec() throws Exception { probe("tokenExpireBeforeExec", 600); }

    @Test @DisplayName("Feat-096 日志模型结果不泄漏token（Feature A24/§6.4）")
    @Tag("story-feat-096-token-noleak")
    @Story("FEAT-096.token.noLeak: 日志模型结果不泄漏token（Feature A24/§6.4）")
    void tokenNoLeak() throws Exception { probe("tokenNoLeak", 600); }

    @Test @DisplayName("Feat-096 终态清理认证材料（Feature A24）")
    @Tag("story-feat-096-token-terminalcleanup")
    @Story("FEAT-096.token.terminalCleanup: 终态清理认证材料（Feature A24）")
    void tokenTerminalCleanup() throws Exception { probe("tokenTerminalCleanup", 600); }

    @Test @DisplayName("Feat-096 未知及死信有界保留处置（Feature A24）")
    @Tag("story-feat-096-token-unresolvedretention")
    @Story("FEAT-096.token.unresolvedRetention: 未知及死信有界保留处置（Feature A24）")
    void tokenUnresolvedRetention() throws Exception { probe("tokenUnresolvedRetention", 600); }

    @Test @DisplayName("Feat-096 outcomeRDC数据库故障（Feature A25/§6.4）")
    @Tag("story-feat-096-direct-outcomerdcdatabase")
    @Story("FEAT-096.direct.outcomeRdcDatabase: outcomeRDC数据库故障（Feature A25/§6.4）")
    void directOutcomeRdcDatabase() throws Exception { probe("directOutcomeRdcDatabase", 600); }

    @Test @DisplayName("Feat-096 outcomeRDC无响应（Feature A25/§6.4）")
    @Tag("story-feat-096-direct-outcomerdctimeout")
    @Story("FEAT-096.direct.outcomeRdcTimeout: outcomeRDC无响应（Feature A25/§6.4）")
    void directOutcomeRdcTimeout() throws Exception { probe("directOutcomeRdcTimeout", 600); }

    @Test @DisplayName("Feat-096 outcome身份依赖故障（Feature A25/§6.4）")
    @Tag("story-feat-096-direct-outcomeidentitydependency")
    @Story("FEAT-096.direct.outcomeIdentityDependency: outcome身份依赖故障（Feature A25/§6.4）")
    void directOutcomeIdentityDependency() throws Exception { probe("directOutcomeIdentityDependency", 600); }

    @Test @DisplayName("Feat-096 batchOneRDC数据库故障（Feature A25/§6.4）")
    @Tag("story-feat-096-direct-batchonerdcdatabase")
    @Story("FEAT-096.direct.batchOneRdcDatabase: batchOneRDC数据库故障（Feature A25/§6.4）")
    void directBatchOneRdcDatabase() throws Exception { probe("directBatchOneRdcDatabase", 600); }

    @Test @DisplayName("Feat-096 batchOneRDC无响应（Feature A25/§6.4）")
    @Tag("story-feat-096-direct-batchonerdctimeout")
    @Story("FEAT-096.direct.batchOneRdcTimeout: batchOneRDC无响应（Feature A25/§6.4）")
    void directBatchOneRdcTimeout() throws Exception { probe("directBatchOneRdcTimeout", 600); }

    @Test @DisplayName("Feat-096 batchOne身份依赖故障（Feature A25/§6.4）")
    @Tag("story-feat-096-direct-batchoneidentitydependency")
    @Story("FEAT-096.direct.batchOneIdentityDependency: batchOne身份依赖故障（Feature A25/§6.4）")
    void directBatchOneIdentityDependency() throws Exception { probe("directBatchOneIdentityDependency", 600); }

}

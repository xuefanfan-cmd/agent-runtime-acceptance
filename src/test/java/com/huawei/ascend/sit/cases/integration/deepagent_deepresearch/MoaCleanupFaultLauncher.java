package com.huawei.ascend.sit.cases.integration.deepagent_deepresearch;

import com.huawei.ascend.sit.config.TestConfig;
import com.huawei.ascend.sit.lifecycle.*;
import java.nio.file.*;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.awaitility.Awaitility.await;

/** Test-owned launcher through the public SPI; one disposable Linux PID/user/mount namespace. */
final class MoaCleanupFaultLauncher implements SutLauncher, AutoCloseable {
    final TestConfig config;
    final Path root;
    Process supervisor;
    MoaCleanupFaultLauncher(TestConfig config, Path root) { this.config=config; this.root=root; }
    @Override public SutInstance start(SutAgent agent, AgentConfig options) {
        if(!agent.name().equals("l1")) return new MoaAcceptanceLauncher(config).start(agent,options);
        try {
            Files.createDirectories(root);
            int port;
            try(var socket=new ServerSocket(0)){port=socket.getLocalPort();}
            options.port(port);
            var command=new ArrayList<String>();
            command.add(Path.of(System.getProperty("java.home"),"bin/java").toString());
            options.jvmSystemProperties().forEach((k,v)->command.add("-D"+k+"="+v));
            command.add("-DLOG_HOME="+root);
            String repository = config.getString("sut.m2.repo", MoaAcceptanceLauncher.defaultMavenRepository());
            MoaAcceptanceLauncher.appendApplicationCommand(command, agent.artifact().jarPath(repository));
            command.addAll(options.toProgramArgs());
            var payload=Map.of("command",command,"environment",options.environment(),
                    "hostNamespace",Files.readSymbolicLink(Path.of("/proc/self/ns/pid")).toString());
            supervisor=new ProcessBuilder("unshare","--user","--map-root-user","--pid","--fork","--mount-proc",
                    "python3",Path.of("src/test/resources/testdata/integration/feat129_130/namespace_host.py").toAbsolutePath().toString(),root.toString())
                    .redirectErrorStream(true).redirectOutput(root.resolve("supervisor.log").toFile()).start();
            try(var stdin=supervisor.getOutputStream()){stdin.write(MoaSkillAcceptanceFixture.JSON.writeValueAsBytes(payload));}
            var http=com.huawei.ascend.sit.transport.HttpClients.newHttp1Client();
            String url="http://127.0.0.1:"+port;
            await().atMost(Duration.ofSeconds(180)).ignoreExceptions().until(()->{
                if(!supervisor.isAlive())throw new IllegalStateException("isolated supervisor stopped");
                return http.send(HttpRequest.newBuilder(URI.create(url+"/actuator/health/readiness"))
                        .timeout(Duration.ofSeconds(2)).GET().build(),HttpResponse.BodyHandlers.discarding()).statusCode()==200;
            });
            return new ManagedSutInstance(agent.name(),supervisor.pid(),port,url,supervisor,root.resolve("stdout.log"));
        } catch(Exception failure) { close(); throw new IllegalStateException("A65 isolated startup failed",failure); }
    }
    @Override public void close() {
        try {
            Files.createDirectories(root);Files.writeString(root.resolve("stop"),"stop");
            if(supervisor!=null&&!supervisor.waitFor(10,TimeUnit.SECONDS))supervisor.destroy();
        } catch(Exception failure){throw new IllegalStateException("A65 supervisor cleanup failed",failure);}
    }
}

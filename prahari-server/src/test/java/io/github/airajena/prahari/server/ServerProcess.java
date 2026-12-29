package io.github.airajena.prahari.server;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** A Prahari in a process of its own, so that a test can kill it. */
final class ServerProcess implements AutoCloseable {

    private final Process process;
    private final int adminPort;
    private final int decisionPort;

    private ServerProcess(Process process, int adminPort, int decisionPort) {
        this.process = process;
        this.adminPort = adminPort;
        this.decisionPort = decisionPort;
    }

    /**
     * Starts it and waits until it takes decisions.
     *
     * @param log gets everything the process prints
     */
    static ServerProcess start(
            Class<?> main, List<String> javaOptions, TestDatabase database, Path data, File log, String... settings)
            throws IOException, InterruptedException {
        int adminPort = LifecycleTest.freePort();
        int decisionPort = LifecycleTest.freePort();
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(javaOptions);
        command.add(main.getName());
        String[] all = new String[settings.length + 2];
        all[0] = "--server.port=" + adminPort;
        all[1] = "--prahari.decision-port=" + decisionPort;
        System.arraycopy(settings, 0, all, 2, settings.length);
        command.addAll(List.of(TestServer.arguments(database.url(), data, all)));
        ProcessBuilder builder = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log));
        builder.environment().put("CLASSPATH", System.getProperty("java.class.path"));
        ServerProcess server = new ServerProcess(builder.start(), adminPort, decisionPort);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        while (!LifecycleTest.isOpen(adminPort) || !LifecycleTest.isOpen(decisionPort)) {
            if (!server.process.isAlive() || System.nanoTime() > deadline) {
                server.close();
                throw new IOException("the server did not start, see " + log);
            }
            Thread.sleep(20);
        }
        return server;
    }

    String target() {
        return "127.0.0.1:" + decisionPort;
    }

    URI admin() {
        return URI.create("http://127.0.0.1:" + adminPort);
    }

    /** Its exit code. Fails after 30 seconds. */
    int awaitExit() throws InterruptedException {
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            throw new IllegalStateException("the server still runs");
        }
        return process.exitValue();
    }

    /** Like {@code kill -9}: the process gets no chance to finish anything. */
    void kill() throws InterruptedException {
        process.destroyForcibly().waitFor();
    }

    /** Waits for the end, or Windows would not let the test delete the files. */
    @Override
    public void close() {
        process.destroyForcibly().onExit().join();
    }
}

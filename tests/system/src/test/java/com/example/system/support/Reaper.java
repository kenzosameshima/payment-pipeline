package com.example.system.support;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Kills the services when the tests' JVM is gone, however it went: a shutdown hook does not run when that JVM is killed
 * or halted. It is a process of its own that reads process ids from its input. The input ends when the other end does,
 * and then every process named on it is killed. Testcontainers does the same for the containers.
 */
public final class Reaper implements AutoCloseable {

    private final Process process;
    private final PrintStream input;

    Reaper(File output) {
        try {
            process = new ProcessBuilder(ServiceProcess.JAVA, "-Xmx32m", "-XX:TieredStopAtLevel=1",
                    "-cp", new File(Reaper.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getPath(), Reaper.class.getName())
                    .redirectErrorStream(true)
                    .redirectOutput(output)
                    .start();
        } catch (IOException | java.net.URISyntaxException ex) {
            throw new IllegalStateException("Cannot start the reaper", ex);
        }
        input = new PrintStream(process.getOutputStream(), true, StandardCharsets.UTF_8);
    }

    void watch(Process service) {
        input.println(service.pid());
        if (input.checkError()) {
            service.destroyForcibly();
            throw new IllegalStateException("The reaper is gone; a service must not run without it");
        }
    }

    @Override
    public void close() {
        input.close();
    }

    public static void main(String[] args) throws IOException {
        // A handle also knows when its process started, so a process that got a dead one's id later is left alone.
        List<ProcessHandle> services = new ArrayList<>();
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            for (String line = lines.readLine(); line != null; line = lines.readLine()) {
                Optional<ProcessHandle> service = ProcessHandle.of(Long.parseLong(line.trim()));
                service.ifPresent(services::add);
            }
        } finally {
            services.forEach(ProcessHandle::destroyForcibly);
        }
    }
}

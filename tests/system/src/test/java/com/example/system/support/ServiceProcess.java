package com.example.system.support;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * One service, run from its packaged jar in a JVM of its own, so that it can be killed like a real one. It keeps its port
 * and settings over a restart, and its log in {@code target/service-logs/<name>.log}.
 */
public final class ServiceProcess {

    static final String JAVA = Path.of(System.getProperty("java.home"), "bin", "java").toString();

    private static final Logger log = LoggerFactory.getLogger(ServiceProcess.class);
    private static final Duration START_LIMIT = Duration.ofSeconds(90);

    private final String name;
    private final Path jar;
    private final String healthPath;
    private final Map<String, String> settings;
    private final int port;
    private final Path logFile;
    private final Reaper reaper;

    private Process process;

    ServiceProcess(String name, Path jar, String healthPath, int port, Map<String, String> settings, Path logs, Reaper reaper) {
        if (!Files.isRegularFile(jar)) {
            throw new IllegalStateException(jar.toAbsolutePath().normalize() + " does not exist. Package the services first: "
                    + "./mvnw package -DskipTests");
        }
        this.name = name;
        this.jar = jar;
        this.healthPath = healthPath;
        this.port = port;
        this.settings = settings;
        this.logFile = logs.resolve(name + ".log");
        this.reaper = reaper;
    }

    public String name() {
        return name;
    }

    public String url() {
        return "http://localhost:" + port;
    }

    /** Starts the process without waiting for it to be ready. */
    public synchronized void start() {
        if (isRunning()) {
            return;
        }
        note("started");
        // A small heap and only the quick compiler: five of these start at the same time and live for minutes.
        ProcessBuilder builder = new ProcessBuilder(JAVA, "-Xmx256m", "-XX:TieredStopAtLevel=1", "-jar", jar.toString())
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
        builder.environment().putAll(settings);
        try {
            process = builder.start();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        reaper.watch(process);
    }

    public void awaitReady() {
        Instant deadline = Instant.now().plus(START_LIMIT);
        while (!isReady()) {
            if (!isRunning() || Instant.now().isAfter(deadline)) {
                throw new IllegalStateException(name + (isRunning() ? " is not ready after " + START_LIMIT : " exited while starting")
                        + ". Its log ends with:\n" + logTail(60));
            }
            pause();
        }
    }

    /** Ends the process at once, as a crash does: nothing is flushed, committed or said goodbye to. */
    public synchronized void kill() {
        if (process == null) {
            return;
        }
        process.destroyForcibly();
        try {
            if (!process.waitFor(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException(name + " did not die");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
        note("killed");
        log.info("Killed {}", name);
    }

    public synchronized boolean isRunning() {
        return process != null && process.isAlive();
    }

    private boolean isReady() {
        try {
            return Http.get(url() + healthPath, null).status() == 200;
        } catch (UncheckedIOException ex) {
            return false;
        }
    }

    public String logTail(int lines) {
        try {
            // Not strict about the encoding: the process may have died in the middle of a character.
            List<String> all = new String(Files.readAllBytes(logFile), StandardCharsets.UTF_8).lines().toList();
            return String.join("\n", all.subList(Math.max(0, all.size() - lines), all.size()));
        } catch (IOException ex) {
            return "(no log: " + ex + ")";
        }
    }

    Path logFile() {
        return logFile;
    }

    /** Marks the log, which goes on over restarts. */
    void note(String what) {
        try {
            Files.writeString(logFile, "======== " + Instant.now() + " " + what + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static void pause() {
        try {
            Thread.sleep(100);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }
}

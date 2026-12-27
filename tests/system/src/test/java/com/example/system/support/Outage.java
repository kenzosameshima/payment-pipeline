package com.example.system.support;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;

/** Takes a container down and brings the same one back, with its data. Its port is bound to a fixed one, so it stays. */
final class Outage {

    private static final Logger log = LoggerFactory.getLogger(Outage.class);

    private Outage() {
    }

    /** Kills the server in the container. Connections break and new ones are refused, as when the machine it is on dies. */
    static void begin(GenericContainer<?> container, String name) {
        DockerClientFactory.instance().client().killContainerCmd(container.getContainerId()).exec();
        log.info("Killed {}", name);
    }

    static void end(GenericContainer<?> container, String name) {
        if (!isDown(container)) {
            return;
        }
        DockerClientFactory.instance().client().startContainerCmd(container.getContainerId()).exec();
        log.info("Started {} again", name);
    }

    static boolean isDown(GenericContainer<?> container) {
        return !Boolean.TRUE.equals(DockerClientFactory.instance().client()
                .inspectContainerCmd(container.getContainerId()).exec().getState().getRunning());
    }
}

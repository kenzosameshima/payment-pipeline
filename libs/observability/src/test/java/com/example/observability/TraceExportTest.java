package com.example.observability;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Traces really leave the service. What sends them is found at run time, so a version of it that does not fit the other
 * libraries would only be noticed by the traces that are missing.
 */
class TraceExportTest {

    private record Received(String method, String path, String contentType, String body) {
    }

    @Test
    void sendsAFinishedStepToTheConfiguredEndpoint() throws Exception {
        BlockingQueue<Received> requests = new LinkedBlockingQueue<>();
        HttpServer collector = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        collector.createContext("/", exchange -> {
            requests.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders().getFirst("Content-Type"),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1)));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        collector.start();
        try {
            // Closing the application sends what is still waiting.
            try (ConfigurableApplicationContext app = new SpringApplicationBuilder(App.class).web(WebApplicationType.NONE)
                    .run("--management.tracing.sampling.probability=1.0", "--management.otlp.tracing.endpoint=http://"
                            + collector.getAddress().getAddress().getHostAddress() + ":" + collector.getAddress().getPort() + "/v1/traces")) {
                app.getBean(Tracer.class).nextSpan().name("a step to export").start().end();
            }

            Received request = requests.poll(10, TimeUnit.SECONDS);
            assertThat(request).as("nothing was sent").isNotNull();
            assertThat(request.method()).isEqualTo("POST");
            assertThat(request.path()).isEqualTo("/v1/traces");
            assertThat(request.contentType()).isEqualTo("application/x-protobuf");
            assertThat(request.body()).contains("a step to export");
        } finally {
            collector.stop(0);
        }
    }

    @EnableAutoConfiguration
    static class App {
    }
}

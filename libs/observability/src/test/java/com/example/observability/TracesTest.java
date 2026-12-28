package com.example.observability;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.data.StatusData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** With Spring Boot's real tracing, and an exporter that keeps the finished steps in memory. */
@SpringBootTest(classes = TracesTest.App.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "management.tracing.sampling.probability=1.0")
@AutoConfigureObservability
class TracesTest {

    private static final String TRACE = "0af7651916cd43dd8448eb211c80319c";
    private static final String STORED = "00-" + TRACE + "-b7ad6b7169203331-01";

    @Autowired
    private Traces traces;

    @Autowired
    private Tracer tracer;

    @Autowired
    private App app;

    @Autowired
    private TestRestTemplate http;

    @BeforeEach
    void forget() {
        app.exporter.reset();
    }

    @Test
    void thereIsNothingToStoreOutsideATrace() {
        assertThat(traces.current()).isNull();
    }

    @Test
    void theRequestsTraceIsWhatGetsStored() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("traceparent", STORED);

        String stored = http.exchange("/stored", HttpMethod.GET, new HttpEntity<>(headers), String.class).getBody();

        assertThat(stored).hasSize(Traces.MAX_LENGTH).startsWith("00-" + TRACE + "-").endsWith("-01").isNotEqualTo(STORED);
    }

    @Test
    void resumedWorkIsAStepOfTheStoredTrace() {
        List<String> during = new ArrayList<>();

        traces.resume(STORED, "payment.events publish", Span.Kind.PRODUCER, () -> during.add(traces.current()));

        SpanData step = onlyStep();
        assertThat(step.getTraceId()).isEqualTo(TRACE);
        assertThat(step.getParentSpanId()).isEqualTo("b7ad6b7169203331");
        assertThat(step.getName()).isEqualTo("payment.events publish");
        assertThat(step.getKind()).isEqualTo(SpanKind.PRODUCER);
        assertThat(during).containsExactly("00-" + TRACE + "-" + step.getSpanId() + "-01");
        assertThat(traces.current()).as("the trace is left again").isNull();
    }

    @Test
    void aTraceThatIsNotRecordedStaysUnrecorded() {
        List<String> during = new ArrayList<>();

        traces.resume("00-" + TRACE + "-b7ad6b7169203331-00", "publish", Span.Kind.PRODUCER, () -> during.add(traces.current()));

        assertThat(during.getFirst()).startsWith("00-" + TRACE).endsWith("-00");
        assertThat(app.exporter.getFinishedSpanItems()).isEmpty();
    }

    @Test
    void aFailureIsRecordedAndPassedOn() {
        assertThatThrownBy(() -> traces.resume(STORED, "publish", Span.Kind.PRODUCER, () -> {
            throw new IllegalStateException("no broker");
        })).hasMessage("no broker");

        assertThat(onlyStep().getStatus()).isEqualTo(StatusData.create(StatusCode.ERROR, "no broker"));
        assertThat(traces.current()).isNull();
    }

    @Test
    void workWithoutAUsableTraceIsStillDone() {
        AtomicInteger done = new AtomicInteger();

        traces.resume(null, "publish", Span.Kind.PRODUCER, done::incrementAndGet);
        traces.resume("not a traceparent", "publish", Span.Kind.PRODUCER, done::incrementAndGet);
        Traces.NONE.resume(STORED, "publish", Span.Kind.PRODUCER, done::incrementAndGet);

        assertThat(done).hasValue(3);
        assertThat(Traces.NONE.current()).isNull();
    }

    @Test
    void healthChecksAndPollingLeaveNoTraces() {
        int polls = app.polls.get();
        assertThat(http.getForEntity("/actuator/health", String.class).getStatusCode().value()).isEqualTo(200);
        await().until(() -> app.polls.get() > polls + 2);
        http.getForObject("/stored", String.class);

        await().untilAsserted(() -> assertThat(app.exporter.getFinishedSpanItems())
                .filteredOn(step -> step.getKind() != SpanKind.CLIENT) // this test's own requests
                .extracting(SpanData::getName).containsExactly("http get /stored"));
    }

    private SpanData onlyStep() {
        assertThat(app.exporter.getFinishedSpanItems()).hasSize(1);
        return app.exporter.getFinishedSpanItems().getFirst();
    }

    @SpringBootApplication
    @EnableScheduling
    @RestController
    static class App {

        final InMemorySpanExporter exporter = InMemorySpanExporter.create();
        final AtomicInteger polls = new AtomicInteger();

        @Autowired
        private org.springframework.beans.factory.ObjectProvider<Traces> traces;

        @Bean
        SimpleSpanProcessor keepInMemory() {
            return (SimpleSpanProcessor) SimpleSpanProcessor.create(exporter);
        }

        @GetMapping("/stored")
        String stored() {
            return traces.getObject().current();
        }

        @Scheduled(fixedDelay = 20)
        void poll() {
            polls.incrementAndGet();
        }
    }
}

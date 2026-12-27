package com.example.observability;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;

import java.util.HashMap;
import java.util.Map;

/**
 * Carries a trace over work that waits in a table. A request that writes a row is over when a scheduled job picks the row
 * up, on another thread and maybe in another process, so the trace has to be stored with the row and continued from it.
 *
 * What is stored is the value of the W3C {@code traceparent} header, at most {@value #MAX_LENGTH} characters. It names the
 * trace and the span to continue, and says whether the trace is recorded.
 */
public class Traces {

    public static final String TRACEPARENT = "traceparent";
    public static final int MAX_LENGTH = 55;

    /** For a service or a test without tracing: there is never a trace to store, and work simply runs. */
    public static final Traces NONE = new Traces(Tracer.NOOP, Propagator.NOOP);

    private final Tracer tracer;
    private final Propagator propagator;

    public Traces(Tracer tracer, Propagator propagator) {
        this.tracer = tracer;
        this.propagator = propagator;
    }

    /** The trace this thread is in, to be stored; null if it is in none. */
    public String current() {
        Span span = tracer.currentSpan();
        if (span == null) {
            return null;
        }
        Map<String, String> carrier = new HashMap<>();
        propagator.inject(span.context(), carrier, Map::put);
        String traceparent = carrier.get(TRACEPARENT);
        // A version of the format that is yet to come may be longer. Losing a trace is better than failing to store the row.
        return traceparent == null || traceparent.length() > MAX_LENGTH ? null : traceparent;
    }

    /**
     * Does the work as a new step of a stored trace. Without a stored trace it is done all the same, as part of none.
     *
     * @param traceparent what {@link #current()} returned when the work was asked for, or null
     * @param name        the step's name; one of a few, so no ids
     */
    public void resume(String traceparent, String name, Span.Kind kind, Runnable work) {
        if (traceparent == null) {
            work.run();
            return;
        }
        Span span = propagator.extract(Map.of(TRACEPARENT, traceparent), Map::get).name(name).kind(kind).start();
        try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
            work.run();
        } catch (RuntimeException | Error ex) {
            span.error(ex);
            throw ex;
        } finally {
            span.end();
        }
    }
}

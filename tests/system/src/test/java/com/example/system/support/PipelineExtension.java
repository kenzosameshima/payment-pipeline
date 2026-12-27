package com.example.system.support;

import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ExtensionContext.Namespace;
import org.junit.jupiter.api.extension.ExtensionContext.Store.CloseableResource;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.ParameterResolver;

/**
 * Gives the tests one {@link Pipeline}, started for the first of them and closed after the last, because starting it takes
 * longer than most of them. After each test it is made whole again; after a failed one the services' logs are shown.
 */
public final class PipelineExtension implements ParameterResolver, BeforeEachCallback, AfterEachCallback {

    /** A failure to start is kept too, or every test would spend minutes to find out the same. */
    private record Shared(Pipeline pipeline, Throwable failure) implements CloseableResource {

        static Shared launch() {
            try {
                return new Shared(Pipeline.launch(), null);
            } catch (RuntimeException | Error ex) {
                return new Shared(null, ex);
            }
        }

        Pipeline get() {
            if (pipeline == null) {
                throw new IllegalStateException("The pipeline did not start", failure);
            }
            return pipeline;
        }

        @Override
        public void close() {
            if (pipeline != null) {
                pipeline.close();
            }
        }
    }

    @Override
    public boolean supportsParameter(ParameterContext parameter, ExtensionContext context) {
        return parameter.getParameter().getType() == Pipeline.class;
    }

    @Override
    public Object resolveParameter(ParameterContext parameter, ExtensionContext context) {
        return pipeline(context);
    }

    @Override
    public void beforeEach(ExtensionContext context) {
        pipeline(context).noteInLogs("test: " + name(context));
    }

    @Override
    public void afterEach(ExtensionContext context) {
        Pipeline pipeline = pipeline(context);
        if (context.getExecutionException().isPresent()) {
            System.err.println("The services' logs at the failure of " + name(context) + ":" + pipeline.logTails());
        }
        pipeline.restore();
    }

    private static String name(ExtensionContext context) {
        return context.getRequiredTestClass().getSimpleName() + "." + context.getRequiredTestMethod().getName();
    }

    private static Pipeline pipeline(ExtensionContext context) {
        return context.getRoot().getStore(Namespace.create(PipelineExtension.class))
                .getOrComputeIfAbsent(Shared.class, type -> Shared.launch(), Shared.class)
                .get();
    }
}

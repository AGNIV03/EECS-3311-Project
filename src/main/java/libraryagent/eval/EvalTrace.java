package libraryagent.eval;

import com.fasterxml.jackson.databind.JsonNode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.TracerProvider;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.io.PrintStream;
import java.time.Duration;
import java.util.Collection;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

/**
 * The trace exporter for one input of an evaluation session. The runner sends fresh export
 * settings with every input, so each input gets its own exporter, which is flushed and closed
 * before the answer is returned.
 *
 * <p>Adapted from the course template's {@code EvalTrace}. A trace that cannot be set up or
 * delivered never stops the answer: {@link #delivered()} then reports false.
 */
final class EvalTrace implements AutoCloseable {

    static final String ENDPOINT = "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT";
    static final String PROTOCOL = "OTEL_EXPORTER_OTLP_TRACES_PROTOCOL";
    static final String HEADERS = "OTEL_EXPORTER_OTLP_TRACES_HEADERS";
    private static final String AUTH_PREFIX = "Authorization=";

    private final CheckedExporter exporter;
    private final SdkTracerProvider provider;

    private EvalTrace(CheckedExporter exporter) {
        this.exporter = exporter;
        this.provider = exporter == null ? null
                : SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
    }

    /** A trace that records nothing; used when the input carries no usable export settings. */
    static EvalTrace none() {
        return new EvalTrace(null);
    }

    /**
     * Opens the exporter described by the input's {@code otlp} object. Missing or unexpected
     * settings give a trace that records nothing, with a note on {@code err}.
     */
    static EvalTrace open(JsonNode settings, PrintStream err) {
        try {
            return fromSettings(settings);
        } catch (RuntimeException e) {
            err.println("Trace export is off for this input: " + e.getMessage());
            return none();
        }
    }

    /** @throws IllegalArgumentException if the settings are not the runner's OTLP settings */
    static EvalTrace fromSettings(JsonNode settings) {
        if (settings == null || !settings.isObject()) {
            throw new IllegalArgumentException("no otlp settings");
        }
        String endpoint = settings.path(ENDPOINT).asText("");
        String protocol = settings.path(PROTOCOL).asText("");
        String headers = settings.path(HEADERS).asText("");
        if (endpoint.isBlank() || !protocol.equals("http/protobuf") || !headers.startsWith(AUTH_PREFIX + "Bearer ")) {
            throw new IllegalArgumentException("unexpected otlp settings");
        }
        SpanExporter delegate = OtlpHttpSpanExporter.builder()
                .setEndpoint(endpoint)
                .addHeader("Authorization", headers.substring(AUTH_PREFIX.length()))
                .setTimeout(Duration.ofSeconds(3))
                .build();
        return new EvalTrace(new CheckedExporter(delegate));
    }

    boolean enabled() {
        return provider != null;
    }

    Tracer tracer() {
        return provider == null ? TracerProvider.noop().get("libraryagent.eval") : provider.get("libraryagent.eval");
    }

    /** Flushes the spans and reports whether every export reached the receiver. */
    boolean delivered() {
        if (provider == null) {
            return false;
        }
        boolean flushed = provider.forceFlush().join(4, TimeUnit.SECONDS).isSuccess();
        return flushed && !exporter.exports.isEmpty()
                && CompletableResultCode.ofAll(exporter.exports).join(4, TimeUnit.SECONDS).isSuccess();
    }

    @Override
    public void close() {
        if (provider != null) {
            provider.close();
        }
    }

    /** Remembers the outcome of every export, so that delivery can be checked and not assumed. */
    private static final class CheckedExporter implements SpanExporter {
        private final SpanExporter delegate;
        private final Collection<CompletableResultCode> exports = new ConcurrentLinkedQueue<>();

        CheckedExporter(SpanExporter delegate) {
            this.delegate = delegate;
        }

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            CompletableResultCode result = delegate.export(spans);
            exports.add(result);
            return result;
        }

        @Override
        public CompletableResultCode flush() {
            return delegate.flush();
        }

        @Override
        public CompletableResultCode shutdown() {
            return delegate.shutdown();
        }
    }
}

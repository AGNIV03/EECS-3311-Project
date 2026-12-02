package libraryagent.eval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Trace export for one input, against a local HTTP server standing in for the runner's receiver. */
class EvalTraceTest {

    private final ObjectMapper json = new ObjectMapper();
    private final List<String> authorizations = new CopyOnWriteArrayList<>();
    private final List<Integer> bodySizes = new CopyOnWriteArrayList<>();
    private HttpServer receiver;
    private volatile int status = 200;

    @BeforeEach
    void startReceiver() throws IOException {
        receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        receiver.createContext("/v1/traces", exchange -> {
            authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
            bodySizes.add(exchange.getRequestBody().readAllBytes().length);
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        receiver.start();
    }

    @AfterEach
    void stopReceiver() {
        receiver.stop(0);
    }

    private ObjectNode settings() {
        return json.createObjectNode()
                .put(EvalTrace.ENDPOINT, "http://127.0.0.1:" + receiver.getAddress().getPort() + "/v1/traces")
                .put(EvalTrace.PROTOCOL, "http/protobuf")
                .put(EvalTrace.HEADERS, "Authorization=Bearer step-token");
    }

    @Test
    void spansAreDeliveredToTheEndpointWithTheBearerToken() {
        try (EvalTrace trace = EvalTrace.fromSettings(settings())) {
            assertTrue(trace.enabled());
            trace.tracer().spanBuilder("execute_tool searchCatalog").startSpan().end();
            assertTrue(trace.delivered());
        }
        assertEquals(List.of("Bearer step-token"), authorizations);
        assertTrue(bodySizes.get(0) > 0);
    }

    @Test
    void rejectedExportIsNotReportedAsDelivered() {
        status = 400;
        try (EvalTrace trace = EvalTrace.fromSettings(settings())) {
            trace.tracer().spanBuilder("chat").startSpan().end();
            assertFalse(trace.delivered());
        }
    }

    @Test
    void nothingRecordedIsNotReportedAsDelivered() {
        try (EvalTrace trace = EvalTrace.fromSettings(settings())) {
            assertFalse(trace.delivered());
        }
        assertTrue(authorizations.isEmpty());
    }

    @Test
    void unreachableReceiverIsNotReportedAsDelivered() {
        ObjectNode settings = settings();
        receiver.stop(0);
        try (EvalTrace trace = EvalTrace.fromSettings(settings)) {
            trace.tracer().spanBuilder("chat").startSpan().end();
            assertFalse(trace.delivered());
        }
    }

    @Test
    void unexpectedSettingsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> EvalTrace.fromSettings(null));
        assertThrows(IllegalArgumentException.class, () -> EvalTrace.fromSettings(json.createObjectNode()));
        assertThrows(IllegalArgumentException.class,
                () -> EvalTrace.fromSettings(settings().put(EvalTrace.PROTOCOL, "grpc")));
        assertThrows(IllegalArgumentException.class,
                () -> EvalTrace.fromSettings(settings().put(EvalTrace.HEADERS, "X-Key=abc")));
        assertThrows(IllegalArgumentException.class,
                () -> EvalTrace.fromSettings(settings().put(EvalTrace.ENDPOINT, " ")));
    }

    @Test
    void openFallsBackToNoTraceAndSaysSo() {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        try (EvalTrace trace = EvalTrace.open(json.createObjectNode(), new PrintStream(err, true, StandardCharsets.UTF_8))) {
            assertFalse(trace.enabled());
            trace.tracer().spanBuilder("chat").startSpan().end();
            assertFalse(trace.delivered());
        }
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("Trace export is off for this input"));
        assertTrue(authorizations.isEmpty());
    }
}

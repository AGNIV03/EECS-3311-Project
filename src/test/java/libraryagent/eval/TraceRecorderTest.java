package libraryagent.eval;

import static libraryagent.agent.llm.FakeLLMClient.call;
import static libraryagent.agent.llm.FakeLLMClient.text;
import static libraryagent.agent.llm.FakeLLMClient.toolCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.util.List;
import java.util.Map;
import libraryagent.agent.ToolCall;
import libraryagent.agent.llm.FakeLLMClient;
import libraryagent.agent.llm.LLMClient;
import libraryagent.agent.llm.LlmException;
import libraryagent.agent.llm.LlmRequest;
import libraryagent.agent.llm.LlmResponse;
import libraryagent.agent.llm.Message;
import libraryagent.agent.llm.MessagePart;
import libraryagent.agent.tools.ToolResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The model and tool records written around the real calls, read back from an in-memory exporter. */
class TraceRecorderTest {

    private final ObjectMapper json = new ObjectMapper();
    private final TraceRecorder recorder = new TraceRecorder();
    private InMemorySpanExporter exported;
    private SdkTracerProvider provider;
    private Tracer tracer;

    @BeforeEach
    void setUp() {
        exported = InMemorySpanExporter.create();
        provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exported)).build();
        tracer = provider.get("test");
    }

    @AfterEach
    void tearDown() {
        provider.close();
    }

    private static String attribute(SpanData span, String name) {
        return span.getAttributes().get(AttributeKey.stringKey(name));
    }

    private SpanData span(String name) {
        return exported.getFinishedSpanItems().stream().filter(s -> s.getName().equals(name)).findFirst()
                .orElseThrow(() -> new AssertionError("no span named " + name + " in " + exported.getFinishedSpanItems()));
    }

    private static LlmRequest request(Message... messages) {
        return new LlmRequest("You are the library assistant.", List.of(), List.of(messages), 1000);
    }

    @Test
    void modelCallIsRecordedWithItsInputAndOutput() throws Exception {
        LLMClient llm = recorder.wrap(new FakeLLMClient().reply(text("Dune is available.")));

        LlmResponse response = recorder.invocation(tracer, () -> llm.complete(request(Message.user("Is Dune in?"))));

        assertEquals("Dune is available.", ((MessagePart.Text) response.content().get(0)).text());
        SpanData model = span("chat claude-sonnet-5-5");
        assertEquals("chat", attribute(model, "gen_ai.operation.name"));
        assertEquals("claude-sonnet-5-5", attribute(model, "gen_ai.request.model"));
        JsonNode input = json.readTree(attribute(model, "gen_ai.input.messages"));
        assertEquals("system", input.get(0).get("role").asText());
        assertEquals("You are the library assistant.", input.get(0).get("content").asText());
        assertEquals("user", input.get(1).get("role").asText());
        assertEquals("Is Dune in?", input.get(1).get("content").asText());
        JsonNode output = json.readTree(attribute(model, "gen_ai.output.messages"));
        assertEquals("assistant", output.get(0).get("role").asText());
        assertEquals("Dune is available.", output.get(0).get("content").asText());
        assertEquals(StatusCode.OK, model.getStatus().getStatusCode());
    }

    @Test
    void toolRequestsAndToolResultsAppearInTheModelMessages() throws Exception {
        MessagePart.ToolUse use = call("t1", "searchCatalog", Map.of("keywords", "dune"));
        LLMClient llm = recorder.wrap(new FakeLLMClient().reply(toolCalls(use)).reply(text("Found it.")));

        recorder.invocation(tracer, () -> {
            LlmResponse first = llm.complete(request(Message.user("find dune")));
            return llm.complete(request(Message.user("find dune"), first.toMessage(),
                    Message.toolResults(List.of(new MessagePart.ToolResult("t1", "{\"ok\":true}", false)))));
        });

        List<SpanData> models = exported.getFinishedSpanItems().stream()
                .filter(s -> s.getName().startsWith("chat ")).toList();
        assertEquals(2, models.size());
        JsonNode firstOutput = json.readTree(attribute(models.get(0), "gen_ai.output.messages"));
        JsonNode toolCall = firstOutput.get(0).get("tool_calls").get(0);
        assertEquals("t1", toolCall.get("id").asText());
        assertEquals("searchCatalog", toolCall.get("function").get("name").asText());
        assertEquals("dune", json.readTree(toolCall.get("function").get("arguments").asText()).get("keywords").asText());

        JsonNode secondInput = json.readTree(attribute(models.get(1), "gen_ai.input.messages"));
        JsonNode last = secondInput.get(secondInput.size() - 1);
        assertEquals("tool", last.get("role").asText());
        assertEquals("t1", last.get("tool_call_id").asText());
        assertEquals("{\"ok\":true}", last.get("content").asText());
    }

    @Test
    void toolRunIsRecordedWithItsArgumentsAndResult() throws Exception {
        ToolCall toolCall = new ToolCall("t9", "renewLoan", Map.of("loanId", "L0001"));
        ToolResult result = ToolResult.ok(Map.of("dueDate", "2026-12-01"));

        ToolResult returned = recorder.invocation(tracer, () -> recorder.around(toolCall, () -> result));

        assertSame(result, returned);
        SpanData tool = span("execute_tool renewLoan");
        assertEquals("execute_tool", attribute(tool, "gen_ai.operation.name"));
        assertEquals("renewLoan", attribute(tool, "gen_ai.tool.name"));
        assertEquals("t9", attribute(tool, "gen_ai.tool.call.id"));
        assertEquals("L0001", json.readTree(attribute(tool, "gen_ai.tool.call.arguments")).get("loanId").asText());
        JsonNode recorded = json.readTree(attribute(tool, "gen_ai.tool.call.result"));
        assertTrue(recorded.get("ok").asBoolean());
        assertEquals("2026-12-01", recorded.get("result").get("dueDate").asText());
        assertEquals(StatusCode.OK, tool.getStatus().getStatusCode());
    }

    @Test
    void refusedToolRunIsRecordedAsAnErrorWithItsMessage() throws Exception {
        ToolCall toolCall = new ToolCall("t1", "renewLoan", Map.of("loanId", "L0001"));

        recorder.invocation(tracer, () -> recorder.around(toolCall,
                () -> ToolResult.error("\"Dune\" is overdue and cannot be renewed; please return it.")));

        SpanData tool = span("execute_tool renewLoan");
        JsonNode recorded = json.readTree(attribute(tool, "gen_ai.tool.call.result"));
        assertEquals(false, recorded.get("ok").asBoolean());
        assertTrue(recorded.get("error").asText().contains("overdue"));
        assertEquals(StatusCode.ERROR, tool.getStatus().getStatusCode());
    }

    @Test
    void modelAndToolRecordsBelongToTheInvocation() {
        LLMClient llm = recorder.wrap(new FakeLLMClient().reply(text("ok")));

        recorder.invocation(tracer, () -> {
            llm.complete(request(Message.user("hi")));
            return recorder.around(new ToolCall("t1", "accountSummary", Map.of()), () -> ToolResult.ok(Map.of()));
        });

        SpanData invocation = span("invoke_agent library-agent");
        assertEquals("invoke_agent", attribute(invocation, "gen_ai.operation.name"));
        String parent = invocation.getSpanContext().getSpanId();
        assertEquals(parent, span("chat claude-sonnet-5-5").getParentSpanId());
        assertEquals(parent, span("execute_tool accountSummary").getParentSpanId());
        assertEquals(3, exported.getFinishedSpanItems().size());
    }

    @Test
    void modelFailureIsRecordedAndStillThrown() {
        LLMClient llm = recorder.wrap(new FakeLLMClient().fail(new LlmException(LlmException.Kind.UNAVAILABLE, "down", null)));

        assertThrows(LlmException.class,
                () -> recorder.invocation(tracer, () -> llm.complete(request(Message.user("hi")))));

        assertEquals(StatusCode.ERROR, span("chat claude-sonnet-5-5").getStatus().getStatusCode());
        assertEquals(StatusCode.ERROR, span("invoke_agent library-agent").getStatus().getStatusCode());
    }

    @Test
    void nothingIsRecordedOutsideAnInvocation() {
        LLMClient llm = recorder.wrap(new FakeLLMClient().reply(text("ok")));
        ToolResult result = ToolResult.ok(Map.of());

        assertNotNull(llm.complete(request(Message.user("hi"))));
        assertSame(result, recorder.around(new ToolCall("t1", "accountSummary", Map.of()), () -> result));

        assertTrue(exported.getFinishedSpanItems().isEmpty());
    }

    @Test
    void emptyModelReplyStillGivesAnOutputMessage() throws Exception {
        LLMClient llm = recorder.wrap(new FakeLLMClient().reply(FakeLLMClient.refusal()));
        recorder.invocation(tracer, () -> llm.complete(request(Message.user("hi"))));
        JsonNode output = json.readTree(attribute(span("chat claude-sonnet-5-5"), "gen_ai.output.messages"));
        assertEquals(1, output.size());
        assertEquals("", output.get(0).get("content").asText());
    }
}

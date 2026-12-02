package libraryagent.eval;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.TracerProvider;
import io.opentelemetry.context.Scope;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import libraryagent.agent.ToolCall;
import libraryagent.agent.llm.LLMClient;
import libraryagent.agent.llm.LlmRequest;
import libraryagent.agent.llm.LlmResponse;
import libraryagent.agent.llm.Message;
import libraryagent.agent.llm.MessagePart;
import libraryagent.agent.llm.TokenUsage;
import libraryagent.agent.tools.ToolObserver;
import libraryagent.agent.tools.ToolResult;
import libraryagent.config.AppConfig;

/**
 * Records what the agent actually did while answering one input: each request to the model with
 * its reply, and each executed tool with its arguments and result. The records are OpenTelemetry
 * spans that follow the generative-AI attribute names used by the course template.
 *
 * <p>The Anthropic SDK has no automatic instrumentation in the template, so the model span is
 * written around the real {@link LLMClient#complete} call (a Decorator) and the tool span around
 * the real tool run (through {@link ToolObserver}). Nothing is recorded that did not happen.
 */
final class TraceRecorder implements ToolObserver {

    private static final Tracer OFF = TracerProvider.noop().get("libraryagent.eval");

    private final ObjectMapper json = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private volatile Tracer tracer = OFF;

    /** Runs the agent for one input inside an invocation span that the other spans attach to. */
    <T> T invocation(Tracer current, Supplier<T> agentCall) {
        tracer = current == null ? OFF : current;
        Span span = tracer.spanBuilder("invoke_agent library-agent").startSpan();
        span.setAttribute("gen_ai.operation.name", "invoke_agent");
        try (Scope ignored = span.makeCurrent()) {
            T result = agentCall.get();
            span.setStatus(StatusCode.OK);
            return result;
        } catch (RuntimeException e) {
            span.setStatus(StatusCode.ERROR);
            throw e;
        } finally {
            span.end();
            tracer = OFF;
        }
    }

    /** The same client, with every request and reply recorded. */
    LLMClient wrap(LLMClient inner) {
        return new LLMClient() {
            @Override
            public LlmResponse complete(LlmRequest request) {
                Span span = tracer.spanBuilder("chat " + AppConfig.MODEL).setSpanKind(SpanKind.CLIENT).startSpan();
                span.setAttribute("gen_ai.operation.name", "chat");
                span.setAttribute("gen_ai.provider.name", "anthropic");
                span.setAttribute("gen_ai.system", "anthropic");
                span.setAttribute("gen_ai.request.model", AppConfig.MODEL);
                span.setAttribute("gen_ai.input.messages", inputMessages(request).toString());
                try (Scope ignored = span.makeCurrent()) {
                    LlmResponse response = inner.complete(request);
                    span.setAttribute("gen_ai.output.messages", outputMessages(response).toString());
                    span.setAttribute("gen_ai.usage.input_tokens", response.usage().inputTokens());
                    span.setAttribute("gen_ai.usage.output_tokens", response.usage().outputTokens());
                    span.setStatus(StatusCode.OK);
                    return response;
                } catch (RuntimeException e) {
                    span.setStatus(StatusCode.ERROR);
                    throw e;
                } finally {
                    span.end();
                }
            }

            @Override
            public TokenUsage totalUsage() {
                return inner.totalUsage();
            }
        };
    }

    @Override
    public ToolResult around(ToolCall call, Supplier<ToolResult> run) {
        Span span = tracer.spanBuilder("execute_tool " + call.toolName()).startSpan();
        span.setAttribute("gen_ai.operation.name", "execute_tool");
        span.setAttribute("gen_ai.tool.name", call.toolName());
        if (call.id() != null) {
            span.setAttribute("gen_ai.tool.call.id", call.id());
        }
        span.setAttribute("gen_ai.tool.call.arguments", write(call.args()));
        try (Scope ignored = span.makeCurrent()) {
            ToolResult result = run.get();
            span.setAttribute("gen_ai.tool.call.result", write(resultView(result)));
            span.setStatus(result.success() ? StatusCode.OK : StatusCode.ERROR);
            return result;
        } catch (RuntimeException e) {
            span.setStatus(StatusCode.ERROR);
            throw e;
        } finally {
            span.end();
        }
    }

    /** The tool result in the shape the model itself is given. */
    static Map<String, Object> resultView(ToolResult result) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("ok", result.success());
        if (result.success()) {
            view.put("result", result.data());
        } else {
            view.put("error", result.error());
        }
        return view;
    }

    ArrayNode inputMessages(LlmRequest request) {
        ArrayNode messages = json.createArrayNode();
        messages.addObject().put("role", "system").put("content", request.system());
        for (Message message : request.messages()) {
            addMessage(messages, message.role().name().toLowerCase(), message.parts());
        }
        return messages;
    }

    ArrayNode outputMessages(LlmResponse response) {
        ArrayNode messages = json.createArrayNode();
        addMessage(messages, "assistant", response.content());
        if (messages.isEmpty()) {
            messages.addObject().put("role", "assistant").put("content", "");
        }
        return messages;
    }

    /** Text and tool requests go into one message; each tool result becomes a "tool" message. */
    private void addMessage(ArrayNode messages, String role, Iterable<MessagePart> parts) {
        StringBuilder text = new StringBuilder();
        ArrayNode toolCalls = json.createArrayNode();
        ArrayNode toolResults = json.createArrayNode();
        for (MessagePart part : parts) {
            switch (part) {
                case MessagePart.Text t -> text.append(text.isEmpty() ? "" : "\n").append(t.text());
                case MessagePart.ToolUse use -> {
                    ObjectNode call = toolCalls.addObject().put("id", use.id()).put("type", "function");
                    call.putObject("function").put("name", use.name()).put("arguments", write(use.input()));
                }
                case MessagePart.ToolResult result -> toolResults.addObject().put("role", "tool")
                        .put("tool_call_id", result.toolUseId()).put("content", result.content());
            }
        }
        if (!text.isEmpty() || !toolCalls.isEmpty()) {
            ObjectNode message = messages.addObject().put("role", role).put("content", text.toString());
            if (!toolCalls.isEmpty()) {
                message.set("tool_calls", toolCalls);
            }
        }
        messages.addAll(toolResults);
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            return "\"(could not be encoded)\"";
        }
    }
}

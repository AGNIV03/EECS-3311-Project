package libraryagent.eval;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.PrintStream;
import libraryagent.agent.AgentFactory;
import libraryagent.agent.AgentResponse;
import libraryagent.agent.Planner;
import libraryagent.agent.llm.LLMClient;
import libraryagent.controller.AgentController;
import libraryagent.controller.LibraryServices;
import libraryagent.controller.SessionContext;
import libraryagent.domain.Book;

/**
 * One evaluation Case: one library, one signed-in member and one conversation, kept for every
 * input of the Case. Each input is a JSON line with {@code id}, {@code input} and {@code otlp};
 * each answer is a JSON line with the same {@code id}, the agent's actual {@code output} and
 * {@code telemetry_export_ok}.
 *
 * <p>The input goes to the same {@link AgentController#chat} that the GUI, CLI and web version
 * use, so the evaluated agent is the application's agent, with its tools and rules unchanged.
 */
public final class EvalSession implements AutoCloseable {

    private final ObjectMapper json = new ObjectMapper();
    private final LibraryServices services;
    private final AgentController controller;
    private final TraceRecorder recorder = new TraceRecorder();
    private final PrintStream err;

    /**
     * @param memberId the member signed in at the start of the Case, or null to start as a guest
     * @param err      where diagnostics go; never the stream that carries the JSON answers
     */
    public EvalSession(LibraryServices services, LLMClient llm, int maxSteps, String memberId, PrintStream err) {
        this.services = services;
        this.err = err;
        Planner planner = AgentFactory.createPlanner(services, recorder.wrap(llm), maxSteps, null, recorder);
        this.controller = new AgentController(services, new SessionContext(), planner);
        if (memberId != null && !memberId.isBlank()) {
            controller.login(memberId.strip());
        }
    }

    /**
     * Answers one request line.
     *
     * @throws IllegalArgumentException if the line is not a JSON object with a text id and input
     */
    public String respond(String line) {
        JsonNode request;
        try {
            request = json.readTree(line);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("The request line is not valid JSON");
        }
        if (request == null || !request.isObject() || !request.path("id").isTextual()
                || !request.path("input").isTextual()) {
            throw new IllegalArgumentException("The request line needs a text id and a text input");
        }
        String answer;
        boolean exported;
        try (EvalTrace trace = EvalTrace.open(request.get("otlp"), err)) {
            answer = recorder.invocation(trace.tracer(), () -> answer(request.get("input").asText()));
            exported = trace.delivered();
            if (trace.enabled() && !exported) {
                err.println("Trace export incomplete; returning the actual answer.");
            }
        }
        ObjectNode response = json.createObjectNode();
        response.put("id", request.get("id").asText());
        response.put("output", answer);
        response.put("telemetry_export_ok", exported);
        return response.toString();
    }

    /** The agent's reply to one input: its text, then the books it displayed with it. */
    String answer(String input) {
        AgentResponse response = controller.chat(input);
        StringBuilder text = new StringBuilder(response.text() == null ? "" : response.text());
        if (!response.books().isEmpty()) {
            text.append("\n\nBooks shown with this answer:");
            for (Book book : response.books()) {
                text.append("\n- ").append(book.getTitle()).append(" by ").append(book.getAuthor())
                        .append(" (ISBN ").append(book.getIsbn()).append(")");
            }
        }
        return text.toString();
    }

    AgentController controller() {
        return controller;
    }

    @Override
    public void close() {
        services.close();
    }
}

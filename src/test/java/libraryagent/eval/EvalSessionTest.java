package libraryagent.eval;

import static libraryagent.agent.llm.FakeLLMClient.call;
import static libraryagent.agent.llm.FakeLLMClient.text;
import static libraryagent.agent.llm.FakeLLMClient.toolCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Map;
import libraryagent.agent.llm.FakeLLMClient;
import libraryagent.agent.llm.LlmException;
import libraryagent.agent.llm.LlmRequest;
import libraryagent.controller.LibraryServices;
import libraryagent.domain.LibraryException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The evaluation session's JSON-line protocol and its state across the inputs of one Case,
 * with scripted model replies and the seeded library (Alex, M001, has Dune overdue).
 */
class EvalSessionTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-28T14:00:00Z"), ZoneId.of("America/Toronto"));
    private static final String PERSUASION = "9781000000018";

    private final ObjectMapper json = new ObjectMapper();
    private final ByteArrayOutputStream errors = new ByteArrayOutputStream();
    private FakeLLMClient llm;
    private EvalSession session;

    @BeforeEach
    void setUp() {
        llm = new FakeLLMClient();
        session = new EvalSession(LibraryServices.inMemory(CLOCK), llm, 8, "M001",
                new PrintStream(errors, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void tearDown() {
        session.close();
    }

    private static String request(String id, String input) {
        return "{\"id\":\"" + id + "\",\"input\":\"" + input + "\",\"otlp\":{}}";
    }

    private JsonNode respond(String id, String input) throws Exception {
        return json.readTree(session.respond(request(id, input)));
    }

    @Test
    void answerCarriesTheSameIdAndTheAgentsText() throws Exception {
        llm.reply(text("Hello Alex."));
        JsonNode response = respond("7", "hi");
        assertEquals("7", response.get("id").asText());
        assertEquals("Hello Alex.", response.get("output").asText());
        assertTrue(response.get("telemetry_export_ok").isBoolean());
    }

    @Test
    void eachAnswerIsOneLine() {
        llm.reply(text("Line one.\nLine two."));
        String line = session.respond(request("1", "hi"));
        assertFalse(line.contains("\n"), line);
        assertTrue(line.contains("Line one.\\nLine two."), line);
    }

    @Test
    void sessionStartsSignedInAsTheGivenMember() {
        assertEquals("M001", session.controller().currentMember().orElseThrow().getMemberId());
    }

    @Test
    void sessionCanStartAsAGuest() {
        try (EvalSession guest = new EvalSession(LibraryServices.inMemory(CLOCK), new FakeLLMClient(), 8, null,
                new PrintStream(errors, true, StandardCharsets.UTF_8))) {
            assertTrue(guest.controller().currentMember().isEmpty());
        }
    }

    @Test
    void unknownStartingMemberIsRejected() {
        assertThrows(LibraryException.class, () -> new EvalSession(LibraryServices.inMemory(CLOCK),
                new FakeLLMClient(), 8, "M999", new PrintStream(errors, true, StandardCharsets.UTF_8)));
    }

    @Test
    void libraryStateIsKeptAcrossInputs() throws Exception {
        llm.reply(toolCalls(call("t1", "reserveBook", Map.of("isbn", PERSUASION, "joinQueue", false))))
                .reply(text("Reserved Persuasion."))
                .reply(toolCalls(call("t2", "undoLastAction", Map.of())))
                .reply(text("Undone."));

        assertEquals("Reserved Persuasion.", respond("1", "reserve Persuasion").get("output").asText().lines()
                .findFirst().orElseThrow());
        assertEquals(1, session.controller().accountSummary("M001").holds().size());

        // The second input undoes what the first one did: same library, same undo history.
        assertEquals("Undone.", respond("2", "undo that").get("output").asText());
        assertEquals(0, session.controller().accountSummary("M001").holds().size());
    }

    @Test
    void conversationIsKeptAcrossInputs() throws Exception {
        llm.reply(text("First answer.")).reply(text("Second answer."));
        respond("1", "my first question");
        respond("2", "my second question");

        LlmRequest second = llm.requests().get(1);
        String conversation = second.messages().toString();
        assertTrue(conversation.contains("my first question"), conversation);
        assertTrue(conversation.contains("First answer."), conversation);
        assertTrue(conversation.contains("my second question"), conversation);
    }

    @Test
    void booksShownWithTheAnswerAreListed() throws Exception {
        llm.reply(toolCalls(call("t1", "getBookDetails", Map.of("isbn", PERSUASION))))
                .reply(text("Persuasion is a novel by Jane Austen."));
        String output = respond("1", "tell me about Persuasion").get("output").asText();
        assertTrue(output.startsWith("Persuasion is a novel by Jane Austen."), output);
        assertTrue(output.contains("Books shown with this answer:"), output);
        assertTrue(output.contains("- Persuasion by Jane Austen (ISBN " + PERSUASION + ")"), output);
    }

    @Test
    void answerWithoutBooksHasNoBookList() throws Exception {
        llm.reply(text("The library opens at nine."));
        assertEquals("The library opens at nine.", respond("1", "when do you open").get("output").asText());
    }

    @Test
    void modelFailureIsAnsweredNotThrown() throws Exception {
        llm.fail(new LlmException(LlmException.Kind.UNAVAILABLE, "down", null));
        JsonNode response = respond("1", "hi");
        assertEquals("1", response.get("id").asText());
        assertFalse(response.get("output").asText().isBlank());
    }

    @Test
    void exportIsReportedFalseWithoutUsableOtlpSettings() throws Exception {
        llm.reply(text("ok"));
        assertFalse(respond("1", "hi").get("telemetry_export_ok").asBoolean());
        assertTrue(errors.toString(StandardCharsets.UTF_8).contains("Trace export is off"));
    }

    @Test
    void invalidRequestLinesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> session.respond("not json"));
        assertThrows(IllegalArgumentException.class, () -> session.respond("[1,2]"));
        assertThrows(IllegalArgumentException.class, () -> session.respond("{\"input\":\"hi\"}"));
        assertThrows(IllegalArgumentException.class, () -> session.respond("{\"id\":\"1\"}"));
        assertThrows(IllegalArgumentException.class, () -> session.respond("{\"id\":1,\"input\":\"hi\"}"));
        assertThrows(IllegalArgumentException.class, () -> session.respond("{\"id\":\"1\",\"input\":5}"));
        assertTrue(llm.requests().isEmpty(), "a rejected line must not reach the model");
    }
}

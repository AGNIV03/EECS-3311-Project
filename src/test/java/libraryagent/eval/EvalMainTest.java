package libraryagent.eval;

import static libraryagent.agent.llm.FakeLLMClient.text;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.function.Function;
import libraryagent.agent.llm.FakeLLMClient;
import libraryagent.controller.LibraryServices;
import org.junit.jupiter.api.Test;

/** The evaluation entry point's command line, input loop, output stream and exit codes. */
class EvalMainTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-28T14:00:00Z"), ZoneId.of("America/Toronto"));

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    private int run(String[] args, String input, FakeLLMClient llm) {
        Function<PrintStream, EvalSession> sessions =
                errors -> new EvalSession(LibraryServices.inMemory(CLOCK), llm, 8, "M001", errors);
        return EvalMain.run(args, new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8),
                sessions);
    }

    private List<String> answers() {
        return out.toString(StandardCharsets.UTF_8).lines().toList();
    }

    @Test
    void oneJsonLinePerInputWithMatchingIdsThenExitZero() throws Exception {
        FakeLLMClient llm = new FakeLLMClient().reply(text("one")).reply(text("two"));
        int code = run(new String[] {"--eval-session"},
                "{\"id\":\"1\",\"input\":\"a\",\"otlp\":{}}\n{\"id\":\"2\",\"input\":\"b\",\"otlp\":{}}\n", llm);

        assertEquals(0, code);
        assertEquals(2, answers().size());
        ObjectMapper json = new ObjectMapper();
        assertEquals("1", json.readTree(answers().get(0)).get("id").asText());
        assertEquals("one", json.readTree(answers().get(0)).get("output").asText());
        assertEquals("2", json.readTree(answers().get(1)).get("id").asText());
        assertEquals("two", json.readTree(answers().get(1)).get("output").asText());
    }

    @Test
    void emptyInputEndsCleanly() {
        assertEquals(0, run(new String[] {"--eval-session"}, "", new FakeLLMClient()));
        assertTrue(answers().isEmpty());
    }

    @Test
    void blankLinesAreSkipped() {
        FakeLLMClient llm = new FakeLLMClient().reply(text("one"));
        assertEquals(0, run(new String[] {"--eval-session"}, "\n{\"id\":\"1\",\"input\":\"a\"}\n\n", llm));
        assertEquals(1, answers().size());
    }

    @Test
    void wrongCommandLineGivesUsageAndExitTwo() {
        for (String[] args : new String[][] {{}, {"--help"}, {"--eval-session", "extra"}, {"eval-session"}}) {
            out.reset();
            err.reset();
            assertEquals(2, run(args, "{\"id\":\"1\",\"input\":\"a\"}\n", new FakeLLMClient()));
            assertTrue(err.toString(StandardCharsets.UTF_8).contains(EvalMain.USAGE));
            assertEquals(0, out.size(), "nothing but JSON answers may go to standard output");
        }
    }

    @Test
    void invalidLineStopsWithExitOneAndKeepsEarlierAnswers() {
        FakeLLMClient llm = new FakeLLMClient().reply(text("one"));
        int code = run(new String[] {"--eval-session"}, "{\"id\":\"1\",\"input\":\"a\"}\nnot json\n", llm);

        assertEquals(1, code);
        assertEquals(1, answers().size());
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("Evaluation failed"));
    }

    @Test
    void diagnosticsNeverReachStandardOutput() {
        FakeLLMClient llm = new FakeLLMClient().reply(text("one"));
        run(new String[] {"--eval-session"}, "{\"id\":\"1\",\"input\":\"a\"}\n", llm);
        // No otlp settings were sent, so a note is written; it must be on the error stream only.
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("Trace export is off"));
        assertTrue(answers().stream().allMatch(line -> line.startsWith("{") && line.endsWith("}")));
    }

    @Test
    void sessionThatCannotStartGivesExitOne() {
        int code = EvalMain.run(new String[] {"--eval-session"}, new ByteArrayInputStream(new byte[0]),
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8),
                errors -> {
                    throw new IllegalStateException("ANTHROPIC_API_KEY is not set, so the agent cannot run");
                });
        assertEquals(1, code);
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("ANTHROPIC_API_KEY is not set"));
        assertEquals(0, out.size());
    }
}

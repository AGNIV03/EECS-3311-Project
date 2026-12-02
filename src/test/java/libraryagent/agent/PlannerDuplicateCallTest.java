package libraryagent.agent;

import static libraryagent.agent.llm.FakeLLMClient.call;
import static libraryagent.agent.llm.FakeLLMClient.text;
import static libraryagent.agent.llm.FakeLLMClient.toolCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import libraryagent.agent.llm.FakeLLMClient;
import libraryagent.agent.llm.Message;
import libraryagent.agent.llm.MessagePart;
import libraryagent.command.CommandHistory;
import libraryagent.controller.LibraryServices;
import libraryagent.domain.Member;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The same tool call requested twice in one model step runs once. Added after KUMA Case 02,
 * where the model sent two identical searchCatalog calls in one step.
 */
class PlannerDuplicateCallTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-28T14:00:00Z"), ZoneId.of("America/Toronto"));
    private static final String PERSUASION = "9781000000018";
    private static final String FOUNDATION = "9781000000010";

    private LibraryServices services;
    private FakeLLMClient llm;
    private List<String> executed;
    private Planner planner;
    private Member alex;
    private CommandHistory history;

    @BeforeEach
    void setUp() {
        services = LibraryServices.inMemory(CLOCK);
        llm = new FakeLLMClient();
        executed = new ArrayList<>();
        planner = AgentFactory.createPlanner(services, llm, 8, null, (toolCall, run) -> {
            executed.add(toolCall.toolName() + toolCall.args().get("isbn"));
            return run.get();
        });
        alex = services.members().requireMember("M001");
        history = new CommandHistory();
    }

    @AfterEach
    void tearDown() {
        services.close();
    }

    private static Map<String, Object> reserve(String isbn) {
        return Map.of("isbn", isbn, "joinQueue", false);
    }

    private List<MessagePart.ToolResult> toolResultsSentBack() {
        List<Message> messages = llm.requests().get(1).messages();
        return messages.get(messages.size() - 1).parts().stream()
                .filter(MessagePart.ToolResult.class::isInstance).map(MessagePart.ToolResult.class::cast).toList();
    }

    @Test
    void identicalCallsInOneStepRunOnceAndBothGetTheResult() {
        llm.reply(toolCalls(call("a", "reserveBook", reserve(PERSUASION)), call("b", "reserveBook", reserve(PERSUASION))))
                .reply(text("Reserved Persuasion."));

        planner.run("s", alex, history, "reserve Persuasion");

        assertEquals(List.of("reserveBook" + PERSUASION), executed);
        assertEquals(1, services.circulation().holdsFor(alex).size());
        List<MessagePart.ToolResult> results = toolResultsSentBack();
        assertEquals(List.of("a", "b"), results.stream().map(MessagePart.ToolResult::toolUseId).toList());
        assertFalse(results.get(0).isError());
        assertFalse(results.get(1).isError(), "the repeat must not be reported as a failed second reservation");
        assertEquals(results.get(0).content(), results.get(1).content());
    }

    @Test
    void differentCallsInOneStepBothRun() {
        llm.reply(toolCalls(call("a", "reserveBook", reserve(PERSUASION)), call("b", "reserveBook", reserve(FOUNDATION))))
                .reply(text("Reserved both."));

        planner.run("s", alex, history, "reserve Persuasion and Foundation");

        assertEquals(List.of("reserveBook" + PERSUASION, "reserveBook" + FOUNDATION), executed);
        assertEquals(2, services.circulation().holdsFor(alex).size());
    }

    @Test
    void theSameCallInALaterStepRunsAgain() {
        llm.reply(toolCalls(call("a", "getBookDetails", Map.of("isbn", PERSUASION))))
                .reply(toolCalls(call("b", "getBookDetails", Map.of("isbn", PERSUASION))))
                .reply(text("Done."));

        planner.run("s", alex, history, "tell me about Persuasion");

        assertEquals(2, executed.size());
    }
}

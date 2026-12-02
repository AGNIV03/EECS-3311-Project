package libraryagent.agent.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import libraryagent.agent.AgentContext;
import libraryagent.agent.ToolCall;
import libraryagent.agent.llm.ToolSpec;
import libraryagent.command.CommandHistory;
import libraryagent.domain.LibraryException;
import org.junit.jupiter.api.Test;

/** Dispatch by name, error results in place of exceptions, and the observer hook. */
class ToolManagerTest {

    private static final AgentContext CONTEXT = new AgentContext("s", null, new CommandHistory(), List.of(), List.of());

    /** A tool that returns, refuses or crashes, depending on its "mode" argument. */
    private static Tool tool(String name) {
        return new Tool() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public ToolSpec spec() {
                return new ToolSpec(name, "test tool", Map.of(), List.of());
            }

            @Override
            public ToolResult execute(Map<String, Object> args, AgentContext context) {
                return switch (String.valueOf(args.get("mode"))) {
                    case "refuse" -> throw new LibraryException("That is not allowed.");
                    case "crash" -> throw new IllegalStateException("boom");
                    default -> ToolResult.ok(Map.of("tool", name));
                };
            }
        };
    }

    private static ToolCall call(String name, String mode) {
        return new ToolCall("t1", name, Map.of("mode", mode));
    }

    @Test
    void runsTheNamedTool() {
        ToolManager tools = new ToolManager();
        tools.register(tool("first"));
        tools.register(tool("second"));

        ToolResult result = tools.execute(call("second", "ok"), CONTEXT);

        assertTrue(result.success());
        assertEquals(Map.of("tool", "second"), result.data());
        assertEquals(List.of("first", "second"), tools.names());
    }

    @Test
    void unknownToolIsAnErrorResult() {
        ToolResult result = new ToolManager().execute(call("missing", "ok"), CONTEXT);
        assertFalse(result.success());
        assertTrue(result.error().contains("no tool called \"missing\""));
    }

    @Test
    void ruleViolationBecomesAnErrorResultWithItsMessage() {
        ToolManager tools = new ToolManager();
        tools.register(tool("t"));
        ToolResult result = tools.execute(call("t", "refuse"), CONTEXT);
        assertFalse(result.success());
        assertEquals("That is not allowed.", result.error());
    }

    @Test
    void unexpectedFailureBecomesAGenericErrorResult() {
        ToolManager tools = new ToolManager();
        tools.register(tool("t"));
        ToolResult result = tools.execute(call("t", "crash"), CONTEXT);
        assertFalse(result.success());
        assertTrue(result.error().contains("failed unexpectedly"));
        assertFalse(result.error().contains("boom"), "internal details must not reach the model");
    }

    @Test
    void sameNameCannotBeRegisteredTwice() {
        ToolManager tools = new ToolManager();
        tools.register(tool("t"));
        assertThrows(IllegalArgumentException.class, () -> tools.register(tool("t")));
    }

    @Test
    void observerSeesEachRunAndItsResult() {
        ToolManager tools = new ToolManager();
        tools.register(tool("t"));
        List<String> seen = new ArrayList<>();
        tools.setObserver((call, run) -> {
            ToolResult result = run.get();
            seen.add(call.toolName() + ":" + (result.success() ? "ok" : result.error()));
            return result;
        });

        ToolResult ok = tools.execute(call("t", "ok"), CONTEXT);
        ToolResult refused = tools.execute(call("t", "refuse"), CONTEXT);

        assertTrue(ok.success());
        assertFalse(refused.success());
        assertEquals(List.of("t:ok", "t:That is not allowed."), seen);
    }

    @Test
    void observerIsNotCalledForAnUnknownTool() {
        ToolManager tools = new ToolManager();
        List<String> seen = new ArrayList<>();
        tools.setObserver((call, run) -> {
            seen.add(call.toolName());
            return run.get();
        });
        tools.execute(call("missing", "ok"), CONTEXT);
        assertTrue(seen.isEmpty());
    }

    @Test
    void withoutAnObserverTheResultIsReturnedDirectly() {
        ToolManager tools = new ToolManager();
        tools.register(tool("t"));
        tools.setObserver(null);
        ToolResult result = tools.execute(call("t", "ok"), CONTEXT);
        assertSame(Map.of("tool", "t").getClass(), result.data().getClass());
    }
}

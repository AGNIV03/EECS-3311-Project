package libraryagent.agent.tools;

import java.util.function.Supplier;
import libraryagent.agent.ToolCall;

/**
 * Watches each tool call as it runs. The evaluation entry point uses it to record the arguments
 * and the result of every executed tool; the application itself registers none.
 */
public interface ToolObserver {

    /**
     * Called in place of the tool run. The implementation must call {@code run} exactly once and
     * return its result unchanged.
     */
    ToolResult around(ToolCall call, Supplier<ToolResult> run);
}

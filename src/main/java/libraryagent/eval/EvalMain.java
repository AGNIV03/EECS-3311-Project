package libraryagent.eval;

import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.function.Function;
import libraryagent.agent.llm.ClaudeClient;
import libraryagent.config.AppConfig;
import libraryagent.controller.LibraryServices;

/**
 * Entry point for the KUMA evaluation runner: {@code java -jar my-agent.jar --eval-session}.
 *
 * <p>The runner starts this once per Case and writes one JSON line per input to standard input.
 * Each line is answered with one JSON line on standard output; everything else (notes, errors)
 * goes to standard error. The session ends at end of input with exit code 0. A failure of the
 * agent or of the protocol ends it with exit code 1, and a wrong command line with 2.
 *
 * <p>Every Case starts from the same state: a fresh in-memory copy of the sample library, with
 * the member named by {@code EVAL_MEMBER} (default M001) signed in. The model is the
 * application's own, configured by {@code ANTHROPIC_API_KEY} and {@code LLM_EFFORT}.
 */
public final class EvalMain {

    static final String USAGE = "Usage: java -jar my-agent.jar --eval-session";
    static final String DEFAULT_MEMBER = "M001";

    private EvalMain() {
    }

    public static void main(String[] args) {
        PrintStream answers = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
        // Anything else that prints to standard output must not corrupt the JSON lines.
        System.setOut(System.err);
        System.exit(run(args, System.in, answers, System.err, EvalMain::liveSession));
    }

    /**
     * Runs one evaluation session and returns the exit code.
     *
     * @param sessions builds the session; given the stream for diagnostics
     */
    static int run(String[] args, InputStream in, PrintStream out, PrintStream err,
                   Function<PrintStream, EvalSession> sessions) {
        if (args.length != 1 || !args[0].equals("--eval-session")) {
            err.println(USAGE);
            return 2;
        }
        try (EvalSession session = sessions.apply(err)) {
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                out.println(session.respond(line));
                if (out.checkError()) {
                    throw new IOException("The response pipe is closed");
                }
            }
            return 0;
        } catch (IOException | RuntimeException e) {
            err.println("Evaluation failed: " + e.getMessage());
            return 1;
        }
    }

    /** The real agent: the sample library in memory and Claude Sonnet 5.5 through the API. */
    static EvalSession liveSession(PrintStream err) {
        AppConfig config = AppConfig.load();
        String key = config.apiKey().orElseThrow(
                () -> new IllegalStateException("ANTHROPIC_API_KEY is not set, so the agent cannot run"));
        String member = System.getenv("EVAL_MEMBER");
        LibraryServices services = LibraryServices.inMemory(Clock.systemDefaultZone());
        return new EvalSession(services, new ClaudeClient(key, config.effort()), config.maxSteps(),
                member == null ? DEFAULT_MEMBER : member, err);
    }
}

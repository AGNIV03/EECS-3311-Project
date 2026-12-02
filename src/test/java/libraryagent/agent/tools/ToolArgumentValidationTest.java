package libraryagent.agent.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import libraryagent.agent.AgentContext;
import libraryagent.command.CommandHistory;
import libraryagent.controller.LibraryServices;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Every tool checks the model's arguments before it touches a service. These tests send each
 * tool missing, blank, wrongly typed and out-of-range arguments, and check that it answers with
 * an error naming the problem and leaves the library unchanged.
 */
class ToolArgumentValidationTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-28T14:00:00Z"), ZoneId.of("America/Toronto"));
    private static final String DUNE = "9781000000006";

    private LibraryServices services;
    private CommandHistory history;
    private Map<String, Tool> tools;

    @BeforeEach
    void setUp() {
        services = LibraryServices.inMemory(CLOCK);
        history = new CommandHistory();
        tools = new HashMap<>();
        for (Tool tool : List.of(
                new SearchCatalogTool(services.catalog()),
                new GetBookDetailsTool(services.catalog()),
                new CheckAvailabilityTool(services.catalog(), services.circulation()),
                new ReserveBookTool(services.catalog(), services.circulation()),
                new ReturnBookTool(services.circulation()),
                new RenewLoanTool(services.circulation()),
                new RegisterMemberTool(services.members()),
                new ManageReadingListTool(services.readingLists(), services.catalog()),
                new RecordFeedbackTool(services.feedback(), services.catalog()),
                new RecommendBooksTool(services.feedback(), services.catalog()),
                new CreateCuratedListTool(services.readingLists(), services.feedback(), services.catalog()))) {
            tools.put(tool.name(), tool);
        }
    }

    @AfterEach
    void tearDown() {
        services.close();
    }

    private AgentContext alex() {
        return new AgentContext("s", member(), history, List.of(), List.of());
    }

    private libraryagent.domain.Member member() {
        return services.members().requireMember("M001");
    }

    private static Map<String, Object> args(Object... pairs) {
        Map<String, Object> map = new HashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put((String) pairs[i], pairs[i + 1]);
        }
        return map;
    }

    static Stream<Arguments> invalidCalls() {
        List<String> tooMany = new ArrayList<>(Collections.nCopies(200, DUNE));
        return Stream.of(
                Arguments.of("searchCatalog", args(), "give at least one of"),
                Arguments.of("searchCatalog", args("keywords", "   "), "give at least one of"),
                Arguments.of("searchCatalog", args("genre", "Fantasy", "maxPages", -1), "maxPages must be at least 0"),
                Arguments.of("searchCatalog", args("genre", "Fantasy", "maxPages", "short"), "maxPages must be a whole number"),
                Arguments.of("searchCatalog", args("genre", "Fantasy", "maxPages", 250.5), "maxPages must be a whole number"),
                Arguments.of("getBookDetails", args(), "isbn is required"),
                Arguments.of("getBookDetails", args("isbn", ""), "isbn is required"),
                Arguments.of("checkAvailability", args(), "isbns must list at least one ISBN"),
                Arguments.of("checkAvailability", args("isbns", List.of(" ", "")), "isbns must list at least one ISBN"),
                Arguments.of("checkAvailability", args("isbns", tooMany), "isbns can list at most"),
                Arguments.of("reserveBook", args("joinQueue", true), "isbn is required"),
                Arguments.of("reserveBook", args("isbn", "  ", "joinQueue", false), "isbn is required"),
                Arguments.of("returnBook", args(), "isbn is required"),
                Arguments.of("renewLoan", args(), "isbn is required"),
                Arguments.of("registerMember", args("email", "a@x.com", "memberType", "standard"), "name is required"),
                Arguments.of("registerMember", args("name", "Ana", "memberType", "standard"), "email is required"),
                Arguments.of("registerMember", args("name", "Ana", "email", "a@x.com"), "memberType is required"),
                Arguments.of("registerMember", args("name", "Ana", "email", "a@x.com", "memberType", "standard",
                        "maxPages", -5), "maxPages must be at least 0"),
                Arguments.of("manageReadingList", args(), "action must be create, show, add, remove or move"),
                Arguments.of("manageReadingList", args("action", "delete", "listName", "L"), "action must be"),
                Arguments.of("manageReadingList", args("action", "create"), "listName is required"),
                Arguments.of("manageReadingList", args("action", "add", "listName", "L"), "isbn is required"),
                Arguments.of("manageReadingList", args("action", "move", "listName", "L", "isbn", DUNE),
                        "position must be 1 or more"),
                Arguments.of("manageReadingList", args("action", "move", "listName", "L", "isbn", DUNE, "position", 0),
                        "position must be 1 or more"),
                Arguments.of("manageReadingList", args("action", "move", "listName", "L", "isbn", DUNE, "position", "top"),
                        "position must be a whole number"),
                Arguments.of("recordFeedback", args("rating", "liked"), "isbn is required"),
                Arguments.of("recordFeedback", args("isbn", DUNE), "rating must be liked, neutral or disliked"),
                Arguments.of("recordFeedback", args("isbn", DUNE, "rating", "five stars"), "rating must be"),
                Arguments.of("recommendBooks", args("count", 0), "count must be at least 1"),
                Arguments.of("recommendBooks", args("count", 100000), "count can be at most"),
                Arguments.of("recommendBooks", args("count", 3, "maxPages", -1), "maxPages must be at least 0"),
                Arguments.of("recommendBooks", args("count", "a few"), "count must be a whole number"),
                Arguments.of("createCuratedList", args("isbns", List.of(DUNE)), "listName is required"),
                Arguments.of("createCuratedList", args("listName", "Winter"), "isbns must list at least one book"),
                Arguments.of("createCuratedList", args("listName", "Winter", "isbns", tooMany), "at most"));
    }

    @ParameterizedTest(name = "{0} {1} is refused: {2}")
    @MethodSource("invalidCalls")
    void invalidArgumentsAreRefusedWithoutChangingTheLibrary(String tool, Map<String, Object> arguments, String expected) {
        int membersBefore = services.members().allMembers().size();

        ToolResult result = tools.get(tool).execute(arguments, alex());

        assertFalse(result.success(), () -> tool + " accepted " + arguments);
        assertTrue(result.error().startsWith("Invalid arguments for " + tool + ": "), result.error());
        assertTrue(result.error().contains(expected), result.error());
        assertTrue(result.books().isEmpty());
        assertEquals(0, services.circulation().holdsFor(member()).size(), "no reservation may be made");
        assertEquals(1, services.circulation().loansFor(member()).size(), "Alex's one loan must be untouched");
        assertTrue(services.readingLists().listsFor(member()).isEmpty(), "no reading list may be created");
        assertEquals(membersBefore, services.members().allMembers().size(), "no member may be registered");
        assertFalse(history.canUndo(), "nothing may be recorded for undo");
    }

    @Test
    void severalProblemsAreAllReported() {
        ToolResult result = tools.get("registerMember").execute(args("maxPages", "long"), alex());
        assertFalse(result.success());
        assertTrue(result.error().contains("name is required"), result.error());
        assertTrue(result.error().contains("email is required"), result.error());
        assertTrue(result.error().contains("memberType is required"), result.error());
        assertTrue(result.error().contains("maxPages must be a whole number"), result.error());
    }

    @Test
    void missingArgumentMapIsTreatedAsEmpty() {
        ToolResult result = tools.get("getBookDetails").execute(null, alex());
        assertFalse(result.success());
        assertTrue(result.error().contains("isbn is required"));
    }

    @Test
    void wholeNumbersAreAcceptedAsNumbersOrDigitStrings() {
        assertTrue(tools.get("searchCatalog").execute(args("genre", "Fantasy", "maxPages", 300), alex()).success());
        assertTrue(tools.get("searchCatalog").execute(args("genre", "Fantasy", "maxPages", "300"), alex()).success());
        assertTrue(tools.get("searchCatalog").execute(args("genre", "Fantasy", "maxPages", 300.0), alex()).success());
        assertTrue(tools.get("searchCatalog").execute(args("genre", "Fantasy", "maxPages", 0), alex()).success());
    }
}

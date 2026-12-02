package libraryagent.agent.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import libraryagent.agent.AgentContext;
import libraryagent.command.CommandHistory;
import libraryagent.controller.LibraryServices;
import libraryagent.domain.Book;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The search tool applies the member's limits itself, so the model does not have to filter a
 * wider list. Added after KUMA Case 02, where the model passed only the genre and applied
 * "available now" and "fewer than 400 pages" on its own. Seed: The Hobbit's only copy is out.
 */
class SearchFiltersTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-28T14:00:00Z"), ZoneId.of("America/Toronto"));

    private LibraryServices services;
    private SearchCatalogTool tool;
    private AgentContext guest;

    @BeforeEach
    void setUp() {
        services = LibraryServices.inMemory(CLOCK);
        tool = new SearchCatalogTool(services.catalog());
        guest = new AgentContext("s", null, new CommandHistory(), List.of(), List.of());
    }

    @AfterEach
    void tearDown() {
        services.close();
    }

    /** A complete argument set, as strict mode sends it, with "not applicable" values. */
    private static Map<String, Object> args(String genre, int maxPages, Object availableOnly) {
        Map<String, Object> args = new HashMap<>();
        args.put("keywords", List.of());
        args.put("title", "");
        args.put("author", "");
        args.put("genre", genre);
        args.put("maxPages", maxPages);
        args.put("availableOnly", availableOnly);
        return args;
    }

    private List<String> titles(Map<String, Object> args) {
        ToolResult result = tool.execute(args, guest);
        assertTrue(result.success(), result.error());
        return result.books().stream().map(Book::getTitle).toList();
    }

    @Test
    void everyFieldIsRequiredSoTheModelCannotLeaveALimitOut() {
        assertEquals(List.of("keywords", "title", "author", "genre", "maxPages", "availableOnly"), tool.spec().required());
        assertEquals(tool.spec().properties().keySet(), new java.util.HashSet<>(tool.spec().required()));
    }

    @Test
    void availableOnlyLeavesOutBooksWhoseCopiesAreAllOut() {
        assertTrue(titles(args("Fantasy", 0, false)).contains("The Hobbit"));
        assertFalse(titles(args("Fantasy", 0, true)).contains("The Hobbit"));
    }

    @Test
    void everyBookReturnedWithAvailableOnlyHasAFreeCopy() {
        ToolResult result = tool.execute(args("Fiction", 0, true), guest);
        assertFalse(result.books().isEmpty());
        for (Book book : result.books()) {
            assertTrue(services.catalog().availability(book).isAvailable(), book.getTitle());
        }
    }

    @Test
    void lengthAndAvailabilityLimitsApplyTogether() {
        // The Case 02 request: science fiction, available now, fewer than 400 pages.
        ToolResult result = tool.execute(args("Science Fiction", 399, true), guest);
        assertFalse(result.books().isEmpty());
        for (Book book : result.books()) {
            assertTrue(book.getPageCount() <= 399, book.getTitle() + " has " + book.getPageCount() + " pages");
            assertTrue(services.catalog().availability(book).isAvailable(), book.getTitle());
        }
        List<String> titles = result.books().stream().map(Book::getTitle).toList();
        assertFalse(titles.contains("Dune"), "Dune has 617 pages");
        assertFalse(titles.contains("Project Hail Mary"), "Project Hail Mary has 476 pages");
        assertTrue(titles.contains("Foundation"));
    }

    @Test
    void maxPagesIsInclusive() {
        // Foundation has 255 pages.
        assertTrue(titles(args("Science Fiction", 255, false)).contains("Foundation"));
        assertFalse(titles(args("Science Fiction", 254, false)).contains("Foundation"));
    }

    @Test
    void availableOnlyAloneIsAValidSearch() {
        Map<String, Object> args = args("", 0, true);
        assertFalse(titles(args).isEmpty());
        assertFalse(titles(args).contains("The Hobbit"));
    }

    @Test
    void notApplicableValuesAloneAreNotASearch() {
        ToolResult result = tool.execute(args("", 0, false), guest);
        assertFalse(result.success());
        assertTrue(result.error().contains("give at least one of"));
    }

    @Test
    void availableOnlyAcceptsTheTextTrueAndTreatsAnythingElseAsFalse() {
        assertFalse(titles(args("Fantasy", 0, "true")).contains("The Hobbit"));
        assertTrue(titles(args("Fantasy", 0, "no")).contains("The Hobbit"));
        Map<String, Object> missing = args("Fantasy", 0, false);
        missing.remove("availableOnly");
        assertTrue(titles(missing).contains("The Hobbit"));
    }

    @Test
    void totalMatchesCountsOnlyBooksThatPassTheFilters() {
        ToolResult all = tool.execute(args("Fantasy", 0, false), guest);
        ToolResult free = tool.execute(args("Fantasy", 0, true), guest);
        int allCount = (Integer) ((Map<?, ?>) all.data()).get("totalMatches");
        int freeCount = (Integer) ((Map<?, ?>) free.data()).get("totalMatches");
        assertEquals(allCount - 1, freeCount, "only The Hobbit is unavailable in Fantasy");
    }
}

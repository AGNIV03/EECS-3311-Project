package libraryagent.agent.tools;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import libraryagent.agent.AgentContext;
import libraryagent.agent.llm.ToolSpec;
import libraryagent.domain.Book;
import libraryagent.service.BookQuery;
import libraryagent.service.CatalogService;

/** Searches the catalogue with structured criteria built by the model from a plain-language request. */
public class SearchCatalogTool extends AbstractTool {

    static final int MAX_RESULTS = 10;

    private final CatalogService catalog;

    public SearchCatalogTool(CatalogService catalog) {
        this.catalog = catalog;
    }

    @Override
    public String name() {
        return "searchCatalog";
    }

    @Override
    public ToolSpec spec() {
        return new ToolSpec(name(),
                "Search the library catalogue. Use it whenever the user wants to find books. Pass every limit "
                        + "the user states (title, author, genre, length, availability) in the matching field, so "
                        + "that the catalogue applies it; do not filter the results yourself. Fill fields that do "
                        + "not apply with \"\", [], 0 or false; at least one field must be set. A genre can be a "
                        + "category (Fiction, Nonfiction, "
                        + "Young Adult) or a subgenre (e.g. Fantasy, Science Fiction, Mystery); categories include "
                        + "all their subgenres. Returns up to " + MAX_RESULTS + " books with availability, best "
                        + "matches first. If a genre is unknown, the error lists the real subgenres.",
                properties(
                        "keywords", stringArrayProperty("Words to match in title, author, description or genre, "
                                + "e.g. [\"dragon\", \"quest\"]. Books matching more words rank higher."),
                        "title", stringProperty("Text the title must contain."),
                        "author", stringProperty("Text the author's name must contain."),
                        "genre", stringProperty("Category or subgenre name."),
                        "maxPages", integerProperty("Largest page count allowed, inclusive: 'under 400 pages' is "
                                + "399, 'not too long' about 300; 0 for no limit."),
                        "availableOnly", Map.of("type", "boolean", "description", "true to return only books "
                                + "with a copy free right now ('available now', 'that I can borrow today'); "
                                + "false to include books whose copies are all out.")),
                List.of("keywords", "title", "author", "genre", "maxPages", "availableOnly"));
    }

    @Override
    protected List<String> validate(Map<String, Object> args) {
        List<String> errors = new ArrayList<>();
        checkInteger(args, "maxPages", 0, errors);
        if (errors.isEmpty() && query(args).isEmpty() && !availableOnly(args)) {
            errors.add("give at least one of keywords, title, author, genre or maxPages");
        }
        return errors;
    }

    @Override
    protected ToolResult doExecute(Map<String, Object> args, AgentContext context) {
        boolean availableOnly = availableOnly(args);
        List<Book> matches = catalog.search(query(args)).stream()
                .filter(book -> !availableOnly || catalog.availability(book).isAvailable())
                .toList();
        List<Book> shown = matches.subList(0, Math.min(MAX_RESULTS, matches.size()));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("totalMatches", matches.size());
        data.put("books", shown.stream().map(b -> ToolViews.bookSummary(b, catalog.availability(b))).toList());
        if (matches.isEmpty()) {
            data.put("hint", "No books matched. Try fewer or broader criteria; never suggest titles that are "
                    + "not in the catalogue.");
        }
        return ToolResult.ok(data, shown);
    }

    /** True only for the boolean true or the text "true"; anything else means no filter. */
    private static boolean availableOnly(Map<String, Object> args) {
        Object value = args.get("availableOnly");
        return Boolean.TRUE.equals(value) || (value instanceof String text && text.strip().equalsIgnoreCase("true"));
    }

    private static BookQuery query(Map<String, Object> args) {
        return new BookQuery(string(args, "title"), string(args, "author"), string(args, "genre"),
                positive(integer(args, "maxPages")), strings(args, "keywords"));
    }

    /** 0 means "no limit", as in the other tools. */
    private static Integer positive(Integer value) {
        return value == null || value <= 0 ? null : value;
    }
}

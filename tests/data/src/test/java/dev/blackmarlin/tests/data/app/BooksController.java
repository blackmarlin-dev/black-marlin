package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.QueryBudget;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Two ways to list each book's author: in a loop of queries, or as a result shape. */
@Public
@Controller("/books")
@QueryBudget(4)
public class BooksController {

    private final Books books;

    public BooksController(Books books) {
        this.books = books;
    }

    /** One query for the books, then one per book: over the budget as soon as there are a few. */
    @Get("/authors-in-a-loop")
    public Map<String, String> authorsInALoop() {
        Map<String, String> out = new java.util.TreeMap<>();
        for (Book book : books.findAll()) {
            out.put(book.title(), books.findDetailsById(book.id()).orElseThrow().author().name());
        }
        return out;
    }

    /** The same answer in four queries, however many books. */
    @Get("/authors")
    public Map<String, String> authors() {
        Map<String, String> out = new java.util.TreeMap<>();
        for (Books.BookDetails d : books.details(books.findAll())) {
            out.put(d.book().title(), d.author().name());
        }
        return out;
    }

    @Get("/{id}/chapters")
    @QueryBudget(1)
    public List<String> chapters(@Param UUID id) {
        return books.findDetailsById(id).orElseThrow().chapters().stream().map(Chapter::title).toList();
    }
}

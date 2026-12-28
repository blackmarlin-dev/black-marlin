package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.CrudRepository;
import dev.blackmarlin.data.Page;
import dev.blackmarlin.data.PageRequest;
import dev.blackmarlin.data.Query;
import dev.blackmarlin.data.Repository;
import dev.blackmarlin.data.Via;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Result shapes: each loads its book rows, then one query per related table. */
@Repository
public interface Books extends CrudRepository<Book, UUID> {

    /** A book with its author, its editor (or null) and its chapters in id order. */
    record BookDetails(Book book, @Via("author_id") Author author, @Via("editor_id") Author editor,
                       @Via("book_id") List<Chapter> chapters) {
    }

    /** Two levels: each chapter with the book it belongs to. */
    record Shelf(Book book, @Via("book_id") List<ChapterLine> chapters) {
    }

    record ChapterLine(Chapter chapter, @Via("book_id") Book book) {
    }

    /** covers.book_id isn't unique, so two covers for one book is an error when loading. */
    record WithCover(Book book, @Via("book_id") Cover cover) {
    }

    /** The current tenant's notes only. */
    record Annotated(Book book, @Via("book_id") List<BookNote> notes) {
    }

    /** The book's reviews; deleted ones are skipped. */
    record Reviewed(Book book, @Via("book_id") List<BookReview> reviews) {
    }

    /** Many-to-many: the book's tags through book_tags, in one query. */
    record Tagged(Book book, @Via(table = "book_tags", from = "book_id", to = "tag_id") List<Tag> tags) {
    }

    /** Through the join table and back: each tag with every book that has it. */
    record TaggedShelf(Book book, @Via(table = "book_tags", from = "book_id", to = "tag_id") List<TagUse> tags) {
    }

    record TagUse(Tag tag, @Via(table = "book_tags", from = "tag_id", to = "book_id") List<Book> books) {
    }

    /** Projections (ADR 0085): a column by name, and a title with a count of its chapters. */
    record Title(String title) {
    }

    record TitleChapters(String title, long chapters) {
    }

    Optional<Tagged> findTaggedById(UUID id);

    List<Tagged> tagged(List<Book> books);

    Optional<TaggedShelf> findTaggedShelfById(UUID id);

    Optional<BookDetails> findDetailsById(UUID id);

    List<BookDetails> findByAuthorIdOrderByTitle(UUID authorId);

    Page<BookDetails> findDetailsByAuthorId(UUID authorId, PageRequest page);

    @Query("select * from books where title like :pattern order by title")
    List<BookDetails> titled(String pattern);

    List<BookDetails> details(List<Book> books);

    List<Shelf> findShelfByAuthorId(UUID authorId);

    List<WithCover> withCovers(List<Book> books);

    Optional<Annotated> findAnnotatedById(UUID id);
}

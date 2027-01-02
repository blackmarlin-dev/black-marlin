package dev.blackmarlin.admin.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

/** Reviews customers flagged, held in memory: what a library's moderation queue gives a section. */
public class Reviews {

    /** A flagged review; {@code outcome} is null while it's open. */
    public record Review(String id, String author, String text, String outcome, String note) {
    }

    private final List<Review> reviews = new CopyOnWriteArrayList<>();

    public Reviews() {
        for (int i = 1; i <= 7; i++) {
            reviews.add(new Review("r" + i, "customer" + i, "Review " + i + " says\nsomething rude", null, null));
        }
    }

    /** Open or closed reviews, in order, from after {@code after}. */
    public List<Review> page(boolean open, String after, int size) {
        List<Review> out = new ArrayList<>();
        boolean started = after == null;
        for (Review review : reviews) {
            if (!started) {
                started = review.id().equals(after);
                continue;
            }
            if ((review.outcome() == null) == open && out.size() < size) {
                out.add(review);
            }
        }
        return out;
    }

    public Optional<Review> find(String id) {
        return reviews.stream().filter(r -> r.id().equals(id)).findFirst();
    }

    public Review close(String id, String outcome, String note) {
        Review review = find(id).orElseThrow();
        Review closed = new Review(id, review.author(), review.text(), outcome, note);
        reviews.set(reviews.indexOf(review), closed);
        return closed;
    }
}

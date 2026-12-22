package dev.blackmarlin.tests.mongo.app;

import dev.blackmarlin.mongo.DocumentChange;
import dev.blackmarlin.mongo.DocumentChange.Operation;
import dev.blackmarlin.mongo.OnChange;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;

/** @OnChange listeners the change stream tests read from. */
public class OrderChanges {
    public final BlockingQueue<DocumentChange<Order>> orders = new LinkedBlockingQueue<>();
    public final BlockingQueue<DocumentChange<M2Order>> inserted = new LinkedBlockingQueue<>();
    public final BlockingQueue<DocumentChange<Note>> notes = new LinkedBlockingQueue<>();
    private final Set<Object> failedOnce = ConcurrentHashMap.newKeySet();

    public OrderChanges() {
    }

    @OnChange
    public void order(DocumentChange<Order> change) {
        orders.add(change);
    }

    @OnChange(Operation.INSERT)
    public void m2(DocumentChange<M2Order> change) {
        inserted.add(change);
    }

    /** Fails the first time it sees each note, so the second attempt delivers it. */
    @OnChange(value = Operation.INSERT, attempts = 2)
    public void note(DocumentChange<Note> change) {
        if (failedOnce.add(change.id())) {
            throw new IllegalStateException("the first attempt fails");
        }
        notes.add(change);
    }
}

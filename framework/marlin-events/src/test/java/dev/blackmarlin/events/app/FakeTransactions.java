package dev.blackmarlin.events.app;

import dev.blackmarlin.core.tx.Transactions;
import java.util.ArrayList;
import java.util.List;

/** Transactions without a database: runs the work, then its after-commit actions unless it threw. */
public class FakeTransactions implements Transactions {

    private final ThreadLocal<List<Runnable>> open = new ThreadLocal<>();

    @Override
    public <T, X extends Throwable> T inTransaction(Work<T, X> work) throws X {
        List<Runnable> actions = new ArrayList<>();
        open.set(actions);
        T result;
        try {
            result = work.run();
        } finally {
            open.remove();
        }
        actions.forEach(Runnable::run);
        return result;
    }

    @Override
    public void afterCommit(Runnable action) {
        List<Runnable> actions = open.get();
        if (actions == null) {
            action.run();
        } else {
            actions.add(action);
        }
    }

    @Override
    public boolean active() {
        return open.get() != null;
    }
}

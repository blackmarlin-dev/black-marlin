package dev.blackmarlin.locks;

class MemoryLocksTest extends LockStoreContract {
    @Override
    LockStore store() {
        return new MemoryLocks();
    }
}

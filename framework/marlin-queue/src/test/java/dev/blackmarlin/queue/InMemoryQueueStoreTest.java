package dev.blackmarlin.queue;

class InMemoryQueueStoreTest extends QueueStoreContract {

    @Override
    QueueStore store() {
        return new InMemoryQueueStore();
    }
}

package dev.blackmarlin.storage;

/** The contract in memory. */
class MemoryStorageTest extends StorageContract {

    @Override
    Storage storage() {
        return new MemoryStorage("memory");
    }
}

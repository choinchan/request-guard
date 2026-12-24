package io.github.choinchan.requestguard;

class MemoryStoreTest extends StoreContractTest {
    @Override
    IdempotencyStore newStore() {
        return new MemoryIdempotencyStore();
    }
}

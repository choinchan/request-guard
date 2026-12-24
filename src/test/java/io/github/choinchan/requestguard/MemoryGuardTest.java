package io.github.choinchan.requestguard;

class MemoryGuardTest extends GuardContractTest {
    @Override
    IdempotencyStore newStore() {
        return new MemoryIdempotencyStore();
    }
}

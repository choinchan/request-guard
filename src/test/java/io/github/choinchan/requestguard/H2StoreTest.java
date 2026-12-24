package io.github.choinchan.requestguard;

class H2StoreTest extends StoreContractTest {
    @Override
    IdempotencyStore newStore() {
        return TestSupport.newH2Store();
    }
}

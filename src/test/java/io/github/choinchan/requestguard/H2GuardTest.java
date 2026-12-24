package io.github.choinchan.requestguard;

class H2GuardTest extends GuardContractTest {
    @Override
    IdempotencyStore newStore() {
        return TestSupport.newH2Store();
    }
}

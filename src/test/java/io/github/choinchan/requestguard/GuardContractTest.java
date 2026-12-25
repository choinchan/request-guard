package io.github.choinchan.requestguard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.choinchan.requestguard.TestSupport.Fixture;
import io.github.choinchan.requestguard.TestSupport.OrderRequest;
import io.github.choinchan.requestguard.TestSupport.Receipt;
import io.github.choinchan.requestguard.TestSupport.Result;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** 보관소 구현이 무엇이든 같은 약속을 지켜야 하는 테스트. 메모리·H2(JDBC) 두 판이 이 클래스를 물려받는다. */
abstract class GuardContractTest {

    abstract IdempotencyStore newStore();

    private Fixture start(Map<String, Object> props) {
        return new Fixture(newStore(), props);
    }

    private static final OrderRequest PEN = new OrderRequest("pen", 2);

    @Test
    void sameKeySameBody_runsOnceAndReturnsSameReceipt() {
        try (Fixture f = start(Map.of())) {
            Result<Receipt> first = f.place("alice", "k-1", PEN);
            Result<Receipt> second = f.place("alice", "k-1", PEN);
            assertEquals(200, first.status());
            assertEquals(200, second.status());
            assertEquals(first.body(), second.body());
            assertEquals(1, f.orders.calls());
        }
    }

    @Test
    void sameKeyDifferentBody_is422AndBusinessRunsOnce() {
        try (Fixture f = start(Map.of())) {
            assertEquals(200, f.place("alice", "k-2", PEN).status());
            assertEquals(422, f.place("alice", "k-2", new OrderRequest("pen", 3)).status());
            assertEquals(1, f.orders.calls());
        }
    }

    @Test
    void differentKeys_runIndependently() {
        try (Fixture f = start(Map.of())) {
            Receipt a = f.place("alice", "k-a", PEN).body();
            Receipt b = f.place("alice", "k-b", PEN).body();
            assertNotEquals(a.id(), b.id());
            assertEquals(2, f.orders.calls());
        }
    }

    @Test
    void sameKeyFromDifferentUsers_doesNotMix() {
        try (Fixture f = start(Map.of())) {
            Receipt alice = f.place("alice", "shared-key", PEN).body();
            Receipt bob = f.place("bob", "shared-key", PEN).body();
            assertNotEquals(alice.id(), bob.id());
            assertEquals(2, f.orders.calls());
            assertEquals(alice, f.place("alice", "shared-key", PEN).body());
            assertEquals(bob, f.place("bob", "shared-key", PEN).body());
            assertEquals(2, f.orders.calls());
        }
    }

    @Test
    void manyThreadsSameRequest_businessRunsExactlyOnce() throws Exception {
        try (Fixture f = start(Map.of())) {
            int threads = 32;
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Result<Receipt>>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    go.await();
                    return f.call("alice", "k-race", () -> f.orders.slow(PEN));
                }));
            }
            go.countDown();

            int ok = 0;
            int conflict = 0;
            Receipt winner = null;
            for (Future<Result<Receipt>> future : futures) {
                Result<Receipt> r = future.get(30, TimeUnit.SECONDS);
                if (r.status() == 200) {
                    ok++;
                    if (winner == null) {
                        winner = r.body();
                    }
                    assertEquals(winner, r.body());
                } else {
                    assertEquals(409, r.status());
                    conflict++;
                }
            }
            pool.shutdown();

            assertEquals(1, f.orders.calls(), "business code must run exactly once");
            assertTrue(ok >= 1, "someone must have succeeded");
            assertEquals(threads, ok + conflict);
            // 끝난 뒤의 재시도는 항상 같은 응답을 받는다.
            assertEquals(winner, f.call("alice", "k-race", () -> f.orders.slow(PEN)).body());
            assertEquals(1, f.orders.calls());
        }
    }

    @Test
    void exceptionReleasesKey_soRetryRuns_andThenReplays() {
        try (Fixture f = start(Map.of())) {
            assertThrows(IllegalStateException.class, () -> f.call("alice", "k-fail", () -> f.orders.failFirst(PEN)));
            Result<Receipt> retry = f.call("alice", "k-fail", () -> f.orders.failFirst(PEN));
            assertEquals(200, retry.status());
            assertEquals(2, f.orders.calls());
            assertEquals(retry.body(), f.call("alice", "k-fail", () -> f.orders.failFirst(PEN)).body());
            assertEquals(2, f.orders.calls());
        }
    }

    @Test
    void expiredRecord_allowsRunningAgain() {
        try (Fixture f = start(Map.of("request-guard.ttl", "10m"))) {
            Receipt first = f.place("alice", "k-ttl", PEN).body();
            f.clock.advance(Duration.ofMinutes(9));
            assertEquals(first, f.place("alice", "k-ttl", PEN).body());
            f.clock.advance(Duration.ofMinutes(2));
            Receipt again = f.place("alice", "k-ttl", PEN).body();
            assertNotEquals(first.id(), again.id());
            assertEquals(2, f.orders.calls());
        }
    }

    @Test
    void largeResponseWithinLimit_isReplayedInFull() {
        try (Fixture f = start(Map.of())) {
            OrderRequest request = new OrderRequest("big", 200_000);
            String first = f.call("alice", "k-big", () -> f.orders.big(request)).body();
            String second = f.call("alice", "k-big", () -> f.orders.big(request)).body();
            assertEquals(200_000, first.length());
            assertEquals(first, second);
            assertEquals(1, f.orders.calls());
        }
    }

    @Test
    void responseOverLimit_isNotKept_replayIs409_andBusinessStillRunsOnce() {
        try (Fixture f = start(Map.of("request-guard.max-response-bytes", "1024"))) {
            OrderRequest request = new OrderRequest("big", 5_000);
            assertEquals(200, f.call("alice", "k-huge", () -> f.orders.big(request)).status());
            assertEquals(409, f.call("alice", "k-huge", () -> f.orders.big(request)).status());
            assertEquals(1, f.orders.calls());
        }
    }

    @Test
    void missingKey_isRejectedByDefault_andPassesWhenAllowed() {
        try (Fixture f = start(Map.of())) {
            assertEquals(400, f.place("alice", null, PEN).status());
            assertEquals(0, f.orders.calls());
        }
        try (Fixture f = start(Map.of("request-guard.missing-key", "ALLOW"))) {
            assertEquals(200, f.place("alice", null, PEN).status());
            assertEquals(200, f.place("alice", null, PEN).status());
            assertEquals(2, f.orders.calls());
        }
    }

    @Test
    void malformedKey_is400() {
        try (Fixture f = start(Map.of())) {
            assertEquals(400, f.place("alice", "has space", PEN).status());
            assertEquals(400, f.place("alice", "k".repeat(129), PEN).status());
            assertEquals(0, f.orders.calls());
        }
    }

    @Test
    void responseEntityReturnType_isRefusedLoudly() {
        try (Fixture f = start(Map.of())) {
            assertThrows(IllegalStateException.class, () -> f.call("alice", "k-e", () -> f.orders.entity(PEN)));
            assertEquals(0, f.orders.calls());
        }
    }

    @Test
    void asyncReturnType_isRefusedLoudly() {
        try (Fixture f = start(Map.of())) {
            assertThrows(IllegalStateException.class, () -> f.call("alice", "k-async", () -> f.orders.later(PEN)));
            assertEquals(0, f.orders.calls());
        }
    }

    @Test
    void responseEntityBehindObjectReturnType_isNotReplayedAsAnotherShape() {
        try (Fixture f = start(Map.of())) {
            assertEquals(200, f.call("alice", "k-hidden", () -> f.orders.hiddenEntity(PEN)).status());
            assertEquals(409, f.call("alice", "k-hidden", () -> f.orders.hiddenEntity(PEN)).status());
            assertEquals(1, f.orders.calls());
        }
    }

    /** MySQL 의 TEXT(64KB)처럼 보관소가 큰 응답을 받아 주지 않는 경우. */
    @Test
    void storeRefusingTheResponse_stillRemembersThatTheWorkIsDone() {
        IdempotencyStore real = newStore();
        IdempotencyStore small = new IdempotencyStore() {
            @Override
            public Outcome begin(String key, String fingerprint, String owner, long now, long lockUntil) {
                return real.begin(key, fingerprint, owner, now, lockUntil);
            }

            @Override
            public void complete(String key, String owner, String response, long expiresAt) {
                if (response != null && response.length() > 65_535) {
                    throw new IllegalStateException("Data too long for column 'response'");
                }
                real.complete(key, owner, response, expiresAt);
            }

            @Override
            public void release(String key, String owner) {
                real.release(key, owner);
            }
        };
        try (Fixture f = new Fixture(small, Map.of())) {
            OrderRequest request = new OrderRequest("big", 100_000);
            assertEquals(200, f.call("alice", "k-col", () -> f.orders.big(request)).status());
            f.clock.advance(Duration.ofMinutes(5)); // lock-timeout(60초)이 지난 뒤
            assertEquals(409, f.call("alice", "k-col", () -> f.orders.big(request)).status());
            assertEquals(1, f.orders.calls());
        }
    }
}

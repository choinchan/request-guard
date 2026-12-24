package io.github.choinchan.requestguard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.github.choinchan.requestguard.IdempotencyStore.Outcome;
import io.github.choinchan.requestguard.IdempotencyStore.Outcome.Kind;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** 보관소 하나만 놓고 보는 테스트(시각은 직접 넣는다). */
abstract class StoreContractTest {

    abstract IdempotencyStore newStore();

    private static final long NOW = 1_000_000L;
    private static final long LOCK = NOW + 60_000L;
    private static final long KEEP = NOW + 3_600_000L;

    @Test
    void firstStarts_secondSeesInProgress_differentFingerprintIsMismatch() {
        IdempotencyStore s = newStore();
        assertEquals(Kind.STARTED, s.begin("k", "fp", "o1", NOW, LOCK).kind());
        assertEquals(Kind.IN_PROGRESS, s.begin("k", "fp", "o2", NOW + 1, LOCK).kind());
        assertEquals(Kind.MISMATCH, s.begin("k", "other", "o2", NOW + 1, LOCK).kind());
    }

    @Test
    void complete_thenReplayReturnsStoredResponse() {
        IdempotencyStore s = newStore();
        s.begin("k", "fp", "o1", NOW, LOCK);
        s.complete("k", "o1", "{\"a\":1}", KEEP);
        Outcome again = s.begin("k", "fp", "o2", NOW + 5, LOCK);
        assertEquals(Kind.REPLAY, again.kind());
        assertEquals("{\"a\":1}", again.response());
    }

    @Test
    void completeWithoutResponse_replaysAsNull() {
        IdempotencyStore s = newStore();
        s.begin("k", "fp", "o1", NOW, LOCK);
        s.complete("k", "o1", null, KEEP);
        Outcome again = s.begin("k", "fp", "o2", NOW + 5, LOCK);
        assertEquals(Kind.REPLAY, again.kind());
        assertNull(again.response());
    }

    @Test
    void release_freesTheKey_butOnlyForTheOwner() {
        IdempotencyStore s = newStore();
        s.begin("k", "fp", "o1", NOW, LOCK);
        s.release("k", "someone-else");
        assertEquals(Kind.IN_PROGRESS, s.begin("k", "fp", "o2", NOW + 1, LOCK).kind());
        s.release("k", "o1");
        assertEquals(Kind.STARTED, s.begin("k", "fp", "o2", NOW + 2, LOCK).kind());
    }

    @Test
    void releaseNeverErasesACompletedRecord() {
        IdempotencyStore s = newStore();
        s.begin("k", "fp", "o1", NOW, LOCK);
        s.complete("k", "o1", "\"done\"", KEEP);
        s.release("k", "o1");
        assertEquals(Kind.REPLAY, s.begin("k", "fp", "o2", NOW + 1, LOCK).kind());
    }

    @Test
    void staleLock_canBeTakenOver_andTheOldOwnerCannotOverwrite() {
        IdempotencyStore s = newStore();
        s.begin("k", "fp", "old", NOW, LOCK);
        assertEquals(Kind.STARTED, s.begin("k", "fp", "new", LOCK + 1, LOCK + 60_000L).kind());
        s.complete("k", "old", "\"stale\"", KEEP); // 늦게 끝난 옛 시도: 무시되어야 한다.
        s.complete("k", "new", "\"fresh\"", KEEP);
        Outcome replay = s.begin("k", "fp", "x", LOCK + 2, LOCK + 60_000L);
        assertEquals("\"fresh\"", replay.response());
    }

    @Test
    void expiredRecord_isGone() {
        IdempotencyStore s = newStore();
        s.begin("k", "fp", "o1", NOW, LOCK);
        s.complete("k", "o1", "\"r\"", KEEP);
        assertEquals(Kind.STARTED, s.begin("k", "fp", "o2", KEEP + 1, KEEP + 60_000L).kind());
    }

    @Test
    void manyThreadsBeginSameKey_exactlyOneStarts() throws Exception {
        IdempotencyStore s = newStore();
        int threads = 24;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Kind>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            String owner = "owner-" + i;
            futures.add(pool.submit(() -> {
                go.await();
                return s.begin("race", "fp", owner, NOW, LOCK).kind();
            }));
        }
        go.countDown();
        int started = 0;
        int inProgress = 0;
        for (Future<Kind> f : futures) {
            Kind kind = f.get(30, TimeUnit.SECONDS);
            if (kind == Kind.STARTED) {
                started++;
            } else if (kind == Kind.IN_PROGRESS) {
                inProgress++;
            }
        }
        pool.shutdown();
        assertEquals(1, started);
        assertEquals(threads - 1, inProgress);
    }
}

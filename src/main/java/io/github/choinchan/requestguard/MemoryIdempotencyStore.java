package io.github.choinchan.requestguard;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 한 프로세스 안에서만 유효한 보관소. 서버가 여러 대이거나 재시작 뒤에도 막으려면 JDBC 판을 쓴다. */
public class MemoryIdempotencyStore implements IdempotencyStore {

    private static final Logger log = LoggerFactory.getLogger(MemoryIdempotencyStore.class);
    private static final int PURGE_EVERY = 1024;

    private record Row(String fingerprint, String owner, boolean done, String response, long expiresAt) {
    }

    private final ConcurrentHashMap<String, Row> rows = new ConcurrentHashMap<>();
    private final AtomicInteger calls = new AtomicInteger();

    @Override
    public Outcome begin(String key, String fingerprint, String owner, long nowMillis, long lockUntilMillis) {
        if (calls.incrementAndGet() % PURGE_EVERY == 0) {
            purgeExpired(nowMillis);
        }
        Outcome[] result = new Outcome[1];
        rows.compute(key, (k, cur) -> {
            if (cur == null || cur.expiresAt() <= nowMillis) {
                if (cur != null) {
                    log.info("idempotency expired record cleared record={}: {}, the work runs again",
                            IdempotencyAspect.shortKey(key),
                            cur.done() ? "its ttl passed" : "an earlier attempt is slow or died");
                }
                result[0] = Outcome.started();
                return new Row(fingerprint, owner, false, null, lockUntilMillis);
            }
            if (!cur.fingerprint().equals(fingerprint)) {
                result[0] = Outcome.mismatch();
            } else if (cur.done()) {
                result[0] = Outcome.replay(cur.response());
            } else {
                result[0] = Outcome.inProgress();
            }
            return cur;
        });
        return result[0];
    }

    @Override
    public void complete(String key, String owner, String response, long expiresAtMillis) {
        Row kept = rows.computeIfPresent(key, (k, cur) ->
                cur.owner().equals(owner) ? new Row(cur.fingerprint(), owner, true, response, expiresAtMillis) : cur);
        if (kept == null || !kept.owner().equals(owner)) {
            log.warn("idempotency result dropped record={}: the lock expired and the record was taken over or purged,"
                    + " work may run twice", IdempotencyAspect.shortKey(key));
        }
    }

    @Override
    public void release(String key, String owner) {
        rows.computeIfPresent(key, (k, cur) -> cur.owner().equals(owner) && !cur.done() ? null : cur);
    }

    /** 만료된 기록을 지운다. begin 이 가끔 알아서 부르지만 직접 불러도 된다. */
    public int purgeExpired(long nowMillis) {
        int before = rows.size();
        rows.values().removeIf(r -> r.expiresAt() <= nowMillis);
        return Math.max(0, before - rows.size());
    }

    public int size() {
        return rows.size();
    }
}

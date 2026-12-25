package io.github.choinchan.requestguard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import io.github.choinchan.requestguard.TestSupport.Fixture;
import io.github.choinchan.requestguard.TestSupport.OrderRequest;
import java.time.Duration;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

/** 로그만 보고 원인을 가릴 수 있는지, 그리고 키·사용자·본문·예외 메시지가 새지 않는지 본다. */
class LogTest {

    private static final OrderRequest BODY = new OrderRequest("secret-item", 1);

    private final Logger logger = (Logger) LoggerFactory.getLogger("io.github.choinchan.requestguard");
    private final ListAppender<ILoggingEvent> seen = new ListAppender<>();

    @BeforeEach
    void listen() {
        seen.start();
        logger.addAppender(seen);
    }

    @AfterEach
    void stop() {
        logger.detachAppender(seen);
    }

    private String all() {
        StringBuilder out = new StringBuilder();
        for (ILoggingEvent e : seen.list) {
            out.append(e.getLevel()).append(' ').append(e.getFormattedMessage()).append('\n');
            if (e.getThrowableProxy() != null) {
                out.append(ThrowableProxyUtil.asString(e.getThrowableProxy()));
            }
        }
        return out.toString();
    }

    private void assertLogged(String... parts) {
        for (String part : parts) {
            assertTrue(all().contains(part), () -> "missing: " + part + "\nin:\n" + all());
        }
    }

    private void assertNothingPrivate() {
        for (String part : new String[] {"secret-item", "hong", "order-key-1", "010-1234-5678"}) {
            assertFalse(all().contains(part), () -> "leaked: " + part + "\nin:\n" + all());
        }
    }

    /** complete 가 늘 실패하는 보관소: DB 가 업무 직후에 끊긴 상황. */
    private static final class BrokenComplete extends MemoryIdempotencyStore {
        @Override
        public void complete(String key, String owner, String response, long expiresAtMillis) {
            throw new IllegalStateException("cannot write 010-1234-5678");
        }
    }

    @Test
    void refusalsAndReplaysSayWhy() {
        try (Fixture f = new Fixture(new MemoryIdempotencyStore(), Map.of())) {
            f.place("hong", null, BODY);
            f.place("hong", "bad key!", BODY);
            f.place("hong", "order-key-1", BODY);
            f.place("hong", "order-key-1", BODY);
            f.place("hong", "order-key-1", new OrderRequest("secret-item", 2));
        }
        assertLogged("method=Orders.place status=400 reason=KEY_MISSING", "reason=KEY_MALFORMED length=8",
                "INFO idempotency replayed method=Orders.place record=", "WARN idempotency refused",
                "status=422 reason=DIFFERENT_BODY");
        assertNothingPrivate();
    }

    @Test
    void aFailedWorkSaysThatARetryIsAllowed() {
        try (Fixture f = new Fixture(new MemoryIdempotencyStore(), Map.of())) {
            assertThrows(IllegalStateException.class,
                    () -> f.call("hong", "order-key-1", () -> f.orders.failFirst(BODY)));
        }
        assertLogged("idempotency work failed method=Orders.failFirst", "error=java.lang.IllegalStateException",
                "retryAllowed=now");
        assertNothingPrivate();
    }

    @Test
    void whenTheResultCannotBeRecordedTheLogSaysTheWorkIsDone() {
        try (Fixture f = new Fixture(new BrokenComplete(), Map.of())) {
            assertThrows(IllegalStateException.class, () -> f.place("hong", "order-key-1", BODY));
            assertEquals(1, f.orders.calls());
        }
        assertLogged("ERROR idempotency result not recorded method=Orders.place", "work is DONE",
                "BrokenComplete.complete");
        assertNothingPrivate();
    }

    @Test
    void aResponseThatIsNotKeptExplainsTheLater409() {
        try (Fixture f = new Fixture(new MemoryIdempotencyStore(), Map.of("request-guard.max-response-bytes", "100"))) {
            Supplier<String> big = () -> f.orders.big(new OrderRequest("secret-item", 500));
            f.call("hong", "order-key-1", big);
            assertEquals(409, f.call("hong", "order-key-1", big).status());
        }
        assertLogged("reason=TOO_LARGE bytes=502 limit=100", "status=409 reason=DONE_WITHOUT_RESPONSE");
        assertNothingPrivate();
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "h2"})
    void workThatOutlivesItsLockIsReported(String kind) {
        IdempotencyStore store = kind.equals("h2") ? TestSupport.newH2Store() : new MemoryIdempotencyStore();
        long now = 1_000;
        String key = "0123456789abcdef";
        store.begin(key, "f", "first", now, now + Duration.ofSeconds(60).toMillis());
        store.begin(key, "f", "second", now + 60_000, now + 120_000);
        store.complete(key, "first", "\"secret-item\"", now + 999_999);
        assertLogged("INFO idempotency expired record cleared record=0123456789ab:", "earlier attempt is slow",
                "WARN idempotency result dropped record=0123456789ab:", "work may run twice");
        assertFalse(all().contains(key));
        store.complete(key, "second", "\"ok\"", now + 999_999);
        assertEquals(2, seen.list.size());
        assertNothingPrivate();
    }
}

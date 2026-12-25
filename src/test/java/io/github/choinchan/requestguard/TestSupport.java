package io.github.choinchan.requestguard;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

/** 테스트 전체가 쓰는 작은 도구들: 움직이는 시계, 업무 흉내 빈, 요청 흉내. */
final class TestSupport {

    private TestSupport() {
    }

    static final class MutableClock extends Clock {
        private final AtomicLong millis = new AtomicLong(1_800_000_000_000L);

        void advance(java.time.Duration d) {
            millis.addAndGet(d.toMillis());
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public long millis() {
            return millis.get();
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }
    }

    record OrderRequest(String item, int qty) {
    }

    record Receipt(String id, String item, int qty) {
    }

    /** 업무 코드 흉내. calls() 는 업무 본문이 실제로 몇 번 돌았는지 센다. */
    public static class Orders {
        private final AtomicInteger calls = new AtomicInteger();

        public int calls() {
            return calls.get();
        }

        @Idempotent
        public Receipt place(OrderRequest request) {
            calls.incrementAndGet();
            return new Receipt(UUID.randomUUID().toString(), request.item(), request.qty());
        }

        @Idempotent
        public Receipt slow(OrderRequest request) {
            calls.incrementAndGet();
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new Receipt(UUID.randomUUID().toString(), request.item(), request.qty());
        }

        @Idempotent
        public Receipt failFirst(OrderRequest request) {
            if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("boom");
            }
            return new Receipt(UUID.randomUUID().toString(), request.item(), request.qty());
        }

        @Idempotent
        public String big(OrderRequest request) {
            calls.incrementAndGet();
            return "x".repeat(request.qty());
        }

        @Idempotent
        public ResponseEntity<String> entity(OrderRequest request) {
            calls.incrementAndGet();
            return ResponseEntity.ok("no");
        }

        @Idempotent
        public java.util.concurrent.CompletableFuture<String> later(OrderRequest request) {
            calls.incrementAndGet();
            return new java.util.concurrent.CompletableFuture<>();
        }

        @Idempotent
        public Object hiddenEntity(OrderRequest request) {
            calls.incrementAndGet();
            return ResponseEntity.status(201).body("made");
        }
    }

    @Configuration
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    @Import(RequestGuardAutoConfiguration.class)
    static class AppConfig {
        @Bean
        Orders orders() {
            return new Orders();
        }
    }

    /** 스프링 컨텍스트 한 벌 + 요청 흉내 도우미. */
    static final class Fixture implements AutoCloseable {
        final AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        final MutableClock clock = new MutableClock();
        final Orders orders;

        Fixture(IdempotencyStore store, Map<String, Object> props) {
            ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", props));
            ctx.register(AppConfig.class);
            ctx.registerBean(IdempotencyStore.class, () -> store);
            ctx.registerBean(Clock.class, () -> clock);
            ctx.refresh();
            orders = ctx.getBean(Orders.class);
        }

        /** 로그인 사용자 user(null 이면 비로그인), 멱등 키 key(null 이면 머리글 없음)로 호출한다. */
        <T> Result<T> call(String user, String key, Supplier<T> action) {
            MockHttpServletRequest request = new MockHttpServletRequest("POST", "/orders");
            if (key != null) {
                request.addHeader("Idempotency-Key", key);
            }
            if (user != null) {
                request.setUserPrincipal(() -> user);
            }
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
            try {
                return new Result<>(200, action.get());
            } catch (ResponseStatusException e) {
                return new Result<>(e.getStatusCode().value(), null);
            } finally {
                RequestContextHolder.resetRequestAttributes();
            }
        }

        Result<Receipt> place(String user, String key, OrderRequest body) {
            return call(user, key, () -> orders.place(body));
        }

        @Override
        public void close() {
            ctx.close();
        }
    }

    record Result<T>(int status, T body) {
    }

    static IdempotencyStore newH2Store() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:guard" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1", "sa", "");
        JdbcIdempotencyStore store = new JdbcIdempotencyStore(ds, "idempotency_record");
        store.initializeSchema();
        return store;
    }
}

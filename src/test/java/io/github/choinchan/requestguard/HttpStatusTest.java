package io.github.choinchan.requestguard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.util.AopTestUtils;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 실제 HTTP 서버를 빈 포트에 띄우고, 클라이언트가 받는 상태 코드와 본문을 본다. */
class HttpStatusTest {

    record OrderRequest(String item, int qty) {
    }

    record Receipt(String id, String item, int qty) {
    }

    @RestController
    static class OrderController {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger slowCalls = new AtomicInteger();
        volatile CountDownLatch entered = new CountDownLatch(1);
        volatile CountDownLatch finish = new CountDownLatch(1);

        @PostMapping("/orders")
        @Idempotent
        public Receipt place(@RequestBody OrderRequest request) {
            calls.incrementAndGet();
            return new Receipt(UUID.randomUUID().toString(), request.item(), request.qty());
        }

        @PostMapping("/slow")
        @Idempotent
        public Receipt slow(@RequestBody OrderRequest request) throws InterruptedException {
            slowCalls.incrementAndGet();
            entered.countDown();
            finish.await(20, TimeUnit.SECONDS);
            return new Receipt(UUID.randomUUID().toString(), request.item(), request.qty());
        }
    }

    @Configuration
    @EnableAutoConfiguration
    @Import(OrderController.class)
    static class App {
    }

    private static final Duration LOCK = Duration.ofSeconds(2);
    private static ConfigurableApplicationContext ctx;
    private static OrderController orders;
    private static String base;
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeAll
    static void start() {
        ctx = new SpringApplicationBuilder(App.class)
                .properties("server.port=0", "server.address=127.0.0.1",
                        "request-guard.store=JDBC", "request-guard.initialize-schema=true",
                        "request-guard.lock-timeout=" + LOCK.toSeconds() + "s",
                        "spring.datasource.url=jdbc:h2:mem:httpstatus;DB_CLOSE_DELAY=-1")
                .run();
        // 빈은 AOP 대리 객체라 필드가 비어 있다. 횟수를 읽으려고 실제 객체를 꺼낸다.
        orders = AopTestUtils.getUltimateTargetObject(ctx.getBean(OrderController.class));
        base = "http://127.0.0.1:" + ctx.getEnvironment().getProperty("local.server.port");
    }

    @AfterAll
    static void stop() {
        ctx.close();
    }

    private static HttpRequest post(String path, String key, String body) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (key != null) {
            b.header("Idempotency-Key", key);
        }
        return b.build();
    }

    private static HttpResponse<String> send(String path, String key, String body) throws Exception {
        return HTTP.send(post(path, key, body), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void repeatedRequestGetsTheSameBodyAndRunsOnce() throws Exception {
        int before = orders.calls.get();
        HttpResponse<String> first = send("/orders", "http-1", "{\"item\":\"pen\",\"qty\":1}");
        HttpResponse<String> again = send("/orders", "http-1", "{\"item\":\"pen\",\"qty\":1}");
        assertEquals(200, first.statusCode());
        assertEquals(200, again.statusCode());
        assertEquals(first.body(), again.body());
        assertEquals(before + 1, orders.calls.get());
    }

    @Test
    void sameKeyWithDifferentBodyIs422() throws Exception {
        assertEquals(200, send("/orders", "http-2", "{\"item\":\"pen\",\"qty\":1}").statusCode());
        assertEquals(422, send("/orders", "http-2", "{\"item\":\"pen\",\"qty\":20}").statusCode());
    }

    @Test
    void missingOrMalformedKeyIs400() throws Exception {
        int before = orders.calls.get();
        assertEquals(400, send("/orders", null, "{\"item\":\"pen\",\"qty\":1}").statusCode());
        assertEquals(400, send("/orders", "has space", "{\"item\":\"pen\",\"qty\":1}").statusCode());
        assertEquals(before, orders.calls.get());
    }

    /**
     * 앞 요청이 도는 동안 같은 요청은 409. 다만 업무가 lock-timeout 보다 오래 걸리면 다음 시도가 이어받아
     * 업무가 두 번 돈다. README 에 적은 한계이고, 그래서 lock-timeout 은 가장 느린 업무보다 길어야 한다.
     */
    @Test
    void inFlightIs409_butOutlivingTheLockRunsAgain() throws Exception {
        String body = "{\"item\":\"pen\",\"qty\":1}";
        CompletableFuture<HttpResponse<String>> first =
                HTTP.sendAsync(post("/slow", "http-3", body), HttpResponse.BodyHandlers.ofString());
        assertTrue(orders.entered.await(10, TimeUnit.SECONDS));
        long started = System.nanoTime();
        assertEquals(409, send("/slow", "http-3", body).statusCode());
        assertEquals(1, orders.slowCalls.get());

        long waited = (System.nanoTime() - started) / 1_000_000;
        Thread.sleep(Math.max(0, LOCK.toMillis() + 500 - waited));
        orders.entered = new CountDownLatch(1);
        CompletableFuture<HttpResponse<String>> second =
                HTTP.sendAsync(post("/slow", "http-3", body), HttpResponse.BodyHandlers.ofString());
        assertTrue(orders.entered.await(10, TimeUnit.SECONDS));
        orders.finish.countDown();

        HttpResponse<String> firstDone = first.get(10, TimeUnit.SECONDS);
        HttpResponse<String> secondDone = second.get(10, TimeUnit.SECONDS);
        assertEquals(2, orders.slowCalls.get());
        assertNotEquals(firstDone.body(), secondDone.body());
        // 늦게 끝난 옛 시도가 새 기록을 덮지 못한다: 다시 보내면 이어받은 쪽의 응답이 나온다.
        assertEquals(secondDone.body(), send("/slow", "http-3", body).body());
    }
}

package io.github.choinchan.requestguard;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.choinchan.requestguard.TestSupport.OrderRequest;
import io.github.choinchan.requestguard.TestSupport.Orders;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 실제 Boot 자동 설정 경로(imports 파일 → AOP 자동 설정 → JDBC 보관소)가 이어지는지 본다.
 * 웹 서버는 띄우지 않고 요청 정보만 흉내 낸다.
 */
class BootWiringTest {

    @Configuration
    @EnableAutoConfiguration
    static class BootApp {
        @Bean
        Orders orders() {
            return new Orders();
        }
    }

    @Test
    void autoConfigurationAppliesGuardWithJdbcStore() {
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(BootApp.class)
                .web(WebApplicationType.NONE)
                .properties("request-guard.store=JDBC",
                        "request-guard.initialize-schema=true",
                        "spring.datasource.url=jdbc:h2:mem:bootwiring;DB_CLOSE_DELAY=-1")
                .run()) {
            Orders orders = ctx.getBean(Orders.class);
            MockHttpServletRequest request = new MockHttpServletRequest("POST", "/orders");
            request.addHeader("Idempotency-Key", "boot-1");
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
            try {
                var first = orders.place(new OrderRequest("pen", 1));
                var second = orders.place(new OrderRequest("pen", 1));
                assertEquals(first, second);
            } finally {
                RequestContextHolder.resetRequestAttributes();
            }
            assertEquals(1, orders.calls());
            Integer rows = new JdbcTemplate(ctx.getBean(DataSource.class))
                    .queryForObject("SELECT COUNT(*) FROM idempotency_record", Integer.class);
            assertEquals(1, rows);
        }
    }
}

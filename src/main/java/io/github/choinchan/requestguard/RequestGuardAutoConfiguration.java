package io.github.choinchan.requestguard;

import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * {@code META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports} 로 등록된다.
 * 애플리케이션이 {@link IdempotencyStore}·{@link Clock}·{@link ScopeResolver} 빈을 직접 만들어 두면 그것을 쓰고,
 * 없으면 설정({@code request-guard.*})에 맞는 기본값을 쓴다.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RequestGuardProperties.class)
public class RequestGuardAutoConfiguration {

    @Bean
    public IdempotencyAspect idempotencyAspect(RequestGuardProperties props,
                                               ObjectProvider<IdempotencyStore> stores,
                                               ObjectProvider<DataSource> dataSources,
                                               ObjectProvider<Clock> clocks,
                                               ObjectProvider<ScopeResolver> scopes) {
        IdempotencyStore store = stores.getIfAvailable(() -> defaultStore(props, dataSources));
        Clock clock = clocks.getIfAvailable(Clock::systemUTC);
        ScopeResolver scope = scopes.getIfAvailable(ScopeResolver::byPrincipal);
        return new IdempotencyAspect(store, props, clock, scope, IdempotencyAspect.canonicalMapper());
    }

    private static IdempotencyStore defaultStore(RequestGuardProperties props, ObjectProvider<DataSource> dataSources) {
        if (props.getStore() == RequestGuardProperties.StoreType.MEMORY) {
            return new MemoryIdempotencyStore();
        }
        DataSource dataSource = dataSources.getIfUnique();
        if (dataSource == null) {
            throw new IllegalStateException(
                    "request-guard.store=JDBC needs exactly one DataSource bean (or define your own IdempotencyStore bean)");
        }
        JdbcIdempotencyStore jdbc = new JdbcIdempotencyStore(dataSource, props.getJdbcTable());
        if (props.isInitializeSchema()) {
            jdbc.initializeSchema();
        }
        return jdbc;
    }
}

package io.github.choinchan.requestguard;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** application.yml 의 {@code request-guard.*} 설정. 기본값만으로 동작한다. */
@ConfigurationProperties(prefix = "request-guard")
public class RequestGuardProperties {

    public enum MissingKey { REJECT, ALLOW }

    public enum StoreType { MEMORY, JDBC }

    /** 멱등 키를 읽을 요청 머리글 이름. */
    private String header = "Idempotency-Key";
    /** 키가 없는 요청: REJECT 는 400, ALLOW 는 보호 없이 그냥 처리. */
    private MissingKey missingKey = MissingKey.REJECT;
    /** 처리가 끝난 기록을 보관하는 시간. */
    private Duration ttl = Duration.ofHours(24);
    /** 처리 중 기록을 붙들어 두는 최대 시간. 서버가 처리 도중 죽었을 때 이 시간이 지나면 다시 시도할 수 있다. */
    private Duration lockTimeout = Duration.ofSeconds(60);
    /** 보관할 응답(JSON)의 최대 바이트. 넘으면 처리 완료만 기록하고 응답은 보관하지 않는다. */
    private int maxResponseBytes = 256 * 1024;
    private StoreType store = StoreType.MEMORY;
    /** JDBC 보관소의 표 이름(영문·숫자·밑줄). */
    private String jdbcTable = "idempotency_record";
    /** true 면 시작할 때 표가 없으면 만든다. */
    private boolean initializeSchema = false;

    public String getHeader() {
        return header;
    }

    public void setHeader(String header) {
        this.header = header;
    }

    public MissingKey getMissingKey() {
        return missingKey;
    }

    public void setMissingKey(MissingKey missingKey) {
        this.missingKey = missingKey;
    }

    public Duration getTtl() {
        return ttl;
    }

    public void setTtl(Duration ttl) {
        this.ttl = ttl;
    }

    public Duration getLockTimeout() {
        return lockTimeout;
    }

    public void setLockTimeout(Duration lockTimeout) {
        this.lockTimeout = lockTimeout;
    }

    public int getMaxResponseBytes() {
        return maxResponseBytes;
    }

    public void setMaxResponseBytes(int maxResponseBytes) {
        this.maxResponseBytes = maxResponseBytes;
    }

    public StoreType getStore() {
        return store;
    }

    public void setStore(StoreType store) {
        this.store = store;
    }

    public String getJdbcTable() {
        return jdbcTable;
    }

    public void setJdbcTable(String jdbcTable) {
        this.jdbcTable = jdbcTable;
    }

    public boolean isInitializeSchema() {
        return initializeSchema;
    }

    public void setInitializeSchema(boolean initializeSchema) {
        this.initializeSchema = initializeSchema;
    }
}

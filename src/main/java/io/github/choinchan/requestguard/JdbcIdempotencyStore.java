package io.github.choinchan.requestguard;

import java.util.List;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 기본 키(idem_key) 제약으로 동시에 들어온 호출 중 하나만 INSERT 에 성공하게 하는 보관소.
 * 각 문장은 자기 트랜잭션(자동 커밋)으로 실행되므로, 업무 트랜잭션 안에서 부르지 않는다.
 * 만료 시각은 epoch 밀리초 BIGINT 로 저장해 DB 시간대·시계에 기대지 않는다.
 */
public class JdbcIdempotencyStore implements IdempotencyStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcIdempotencyStore.class);
    private static final Pattern TABLE_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");
    private static final String IN_PROGRESS = "IN_PROGRESS";
    private static final String DONE = "DONE";
    private static final String DONE_EMPTY = "DONE_EMPTY";

    private record Row(String fingerprint, String status, String response) {
    }

    private final JdbcTemplate jdbc;
    private final String table;

    public JdbcIdempotencyStore(DataSource dataSource, String table) {
        if (table == null || !TABLE_NAME.matcher(table).matches()) {
            throw new IllegalArgumentException("table name must match " + TABLE_NAME.pattern());
        }
        this.jdbc = new JdbcTemplate(dataSource);
        this.table = table;
    }

    /** 표가 없으면 만든다(H2·PostgreSQL·MySQL 에서 동작하는 문장). 운영에서는 마이그레이션 도구로 만드는 편이 낫다. */
    public void initializeSchema() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS " + table + " ("
                + "idem_key VARCHAR(64) NOT NULL PRIMARY KEY, "
                + "fingerprint VARCHAR(64) NOT NULL, "
                + "owner_token VARCHAR(36) NOT NULL, "
                + "status VARCHAR(16) NOT NULL, "
                + "response TEXT NOT NULL, "
                + "expires_at BIGINT NOT NULL)");
    }

    @Override
    public Outcome begin(String key, String fingerprint, String owner, long nowMillis, long lockUntilMillis) {
        for (int attempt = 0; attempt < 3; attempt++) {
            int cleared = jdbc.update("DELETE FROM " + table + " WHERE idem_key = ? AND expires_at <= ?",
                    key, nowMillis);
            if (cleared > 0) {
                log.info("idempotency expired record cleared record={}: its ttl passed, or an earlier attempt is slow"
                        + " or died, the work runs again", IdempotencyAspect.shortKey(key));
            }
            try {
                jdbc.update("INSERT INTO " + table
                                + " (idem_key, fingerprint, owner_token, status, response, expires_at)"
                                + " VALUES (?, ?, ?, ?, ?, ?)",
                        key, fingerprint, owner, IN_PROGRESS, "", lockUntilMillis);
                return Outcome.started();
            } catch (DuplicateKeyException lostTheRace) {
                // 다른 호출이 먼저 넣었다. 아래에서 그 기록을 읽는다.
            }
            List<Row> found = jdbc.query(
                    "SELECT fingerprint, status, response FROM " + table + " WHERE idem_key = ?",
                    (rs, i) -> new Row(rs.getString(1), rs.getString(2), rs.getString(3)), key);
            if (found.isEmpty()) {
                continue; // 읽기 직전에 만료·해제로 사라졌다. 처음부터 다시.
            }
            Row row = found.get(0);
            if (!row.fingerprint().equals(fingerprint)) {
                return Outcome.mismatch();
            }
            if (DONE.equals(row.status())) {
                return Outcome.replay(row.response());
            }
            if (DONE_EMPTY.equals(row.status())) {
                return Outcome.replay(null);
            }
            return Outcome.inProgress();
        }
        throw new IllegalStateException("could not settle idempotency record after 3 attempts");
    }

    @Override
    public void complete(String key, String owner, String response, long expiresAtMillis) {
        int stored = jdbc.update("UPDATE " + table + " SET status = ?, response = ?, expires_at = ?"
                        + " WHERE idem_key = ? AND owner_token = ?",
                response == null ? DONE_EMPTY : DONE, response == null ? "" : response, expiresAtMillis, key, owner);
        if (stored == 0) {
            log.warn("idempotency result dropped record={}: the lock expired and the record was taken over or purged,"
                    + " work may run twice", IdempotencyAspect.shortKey(key));
        }
    }

    @Override
    public void release(String key, String owner) {
        jdbc.update("DELETE FROM " + table + " WHERE idem_key = ? AND owner_token = ? AND status = ?",
                key, owner, IN_PROGRESS);
    }

    /** 만료된 기록을 지운다. 스케줄러에서 가끔 불러 주면 표가 불어나지 않는다. */
    public int purgeExpired(long nowMillis) {
        return jdbc.update("DELETE FROM " + table + " WHERE expires_at <= ?", nowMillis);
    }
}

package io.github.choinchan.requestguard;

/**
 * 멱등 키의 처리 상태를 보관하는 곳. 구현은 {@link #begin} 이 키마다 원자적이어야 한다
 * (동시에 들어온 호출 중 하나만 STARTED 를 받는다).
 *
 * <p>시각은 모두 epoch 밀리초다. {@code owner} 는 시도마다 새로 만드는 값으로, 잠금 시간이 지나
 * 다른 시도가 이어받은 뒤에 늦게 끝난 옛 시도가 새 시도의 기록을 덮어쓰지 못하게 한다.
 */
public interface IdempotencyStore {

    /** 처음이면 처리 중 기록을 남기고 STARTED, 아니면 기존 기록에 따라 나머지 셋 중 하나. */
    Outcome begin(String key, String fingerprint, String owner, long nowMillis, long lockUntilMillis);

    /** owner 가 맞을 때만 완료로 바꾼다. response 가 null 이면 "처리는 됐고 응답은 보관하지 않음". */
    void complete(String key, String owner, String response, long expiresAtMillis);

    /** owner 가 맞고 아직 처리 중일 때만 기록을 지운다(예외로 끝났을 때). */
    void release(String key, String owner);

    record Outcome(Kind kind, String response) {
        public enum Kind { STARTED, REPLAY, MISMATCH, IN_PROGRESS }

        public static Outcome started() {
            return new Outcome(Kind.STARTED, null);
        }

        /** response 가 null 이면 응답 없이 완료만 기록된 경우. */
        public static Outcome replay(String response) {
            return new Outcome(Kind.REPLAY, response);
        }

        public static Outcome mismatch() {
            return new Outcome(Kind.MISMATCH, null);
        }

        public static Outcome inProgress() {
            return new Outcome(Kind.IN_PROGRESS, null);
        }
    }
}

package io.github.choinchan.requestguard;

import java.sql.SQLException;

/**
 * 로그에 남길 예외 사본. 클래스 이름·SQL 상태·스택은 그대로 두고 메시지만 뺀다.
 * 업무·DB 예외의 메시지에는 자료가 그대로 들어 있을 때가 많다("Duplicate entry 'kim@...'").
 */
final class MessageWithheld extends Exception {

    private static final int MAX_DEPTH = 10;

    private MessageWithheld(String text) {
        super(text);
    }

    static MessageWithheld of(Throwable t) {
        return copy(t, 0);
    }

    private static MessageWithheld copy(Throwable t, int depth) {
        String text = t.getClass().getName();
        if (t instanceof SQLException sql) {
            text += " [SQLState " + sql.getSQLState() + ", code " + sql.getErrorCode() + "]";
        }
        MessageWithheld copy = new MessageWithheld(text);
        copy.setStackTrace(t.getStackTrace());
        if (depth < MAX_DEPTH) {
            if (t.getCause() != null) {
                copy.initCause(copy(t.getCause(), depth + 1));
            }
            for (Throwable s : t.getSuppressed()) {
                copy.addSuppressed(copy(s, depth + 1));
            }
        }
        return copy;
    }
}

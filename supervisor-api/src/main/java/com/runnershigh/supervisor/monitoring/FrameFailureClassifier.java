package com.runnershigh.supervisor.monitoring;

import com.runnershigh.supervisor.vision.InvalidFrameDataException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import java.util.HashSet;
import java.util.Set;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionTimedOutException;

/**
 * 판정 중 예외를 실패 종류로 나눈다. 예외는 트랜잭션·JPA 계층에서 감싸져 올라오므로 원인 사슬 전체를 본다.
 * 일시적 원인이 하나라도 있으면 TRANSIENT 를 우선한다(감싼 예외 종류보다 실제 원인이 재시도 가능성을 정한다).
 */
public final class FrameFailureClassifier {

    private FrameFailureClassifier() {
    }

    public static FrameFailureKind classify(Throwable error) {
        boolean invalid = false;
        Set<Throwable> seen = new HashSet<>();
        for (Throwable t = error; t != null && seen.add(t); t = t.getCause()) {
            if (isTransient(t)) {
                return FrameFailureKind.TRANSIENT;
            }
            invalid |= isInvalidData(t);
        }
        return invalid ? FrameFailureKind.INVALID_DATA : FrameFailureKind.UNEXPECTED;
    }

    /** 실패 기록용 요약: "종류:가장 안쪽 원인 클래스명". 예외 메시지는 학생 정보가 섞일 수 있어 남기지 않는다. */
    public static String describe(FrameFailureKind kind, Throwable error) {
        Throwable root = error;
        Set<Throwable> seen = new HashSet<>();
        while (root.getCause() != null && seen.add(root)) {
            root = root.getCause();
        }
        String text = kind.name() + ":" + root.getClass().getSimpleName();
        return text.length() <= 255 ? text : text.substring(0, 255);
    }

    private static boolean isTransient(Throwable t) {
        return t instanceof TransientDataAccessException          // 잠금 대기·교착·쿼리 타임아웃 등
                || t instanceof RecoverableDataAccessException
                || t instanceof DataAccessResourceFailureException // DB 연결 실패
                || t instanceof CannotCreateTransactionException   // 커넥션을 얻지 못함
                || t instanceof TransactionTimedOutException
                || t instanceof SQLTransientException
                || t instanceof SQLRecoverableException;
    }

    private static boolean isInvalidData(Throwable t) {
        return t instanceof InvalidFrameDataException
                || t instanceof IllegalArgumentException           // 엔진 입력 검증(FrameInput 등)
                || t instanceof DataIntegrityViolationException;   // 제약 위반: 같은 값이면 다시 실패
    }
}

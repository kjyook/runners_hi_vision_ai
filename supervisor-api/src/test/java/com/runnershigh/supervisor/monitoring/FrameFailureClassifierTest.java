package com.runnershigh.supervisor.monitoring;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.runnershigh.supervisor.vision.InvalidFrameDataException;
import java.sql.SQLTransientConnectionException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.orm.jpa.JpaSystemException;
import org.springframework.transaction.CannotCreateTransactionException;

/** 판정 실패 분류: 데이터 형식 오류 / 일시적 서버 오류 / 분류 안 됨 */
class FrameFailureClassifierTest {

    @Test
    void 데이터_형식_오류는_INVALID_DATA() {
        assertEquals(FrameFailureKind.INVALID_DATA,
                FrameFailureClassifier.classify(new InvalidFrameDataException("카테고리 누락")));
        assertEquals(FrameFailureKind.INVALID_DATA,
                FrameFailureClassifier.classify(new IllegalArgumentException("OK 프레임에는 categories 가 필요합니다")));
        assertEquals(FrameFailureKind.INVALID_DATA,
                FrameFailureClassifier.classify(new DataIntegrityViolationException("uk")));
    }

    @Test
    void DB_연결_잠금_타임아웃은_TRANSIENT() {
        assertEquals(FrameFailureKind.TRANSIENT, FrameFailureClassifier.classify(new CannotAcquireLockException("lock wait")));
        assertEquals(FrameFailureKind.TRANSIENT, FrameFailureClassifier.classify(new QueryTimeoutException("timeout")));
        assertEquals(FrameFailureKind.TRANSIENT,
                FrameFailureClassifier.classify(new DataAccessResourceFailureException("connection refused")));
        assertEquals(FrameFailureKind.TRANSIENT,
                FrameFailureClassifier.classify(new CannotCreateTransactionException("no connection")));
    }

    @Test
    void 감싸진_예외는_원인_사슬에서_일시적_원인을_찾는다() {
        RuntimeException wrapped = new JpaSystemException(
                new RuntimeException("wrapper", new SQLTransientConnectionException("pool exhausted")));
        assertEquals(FrameFailureKind.TRANSIENT, FrameFailureClassifier.classify(wrapped));
        assertEquals(FrameFailureKind.INVALID_DATA,
                FrameFailureClassifier.classify(new RuntimeException(new InvalidFrameDataException("x"))));
    }

    @Test
    void 분류되지_않은_오류는_UNEXPECTED() {
        assertEquals(FrameFailureKind.UNEXPECTED, FrameFailureClassifier.classify(new NullPointerException()));
        assertEquals(FrameFailureKind.UNEXPECTED, FrameFailureClassifier.classify(new IllegalStateException("bug")));
    }

    @Test
    void 실패_요약은_종류와_가장_안쪽_원인_클래스명만_남긴다() {
        RuntimeException error = new RuntimeException("학생 102 의 프레임", new CannotAcquireLockException("student=102"));
        assertEquals("TRANSIENT:CannotAcquireLockException",
                FrameFailureClassifier.describe(FrameFailureKind.TRANSIENT, error));
    }
}

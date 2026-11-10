package com.runnershigh.supervisor.monitoring;

/**
 * {@link FrameDispatcher#runInLane} 결과. 대기 시간을 넘긴 경우에도 작업이 실제로 어떻게 되는지 호출 측이 알 수 있게 한다.
 *
 * @param value COMPLETED 일 때의 작업 결과
 */
public record LaneResult<T>(Status status, T value) {

    public enum Status {
        /** 대기 시간 안에 끝났다 */
        COMPLETED,
        /** 대기 시간 안에 시작하지 못해 취소했다. 작업은 실행되지 않으며 다시 요청해도 안전하다 */
        CANCELLED_NOT_STARTED,
        /** 대기 시간을 넘겼지만 이미 실행 중이다. 취소하지 않고 끝까지 실행한다(DB 트랜잭션 중간에 끊지 않음) */
        STILL_RUNNING
    }

    static <T> LaneResult<T> completed(T value) {
        return new LaneResult<>(Status.COMPLETED, value);
    }

    static <T> LaneResult<T> cancelledNotStarted() {
        return new LaneResult<>(Status.CANCELLED_NOT_STARTED, null);
    }

    static <T> LaneResult<T> stillRunning() {
        return new LaneResult<>(Status.STILL_RUNNING, null);
    }
}

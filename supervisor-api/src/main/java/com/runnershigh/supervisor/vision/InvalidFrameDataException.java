package com.runnershigh.supervisor.vision;

/** 저장된 프레임 값이 판정에 쓸 수 없는 형식일 때. 재시도해도 결과가 같으므로 즉시 FAILED_INVALID_DATA 로 처리한다. */
public class InvalidFrameDataException extends RuntimeException {

    public InvalidFrameDataException(String message) {
        super(message);
    }
}

package com.runnershigh.service.studentnav;

/** 학생 내비게이션 요청 오류. code 는 화면이 그대로 쓰는 영문 코드, message 는 학생에게 보일 문장. */
public class NavException extends RuntimeException {
    private final int status;
    private final String code;

    NavException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    static NavException bad(String code, String message) {
        return new NavException(400, code, message);
    }

    static NavException notFound(String what) {
        return new NavException(404, "not_found", what + "을(를) 찾을 수 없습니다.");
    }

    static NavException forbidden() {
        return new NavException(403, "forbidden", "권한이 없습니다.");
    }

    static NavException conflict(String code, String message) {
        return new NavException(409, code, message);
    }
}

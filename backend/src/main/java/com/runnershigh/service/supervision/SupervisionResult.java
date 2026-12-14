package com.runnershigh.service.supervision;

import java.util.LinkedHashMap;
import java.util.Map;

/** 서비스 결과 = HTTP 상태 + 본문. 거부 사유는 status 문자열로만 알린다(내부 정보 비노출). */
public record SupervisionResult(int httpStatus, Map<String, Object> body) {

    public static SupervisionResult ok(Map<String, Object> body) {
        return new SupervisionResult(200, body);
    }

    public static SupervisionResult error(int httpStatus, String status) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", status);
        return new SupervisionResult(httpStatus, body);
    }

    public static SupervisionResult invalid() {
        return error(400, "invalid_request");
    }

    public static SupervisionResult forbidden() {
        return error(403, "forbidden");
    }

    public static SupervisionResult notFound() {
        return error(404, "not_found");
    }
}

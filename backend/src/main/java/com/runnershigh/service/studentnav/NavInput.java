package com.runnershigh.service.studentnav;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 요청 본문 읽기(엄격): 모르는 키·잘못된 형식은 400 */
final class NavInput {
    static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}");

    private NavInput() {
    }

    static Map<String, Object> body(Map<String, Object> b, Set<String> allowed) {
        if (b == null) throw NavException.bad("invalid_request", "요청 본문이 필요합니다.");
        for (String k : b.keySet()) if (!allowed.contains(k)) throw NavException.bad("invalid_request", "알 수 없는 항목: " + k);
        return b;
    }

    static String text(Map<String, Object> b, String key, int max, boolean required) {
        Object v = b.get(key);
        if (v == null) {
            if (required) throw NavException.bad("invalid_request", key + " 값이 필요합니다.");
            return null;
        }
        if (!(v instanceof String s) || s.strip().isEmpty() || s.strip().length() > max) throw NavException.bad("invalid_request", key + " 형식이 잘못되었습니다.");
        return s.strip();
    }

    static String id(Map<String, Object> b, String key) {
        Object v = b.get(key);
        if (v == null) return null;
        if (!(v instanceof String s) || !ID.matcher(s).matches()) throw NavException.bad("invalid_request", key + " 형식이 잘못되었습니다.");
        return s;
    }

    static Integer integer(Map<String, Object> b, String key, int min, int max) {
        Object v = b.get(key);
        if (v == null) return null;
        if (!(v instanceof Number n) || n.doubleValue() != Math.rint(n.doubleValue()) || n.longValue() < min || n.longValue() > max)
            throw NavException.bad("invalid_request", key + " 는 " + min + "~" + max + " 정수여야 합니다.");
        return n.intValue();
    }

    static LocalDate date(Object v, String key) {
        try {
            return LocalDate.parse((String) v);
        } catch (RuntimeException e) {
            throw NavException.bad("invalid_request", key + " 는 YYYY-MM-DD 형식이어야 합니다.");
        }
    }

    static Instant instant(Object v, String key) {
        if (v == null) return null;
        try {
            return Instant.parse((String) v);
        } catch (RuntimeException e) {
            throw NavException.bad("invalid_request", key + " 는 ISO-8601 시각이어야 합니다.");
        }
    }

    static LocalTime time(Object v, String key) {
        try {
            return LocalTime.parse((String) v);
        } catch (RuntimeException e) {
            throw NavException.bad("invalid_request", key + " 는 HH:mm 형식이어야 합니다.");
        }
    }

    static String member(Map<String, Object> b, String key, Set<String> values) {
        Object v = b.get(key);
        if (v == null) return null;
        if (!(v instanceof String s) || !values.contains(s)) throw NavException.bad("invalid_request", key + " 값이 잘못되었습니다.");
        return s;
    }
}

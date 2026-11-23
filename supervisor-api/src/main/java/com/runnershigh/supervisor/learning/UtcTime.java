package com.runnershigh.supervisor.learning;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * JdbcTemplate 로 읽고 쓰는 DATETIME 을 JPA(hibernate.jdbc.time_zone=UTC)와 같은 UTC 벽시계로 맞춘다.
 * java.sql.Timestamp 는 JVM 기본 시간대로 바뀌므로 쓰지 않고 LocalDateTime(UTC)으로 주고받는다.
 */
final class UtcTime {

    private UtcTime() {
    }

    static LocalDateTime of(Instant t) {
        return t == null ? null : LocalDateTime.ofInstant(t, ZoneOffset.UTC);
    }

    static Instant read(ResultSet rs, String column) throws SQLException {
        LocalDateTime v = rs.getObject(column, LocalDateTime.class);
        return v == null ? null : v.toInstant(ZoneOffset.UTC);
    }

    static Instant read(ResultSet rs, int column) throws SQLException {
        LocalDateTime v = rs.getObject(column, LocalDateTime.class);
        return v == null ? null : v.toInstant(ZoneOffset.UTC);
    }
}

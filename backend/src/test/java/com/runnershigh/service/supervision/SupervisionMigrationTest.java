package com.runnershigh.service.supervision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** 팀 DB 규칙: 새 테이블만 만들고 DROP·TRUNCATE·ALTER 는 쓰지 않는다(SPEC-018 AC-04). */
class SupervisionMigrationTest {

    @Test
    void 감독관_마이그레이션은_새_테이블만_만든다() throws Exception {
        String sql;
        try (InputStream in = getClass().getResourceAsStream("/db/migration/V22__supervision_realtime.sql")) {
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        String code = sql.replaceAll("--[^\\n]*", "").toUpperCase(Locale.ROOT);
        assertFalse(code.matches("(?s).*\\b(ALTER|DROP|TRUNCATE|RENAME|DELETE|UPDATE|INSERT)\\b.*"));
        Matcher m = Pattern.compile("CREATE TABLE (\\w+)").matcher(code);
        int n = 0;
        while (m.find()) {
            n++;
            assertEquals(true, m.group(1).startsWith("RHV_SUPERVISION_"), m.group(1));
        }
        assertEquals(6, n);
    }
}

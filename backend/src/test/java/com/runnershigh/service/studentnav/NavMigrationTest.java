package com.runnershigh.service.studentnav;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** 팀 DB 규칙: 새 테이블만 만들고 DROP·TRUNCATE·ALTER 는 쓰지 않는다(SPEC-018 AC-04). */
class NavMigrationTest {

    @Test
    void 학생_내비게이션_마이그레이션은_새_테이블만_만든다() throws Exception {
        String sql;
        try (InputStream in = getClass().getResourceAsStream("/db/migration/V23__student_navigation.sql")) {
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        String code = sql.replaceAll("--[^\\n]*", "").replaceAll("'[^']*'", "''").toUpperCase(Locale.ROOT);
        assertFalse(code.matches("(?s).*\\b(ALTER|DROP|TRUNCATE|RENAME|DELETE|UPDATE|INSERT)\\b.*"));
        Matcher m = Pattern.compile("CREATE TABLE (\\w+)").matcher(code);
        int n = 0;
        while (m.find()) {
            n++;
            assertTrue(m.group(1).startsWith("RHV_NAV_"), m.group(1));
        }
        assertEquals(11, n);
    }
}

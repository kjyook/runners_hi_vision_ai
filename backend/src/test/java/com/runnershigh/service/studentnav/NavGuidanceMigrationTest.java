package com.runnershigh.service.studentnav;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** 팀 DB 규칙: V24 도 새 테이블만 만든다(SPEC-018-WI-07). */
class NavGuidanceMigrationTest {

    @Test
    void 진단_추천_마이그레이션은_승인된_새_테이블_4개만_만든다() throws Exception {
        String sql;
        try (InputStream in = getClass().getResourceAsStream("/db/migration/V24__student_guidance.sql")) {
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        String code = sql.replaceAll("--[^\\n]*", "").replaceAll("'[^']*'", "''").toUpperCase(Locale.ROOT);
        assertFalse(code.matches("(?s).*\\b(ALTER|DROP|TRUNCATE|RENAME|DELETE|UPDATE|INSERT)\\b.*"));
        Matcher m = Pattern.compile("CREATE TABLE (\\w+)").matcher(code);
        List<String> tables = new ArrayList<>();
        while (m.find()) tables.add(m.group(1));
        assertEquals(List.of("RHV_NAV_ASSESSMENT_RESULT", "RHV_NAV_SUBJECT_SELF_REPORT", "RHV_NAV_CAREER_CHOICE", "RHV_NAV_SUBJECT_RECOMMENDATION"), tables);
    }
}

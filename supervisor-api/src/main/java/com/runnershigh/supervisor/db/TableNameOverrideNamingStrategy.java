package com.runnershigh.supervisor.db;

import java.util.Locale;
import java.util.Map;
import org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy;
import org.hibernate.boot.model.naming.Identifier;
import org.hibernate.engine.jdbc.env.spi.JdbcEnvironment;

/**
 * Spring Boot 기본 이름 규칙(카멜 → 언더스코어)에 "테이블 이름 바꾸기"만 더한다.
 * 컬럼 이름까지 다르면 공동 DB 에 같은 컬럼을 노출하는 뷰를 만들어 연결한다.
 */
public class TableNameOverrideNamingStrategy extends CamelCaseToUnderscoresNamingStrategy {

    private final Map<String, String> overrides;

    public TableNameOverrideNamingStrategy(Map<String, String> overrides) {
        this.overrides = overrides;
    }

    @Override
    public Identifier toPhysicalTableName(Identifier logicalName, JdbcEnvironment jdbcEnvironment) {
        Identifier base = super.toPhysicalTableName(logicalName, jdbcEnvironment);
        if (base == null) {
            return null;
        }
        String mapped = overrides.get(base.getText().toLowerCase(Locale.ROOT));
        return mapped == null || mapped.isBlank() ? base : Identifier.toIdentifier(mapped.trim(), base.isQuoted());
    }
}

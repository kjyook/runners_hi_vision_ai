package com.runnershigh.supervisor.db;

import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 실제 공동 DB 연결 준비용 설정. 기관·학생·감독관 테이블은 공동 DB 의 것을 쓰므로 이름이 다를 수 있다.
 * 예) supervisor.db.table-names.students=academy_students
 */
@ConfigurationProperties("supervisor.db")
public record SupervisorDbProperties(Map<String, String> tableNames) {

    public SupervisorDbProperties {
        tableNames = tableNames == null ? Map.of() : Map.copyOf(tableNames);
    }
}

package com.runnershigh.supervisor.auth;

public enum PrincipalType {
    /** 기관 감독관. 자기 기관 학생만 조회한다. */
    SUPERVISOR,
    /** 학생 기기. 자기 학생 ID 의 프레임만 보낸다. */
    STUDENT,
    /** 학생 웹사이트 서버 등 기관 단위 수집 주체. 자기 기관 학생의 프레임만 보낸다. */
    INGEST_SERVICE
}

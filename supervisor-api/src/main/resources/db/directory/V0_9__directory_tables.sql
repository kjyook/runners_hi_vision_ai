-- 로컬 개발 전용: 실제 공동 DB 의 기관·학생·감독관 테이블을 흉내 낸다.
-- shared 프로파일에서는 로드하지 않는다. 실제 DB 의 테이블/뷰가 아래 이름·컬럼과 다르면
-- supervisor.db.table-names 로 이름을 바꾸거나, 같은 컬럼을 노출하는 뷰를 만든다(README 참고).

CREATE TABLE institutions (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    name        VARCHAR(100) NOT NULL,
    PRIMARY KEY (id)
);

CREATE TABLE students (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    institution_id  BIGINT       NOT NULL,
    name            VARCHAR(100) NOT NULL,
    seat_label      VARCHAR(30)  NULL,
    PRIMARY KEY (id),
    KEY idx_students_institution (institution_id),
    CONSTRAINT fk_students_institution FOREIGN KEY (institution_id) REFERENCES institutions (id)
);

CREATE TABLE supervisors (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    institution_id  BIGINT       NOT NULL,
    name            VARCHAR(100) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_supervisors_institution FOREIGN KEY (institution_id) REFERENCES institutions (id)
);


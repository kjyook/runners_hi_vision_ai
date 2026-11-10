-- 로컬 개발용 시드(local 프로파일에서만 로드). 실제 학생 데이터가 아니다.
-- 개발 토큰 원문은 supervisor-api/README.md 참고. DB 에는 SHA-256 해시만 저장한다.

INSERT INTO institutions (id, name) VALUES (1, 'A 독서실(개발용)'), (2, 'B 학원(개발용)');

INSERT INTO students (id, institution_id, name, seat_label) VALUES
  (101, 1, '학생 01', 'A-01'),
  (102, 1, '학생 02', 'A-02'),
  (103, 1, '학생 03', 'A-03'),
  (104, 1, '학생 04', 'A-04'),
  (105, 1, '학생 05', 'A-05'),
  (106, 1, '학생 06', 'A-06'),
  (107, 1, '학생 07', 'A-07'),
  (108, 1, '학생 08', 'A-08'),
  (109, 1, '학생 09', 'A-09'),
  (110, 1, '학생 10', 'A-10'),
  (201, 2, 'B학원 학생 01', 'B-01'),
  (202, 2, 'B학원 학생 02', 'B-02');

INSERT INTO supervisors (id, institution_id, name) VALUES (1, 1, 'A 감독관'), (2, 2, 'B 감독관');

INSERT INTO api_tokens (token_sha256, principal_type, institution_id, student_id, supervisor_id, label, created_at) VALUES
('910c98bcee88913926f0cfaf9ea071e36e80a4a737eb1f66d6433f9214fe3701', 'SUPERVISOR', 1, NULL, 1, 'dev-supervisor-a', NOW(3)),
('eef84c672f278487fda49f92eef455d0d989d0d2fa8f355264cc082fa3a07a07', 'SUPERVISOR', 2, NULL, 2, 'dev-supervisor-b', NOW(3)),
('df284aca5429a41ba2ee20acd197f5b18942c515ef156f3003bcb9f5f7322022', 'INGEST_SERVICE', 1, NULL, NULL, 'dev-ingest-a', NOW(3)),
('91fcf93aa7cbe98354b5abf4a5477bb64ca553dfa0d9f0ba9fced6a9164a63a8', 'INGEST_SERVICE', 2, NULL, NULL, 'dev-ingest-b', NOW(3)),
('e4fa79a25dd393c10a8335d74afa07adc331b46f07b7624869239d190b05ccfe', 'STUDENT', 1, 101, NULL, 'dev-student-101', NOW(3)),
('7adc64faba0e226c35ce4074884bf5356825d6328f59944235487ec7c071db05', 'STUDENT', 1, 102, NULL, 'dev-student-102', NOW(3)),
('0329900db8d3eb4844bae411dbaf30db825e4760b74b11a7b213e925c8e24905', 'STUDENT', 1, 103, NULL, 'dev-student-103', NOW(3)),
('cab057238c8a9a45eb399d1085f2223b62fd92bbfd571f798ab76d9aec3e1893', 'STUDENT', 1, 104, NULL, 'dev-student-104', NOW(3)),
('6a8814a6f2d66b3a702e8878a97295e6053a4006c2f3b760c5491fbd1e9d9b96', 'STUDENT', 1, 105, NULL, 'dev-student-105', NOW(3)),
('20113d7fd3ad9be36e84be163d582034aadbf3366100ab644af6d0c99e908a42', 'STUDENT', 1, 106, NULL, 'dev-student-106', NOW(3)),
('feecf231ab58ade08ea378103e14b33c1bfcfeffd9fbe7844c2f590b1d342f9a', 'STUDENT', 1, 107, NULL, 'dev-student-107', NOW(3)),
('89514ca0c2c245c5a0341d65849b4bd0f2e50f8735bd2042e6fd313e62f209bd', 'STUDENT', 1, 108, NULL, 'dev-student-108', NOW(3));

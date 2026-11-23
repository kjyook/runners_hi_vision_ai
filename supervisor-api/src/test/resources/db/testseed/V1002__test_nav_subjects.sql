-- SPEC-005 테스트 과목: 공통 2개 + 기관 1 전용 1개 + 기관 2 전용 1개
INSERT INTO nav_subjects (id, institution_id, name, display_order) VALUES
(1, NULL, '[테스트] 수학', 1), (2, NULL, '[테스트] 영어', 2), (3, 1, '[테스트] A학원 특강', 3), (4, 2, '[테스트] B학원 특강', 4);

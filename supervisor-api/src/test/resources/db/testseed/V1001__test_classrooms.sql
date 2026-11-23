-- 테스트용 반(SPEC-016). 학생 이름은 기존 테스트가 쓰므로 바꾸지 않는다.
INSERT INTO students (id, institution_id, name, seat_label) VALUES (111, 1, '학생 11', 'B-05'), (112, 1, '학생 12', 'B-06');
INSERT INTO classrooms (id, institution_id, name, display_order) VALUES
  (1, 1, '[테스트] A반', 1), (2, 1, '[테스트] B반', 2), (3, 2, '[테스트] B학원 1반', 1);
INSERT INTO classroom_students (student_id, classroom_id) VALUES
  (101, 1), (102, 1), (103, 1), (104, 1), (105, 1), (106, 1),
  (107, 2), (108, 2), (109, 2), (110, 2), (111, 2), (112, 2),
  (201, 3), (202, 3);

package com.runnershigh.supervisor.classroom;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** 학생의 반 배정(학생 1명 = 반 1개). 기존 학생 테이블을 바꾸지 않기 위해 따로 둔다. */
@Entity
@Table(name = "classroom_students")
public class ClassroomStudent {

    @Id
    @Column(name = "student_id")
    private Long studentId;

    @Column(name = "classroom_id", nullable = false)
    private Long classroomId;

    protected ClassroomStudent() {
    }

    public ClassroomStudent(Long studentId, Long classroomId) {
        this.studentId = studentId;
        this.classroomId = classroomId;
    }

    public Long getStudentId() {
        return studentId;
    }

    public Long getClassroomId() {
        return classroomId;
    }
}

package com.runnershigh.supervisor.student;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** 기존 학생 시스템의 학생·기관 소속 정보를 비추는 최소 엔티티. */
@Entity
@Table(name = "students")
public class Student {

    @Id
    private Long id;

    @Column(name = "institution_id", nullable = false)
    private Long institutionId;

    @Column(nullable = false)
    private String name;

    @Column(name = "seat_label")
    private String seatLabel;

    protected Student() {
    }

    public Long getId() {
        return id;
    }

    public Long getInstitutionId() {
        return institutionId;
    }

    public String getName() {
        return name;
    }

    public String getSeatLabel() {
        return seatLabel;
    }
}

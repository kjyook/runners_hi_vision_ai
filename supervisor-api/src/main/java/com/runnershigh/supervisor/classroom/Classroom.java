package com.runnershigh.supervisor.classroom;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** 반(교실). 같은 기관 안의 학생 묶음이다(SPEC-004). */
@Entity
@Table(name = "classrooms")
public class Classroom {

    @Id
    private Long id;

    @Column(name = "institution_id", nullable = false)
    private Long institutionId;

    @Column(nullable = false, length = 50)
    private String name;

    @Column(name = "display_order", nullable = false)
    private int displayOrder;

    protected Classroom() {
    }

    public Classroom(Long id, Long institutionId, String name, int displayOrder) {
        this.id = id;
        this.institutionId = institutionId;
        this.name = name;
        this.displayOrder = displayOrder;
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

    public int getDisplayOrder() {
        return displayOrder;
    }
}

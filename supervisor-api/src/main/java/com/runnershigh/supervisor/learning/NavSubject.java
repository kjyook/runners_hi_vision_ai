package com.runnershigh.supervisor.learning;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** 학습 과목(학생이 계획·세션에 지정). institution_id 가 없으면 모든 기관 공통 과목(SPEC-016). */
@Entity
@Table(name = "nav_subjects")
public class NavSubject {

    @Id
    private Long id;

    @Column(name = "institution_id")
    private Long institutionId;

    @Column(nullable = false, length = 50)
    private String name;

    @Column(name = "display_order", nullable = false)
    private int displayOrder;

    protected NavSubject() {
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

    /** 이 기관 학생이 쓸 수 있는 과목인지 */
    public boolean visibleTo(long institutionId) {
        return this.institutionId == null || this.institutionId == institutionId;
    }
}

package com.runnershigh.supervisor.student;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "institutions")
public class Institution {

    @Id
    private Long id;

    @Column(nullable = false)
    private String name;

    protected Institution() {
    }

    public Long getId() {
        return id;
    }

    public String getName() {
        return name;
    }
}

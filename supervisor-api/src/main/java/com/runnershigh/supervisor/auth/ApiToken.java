package com.runnershigh.supervisor.auth;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

@Entity
@Table(name = "api_tokens")
public class ApiToken {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "token_sha256", nullable = false, length = 64)
    private String tokenSha256;

    @Enumerated(EnumType.STRING)
    @Column(name = "principal_type", nullable = false)
    private PrincipalType principalType;

    @Column(name = "institution_id", nullable = false)
    private Long institutionId;

    @Column(name = "student_id")
    private Long studentId;

    @Column(name = "supervisor_id")
    private Long supervisorId;

    private String label;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "revoked_at")
    private Instant revokedAt;

    protected ApiToken() {
    }

    public boolean revoked() {
        return revokedAt != null;
    }

    public AuthPrincipal toPrincipal() {
        return new AuthPrincipal(principalType, institutionId, studentId, supervisorId);
    }
}

package com.runnershigh.service.studentnav;

import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.access.AccessService;
import com.runnershigh.service.shared.MembershipView;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * 학생 본인 확인(ADR-0011 결정 3). 학생 ID 는 세션 계정의 현재 student 소속에서만 얻고 요청 값을 믿지 않는다.
 * 소속이 없거나 여러 개면 거부한다(fail closed).
 */
@Component
public class StudentNavAccess {

    public record Me(String accountId, String facilityId, String facilityName, String studentId) {
    }

    private final AccessService access;

    public StudentNavAccess(AccessService access) {
        this.access = access;
    }

    public Me me(String accountId, Instant now) {
        List<MembershipView> students = access.currentMemberships(accountId, now).stream()
                .filter(m -> "student".equals(m.role())).toList();
        if (students.size() != 1) throw NavException.forbidden();
        MembershipView m = students.get(0);
        AccessDecision d = access.authorize(accountId, "student.read", m.facilityId(), m.studentId(), now);
        if (!d.allowed()) throw NavException.forbidden();
        return new Me(accountId, m.facilityId(), m.facilityName(), m.studentId());
    }

    /** 과목 관리(학습관 관리자) */
    public void requireManager(String accountId, String facilityId, Instant now) {
        AccessDecision d = access.authorize(accountId, "roster.manage", facilityId, null, now);
        if (!(d instanceof AccessDecision.Allowed a && a.scope() instanceof AccessDecision.FacilityScope)) throw NavException.forbidden();
    }
}

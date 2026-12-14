package com.runnershigh.service.supervision;

import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.access.AccessService;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 감독관 화면 권한. 팀 AccessService 결정을 그대로 따른다(ADR-0011 결정 3).
 * facility_admin = 학습관 전체, teacher = 팀 담당 배정(teacher_assignment) 학생만. student 는 거부.
 */
@Component
public class SupervisionAccess {

    /** @param studentIds null 이면 학습관 전체 */
    public record Viewer(String accountId, String facilityId, boolean admin, Set<String> studentIds) {
        public boolean canSee(String studentId) {
            return admin || studentIds.contains(studentId);
        }

        public List<String> filter(List<String> ids) {
            return admin ? ids : ids.stream().filter(studentIds::contains).toList();
        }
    }

    private final AccessService access;

    public SupervisionAccess(AccessService access) {
        this.access = access;
    }

    /** 조회 권한(report.read). 거부면 null */
    public Viewer viewer(String accountId, String facilityId, Instant now) {
        if (!LiveReport.ID.matcher(facilityId).matches()) return null;
        AccessDecision d = access.authorize(accountId, "report.read", facilityId, null, now);
        if (!(d instanceof AccessDecision.Allowed allowed)) return null;
        if (allowed.scope() instanceof AccessDecision.FacilityScope) return new Viewer(accountId, facilityId, true, Set.of());
        if (allowed.scope() instanceof AccessDecision.StudentsScope s) return new Viewer(accountId, facilityId, false, Set.copyOf(s.studentIds()));
        return null;
    }

    /** 반 관리 권한(roster.manage = facility_admin) */
    public boolean manager(String accountId, String facilityId, Instant now) {
        if (!LiveReport.ID.matcher(facilityId).matches()) return false;
        AccessDecision d = access.authorize(accountId, "roster.manage", facilityId, null, now);
        return d instanceof AccessDecision.Allowed a && a.scope() instanceof AccessDecision.FacilityScope;
    }
}

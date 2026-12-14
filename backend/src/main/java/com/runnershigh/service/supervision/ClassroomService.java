package com.runnershigh.service.supervision;

import com.runnershigh.service.supervision.SupervisionRepository.Classroom;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 반 관리(학습관 관리자 전용, SPEC-018 Q-03 답변). teacher 는 조회만 한다.
 * 학생·교사는 팀 명부에 있는 사람만 넣을 수 있다(ADR-0011 결정 10).
 */
@Service
public class ClassroomService {

    private static final int MAX_MEMBERS = 500;

    private final SupervisionAccess access;
    private final SupervisionRepository repo;
    private final TransactionTemplate tx;
    private final Clock clock;

    public ClassroomService(SupervisionAccess access, SupervisionRepository repo, PlatformTransactionManager transactions,
                            Clock clock) {
        this.access = access;
        this.repo = repo;
        this.tx = new TransactionTemplate(transactions);
        this.clock = clock;
    }

    public SupervisionResult create(String accountId, String facilityId, Map<String, Object> body) {
        Instant now = clock.instant();
        if (!access.manager(accountId, facilityId, now)) return SupervisionResult.forbidden();
        String name = name(body == null ? null : body.get("displayName"));
        if (name == null || body.size() != 1) return SupervisionResult.invalid();
        String id = "classroom-" + UUID.randomUUID();
        return tx.execute(st -> {
            repo.insertClassroom(new Classroom(id, facilityId, name, "active"), now);
            return SupervisionResult.ok(view(new Classroom(id, facilityId, name, "active"), List.of(), List.of()));
        });
    }

    /** displayName·status(active/archived) 중 보낸 값만 바꾼다 */
    public SupervisionResult update(String accountId, String facilityId, String classroomId, Map<String, Object> body) {
        Instant now = clock.instant();
        if (!access.manager(accountId, facilityId, now)) return SupervisionResult.forbidden();
        if (body == null || body.isEmpty() || !List.of("displayName", "status").containsAll(body.keySet())) return SupervisionResult.invalid();
        String name = body.containsKey("displayName") ? name(body.get("displayName")) : null;
        Object status = body.get("status");
        if ((body.containsKey("displayName") && name == null)
                || (body.containsKey("status") && !"active".equals(status) && !"archived".equals(status))) return SupervisionResult.invalid();
        return tx.execute(st -> {
            Classroom c = repo.classroom(facilityId, classroomId, true).orElse(null);
            if (c == null) return SupervisionResult.notFound();
            Classroom next = new Classroom(c.classroomId(), facilityId, name == null ? c.displayName() : name,
                    status == null ? c.status() : (String) status);
            repo.updateClassroom(next, now);
            return SupervisionResult.ok(view(next, repo.classroomStudentIds(classroomId), repo.classroomTeacherIds(classroomId)));
        });
    }

    public SupervisionResult members(String accountId, String facilityId, String classroomId) {
        Instant now = clock.instant();
        if (!access.manager(accountId, facilityId, now)) return SupervisionResult.forbidden();
        return tx.execute(st -> repo.classroom(facilityId, classroomId, false)
                .map(c -> SupervisionResult.ok(view(c, repo.classroomStudentIds(classroomId), repo.classroomTeacherIds(classroomId))))
                .orElse(SupervisionResult.notFound()));
    }

    public SupervisionResult replaceStudents(String accountId, String facilityId, String classroomId, Map<String, Object> body) {
        Instant now = clock.instant();
        if (!access.manager(accountId, facilityId, now)) return SupervisionResult.forbidden();
        List<String> ids = idList(body, "studentIds");
        if (ids == null) return SupervisionResult.invalid();
        return tx.execute(st -> {
            Classroom c = repo.classroom(facilityId, classroomId, true).filter(x -> "active".equals(x.status())).orElse(null);
            if (c == null) return SupervisionResult.notFound();
            if (repo.students(facilityId, ids).size() != ids.size()) return SupervisionResult.error(400, "unknown_student");
            repo.replaceClassroomStudents(facilityId, classroomId, ids, now);
            return SupervisionResult.ok(view(c, repo.classroomStudentIds(classroomId), repo.classroomTeacherIds(classroomId)));
        });
    }

    public SupervisionResult replaceTeachers(String accountId, String facilityId, String classroomId, Map<String, Object> body) {
        Instant now = clock.instant();
        if (!access.manager(accountId, facilityId, now)) return SupervisionResult.forbidden();
        List<String> ids = idList(body, "teacherAccountIds");
        if (ids == null) return SupervisionResult.invalid();
        return tx.execute(st -> {
            Classroom c = repo.classroom(facilityId, classroomId, true).filter(x -> "active".equals(x.status())).orElse(null);
            if (c == null) return SupervisionResult.notFound();
            for (String id : ids) if (!repo.activeTeacher(facilityId, id, now)) return SupervisionResult.error(400, "unknown_teacher");
            repo.replaceClassroomTeachers(facilityId, classroomId, ids, now);
            return SupervisionResult.ok(view(c, repo.classroomStudentIds(classroomId), repo.classroomTeacherIds(classroomId)));
        });
    }

    private static Map<String, Object> view(Classroom c, List<String> students, List<String> teachers) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", "available");
        m.put("classroomId", c.classroomId());
        m.put("displayName", c.displayName());
        m.put("classroomStatus", c.status());
        m.put("studentIds", students);
        m.put("teacherAccountIds", teachers);
        return m;
    }

    private static String name(Object v) {
        if (!(v instanceof String s)) return null;
        String t = s.strip();
        return t.isEmpty() || t.length() > 100 ? null : t;
    }

    private static List<String> idList(Map<String, Object> body, String key) {
        if (body == null || !body.keySet().equals(java.util.Set.of(key)) || !(body.get(key) instanceof List<?> raw)
                || raw.size() > MAX_MEMBERS) return null;
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (Object o : raw) {
            if (!(o instanceof String s) || !LiveReport.ID.matcher(s).matches()) return null;
            ids.add(s);
        }
        return ids.size() == raw.size() ? List.copyOf(ids) : null;
    }
}

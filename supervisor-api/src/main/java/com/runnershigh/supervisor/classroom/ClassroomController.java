package com.runnershigh.supervisor.classroom;

import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.auth.CurrentPrincipal;
import com.runnershigh.supervisor.classroom.ClassroomViews.ClassroomOverviewResponse;
import com.runnershigh.supervisor.classroom.ClassroomViews.ClassroomSummary;
import com.runnershigh.supervisor.classroom.ClassroomViews.StudentReportResponse;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 감독관 화면 개편(SPEC-004) 조회 API. /api/supervisor/** 는 감독관 토큰만 허용된다. */
@RestController
@RequestMapping("/api/supervisor")
public class ClassroomController {

    private final ClassroomStatsService stats;

    public ClassroomController(ClassroomStatsService stats) {
        this.stats = stats;
    }

    /** 반 목록과 반별 최근 10분 평균 몰입률 */
    @GetMapping("/classrooms")
    public List<ClassroomSummary> classrooms(@CurrentPrincipal AuthPrincipal p) {
        return stats.classrooms(p);
    }

    /** 대시보드·카메라 모니터링용 반 현황(요약·반 비교·학생 행·시간대별 몰입률) */
    @GetMapping("/classrooms/{classroomId}/overview")
    public ClassroomOverviewResponse overview(@CurrentPrincipal AuthPrincipal p, @PathVariable long classroomId) {
        return stats.overview(p, classroomId);
    }

    /** 학생 리포트: 최근 N분(기본 60) 지표와 1분 칸 타임라인 */
    @GetMapping("/students/{studentId}/report")
    public StudentReportResponse report(@CurrentPrincipal AuthPrincipal p, @PathVariable long studentId,
                                        @RequestParam(defaultValue = "60") int minutes) {
        return stats.report(p, studentId, minutes);
    }
}

package com.runnershigh.supervisor.learning;

import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.auth.CurrentPrincipal;
import com.runnershigh.supervisor.common.ApiException;
import com.runnershigh.supervisor.learning.ReportViews.AvailabilityRequest;
import com.runnershigh.supervisor.learning.ReportViews.AvailabilityWindow;
import com.runnershigh.supervisor.learning.ReportViews.BlockUpdateRequest;
import com.runnershigh.supervisor.learning.ReportViews.BreakDecisionRequest;
import com.runnershigh.supervisor.learning.ReportViews.DailyReport;
import com.runnershigh.supervisor.learning.ReportViews.MonthlyReport;
import com.runnershigh.supervisor.learning.ReportViews.NavigationResponse;
import com.runnershigh.supervisor.learning.ReportViews.RoutineGenerateRequest;
import com.runnershigh.supervisor.learning.ReportViews.RoutineView;
import com.runnershigh.supervisor.learning.ReportViews.WeeklyReport;
import com.runnershigh.supervisor.metrics.StudyMetrics;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.List;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** 학생 홈·리포트·루틴 API(SPEC-005 WI-06~08). /api/student/** 는 학생 토큰만 허용된다. */
@RestController
@RequestMapping("/api/student")
public class StudentReportController {

    private final NavigationService navigation;
    private final ReportService reports;
    private final RoutineService routines;
    private final Clock clock;

    public StudentReportController(NavigationService navigation, ReportService reports, RoutineService routines, Clock clock) {
        this.navigation = navigation;
        this.reports = reports;
        this.routines = routines;
        this.clock = clock;
    }

    /** 루틴 조회 응답(없으면 routine = null) */
    public record RoutineResponse(RoutineView routine) {
    }

    @GetMapping("/navigation")
    public NavigationResponse navigation(@CurrentPrincipal AuthPrincipal p) {
        return navigation.home(p);
    }

    @GetMapping("/reports/daily")
    public DailyReport daily(@CurrentPrincipal AuthPrincipal p,
                             @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return reports.daily(p, date == null ? today() : date);
    }

    /** weekStart 가 월요일이 아니면 그 날짜가 속한 주(월~일) */
    @GetMapping("/reports/weekly")
    public WeeklyReport weekly(@CurrentPrincipal AuthPrincipal p,
                               @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate weekStart) {
        return reports.weekly(p, weekStart == null ? today() : weekStart);
    }

    @GetMapping("/reports/monthly")
    public MonthlyReport monthly(@CurrentPrincipal AuthPrincipal p, @RequestParam(required = false) String month) {
        YearMonth m;
        try {
            m = month == null ? YearMonth.from(today()) : YearMonth.parse(month);
        } catch (DateTimeParseException e) {
            throw ApiException.badRequest("INVALID_MONTH", "month 는 YYYY-MM 형식이어야 합니다.");
        }
        return reports.monthly(p, m);
    }

    @GetMapping("/availabilities")
    public List<AvailabilityWindow> availabilities(@CurrentPrincipal AuthPrincipal p) {
        return routines.availabilities(p);
    }

    @PutMapping("/availabilities")
    public List<AvailabilityWindow> putAvailabilities(@CurrentPrincipal AuthPrincipal p, @RequestBody AvailabilityRequest req) {
        return routines.replaceAvailabilities(p, req.windows());
    }

    @GetMapping("/routines")
    public RoutineResponse routine(@CurrentPrincipal AuthPrincipal p,
                                   @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return new RoutineResponse(routines.find(p, date == null ? today() : date).orElse(null));
    }

    @PostMapping("/routines")
    public RoutineView generateRoutine(@CurrentPrincipal AuthPrincipal p,
                                       @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                                       @RequestBody(required = false) RoutineGenerateRequest req) {
        return routines.generate(p, date == null ? today() : date, req == null ? null : req.windows());
    }

    @PatchMapping("/routines/blocks/{blockId}")
    public RoutineView updateBlock(@CurrentPrincipal AuthPrincipal p, @PathVariable long blockId,
                                   @RequestBody BlockUpdateRequest req) {
        return routines.updateBlock(p, blockId, req);
    }

    @PostMapping("/break-suggestions")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void breakDecision(@CurrentPrincipal AuthPrincipal p, @RequestBody BreakDecisionRequest req) {
        routines.recordBreakDecision(p, req);
    }

    private LocalDate today() {
        return LocalDate.now(clock.withZone(StudyMetrics.ZONE));
    }
}

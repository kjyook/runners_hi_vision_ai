package com.runnershigh.service.reports;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.retention.StudyRetentionPolicy;
import com.runnershigh.service.reports.MysqlReportConfirmationRepository.Confirmed;
import com.runnershigh.service.reports.MysqlReportConfirmationRepository.Missing;
import com.runnershigh.service.reports.MysqlReportConfirmationRepository.Target;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/reports/{facilityId}/students/{studentId}/{reportId}/revisions/{reportRevision}/confirmation")
public final class ReportConfirmationController {
    private final SessionBoundTransactions sessions;
    private final MysqlReportConfirmationRepository confirmations;

    public ReportConfirmationController(SessionBoundTransactions sessions, JdbcTemplate jdbc, StudyRetentionPolicy retention) {
        this.sessions = sessions;
        this.confirmations = new MysqlReportConfirmationRepository(jdbc, retention);
    }

    @RequestMapping(method = {RequestMethod.GET, RequestMethod.POST})
    public ResponseEntity<?> confirmation(@AuthenticationPrincipal AccountPrincipal actor, HttpServletRequest request,
            @PathVariable("facilityId") String facilityId, @PathVariable("studentId") String studentId,
            @PathVariable("reportId") String reportId, @PathVariable("reportRevision") String reportRevision) {
        if (request.getQueryString() != null || request.getContentLengthLong() > 0
                || request.getHeader(HttpHeaders.TRANSFER_ENCODING) != null
                || !reportRevision.matches("[1-9][0-9]{0,15}")) {
            return response(400, Map.of("status", "invalid_request"));
        }
        final Target target;
        try {
            target = new Target(facilityId, studentId, reportId, Long.parseLong(reportRevision));
        } catch (IllegalArgumentException invalidTarget) {
            return response(400, Map.of("status", "invalid_request"));
        }

        boolean write = "POST".equals(request.getMethod());
        try {
            var session = request.getSession(false);
            var state = write
                    ? sessions.executeForAssignedTeacher(actor, session, "review.write",
                            target.facilityId(), target.studentId(), context -> confirmations.confirm(context, target))
                    : sessions.execute(actor, session, "report.read",
                            target.facilityId(), target.studentId(), context -> confirmations.read(context, target));
            return switch (state) {
                case Confirmed confirmed -> response(200, Map.of("status", "confirmed",
                        "confirmation", confirmed.confirmation()));
                case Missing missing -> missing == Missing.TARGET_NOT_FOUND
                        ? response(404, Map.of("status", "target_not_found"))
                        : response(200, Map.of("status", "unconfirmed"));
            };
        } catch (AuthenticationException unauthenticated) {
            return response(401, Map.of("status", "forbidden", "reason", "unauthenticated"));
        } catch (AccessDeniedException forbidden) {
            return response(403, Map.of("status", "forbidden", "reason", "forbidden"));
        } catch (RuntimeException dependencyFailure) {
            return response(503, Map.of("status", "retryable_error", "reason", "dependency_failure"));
        }
    }

    private static ResponseEntity<?> response(int status, Map<String,?> body) {
        return ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, "private, no-store").body(body);
    }
}

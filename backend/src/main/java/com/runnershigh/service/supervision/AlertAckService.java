package com.runnershigh.service.supervision;

import com.runnershigh.service.supervision.SupervisionAccess.Viewer;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 알림 확인 처리. 권한 밖 학생의 알림은 존재 여부를 드러내지 않고 404. 이미 확인한 알림은 그대로 돌려준다(멱등). */
@Service
public class AlertAckService {

    private final SupervisionAccess access;
    private final SupervisionRepository repo;
    private final SupervisionQueryService query;
    private final TransactionTemplate tx;
    private final Clock clock;

    public AlertAckService(SupervisionAccess access, SupervisionRepository repo, SupervisionQueryService query,
                           PlatformTransactionManager transactions, Clock clock) {
        this.access = access;
        this.repo = repo;
        this.query = query;
        this.tx = new TransactionTemplate(transactions);
        this.clock = clock;
    }

    public SupervisionResult acknowledge(String accountId, String facilityId, String alertId) {
        Instant now = clock.instant();
        Viewer v = access.viewer(accountId, facilityId, now);
        if (v == null) return SupervisionResult.forbidden();
        if (!LiveReport.ID.matcher(alertId).matches()) return SupervisionResult.notFound();
        return tx.execute(st -> repo.alertForUpdate(facilityId, alertId)
                .filter(a -> a.notified() && v.canSee(a.studentId()))
                .map(a -> {
                    repo.acknowledge(alertId, accountId, now);
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("status", "available");
                    body.put("alert", query.alertView(repo.alertForUpdate(facilityId, alertId).orElseThrow()));
                    return SupervisionResult.ok(body);
                })
                .orElse(SupervisionResult.notFound()));
    }
}

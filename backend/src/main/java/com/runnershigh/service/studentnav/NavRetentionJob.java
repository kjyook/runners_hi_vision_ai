package com.runnershigh.service.studentnav;

import com.runnershigh.service.supervision.OwnedFixedDelayTimer;
import com.runnershigh.service.retention.StudyRetentionPolicy;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 학생 하루 요약 90일 보관(SPEC-018 Q-06). 지난 요약은 지운다(DELETE, 테이블 구조는 그대로). */
@Component
@ConditionalOnProperty(prefix = "rhv.student-nav", name = "retention-enabled", havingValue = "true")
public class NavRetentionJob implements DisposableBean {
    private static final StudyRetentionPolicy REPORT_WINDOWS = new StudyRetentionPolicy(true);
    private final NavRepository repo;
    private final Clock clock;
    private final OwnedFixedDelayTimer timer;

    public NavRetentionJob(NavRepository repo, Clock clock, @Value("${rhv.student-nav.retention-interval-ms}") long intervalMs) {
        this.repo = repo;
        this.clock = clock;
        this.timer = new OwnedFixedDelayTimer("rhv-student-nav-retention", Duration.ofMillis(intervalMs), this::purge);
    }

    public void purge() {
        repo.purgeSummaries(LocalDate.parse(REPORT_WINDOWS.reportCutoff(clock.instant())));
    }

    @Override
    public void destroy() {
        timer.close();
    }
}

package com.runnershigh.service.studentnav;

import com.runnershigh.service.supervision.metrics.StudyMetrics;
import java.time.Clock;
import java.time.LocalDate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 학생 하루 요약 90일 보관(SPEC-018 Q-06). 지난 요약은 지운다(DELETE, 테이블 구조는 그대로). */
@Component
@EnableScheduling
@ConditionalOnProperty(prefix = "rhv.student-nav", name = "retention-enabled", havingValue = "true")
public class NavRetentionJob {
    static final int SUMMARY_DAYS = 90;
    private final NavRepository repo;
    private final Clock clock;

    public NavRetentionJob(NavRepository repo, Clock clock) {
        this.repo = repo;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${rhv.student-nav.retention-interval-ms}")
    public void purge() {
        repo.purgeSummaries(LocalDate.now(clock.withZone(StudyMetrics.ZONE)).minusDays(SUMMARY_DAYS));
    }
}

package com.runnershigh.supervisor.monitoring;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 일정 시간 프레임이 오지 않은 학생을 CHECK_REQUIRED 로 바꾼다(학생마다 별도 트랜잭션). */
@Component
public class StaleMonitorScheduler {

    private static final Logger log = LoggerFactory.getLogger(StaleMonitorScheduler.class);

    private final MonitoringService monitoring;

    public StaleMonitorScheduler(MonitoringService monitoring) {
        this.monitoring = monitoring;
    }

    @Scheduled(fixedDelayString = "${monitoring.stale-check-interval:PT10S}")
    public void sweep() {
        for (Long studentId : monitoring.staleCandidates()) {
            try {
                monitoring.markStaleIfNeeded(studentId);
            } catch (RuntimeException e) {
                log.warn("수신 끊김 확인 실패: studentId={}", studentId, e);
            }
        }
    }
}

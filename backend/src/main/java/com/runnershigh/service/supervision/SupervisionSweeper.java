package com.runnershigh.service.supervision;

import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 연결 끊김 확인(학생마다 별도 트랜잭션)과 오래된 1분 보고 기록 정리 */
@Component
@EnableScheduling
@ConditionalOnProperty(prefix = "rhv.supervision", name = "sweep-enabled", havingValue = "true")
public class SupervisionSweeper {

    private final SupervisionRepository repo;
    private final LiveStatusService live;
    private final SupervisionProperties props;
    private final Clock clock;

    public SupervisionSweeper(SupervisionRepository repo, LiveStatusService live, SupervisionProperties props, Clock clock) {
        this.repo = repo;
        this.live = live;
        this.props = props;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${rhv.supervision.sweep-interval-ms}")
    public void sweep() {
        for (String[] key : repo.staleCandidates(clock.instant().minus(props.staleAfter()), 500)) {
            live.markStaleIfNeeded(key[0], key[1]);
        }
        repo.deleteSamplesBefore(clock.instant().minus(props.sampleRetention()), 5000);
    }
}

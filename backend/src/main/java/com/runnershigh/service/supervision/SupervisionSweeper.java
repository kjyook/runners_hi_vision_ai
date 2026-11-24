package com.runnershigh.service.supervision;

import java.time.Clock;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 연결 끊김 확인(학생마다 별도 트랜잭션)과 오래된 1분 보고 기록 정리 */
@Component
@ConditionalOnProperty(prefix = "rhv.supervision", name = "sweep-enabled", havingValue = "true")
public class SupervisionSweeper implements DisposableBean {

    private final SupervisionRepository repo;
    private final LiveStatusService live;
    private final SupervisionProperties props;
    private final Clock clock;
    private final OwnedFixedDelayTimer timer;

    public SupervisionSweeper(SupervisionRepository repo, LiveStatusService live, SupervisionProperties props, Clock clock,
                              @Value("${rhv.supervision.sweep-interval-ms}") long intervalMs) {
        this.repo = repo;
        this.live = live;
        this.props = props;
        this.clock = clock;
        this.timer = new OwnedFixedDelayTimer("rhv-supervision-sweep", Duration.ofMillis(intervalMs), this::sweep);
    }

    public void sweep() {
        for (String[] key : repo.staleCandidates(clock.instant().minus(props.staleAfter()), 500)) {
            live.markStaleIfNeeded(key[0], key[1]);
        }
        repo.deleteSamplesBefore(clock.instant().minus(props.sampleRetention()), 5000);
    }

    @Override
    public void destroy() {
        timer.close();
    }
}

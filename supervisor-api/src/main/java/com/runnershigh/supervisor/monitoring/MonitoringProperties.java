package com.runnershigh.supervisor.monitoring;

import com.runnershigh.supervisor.monitoring.engine.Behavior;
import com.runnershigh.supervisor.monitoring.engine.BehaviorThreshold;
import com.runnershigh.supervisor.monitoring.engine.EngineConfig;
import com.runnershigh.supervisor.monitoring.engine.ReasonPolicy;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** application.yml 의 monitoring.* — 판정 기준(제안값)을 설정으로 분리한다. */
@ConfigurationProperties("monitoring")
public record MonitoringProperties(
        Map<Behavior, ThresholdProperties> thresholds,
        Integer normalFramesToClose,
        Duration maxFrameGap,
        Duration staleAfter,
        Duration staleCheckInterval,
        ReasonPolicy reasonPolicy,
        List<Behavior> reasonPriority,
        Duration maxClockSkew,
        AsyncProperties async) {

    /** 비동기 판정 설정 */
    public record AsyncProperties(Integer lanes, Integer queueCapacity, Duration recoveryInterval,
                                  RetryProperties retry, Duration sessionChangeTimeout) {
    }

    /** 세션 변경이 레인에서 끝나기를 기다리는 최대 시간(기본 30초) */
    public Duration effectiveSessionChangeTimeout() {
        return async == null || async.sessionChangeTimeout() == null ? Duration.ofSeconds(30) : async.sessionChangeTimeout();
    }

    /** 일시적 오류 재시도: max-attempts(첫 시도 포함), initial-backoff(두 배씩 증가), max-backoff */
    public record RetryProperties(Integer maxAttempts, Duration initialBackoff, Duration maxBackoff) {
    }

    public FrameRetryPolicy effectiveRetryPolicy() {
        FrameRetryPolicy d = FrameRetryPolicy.defaults();
        RetryProperties r = async == null ? null : async.retry();
        if (r == null) {
            return d;
        }
        return new FrameRetryPolicy(
                r.maxAttempts() == null ? d.maxAttempts() : r.maxAttempts(),
                r.initialBackoff() == null ? d.initialBackoff() : r.initialBackoff(),
                r.maxBackoff() == null ? d.maxBackoff() : r.maxBackoff());
    }

    public int effectiveLanes() {
        return async == null || async.lanes() == null ? 4 : Math.max(1, async.lanes());
    }

    public int effectiveQueueCapacity() {
        return async == null || async.queueCapacity() == null ? 10_000 : Math.max(10, async.queueCapacity());
    }

    public record ThresholdProperties(Duration suspectAfter, Duration nonFocusAfter) {
    }

    public EngineConfig toEngineConfig() {
        EngineConfig d = EngineConfig.defaults();
        Map<Behavior, BehaviorThreshold> map = new EnumMap<>(Behavior.class);
        for (Behavior b : Behavior.values()) {
            ThresholdProperties t = thresholds == null ? null : thresholds.get(b);
            map.put(b, t == null
                    ? (thresholds == null ? d.threshold(b) : BehaviorThreshold.none())
                    : new BehaviorThreshold(t.suspectAfter(), t.nonFocusAfter()));
        }
        return new EngineConfig(
                map,
                normalFramesToClose == null ? d.normalFramesToClose() : normalFramesToClose,
                maxFrameGap == null ? d.maxFrameGap() : maxFrameGap,
                staleAfter == null ? d.staleAfter() : staleAfter,
                reasonPolicy == null ? d.reasonPolicy() : reasonPolicy,
                reasonPriority == null ? d.reasonPriority() : reasonPriority);
    }

    public Duration effectiveMaxClockSkew() {
        return maxClockSkew == null ? Duration.ofSeconds(120) : maxClockSkew;
    }
}

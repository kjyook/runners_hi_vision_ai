package com.runnershigh.service.studentnav;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** 저장 값(서비스 내부용). 화면 응답 형식은 {@link NavViews}. */
public final class NavModels {
    private NavModels() {
    }

    public record Subject(String subjectId, String name) {
    }

    public record Plan(String planId, String subjectId, String title, LocalDate planDate, Integer targetAmount, String unit,
                       Integer difficulty, Integer expectedMinutes, String status, Instant completedAt, Instant updatedAt) {
        Plan withStatus(String next, Instant now) {
            if (next.equals(status)) return this;
            return new Plan(planId, subjectId, title, planDate, targetAmount, unit, difficulty, expectedMinutes, next,
                    "DONE".equals(next) ? now : null, now);
        }
    }

    public record Progress(String eventId, String planId, int completedAmount, Instant recordedAt) {
    }

    /** 팀 학습 세션과 연결한 계획·과목·종류(SELF_STUDY·CLASS) */
    public record Link(String planId, String subjectId, String sessionType) {
    }

    public record Span(Instant from, Instant to) {
        boolean contains(Instant t) {
            return !t.isBefore(from) && t.isBefore(to);
        }
    }

    /** 팀 학습 세션 하나(이벤트로 재구성). endedAt null = 진행 중, pauses = 휴식(팀 일시정지) */
    public record SessionSpan(String sessionId, Instant startedAt, Instant endedAt, String state, List<Span> pauses, Link link) {
        String planId() {
            return link == null ? null : link.planId();
        }

        String subjectId() {
            return link == null ? null : link.subjectId();
        }

        String sessionType() {
            return link == null ? "SELF_STUDY" : link.sessionType();
        }

        Instant end(Instant now) {
            return endedAt == null ? (now.isBefore(startedAt) ? startedAt : now) : endedAt;
        }

        boolean paused(Instant t) {
            return pauses.stream().anyMatch(p -> p.contains(t));
        }
    }
}

package com.runnershigh.supervisor.learning;

import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.learning.LearningViews.ReflectionRequest;
import com.runnershigh.supervisor.learning.LearningViews.ReflectionView;
import java.time.Clock;
import java.time.LocalDate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 하루 만족도·메모(SPEC-005). 없으면 빈 값으로 돌려준다. */
@Service
@Transactional
public class ReflectionService {

    private final DailyReflectionRepository reflections;
    private final Clock clock;

    public ReflectionService(DailyReflectionRepository reflections, Clock clock) {
        this.reflections = reflections;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public ReflectionView get(AuthPrincipal p, LocalDate date) {
        long me = LearningAccess.studentId(p);
        return reflections.findById(new DailyReflection.Key(me, date)).map(ReflectionService::view)
                .orElse(new ReflectionView(date, null, null, null));
    }

    public ReflectionView put(AuthPrincipal p, LocalDate date, ReflectionRequest req) {
        long me = LearningAccess.studentId(p);
        DailyReflection r = reflections.findById(new DailyReflection.Key(me, date))
                .orElseGet(() -> new DailyReflection(me, date));
        String memo = req.memo() == null || req.memo().isBlank() ? null : req.memo().strip();
        r.write(req.satisfaction(), memo, clock.instant());
        return view(reflections.save(r));
    }

    private static ReflectionView view(DailyReflection r) {
        return new ReflectionView(r.getStudyDate(), r.getSatisfaction(), r.getMemo(), r.getUpdatedAt());
    }
}

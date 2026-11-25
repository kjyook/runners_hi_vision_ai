package com.runnershigh.service.studentnav;

import com.runnershigh.service.studentnav.NavViews.ReflectionView;
import com.runnershigh.service.studentnav.StudentNavAccess.Me;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 하루 만족도·메모. 없으면 빈 값 */
@Service
@Transactional
public class ReflectionService {
    private final NavRepository repo;
    private final Clock clock;

    public ReflectionService(NavRepository repo, Clock clock) {
        this.repo = repo;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public ReflectionView get(Me me, LocalDate date) {
        return repo.reflection(me.facilityId(), me.studentId(), date)
                .map(r -> new ReflectionView(date, (Integer) r[0], (String) r[1], (Instant) r[2]))
                .orElse(new ReflectionView(date, null, null, null));
    }

    public ReflectionView put(Me me, LocalDate date, Map<String, Object> raw) {
        Map<String, Object> b = NavInput.body(raw, Set.of("satisfaction", "memo"));
        Integer satisfaction = NavInput.integer(b, "satisfaction", 1, 5);
        Object memoRaw = b.get("memo");
        if (memoRaw != null && !(memoRaw instanceof String)) throw NavException.bad("invalid_request", "memo 형식이 잘못되었습니다.");
        String memo = memoRaw == null || ((String) memoRaw).isBlank() ? null : ((String) memoRaw).strip();
        if (memo != null && memo.length() > 1000) throw NavException.bad("invalid_request", "메모는 1000자까지입니다.");
        repo.putReflection(me.facilityId(), me.studentId(), date, satisfaction, memo, clock.instant());
        return get(me, date);
    }
}

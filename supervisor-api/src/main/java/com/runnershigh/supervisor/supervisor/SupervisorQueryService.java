package com.runnershigh.supervisor.supervisor;

import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.common.ApiException;
import com.runnershigh.supervisor.image.ImageStore;
import com.runnershigh.supervisor.image.StoredImage;
import com.runnershigh.supervisor.monitoring.BehaviorEpisodeEntity;
import com.runnershigh.supervisor.monitoring.BehaviorEpisodeRepository;
import com.runnershigh.supervisor.monitoring.NonFocusEvent;
import com.runnershigh.supervisor.monitoring.NonFocusEventRepository;
import com.runnershigh.supervisor.monitoring.StudentMonitoringState;
import com.runnershigh.supervisor.monitoring.StudentMonitoringStateRepository;
import com.runnershigh.supervisor.monitoring.engine.Behavior;
import com.runnershigh.supervisor.monitoring.engine.BehaviorThreshold;
import com.runnershigh.supervisor.monitoring.engine.EpisodeState;
import com.runnershigh.supervisor.monitoring.engine.EvidenceType;
import com.runnershigh.supervisor.monitoring.engine.MonitoringEngine;
import com.runnershigh.supervisor.monitoring.engine.MonitoringSnapshot;
import com.runnershigh.supervisor.score.NonFocusScoreProvider;
import com.runnershigh.supervisor.student.Institution;
import com.runnershigh.supervisor.student.InstitutionRepository;
import com.runnershigh.supervisor.student.Student;
import com.runnershigh.supervisor.student.StudentRepository;
import com.runnershigh.supervisor.student.SupervisorRepository;
import com.runnershigh.supervisor.supervisor.SupervisorViews.EventView;
import com.runnershigh.supervisor.supervisor.SupervisorViews.EvidenceImageView;
import com.runnershigh.supervisor.supervisor.SupervisorViews.MeResponse;
import com.runnershigh.supervisor.supervisor.SupervisorViews.StudentDetailResponse;
import com.runnershigh.supervisor.supervisor.SupervisorViews.StudentListResponse;
import com.runnershigh.supervisor.supervisor.SupervisorViews.StudentStatusView;
import com.runnershigh.supervisor.supervisor.SupervisorViews.ThresholdView;
import com.runnershigh.supervisor.supervisor.SupervisorViews.LatestImageView;
import com.runnershigh.supervisor.monitoring.engine.Categories;
import com.runnershigh.supervisor.monitoring.engine.FrameStatus;
import com.runnershigh.supervisor.supervisor.SupervisorViews.CategoryObservationsView;
import com.runnershigh.supervisor.supervisor.SupervisorViews.LatestObservationView;
import com.runnershigh.supervisor.supervisor.SupervisorViews.ObservationView;
import com.runnershigh.supervisor.vision.CategoryConfidences;
import com.runnershigh.supervisor.vision.InvalidFrameDataException;
import com.runnershigh.supervisor.vision.VisionFrame;
import com.runnershigh.supervisor.vision.VisionFrameRepository;
import com.runnershigh.supervisor.vision.MonitoringSession;
import com.runnershigh.supervisor.vision.VisionImage;
import com.runnershigh.supervisor.vision.VisionImageRepository;
import com.runnershigh.supervisor.vision.MonitoringSessionRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 기관 범위 조회. 모든 조회는 인증 주체의 기관 ID 로 제한한다(타 기관 자원은 404). */
@Service
@Transactional(readOnly = true)
public class SupervisorQueryService {

    private final StudentRepository students;
    private final StudentMonitoringStateRepository states;
    private final MonitoringSessionRepository sessions;
    private final BehaviorEpisodeRepository episodes;
    private final NonFocusEventRepository events;
    private final SupervisorRepository supervisors;
    private final InstitutionRepository institutions;
    private final NonFocusScoreProvider scores;
    private final ImageStore imageStore;
    private final MonitoringEngine engine;
    private final VisionImageRepository visionImages;
    private final VisionFrameRepository visionFrames;
    private final Clock clock;
    /** 테스트 데이터(LOCAL_TEST) / 공용 DB(SHARED) 구분 표시 — SPEC-004 */
    private String dataSource = "SHARED";

    @org.springframework.beans.factory.annotation.Value("${supervisor.data-source:SHARED}")
    void setDataSource(String dataSource) {
        this.dataSource = dataSource;
    }

    public SupervisorQueryService(StudentRepository students, StudentMonitoringStateRepository states,
                                  MonitoringSessionRepository sessions, BehaviorEpisodeRepository episodes,
                                  NonFocusEventRepository events, SupervisorRepository supervisors,
                                  InstitutionRepository institutions, NonFocusScoreProvider scores,
                                  ImageStore imageStore, MonitoringEngine engine, VisionImageRepository visionImages,
                                  VisionFrameRepository visionFrames, Clock clock) {
        this.students = students;
        this.states = states;
        this.sessions = sessions;
        this.episodes = episodes;
        this.events = events;
        this.supervisors = supervisors;
        this.institutions = institutions;
        this.scores = scores;
        this.imageStore = imageStore;
        this.engine = engine;
        this.visionImages = visionImages;
        this.visionFrames = visionFrames;
        this.clock = clock;
    }

    public MeResponse me(AuthPrincipal p) {
        String supervisorName = p.supervisorId() == null ? null
                : supervisors.findById(p.supervisorId()).map(s -> s.getName()).orElse(null);
        String institutionName = institutions.findById(p.institutionId()).map(Institution::getName).orElse(null);
        return new MeResponse(p.supervisorId() == null ? 0 : p.supervisorId(), supervisorName, p.institutionId(), institutionName,
                dataSource);
    }

    public StudentListResponse listStudents(AuthPrincipal p) {
        List<Student> list = students.findByInstitutionIdOrderByIdAsc(p.institutionId());
        return new StudentListResponse(clock.instant(), p.institutionId(), views(p.institutionId(), list));
    }

    /** 실시간 전송용(기관 ID 는 서버 이벤트에서 온다) */
    public StudentStatusView statusView(long institutionId, long studentId) {
        Student s = students.findByIdAndInstitutionId(studentId, institutionId)
                .orElseThrow(() -> ApiException.notFound("학생"));
        return views(institutionId, List.of(s)).get(0);
    }

    public long institutionOfStudent(long studentId) {
        return students.findById(studentId).map(Student::getInstitutionId)
                .orElseThrow(() -> ApiException.notFound("학생"));
    }

    public StudentDetailResponse detail(AuthPrincipal p, long studentId) {
        Student s = students.findByIdAndInstitutionId(studentId, p.institutionId())
                .orElseThrow(() -> ApiException.notFound("학생"));
        StudentStatusView view = views(p.institutionId(), List.of(s)).get(0);

        StudentMonitoringState state = states.findById(studentId).orElse(null);
        var progress = state == null ? List.<com.runnershigh.supervisor.monitoring.engine.BehaviorProgress>of()
                : engine.progress(snapshot(state, episodes.findByStudentIdAndSessionIdAndEndedAtIsNull(studentId, state.getSessionId())));

        List<ThresholdView> thresholds = new ArrayList<>();
        for (Behavior b : Behavior.values()) {
            BehaviorThreshold t = engine.config().threshold(b);
            thresholds.add(new ThresholdView(b,
                    t.suspectAfter() == null ? null : t.suspectAfter().toSeconds(),
                    t.nonFocusAfter() == null ? null : t.nonFocusAfter().toSeconds()));
        }
        LatestImageView latest = state == null ? null
                : visionImages.findFirstByStudentIdAndSessionIdOrderByCapturedAtDesc(studentId, state.getSessionId())
                .map(img -> new LatestImageView(img.getImageRef(), img.getCapturedAt(),
                        "/api/supervisor/students/" + studentId + "/images/" + img.getImageRef()))
                .orElse(null);
        LatestObservationView observation = state == null ? null
                : visionFrames.findFirstByStudentIdAndSessionIdOrderByCapturedAtDesc(studentId, state.getSessionId())
                .map(SupervisorQueryService::observationView)
                .orElse(null);
        return new StudentDetailResponse(clock.instant(), view, latest, progress, eventViews(studentId, 10), thresholds,
                observation);
    }

    /** 가장 최근 프레임의 AI 분석값(카테고리 값 + 신뢰값). 데이터가 불완전하면 카테고리 없이 돌려준다. */
    public static LatestObservationView observationView(VisionFrame f) {
        CategoryObservationsView categories = null;
        if (f.getFrameStatus() == FrameStatus.OK) {
            try {
                Categories c = f.categories();
                CategoryConfidences k = f.confidences();
                categories = new CategoryObservationsView(
                        new ObservationView(c.presence(), k.presence()),
                        new ObservationView(c.lyingDown(), k.lyingDown()),
                        new ObservationView(c.phoneUsage(), k.phoneUsage()),
                        new ObservationView(c.headDown(), k.headDown()),
                        new ObservationView(c.handVisible(), k.handVisible()));
            } catch (InvalidFrameDataException e) {
                categories = null;
            }
        }
        return new LatestObservationView(f.getFrameId(), f.getCapturedAt(), f.getFrameStatus(), categories);
    }

    /** 학생 기기가 올린 캡처 원본(같은 기관 감독관만). 학생·이미지가 맞지 않으면 404 */
    public StoredImage studentImage(AuthPrincipal p, long studentId, String imageRef) {
        students.findByIdAndInstitutionId(studentId, p.institutionId()).orElseThrow(() -> ApiException.notFound("학생"));
        VisionImage img = visionImages.findByImageRefAndStudentId(imageRef, studentId)
                .orElseThrow(() -> ApiException.notFound("이미지"));
        return imageStore.load(img.getImageRef()).orElseThrow(() -> ApiException.notFound("이미지 원본"));
    }

    public List<EventView> studentEvents(AuthPrincipal p, long studentId, int limit) {
        students.findByIdAndInstitutionId(studentId, p.institutionId()).orElseThrow(() -> ApiException.notFound("학생"));
        return eventViews(studentId, Math.max(1, Math.min(limit, 200)));
    }

    public List<EvidenceImageView> eventImages(AuthPrincipal p, long eventId) {
        NonFocusEvent e = events.findByIdAndInstitutionId(eventId, p.institutionId())
                .orElseThrow(() -> ApiException.notFound("이벤트"));
        return imageViews(e, capturedAtOf(List.of(e)));
    }

    public StoredImage eventImage(AuthPrincipal p, long eventId, EvidenceType type) {
        NonFocusEvent e = events.findByIdAndInstitutionId(eventId, p.institutionId())
                .orElseThrow(() -> ApiException.notFound("이벤트"));
        String ref = e.evidenceRef(type);
        if (ref == null) {
            throw ApiException.notFound("근거 이미지");
        }
        // 이벤트 기관만이 아니라 참조된 이미지의 소유 학생·기관까지 확인한다.
        // (이미지 소유 학생 = 이벤트 학생, 그 학생이 감독관 기관 소속) 하나라도 어긋나면 존재를 드러내지 않고 404.
        VisionImage owned = visionImages.findByImageRefAndStudentId(ref, e.getStudentId())
                .orElseThrow(() -> ApiException.notFound("근거 이미지"));
        students.findByIdAndInstitutionId(owned.getStudentId(), p.institutionId())
                .orElseThrow(() -> ApiException.notFound("근거 이미지"));
        return imageStore.load(owned.getImageRef()).orElseThrow(() -> ApiException.notFound("근거 이미지 원본"));
    }

    // ------------------------------------------------------------------

    private List<StudentStatusView> views(long institutionId, List<Student> list) {
        List<Long> ids = list.stream().map(Student::getId).toList();
        Map<Long, StudentMonitoringState> stateById = states.findAllById(ids).stream()
                .collect(Collectors.toMap(StudentMonitoringState::getStudentId, Function.identity()));
        Map<String, MonitoringSession> sessionById = sessions.findAllById(
                        stateById.values().stream().map(StudentMonitoringState::getSessionId).toList())
                .stream().collect(Collectors.toMap(MonitoringSession::getSessionId, Function.identity()));
        Map<Long, List<BehaviorEpisodeEntity>> openByStudent = ids.isEmpty() ? Map.of()
                : episodes.findByStudentIdInAndEndedAtIsNull(ids).stream()
                .collect(Collectors.groupingBy(BehaviorEpisodeEntity::getStudentId));
        Map<Long, Long> openAlertByStudent = new HashMap<>();
        for (NonFocusEvent a : events.findByInstitutionIdAndNotifiedTrueAndAcknowledgedAtIsNull(institutionId)) {
            openAlertByStudent.merge(a.getStudentId(), a.getId(), Math::max); // 알림 ID = 이벤트 ID
        }
        Map<Long, Double> scoreById = ids.isEmpty() ? Map.of() : scores.scoresFor(ids);

        List<StudentStatusView> out = new ArrayList<>();
        for (Student s : list) {
            StudentMonitoringState st = stateById.get(s.getId());
            MonitoringSession session = st == null ? null : sessionById.get(st.getSessionId());
            if (st == null || session == null) {
                out.add(new StudentStatusView(s.getId(), s.getName(), s.getSeatLabel(), null, "NONE", null, null, null, null,
                        null, null, null, null, null, openAlertByStudent.get(s.getId()), scoreById.get(s.getId())));
                continue;
            }
            EpisodeState reasonEpisode = null;
            if (st.getReason() != null) {
                reasonEpisode = openByStudent.getOrDefault(s.getId(), List.of()).stream()
                        .filter(e -> e.getBehaviorType() == st.getReason())
                        .map(BehaviorEpisodeEntity::toState)
                        .findFirst().orElse(null);
            }
            boolean active = session.getState() == com.runnershigh.supervisor.vision.SessionState.ACTIVE;
            out.add(new StudentStatusView(s.getId(), s.getName(), s.getSeatLabel(), st.getSessionId(),
                    session.getState().name(),
                    active ? DisplayCategory.of(st.getStatus()) : null,
                    active ? DisplayCategory.checkReason(st.getStatus()) : null,
                    st.getStatus(), st.getReason(), st.getStateChangedAt(),
                    reasonEpisode == null ? null : reasonEpisode.startedAt(),
                    reasonEpisode == null ? null : reasonEpisode.duration().toSeconds(),
                    st.getLastFrameAt(), st.getLastReceivedAt(),
                    openAlertByStudent.get(s.getId()), scoreById.get(s.getId())));
        }
        return out;
    }

    private List<EventView> eventViews(long studentId, int limit) {
        List<NonFocusEvent> rows = events.findByStudentIdAndKindOrderByConfirmedAtDesc(studentId,
                com.runnershigh.supervisor.monitoring.EventKind.NON_FOCUSED, PageRequest.of(0, limit));
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<String, Instant> capturedAt = capturedAtOf(rows);
        List<EventView> out = new ArrayList<>();
        for (NonFocusEvent e : rows) {
            // 이벤트 1건 = 알림 1건(SPEC-003 v3): 알림 ID 는 이벤트 ID
            out.add(new EventView(e.getId(), e.getReason(), e.getStartedAt(), e.getConfirmedAt(), e.getEndedAt(),
                    e.isNotified() ? e.getId() : null, e.getAcknowledgedAt() != null, imageViews(e, capturedAt)));
        }
        return out;
    }

    /** 근거 이미지의 캡처 시각은 이미지 메타데이터(vision_images)에서 읽는다 */
    private Map<String, Instant> capturedAtOf(List<NonFocusEvent> rows) {
        List<String> refs = rows.stream().flatMap(e -> e.evidenceRefs().values().stream()).distinct().toList();
        if (refs.isEmpty()) {
            return Map.of();
        }
        return visionImages.findAllById(refs).stream()
                .collect(Collectors.toMap(VisionImage::getImageRef, VisionImage::getCapturedAt, (a, b) -> a));
    }

    private static List<EvidenceImageView> imageViews(NonFocusEvent e, Map<String, Instant> capturedAt) {
        return e.evidenceRefs().entrySet().stream()
                .map(en -> new EvidenceImageView(en.getKey(), en.getValue(), capturedAt.get(en.getValue()),
                        "/api/supervisor/events/" + e.getId() + "/images/" + en.getKey().name()))
                .toList();
    }

    private static MonitoringSnapshot snapshot(StudentMonitoringState st, List<BehaviorEpisodeEntity> open) {
        Map<Behavior, EpisodeState> map = new EnumMap<>(Behavior.class);
        for (BehaviorEpisodeEntity e : open) {
            map.put(e.getBehaviorType(), e.toState());
        }
        return new MonitoringSnapshot(st.getStatus(), st.getReason(), st.getStateChangedAt(), st.getLastFrameAt(),
                st.getLastValidFrameAt(), st.getLastReceivedAt(), map);
    }
}

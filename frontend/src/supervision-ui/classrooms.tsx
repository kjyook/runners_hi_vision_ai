import type { SupervisionClassroomMembers } from "@runners-high/contracts";
import { useEffect, useState, type FormEvent } from "react";
import { useSupervision } from "./shell";
import styles from "./supervisor.module.css";
import { cx, Placeholder } from "./ui";

/** 반 관리(학습관 관리자, SPEC-018 Q-03): 반 만들기·이름 변경·보관·학생 배정·담당 교사 지정 */
export function ClassroomsPage() {
  const { api, role, classrooms, reloadClassrooms } = useSupervision();
  const [selected, setSelected] = useState<string | null>(null);
  const [members, setMembers] = useState<SupervisionClassroomMembers | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);
  useEffect(() => {
    if (!selected) { setMembers(null); return; }
    let cancelled = false;
    api.members(selected).then((m) => { if (!cancelled) setMembers(m); })
      .catch((e: unknown) => { if (!cancelled) setError(e instanceof Error ? e.message : "반 정보를 불러오지 못했습니다."); });
    return () => { cancelled = true; };
  }, [api, selected]);
  if (role !== "facility_admin") return <Placeholder>반 관리는 학습관 관리자만 할 수 있습니다.</Placeholder>;

  async function run(action: () => Promise<SupervisionClassroomMembers | void>) {
    setSaving(true); setError(null);
    try {
      const r = await action();
      if (r) { setMembers(r); setSelected(r.classroomId); }
      await reloadClassrooms();
    } catch (e) { setError(e instanceof Error ? e.message : "저장하지 못했습니다."); }
    finally { setSaving(false); }
  }
  function create(e: FormEvent<HTMLFormElement>) {
    e.preventDefault();
    const name = String(new FormData(e.currentTarget).get("name") ?? "").trim();
    if (name) void run(() => api.createClassroom(name));
    e.currentTarget.reset();
  }
  const ids = (raw: string) => [...new Set(raw.split(/[\s,]+/).map((x) => x.trim()).filter(Boolean))];
  return (
    <div className={styles.dashGrid}>
      <section className={styles.card} aria-labelledby="rooms-title">
        <div className={styles.cardHead}><h2 id="rooms-title">반 목록</h2></div>
        <form onSubmit={create} className={styles.filterBar}>
          <input className={styles.search} name="name" placeholder="새 반 이름" aria-label="새 반 이름" maxLength={100} required />
          <button type="submit" className={cx(styles.btn, styles.btnPrimary)} disabled={saving}>반 만들기</button>
        </form>
        {error && <Placeholder error>{error}</Placeholder>}
        {classrooms.length === 0 ? <Placeholder>아직 반이 없습니다.</Placeholder> : (
          <div className={styles.alertList}>
            {classrooms.map((c) => (
              <button key={c.classroomId} type="button" className={cx(styles.alertItem, c.classroomId === selected && styles.alertItemActive)}
                onClick={() => setSelected(c.classroomId)} style={{ textAlign: "left" }}>
                <b>{c.displayName}</b><span className={cx(styles.muted, styles.small)}>학생 {c.studentCount}명</span>
              </button>
            ))}
          </div>
        )}
      </section>
      <section className={styles.card} aria-labelledby="room-detail">
        {!members ? <Placeholder>반을 고르면 학생과 담당 선생님을 정할 수 있습니다.</Placeholder> : (
          <form key={members.classroomId} onSubmit={(e) => {
            e.preventDefault();
            const f = new FormData(e.currentTarget);
            const name = String(f.get("displayName") ?? "").trim();
            void run(async () => {
              if (name && name !== members.displayName) await api.updateClassroom(members.classroomId, { displayName: name });
              await api.setStudents(members.classroomId, ids(String(f.get("students") ?? "")));
              return api.setTeachers(members.classroomId, ids(String(f.get("teachers") ?? "")));
            });
          }}>
            <div className={styles.cardHead}><h2 id="room-detail">{members.displayName}</h2></div>
            <label htmlFor="room-name">반 이름</label>
            <input id="room-name" className={styles.search} name="displayName" defaultValue={members.displayName} maxLength={100} />
            <label htmlFor="room-students">학생 ID(쉼표·줄바꿈으로 구분)</label>
            <textarea id="room-students" name="students" rows={5} defaultValue={members.studentIds.join("\n")} style={{ width: "100%" }} />
            <label htmlFor="room-teachers">담당 선생님 계정 ID</label>
            <textarea id="room-teachers" name="teachers" rows={3} defaultValue={members.teacherAccountIds.join("\n")} style={{ width: "100%" }} />
            <p className={cx(styles.muted, styles.small)}>선생님은 이 반 학생 중 팀 명부에서 담당으로 배정된 학생만 볼 수 있습니다. 학생은 한 반에만 속하며, 다른 반에 있던 학생은 이 반으로 옮겨집니다.</p>
            <div className={styles.actions}>
              <button type="button" className={styles.btn} disabled={saving}
                onClick={() => void run(async () => { await api.updateClassroom(members.classroomId, { status: "archived" }); setSelected(null); })}>반 보관</button>
              <button type="submit" className={cx(styles.btn, styles.btnPrimary)} disabled={saving}>저장</button>
            </div>
          </form>
        )}
      </section>
    </div>
  );
}

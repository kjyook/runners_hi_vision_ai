
import type { SupervisionStudentRow as ClassroomStudentRow } from "@runners-high/contracts";
import { useRouter } from "../ui/router";
import { useEffect, useMemo, useState } from "react";
import { StudentCard } from "./student-card";
import { useLiveStudentPhoto } from "./live-photo";
import { NoClassroom, useSupervision as useSupervisor } from "./shell";
import styles from "./supervisor.module.css";
import { cx, LabelBadge, Placeholder } from "./ui";
import { countByLabel, filterRows, FILTER_LABELS, formatHm, labelOf, LABEL_TEXT, pageCount, paginate, type FilterKey } from "./view";

const SIZES = { 3: 9, 4: 12, 6: 24 } as const;
type Cols = keyof typeof SIZES;

/** 학생 타일과 오른쪽 상세는 선택한 학생의 사진 요청을 공유한다. */
export function MonitoringPage() {
  const { overview, overviewError, classroomId, facilityId, role, setFocusStudentId } = useSupervisor();
  const router = useRouter();
  const [filter, setFilter] = useState<FilterKey>("ALL");
  const [query, setQuery] = useState("");
  const [cols, setCols] = useState<Cols>(4);
  const [page, setPage] = useState(1);
  const [selectedId, setSelectedId] = useState<string | null>();

  useEffect(() => { setSelectedId(undefined); setPage(1); }, [classroomId]);
  useEffect(() => { setPage(1); }, [filter, query, cols]);

  const rows = overview?.students ?? [];
  const counts = useMemo(() => countByLabel(rows), [rows]);
  const shown = useMemo(() => filterRows(rows, filter, query), [rows, filter, query]);
  const pageSize = SIZES[cols];
  const pages = pageCount(shown.length, pageSize);
  const current = paginate(shown, page, pageSize);

  const selected = selectedId === undefined
    ? current.items.find((row) => role === "facility_admin" && row.sessionState === "active")
    : current.items.find((row) => row.studentId === selectedId);
  const enabled = role === "facility_admin" && selected?.sessionState === "active";
  const photo = useLiveStudentPhoto(enabled ? facilityId : null, enabled ? selected.studentId : null);
  if (classroomId === null) return <NoClassroom />;
  if (!overview) return <Placeholder error={Boolean(overviewError)}>{overviewError ?? "반 현황을 불러오는 중…"}</Placeholder>;
  const keys: FilterKey[] = ["ALL", ...FILTER_LABELS];

  return (
    <>
      <div className={styles.counts}>
        {keys.map((k) => (
          <button key={k} type="button" className={cx(styles.countCard, styles[`cc-${k}`], filter === k && styles.tileSelected)} aria-pressed={filter === k} onClick={() => setFilter(k)}>
            <h3>{k === "ALL" ? "전체" : LABEL_TEXT[k]}</h3>
            <b>{counts[k]}</b>
          </button>
        ))}
      </div>
      <div className={styles.monGrid}>
        <section className={styles.card}>
          <div className={styles.filterBar}>
            {keys.map((k) => (
              <button key={k} type="button" className={cx(styles.chip, filter === k && styles.chipActive)} aria-pressed={filter === k} onClick={() => setFilter(k)}>
                {k === "ALL" ? "전체" : LABEL_TEXT[k]}
              </button>
            ))}
            <span style={{ flex: 1 }} />
            <input className={styles.search} type="search" placeholder="학생 이름 검색" aria-label="학생 이름 검색" value={query} onChange={(e) => setQuery(e.target.value)} />
            <select className={styles.select} aria-label="한 줄에 보기" value={cols} onChange={(e) => setCols(Number(e.target.value) as Cols)}>
              <option value={3}>3열</option><option value={4}>4열</option><option value={6}>6열</option>
            </select>
          </div>
          {current.items.length === 0 ? <Placeholder>해당하는 학생이 없습니다.</Placeholder> : (
            <div className={cx(styles.grid, styles[`cols-${cols}`])} style={{ marginTop: 16 }}>
              {current.items.map((r) => <Tile key={r.studentId} row={r} selected={r.studentId === selected?.studentId}
                photoUrl={r.studentId === selected?.studentId ? photo.image?.url : undefined} onSelect={() => setSelectedId(r.studentId)} />)}
            </div>
          )}
          {pages > 1 && (
            <nav className={styles.pager} aria-label="페이지">
              <button type="button" className={styles.chip} disabled={current.page <= 1} onClick={() => setPage(current.page - 1)}>‹</button>
              {Array.from({ length: pages }, (_, i) => i + 1).map((p) => (
                <button key={p} type="button" className={cx(styles.chip, p === current.page && styles.chipActive)} aria-current={p === current.page ? "page" : undefined} onClick={() => setPage(p)}>{p}</button>
              ))}
              <button type="button" className={styles.chip} disabled={current.page >= pages} onClick={() => setPage(current.page + 1)}>›</button>
            </nav>
          )}
        </section>
        {selected ? (
          <StudentCard key={selected.studentId} row={selected} photo={enabled ? photo : undefined} onClose={() => setSelectedId(null)}
            onAlerts={() => { setFocusStudentId(selected.studentId); router.push("/supervisor/alerts"); }} />
        ) : (
          <section className={styles.card}><Placeholder>학생 카드를 누르면 상세 정보가 나타납니다.</Placeholder></section>
        )}
      </div>
    </>
  );
}

function Tile({ row, selected, photoUrl, onSelect }: { row: ClassroomStudentRow; selected: boolean; photoUrl?: string; onSelect: () => void }) {
  const label = labelOf(row);
  return (
    <div role="button" tabIndex={0} className={cx(styles.tile, selected && styles.tileSelected)} onClick={onSelect}
      onKeyDown={(e) => { if (e.key === "Enter" || e.key === " ") { e.preventDefault(); onSelect(); } }}
      aria-pressed={selected} aria-label={`${row.displayName} ${LABEL_TEXT[label]}`}>
      <div className={styles.tileMedia}>
        {photoUrl && <img src={photoUrl} alt="" />}
        <LabelBadge label={label} />
      </div>
      <div className={styles.tileName}>{row.displayName}</div>
      <div className={styles.tileTime}>마지막 보고 {formatHm(row.lastReportAt)}</div>
    </div>
  );
}

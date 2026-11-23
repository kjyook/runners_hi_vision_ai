"use client";

import type { ClassroomStudentRow, LatestImage } from "@runners-high/contracts";
import { useRouter } from "next/navigation";
import { useEffect, useMemo, useState } from "react";
import { countByLabel, filterRows, FILTER_LABELS, formatHm, labelOf, LABEL_TEXT, pageCount, paginate, showPhoto, type FilterKey } from "../../../lib/supervisor/view";
import { AuthImage } from "../evidence-image";
import { StudentCard } from "../student-card";
import { useSupervisor } from "../supervisor-shell";
import styles from "../supervisor.module.css";
import { cx, LabelBadge, Placeholder } from "../ui";

const SIZES = { 3: 9, 4: 12, 6: 24 } as const;
type Cols = keyof typeof SIZES;

/** 카메라 모니터링(SPEC-015): 상태 카드 기본, 주의 학생이고 최근 2분 안의 저장 이미지가 있을 때만 사진 */
export function MonitoringView() {
  const { overview, overviewError, classroomId, setFocusStudentId } = useSupervisor();
  const router = useRouter();
  const [filter, setFilter] = useState<FilterKey>("ALL");
  const [query, setQuery] = useState("");
  const [cols, setCols] = useState<Cols>(4);
  const [page, setPage] = useState(1);
  const [selectedId, setSelectedId] = useState<number | null>(null);

  useEffect(() => { setSelectedId(null); setPage(1); }, [classroomId]);
  useEffect(() => { setPage(1); }, [filter, query, cols]);

  const rows = overview?.students ?? [];
  const counts = useMemo(() => countByLabel(rows), [rows]);
  const shown = useMemo(() => filterRows(rows, filter, query), [rows, filter, query]);
  const pageSize = SIZES[cols];
  const pages = pageCount(shown.length, pageSize);
  const current = paginate(shown, page, pageSize);

  if (!overview) return <Placeholder error={Boolean(overviewError)}>{overviewError ?? (classroomId === null ? "등록된 반이 없습니다." : "반 현황을 불러오는 중…")}</Placeholder>;
  const selected = selectedId === null ? null : rows.find((r) => r.studentId === selectedId) ?? null;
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
              {current.items.map((r) => <Tile key={r.studentId} row={r} selected={r.studentId === selectedId} onSelect={() => setSelectedId(r.studentId)} />)}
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
          <StudentCard key={selected.studentId} row={selected} onClose={() => setSelectedId(null)}
            onAlerts={() => { setFocusStudentId(selected.studentId); router.push("/supervisor/alerts"); }} />
        ) : (
          <section className={styles.card}><Placeholder>학생 카드를 누르면 상세 정보가 나타납니다.</Placeholder></section>
        )}
      </div>
    </>
  );
}

function Tile({ row, selected, onSelect }: { row: ClassroomStudentRow; selected: boolean; onSelect: () => void }) {
  const { api, now } = useSupervisor();
  const [image, setImage] = useState<LatestImage | null>(null);
  const label = labelOf(row);

  useEffect(() => {
    let cancelled = false;
    setImage(null);
    if (!row.attention) return;
    api.student(row.studentId).then((d) => { if (!cancelled) setImage(d.latestImage); }).catch(() => undefined);
    return () => { cancelled = true; };
  }, [api, row.studentId, row.attention, row.lastFrameAt]);

  const photo = image && showPhoto(row, image.capturedAt, now.getTime()) ? image : null;
  return (
    <div role="button" tabIndex={0} className={cx(styles.tile, selected && styles.tileSelected)} onClick={onSelect}
      onKeyDown={(e) => { if (e.key === "Enter" || e.key === " ") { e.preventDefault(); onSelect(); } }}
      aria-pressed={selected} aria-label={`${row.name} ${LABEL_TEXT[label]}`}>
      <div className={cx(styles.tileMedia, !photo && styles[`s-${label}`])}>
        {photo ? <AuthImage api={api} url={photo.url} alt={`${row.name} 최근 저장 이미지`} caption="" /> : LABEL_TEXT[label]}
        {photo && <LabelBadge label={label} />}
      </div>
      <div className={styles.tileName}>{row.name}</div>
      <div className={styles.tileTime}>마지막 측정 {formatHm(row.lastFrameAt)}</div>
    </div>
  );
}

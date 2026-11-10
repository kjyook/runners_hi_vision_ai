// 시각·기간 표시. 서버 값은 UTC ISO 문자열이며 화면은 Asia/Seoul 로 표시한다.

const KST_TIME = new Intl.DateTimeFormat("ko-KR", {
  timeZone: "Asia/Seoul",
  hour: "2-digit",
  minute: "2-digit",
  second: "2-digit",
  hour12: false,
});

const KST_DATETIME = new Intl.DateTimeFormat("ko-KR", {
  timeZone: "Asia/Seoul",
  month: "2-digit",
  day: "2-digit",
  hour: "2-digit",
  minute: "2-digit",
  hour12: false,
});

export function formatKstTime(iso: string | null | undefined): string {
  if (!iso) return "-";
  const d = new Date(iso);
  return Number.isNaN(d.getTime()) ? "-" : KST_TIME.format(d);
}

export function formatKstDateTime(iso: string | null | undefined): string {
  if (!iso) return "-";
  const d = new Date(iso);
  return Number.isNaN(d.getTime()) ? "-" : KST_DATETIME.format(d);
}

/** 125 → "2분 5초", 60 → "1분", 0 → "0초" */
export function formatDuration(seconds: number | null | undefined): string {
  if (seconds === null || seconds === undefined || !Number.isFinite(seconds) || seconds < 0) return "-";
  const s = Math.floor(seconds);
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  const r = s % 60;
  const parts: string[] = [];
  if (h) parts.push(`${h}시간`);
  if (m) parts.push(`${m}분`);
  if (r || parts.length === 0) parts.push(`${r}초`);
  return parts.join(" ");
}

/** 점수는 다른 팀원 계산 결과를 그대로 표시한다. 없으면 "집계 전" */
export function formatScore(score: number | null | undefined): string {
  if (score === null || score === undefined || !Number.isFinite(score)) return "집계 전";
  return Number.isInteger(score) ? String(score) : score.toFixed(1);
}

/** 모델 신뢰값(0~1)을 백분율로. 없으면 "-" */
export function formatConfidence(confidence: number | null | undefined): string {
  if (confidence === null || confidence === undefined || !Number.isFinite(confidence)) return "-";
  return `${Math.round(confidence * 100)}%`;
}

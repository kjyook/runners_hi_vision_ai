"use strict";

const roster = [
  { id: "minseo", name: "김민서", seat: "01" },
  { id: "jiho", name: "박지호", seat: "02" },
  { id: "dohyeon", name: "이도현", seat: "03" },
  { id: "yuna", name: "최유나", seat: "04" },
  { id: "seojun", name: "정서준", seat: "05" },
  { id: "harin", name: "윤하린", seat: "06" },
  { id: "junho", name: "한준호", seat: "07" },
  { id: "soeun", name: "오소은", seat: "08" },
  { id: "yujin", name: "문유진", seat: "09" },
  { id: "minjae", name: "강민재", seat: "10" },
  { id: "haneul", name: "서하늘", seat: "11" },
  { id: "jiwoo", name: "신지우", seat: "12" },
];
const reportPath = "/api/reports/facility/2026-11-11";
const reviewKinds = new Set(["repeated_across_periods", "single_prolonged"]);
const filters = [["all", "전체"], ["review", "확인 필요"], ["stable", "안정적 관찰"], ["observed", "기록 있음"], ["limited", "자료 부족"]];
const labels = new Map(filters);
const clock = new Intl.DateTimeFormat("ko-KR", {
  timeZone: "Asia/Seoul", hour: "2-digit", minute: "2-digit", second: "2-digit", hourCycle: "h23",
});
const dom = Object.fromEntries(["tiles", "filters", "status", "revision", "detail", "detail-seat", "detail-title", "detail-body"]
  .map(id => [id, document.getElementById(id)]));
let report;
let filter = "all";
let request;

function el(tag, value, className) {
  const node = document.createElement(tag);
  if (value) node.textContent = value;
  if (className) node.className = className;
  return node;
}

function summaryOf(document) {
  const review = document.findings.filter(finding => reviewKinds.has(finding.kind));
  const limited = document.facts.quality !== "sufficient";
  const stable = document.findings.some(finding => finding.kind === "stable_study_observation");
  const key = review.length ? "review" : limited ? "limited" : stable ? "stable" : "observed";
  return { key, reasons: review.map(finding => finding.text) };
}

function captureTime(document) {
  const latest = [...(document.timeline?.entries ?? [])].reverse().find(row => row.kind === "observation" || row.kind === "empty_seat");
  return latest ? clock.format(new Date(latest.at)) : "시각 없음";
}

function openDetail(student, document, summary) {
  dom["detail-seat"].textContent = student.seat + "번 좌석 · " + labels.get(summary.key);
  dom["detail-title"].textContent = student.name + " (가상)";
  const counts = document.content.supportingFacts.counts;
  const times = new Map([
    ["study_start", "학습 시작"], ["study_end", "학습 종료"],
    ["capture_start", "촬영 시작"], ["capture_stop", "촬영 중지"], ["empty_seat", "빈자리 관찰"],
  ]);
  const timeline = el("ul");
  for (const row of document.timeline?.entries ?? []) {
    if (times.has(row.kind)) timeline.append(el("li", clock.format(new Date(row.at)) + " · " + times.get(row.kind)));
  }
  const body = dom["detail-body"];
  body.replaceChildren(el("p", document.summary), ...summary.reasons.map(text => el("p", text, "detail-reason")),
    el("p", "사진 " + counts.capturesReceived + "건 · 판독 " + counts.observationsReceived + "건", "detail-meta"),
    el("h3", "하루 타임라인"), timeline, el("h3", "선정 근거 사진"));
  const evidence = report.evidenceAvailability?.find(photo => photo.reportId === document.reportId
    && photo.reportRevision === document.revision && photo.status === "available");
  if (evidence) {
    const image = el("img", "", "evidence");
    image.alt = student.name + " 학생의 선정 근거 사진";
    image.src = reportPath + "/students/" + [student.id, document.reportId, "revisions", document.revision, "evidence", evidence.evidenceId]
      .map(encodeURIComponent).join("/");
    image.addEventListener("error", () => image.replaceWith(el("p", "근거 사진을 불러올 수 없습니다.", "detail-meta")));
    body.append(image);
  } else {
    body.append(el("p", "이 발행본에서 열 수 있는 선정 근거가 없습니다.", "detail-meta"));
  }
  dom.detail.showModal();
}

function render() {
  const students = roster.flatMap(student => {
    const document = report.reports.find(row => row.facts.studentId === student.id);
    return document ? [{ student, document, summary: summaryOf(document) }] : [];
  });
  dom.filters.hidden = false;
  dom.filters.replaceChildren(...filters.map(([key, name]) => {
    const total = students.filter(row => key === "all" || row.summary.key === key).length;
    const button = el("button", name + " " + total);
    button.type = "button";
    button.setAttribute("aria-pressed", String(filter === key));
    button.addEventListener("click", () => {
      filter = key;
      render();
      dom.filters.querySelector('[aria-pressed="true"]')?.focus();
    });
    return button;
  }));
  const visible = students.filter(row => filter === "all" || row.summary.key === filter);
  dom.status.textContent = visible.length ? "" : "해당 상태의 학생이 없습니다.";
  dom.tiles.replaceChildren(...visible.map(({ student, document, summary }) => {
    const button = el("button", "", "tile");
    button.type = "button";
    button.setAttribute("aria-label", student.seat + "번 좌석 " + student.name + " · " + labels.get(summary.key));
    const frame = el("span", "", "frame");
    const image = el("img");
    image.src = "./photos/" + student.id + ".jpg";
    image.alt = "";
    frame.append(image, el("span", labels.get(summary.key), "badge " + summary.key), el("span", student.seat + "번", "seat"));
    const caption = el("span", "", "caption");
    caption.append(el("strong", student.name), el("small", "마지막 관찰 " + captureTime(document)));
    button.append(frame, caption);
    button.addEventListener("click", () => openDetail(student, document, summary));
    return button;
  }));
}

async function loadReport() {
  request?.abort();
  const active = new AbortController();
  request = active;
  dom.filters.hidden = true;
  dom.tiles.replaceChildren();
  dom.status.textContent = "보고서를 불러오는 중입니다.";
  try {
    const response = await fetch(reportPath + "?facilityRevision=" + dom.revision.value, {
      credentials: "same-origin", cache: "no-store", signal: active.signal,
    });
    if (response.status === 401 || response.status === 403) {
      const login = el("a", "교사 계정으로 로그인");
      login.href = "/";
      dom.status.replaceChildren(login, " 후 이 화면을 새로고침해 주세요.");
      return;
    }
    if (!response.ok) throw new Error("report_unavailable");
    const body = await response.json();
    if (active.signal.aborted) return;
    if (body.status !== "available") throw new Error("report_unavailable");
    report = body.report;
    render();
  } catch {
    if (!active.signal.aborted) dom.status.textContent = "보고서를 불러올 수 없습니다. 시연 서버 연결을 확인해 주세요.";
  }
}

dom.revision.addEventListener("change", loadReport);
loadReport();

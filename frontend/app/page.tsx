import { isHealthResponse } from "@runners-high/contracts";

export const dynamic = "force-dynamic";

async function isBackendReady(): Promise<boolean> {
  try {
    const origin = process.env.API_URL ?? "http://127.0.0.1:3001";
    const response = await fetch(new URL("/health", origin), {
      cache: "no-store",
      signal: AbortSignal.timeout(2000),
    });

    if (!response.ok) return false;

    const data: unknown = await response.json();
    return isHealthResponse(data);
  } catch {
    return false;
  }
}

const steps = [
  {
    number: "01",
    title: "관찰 기록",
    description: "학생 자리의 사진에서 관찰한 행동을 차곡차곡 모읍니다.",
  },
  {
    number: "02",
    title: "주기적 브리핑",
    description: "정해진 주기에 반복과 변화를 살펴 확인할 학생을 안내합니다.",
  },
  {
    number: "03",
    title: "선생님의 확인",
    description: "관찰 근거를 살펴보고 학생에게 필요한 확인을 이어갑니다.",
  },
];

export default async function HomePage() {
  const backendReady = await isBackendReady();

  return (
    <div className="shell">
      <header className="site-header">
        <a className="brand" href="/" aria-label="러너스 하이 시작 화면">
          <span className="brand-symbol" aria-hidden="true">r</span>
          <span>러너스 하이</span>
        </a>
        <span className="setup-badge">개발 준비</span>
      </header>

      <main>
        <section className="intro" aria-labelledby="intro-title">
          <p className="eyebrow">RUNNERS HIGH</p>
          <h1 id="intro-title">하루의 관찰을 모아,<br />선생님의 확인을 돕습니다.</h1>
          <p className="intro-description">
            순간의 행동보다 반복과 변화에 주목합니다.<br />
            선생님이 학생에게 한 걸음 더 다가갈 수 있도록 준비하고 있습니다.
          </p>
        </section>

        <section className="steps" aria-label="서비스가 준비하는 흐름">
          {steps.map((step) => (
            <article className="step-card" key={step.number}>
              <span className="step-number">{step.number}</span>
              <h2>{step.title}</h2>
              <p>{step.description}</p>
            </article>
          ))}
        </section>

        <section className="connection-panel" aria-labelledby="connection-title">
          <div>
            <h2 id="connection-title">초기 실행 환경</h2>
            <p>실제 학생과 관찰 데이터는 기능 계약을 확정한 뒤 연결합니다.</p>
          </div>
          <div className="connection-status" role="status">
            <span className={`status-dot ${backendReady ? "ready" : "pending"}`} aria-hidden="true" />
            <span>{backendReady ? "백엔드 연결 완료" : "백엔드 연결 대기"}</span>
          </div>
        </section>
      </main>

      <footer>러너스 하이 · 학생 관리 브리핑</footer>
    </div>
  );
}

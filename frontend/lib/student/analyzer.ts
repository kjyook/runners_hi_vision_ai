import type { VisionCategories } from "@runners-high/contracts";

// Vision AI 분석기 연결 지점. 실제 모델(출력 형식 미확정)이 정해지면 같은 인터페이스로 구현을 추가해 교체한다.
// 신뢰도는 판정에 쓰지 않으므로 5개 이진 카테고리만 돌려준다.

export interface FrameAnalyzer {
  readonly id: string;
  readonly label: string;
  /** 캡처한 이미지 한 장을 분석한다. 분석할 수 없으면 null(→ 분석 불가 프레임으로 전송) */
  analyze(image: Blob): Promise<VisionCategories | null>;
}

export const DEFAULT_CATEGORIES: VisionCategories = Object.freeze({
  presence: true,
  lyingDown: false,
  phoneUsage: false,
  headDown: false,
  handVisible: true,
});

/** 테스트용 수동 분석기: 화면의 체크박스 값을 그대로 결과로 쓴다. */
export function createManualAnalyzer(read: () => VisionCategories): FrameAnalyzer {
  return {
    id: "manual",
    label: "수동 입력(테스트용)",
    async analyze() {
      return { ...read() };
    },
  };
}

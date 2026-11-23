import type { VisionCategories, VisionCategoryReadings } from "@runners-high/contracts";

// Vision AI 분석기 연결 지점. 실제 모델(출력 형식 미확정)이 정해지면 같은 인터페이스로 구현을 추가해 교체한다.
// 카테고리마다 true / false / "unknown" 또는 { value, confidence(0~1) } 를 돌려줄 수 있다(SPEC-015 v2).
// 신뢰값은 서버에 저장·표시만 되고 판정에는 쓰이지 않는다.

export interface FrameAnalyzer {
  readonly id: string;
  readonly label: string;
  /** 캡처한 이미지 한 장을 분석한다. 분석할 수 없으면 null(→ 분석 불가 프레임으로 전송) */
  analyze(image: Blob): Promise<VisionCategoryReadings | null>;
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

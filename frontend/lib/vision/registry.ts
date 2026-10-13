import type { VisionAdapterId } from "@runners-high/contracts";
import { type VisionAdapter, type VisionCandidate } from "./adapter";

export const VISION_CANDIDATES: readonly VisionCandidate[] = [
  { id: "lightweight", title: "경량 Vision", subtitle: "MediaPipe · 객체 + 자세", estimatedBytes: 23_869_317, needsWebGPU: false, description: "명시한 규칙으로 관찰합니다. 읽기·필기 등 미지원 축은 보류합니다." },
  { id: "small-vlm", title: "작은 이미지 언어모델", subtitle: "SmolVLM 500M · q4f16", estimatedBytes: 391_001_572, needsWebGPU: true, description: "이미지와 같은 영어 질문으로 네 가지 관찰을 생성합니다." },
  { id: "gemma", title: "웹용 Gemma", subtitle: "Gemma 4 E2B · q4f16", estimatedBytes: 3_430_421_730, needsWebGPU: true, description: "기본 로더의 음성부도 포함합니다. 큰 다운로드와 적재 비용을 측정합니다." },
];

/** Parent integrates actual modules here once each adapter owns its implementation. */
export async function loadAdapter(id: VisionAdapterId): Promise<VisionAdapter> {
  if (id === "lightweight") return (await import("./adapters/lightweight")).createAdapter();
  if (id === "small-vlm") return (await import("./adapters/small-vlm")).createAdapter();
  return (await import("./adapters/gemma")).createAdapter();
}

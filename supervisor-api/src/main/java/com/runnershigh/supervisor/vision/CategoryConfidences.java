package com.runnershigh.supervisor.vision;

/**
 * AI 모델이 보낸 카테고리별 신뢰값(0~1, 보내지 않으면 null). 저장·표시만 하고 판정에는 쓰지 않는다(SPEC-014 v2).
 */
public record CategoryConfidences(
        Double presence,
        Double lyingDown,
        Double phoneUsage,
        Double headDown,
        Double handVisible) {

    public static final CategoryConfidences NONE = new CategoryConfidences(null, null, null, null, null);
}

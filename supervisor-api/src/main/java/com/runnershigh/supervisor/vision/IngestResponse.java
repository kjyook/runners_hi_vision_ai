package com.runnershigh.supervisor.vision;

/**
 * 수신 응답(202). 판정은 비동기로 이어지며 결과는 GET /api/vision/frames/{frameId} 로 확인한다.
 *
 * @param result      ACCEPTED(새로 접수) | DUPLICATE(이미 받은 frameId)
 * @param imageRef    저장된 이미지 참조값(없으면 null)
 * @param imageStored 이미지 원본을 저장했는지(저장소 미설정이면 false)
 */
public record IngestResponse(String frameId, Result result, String imageRef, boolean imageStored) {

    public enum Result { ACCEPTED, DUPLICATE }
}

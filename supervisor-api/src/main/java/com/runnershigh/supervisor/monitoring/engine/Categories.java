package com.runnershigh.supervisor.monitoring.engine;

/**
 * Vision AI 의 5개 이진 카테고리. 신뢰도는 판정에 사용하지 않으므로 받지 않는다.
 */
public record Categories(
        boolean presence,
        boolean lyingDown,
        boolean phoneUsage,
        boolean headDown,
        boolean handVisible) {
}

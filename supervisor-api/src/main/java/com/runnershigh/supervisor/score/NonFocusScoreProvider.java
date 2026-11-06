package com.runnershigh.supervisor.score;

import java.util.Collection;
import java.util.Map;

/**
 * 비몰입도 점수 연동 지점. 점수 계산식은 다른 팀원 담당이며 이 서비스는 계산하지 않는다.
 * 데이터 계약이 확정되면 외부 결과를 읽는 구현을 등록한다. 값이 없으면 화면은 "집계 전" 으로 표시한다.
 */
public interface NonFocusScoreProvider {

    Map<Long, Double> scoresFor(Collection<Long> studentIds);
}

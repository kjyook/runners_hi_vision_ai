package com.runnershigh.service.supervision;

import java.time.Duration;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 감독관 실시간 판정 설정(ADR-0011 결정 7·14, SPEC-018-WI-03).
 * 하루 보고·관리 후보는 팀 15분 기준을 따로 쓰며 이 값과 섞지 않는다.
 *
 * @param maxReportGap         유효 보고 사이가 이보다 길면 진행 중인 행동 구간을 끊는다(1분 보고 기준 150초)
 * @param staleAfter           마지막 수신 후 이 시간 동안 보고가 없으면 확인 필요(연결 끊김)
 * @param normalReportsToClose 해당 행동이 이 횟수만큼 연속 미검출이면 구간 종료
 * @param alertCooldown        같은 학생·같은 종류 알림을 다시 띄우지 않는 시간
 * @param maxFutureSkew        학생 기기 시계가 서버보다 이만큼 앞선 보고까지 받는다
 * @param sampleRetention      1분 보고 기록 보관 기간
 */
@ConfigurationProperties("rhv.supervision")
public record SupervisionProperties(
        Duration absenceSuspect,
        Duration absenceNonFocus,
        Duration lyingSuspect,
        Duration lyingNonFocus,
        Duration phoneSuspect,
        Duration phoneNonFocus,
        int normalReportsToClose,
        Duration maxReportGap,
        Duration staleAfter,
        Duration alertCooldown,
        Duration maxFutureSkew,
        Duration sampleRetention) {

    public SupervisionProperties {
        Objects.requireNonNull(absenceSuspect, "rhv.supervision.absence-suspect");
        Objects.requireNonNull(absenceNonFocus, "rhv.supervision.absence-non-focus");
        Objects.requireNonNull(lyingSuspect, "rhv.supervision.lying-suspect");
        Objects.requireNonNull(lyingNonFocus, "rhv.supervision.lying-non-focus");
        Objects.requireNonNull(phoneSuspect, "rhv.supervision.phone-suspect");
        Objects.requireNonNull(phoneNonFocus, "rhv.supervision.phone-non-focus");
        if (normalReportsToClose < 1) throw new IllegalArgumentException("rhv.supervision.normal-reports-to-close");
        Objects.requireNonNull(maxReportGap, "rhv.supervision.max-report-gap");
        Objects.requireNonNull(staleAfter, "rhv.supervision.stale-after");
        Objects.requireNonNull(alertCooldown, "rhv.supervision.alert-cooldown");
        Objects.requireNonNull(maxFutureSkew, "rhv.supervision.max-future-skew");
        Objects.requireNonNull(sampleRetention, "rhv.supervision.sample-retention");
    }
}

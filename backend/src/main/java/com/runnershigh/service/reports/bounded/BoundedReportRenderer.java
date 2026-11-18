package com.runnershigh.service.reports.bounded;

import java.util.*;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Deterministic wording over interval sufficient statistics. No fabricated per-capture episodes. */
public final class BoundedReportRenderer {
    public static final String VERSION="study-report-interval-ko-v1";
    private static final Map<String,String> LABELS=Map.of("absence_observed","자리비움으로 분류된 관찰","phone_interaction_observed","휴대전화 상호작용","desk_resting_observed","엎드린 모습");
    private BoundedReportRenderer(){}
    private static String time(Object at){return DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss",Locale.ROOT).withZone(ZoneId.of("Asia/Seoul")).format(Instant.parse((String)at));}
    private static Map<String,Object> sentence(String kind,String text,String path){return map("kind",kind,"text",text,"factPaths",List.of(path));}
    public static Map<String,Object> render(Map<String,Object> facts,String sourceKind){
        var sentences=new ArrayList<Map<String,Object>>();var findings=new ArrayList<Map<String,Object>>();
        boolean interval=sourceKind.equals("interval-v1"), sufficient=Objects.equals(facts.get("quality"),"sufficient");
        if(interval)for(var f:records(facts.get("findings"))){String reason=(String)f.get("reason"),kind=(String)f.get("kind");
            String text=LABELS.containsKey(reason)?kind.equals("repeated_across_periods")?LABELS.get(reason)+"이 서로 다른 시간대에 반복됐습니다.":"한 구간에서 "+LABELS.get(reason)+"이 이어졌습니다. 반복 발생과는 구분해 확인해 주세요.":reason.equals("stable_study_observation")?"오늘 관찰된 학습 모습은 안정적입니다.":"자료가 부족해 하루 종합 판단을 유보합니다.";
            findings.add(map("findingId","interval-finding-"+manifestHash(List.of(facts.get("studentId"),reason,kind,f.get("episodeKeys"),f.get("periodKeys"))),"reason",reason,"kind",kind,"episodeKeys",f.get("episodeKeys"),"periodKeys",f.get("periodKeys"),"text",text));
        }
        var order=Map.of("repeated_across_periods",0,"single_prolonged",1,"limited_observation",2,"stable_study_observation",3);
        findings.sort(Comparator.comparingInt((Map<String,Object> f)->order.get(f.get("kind"))).thenComparing(f->(String)f.get("findingId")));
        var management=findings.stream().filter(f->LABELS.containsKey(f.get("reason"))).toList();
        String priority=!management.isEmpty()?(String)management.getFirst().get("kind"):!sufficient?"limited_observation":findings.stream().anyMatch(f->Objects.equals(f.get("kind"),"stable_study_observation"))?"stable_study_observation":"observation_only";
        String summary=!management.isEmpty()?priority.equals("repeated_across_periods")?"여러 시간대에 반복된 관찰이 있어 확인이 필요합니다.":"한 구간에서 이어진 관찰이 있어 확인이 필요합니다.":sourceKind.equals("mixed-unsupported-v1")?"서로 다른 입력 자료의 연결을 확인할 수 없어 하루 종합 판단을 유보합니다.":Objects.equals(facts.get("sessionState"),"not_started")?"학습 시작 기록이 없어 학습 중 관찰을 확인할 수 없습니다.":Objects.equals(facts.get("sessionState"),"unresolved")?"학습 구간을 확인할 수 없어 하루 종합 판단을 유보합니다.":Objects.equals(facts.get("sessionState"),"end_unknown")?"학습 종료가 확인되지 않아 하루 종합 판단을 유보합니다.":Objects.equals(facts.get("quality"),"no_data")?"학습 기록은 있으나 분석 결과가 없어 하루 종합 판단을 유보합니다.":!sufficient?"자료가 부족해 하루 종합 판단을 유보합니다.":priority.equals("stable_study_observation")?"오늘 관찰된 학습 모습은 안정적입니다.":"관찰 결과를 요약했습니다. 하루 학습 태도를 단정할 근거는 부족합니다.";
        if(!management.isEmpty()&&!sufficient)summary+=" 자료가 부족해 하루 종합 판단은 유보합니다.";
        sentences.add(sentence("summary",summary,"facts.quality"));
        if(interval){var statistics=object(facts.get("summary"));var names=Map.of("person_visible","재석","reading_or_writing","읽기·필기","phone_interaction","휴대전화 상호작용","desk_resting","엎드린 모습","head_down","머리 숙임");
            for(String key:List.of("person_visible","reading_or_writing","phone_interaction","desk_resting","head_down")){var ratio=object(object(statistics.get("metrics")).get(key));sentences.add(sentence("metric",names.get(key)+" 관찰: "+ratio.get("numerator")+"/"+ratio.get("denominator")+"회. 사진 관찰 비율이며 실제 행동 시간은 아닙니다.","facts.summary.metrics."+key));}
            for(var ep:records(facts.get("episodes")))sentences.add(sentence("timeline",time(ep.get("firstObservedAt"))+"~"+time(ep.get("lastObservedAt"))+"(한국 시간)의 "+ep.get("observationCount")+"개 관찰 시점에서 "+LABELS.get(ep.get("reason"))+"이 확인됐습니다.","facts.episodes"));
            sentences.add(sentence("quality","수신·누락·실패·판독 불가·제외 건수와 분모를 함께 확인해 주세요.","facts.summary.counts"));
        }
        sentences.add(sentence("quality","자료가 없는 구간을 자리비움이나 정상 관찰로 판정하지 않습니다.","facts.limitations"));
        return map("templateVersion",VERSION,"summary",summary,"priority",priority,"findings",findings,"highlightedFindingIds",findings.stream().limit(3).map(f->f.get("findingId")).toList(),"sentences",sentences,"focusValue",null);
    }
}

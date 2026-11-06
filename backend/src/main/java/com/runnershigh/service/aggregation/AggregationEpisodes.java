package com.runnershigh.service.aggregation;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Pure v6 observation episodes. Structural adjacency is never inferred from elapsed time. */
public final class AggregationEpisodes {
    private AggregationEpisodes(){}
    private static final List<String> REASONS=List.of("absence_observed","phone_interaction_observed","desk_resting_observed");
    private static boolean yes(Object v){return Boolean.TRUE.equals(v);}
    private static String text(Map<String,Object> m,String field){return (String)m.get(field);}
    private static Map<String,Object> submission(Map<String,Object> row){return row.get("capture")==null?null:object(object(row.get("capture")).get("submission"));}
    private static Object session(Map<String,Object> row){var s=submission(row);return s==null?null:s.get("sessionId");}
    private static String digestId(String prefix,Object...values){try{return prefix+"-"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encode(Arrays.asList(values)).getBytes(StandardCharsets.UTF_8)));}catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException("aggregation_hash_failure");}}
    private static boolean eligible(Map<String,Object> row){return Objects.equals(row.get("kind"),"observation")&&row.get("capture")!=null&&yes(row.get("hasReceivedObservation"))&&yes(row.get("targetEligible"))&&Objects.equals(row.get("status"),"eligible")&&row.get("factors")!=null;}
    private static boolean adjacent(Map<String,Object> previous,Map<String,Object> current){return yes(current.get("contiguousToPrevious"))&&current.get("continuityKey")!=null&&Objects.equals(current.get("continuityKey"),previous.get("continuityKey"))&&compare(current.get("at"),previous.get("at"))>0&&session(previous)!=null&&Objects.equals(session(previous),session(current));}
    private static List<Map<String,Object>> evidence(List<Map<String,Object>> rows){
        var refs=new LinkedHashMap<String,Map<String,Object>>();
        for(var row:rows){var s=submission(row);if(s!=null&&s.get("imageRef")!=null){var ref=object(s.get("imageRef"));refs.put(encode(List.of(ref.get("evidenceId"),ref.get("contentHash"))),copy(ref));}}
        var result=new ArrayList<>(refs.values());result.sort((a,b)->{int c=localeCompare(text(a,"evidenceId"),text(b,"evidenceId"));return c!=0?c:localeCompare(text(a,"contentHash"),text(b,"contentHash"));});return result;
    }
    private static boolean positive(Map<String,Object> row,String reason){
        if(!eligible(row))return false;var factors=object(row.get("factors"));
        if(reason.equals("absence_observed"))return Objects.equals(factors.get("person_visible"),"no");
        if(!Objects.equals(factors.get("person_visible"),"yes"))return false;
        if(reason.equals("phone_interaction_observed"))return !yes(row.get("authorizedPhoneStudy"))&&Objects.equals(factors.get("phone_interaction"),"yes");
        return Objects.equals(factors.get("desk_resting"),"yes");
    }
    private record RawEpisode(String reason,List<Map<String,Object>> rows){}
    private static List<RawEpisode> rawEpisodes(List<Map<String,Object>> rows){
        var result=new ArrayList<RawEpisode>();var current=new HashMap<String,RawEpisode>();Map<String,Object> previous=null;
        for(var row:rows){for(String reason:REASONS){
            if(!positive(row,reason)||session(row)==null){current.remove(reason);continue;}
            var episode=current.get(reason);
            if(episode==null||previous==null||!adjacent(previous,row)||!Objects.equals(previous.get("operatingDayKey"),row.get("operatingDayKey"))){episode=new RawEpisode(reason,new ArrayList<>());current.put(reason,episode);result.add(episode);}
            episode.rows().add(row);
        }previous=row;}return result;
    }
    /** Grace history survives day/window/plan boundaries; return confirmation has separate rules. */
    private static List<Map<String,Object>> absenceHistory(Map<String,Object> input,List<Map<String,Object>> rows){
        var result=new ArrayList<Map<String,Object>>();var whole=object(input.get("policy"));var policy=whole.get("focus")==null?null:object(whole.get("focus"));
        String state="unknown",returnFirst=null;Map<String,Object> origin=null,previous=null;long returnCount=0;
        for(int index=0;index<rows.size();index++){
            var row=rows.get(index);if(index==0&&yes(row.get("historyOriginKnown")))state="ready";
            if(previous!=null&&!adjacent(previous,row)){state="unknown";origin=null;returnFirst=null;returnCount=0;}
            Object person=eligible(row)?object(row.get("factors")).get("person_visible"):"unknown";
            if(Objects.equals(person,"unknown")){state="unknown";origin=null;returnFirst=null;returnCount=0;}
            else if(Objects.equals(person,"yes")){
                if(returnFirst==null)returnFirst=text(row,"at");returnCount++;
                if(policy!=null&&returnCount>=countValue(policy.get("minReturnObservations"))&&ms(row.get("at"))-ms(returnFirst)>=countValue(policy.get("minReturnSpanMs"))){state="ready";origin=null;}
            }else{
                returnFirst=null;returnCount=0;if(state.equals("ready")){state="absent";origin=row;}
                if(yes(row.get("inWindow"))&&yes(row.get("withinDay"))){
                    boolean known=policy!=null&&state.equals("absent")&&origin!=null;
                    String disposition=!known?"unknown":ms(row.get("at"))-ms(origin.get("at"))>countValue(policy.get("graceMs"))?"charged":"grace";
                    result.add(map("captureId",submission(row).get("captureId"),"disposition",disposition,"originObservedAt",known?origin.get("at"):null,
                        "chainId",known?digestId("absence",object(input.get("period")).get("facilityId"),input.get("studentId"),session(origin),submission(origin).get("captureId")):null));
                }
            }previous=row;
        }return result;
    }
    /** No model-quality or operating threshold defaults are selected here. */
    public static Map<String,Object> analyze(Map<String,Object> input){
        var window=object(input.get("window"));var rows=new ArrayList<Map<String,Object>>();
        for(var row:records(input.get("rows")))if(compare(row.get("at"),window.get("end"))<0&&compare(row.get("at"),input.get("dataCutoff"))<=0
                &&!(Objects.equals(row.get("kind"),"observation")&&strings(row.get("exclusionReasons")).contains("not_analysis_target")))rows.add(row);
        rows.sort((a,b)->{int c=localeCompare(text(a,"at"),text(b,"at"));return c!=0?c:localeCompare(text(a,"key"),text(b,"key"));});
        var absence=absenceHistory(input,rows);var whole=object(input.get("policy"));var policy=whole.get("attention")==null?null:object(whole.get("attention"));
        boolean qualityAllowed=whole.get("qualityEvidenceRef")!=null&&(Objects.equals(whole.get("modelQuality"),"field_validated")||Objects.equals(whole.get("mode"),"research")&&Objects.equals(whole.get("modelQuality"),"research_validated"));
        var limitations=new ArrayList<String>();if(policy==null)limitations.add("attention_policy_unconfigured");else if(!qualityAllowed)limitations.add("attention_quality_unverified");
        if(absence.stream().anyMatch(a->Objects.equals(a.get("disposition"),"unknown")))limitations.add(whole.get("focus")==null?"absence_policy_unconfigured":"absence_continuity_unknown");
        var episodeRows=new HashMap<String,List<Map<String,Object>>>();var originPeriods=new HashMap<String,String>();var episodes=new ArrayList<Map<String,Object>>();
        for(var raw:rawEpisodes(rows)){
            var selected=raw.rows().stream().filter(row->yes(row.get("inWindow"))&&yes(row.get("withinDay"))).toList();if(selected.isEmpty())continue;
            var first=selected.getFirst();var last=selected.getLast();var origin=raw.rows().getFirst();
            String episodeId=digestId("episode",object(input.get("period")).get("facilityId"),input.get("studentId"),session(origin),origin.get("operatingDayKey"),raw.reason(),submission(origin).get("captureId"));
            var rule=policy==null?null:object(object(policy.get("rules")).get(raw.reason()));long span=ms(last.get("at"))-ms(first.get("at")),maxGap=0;
            for(int index=1;index<selected.size();index++)maxGap=Math.max(maxGap,ms(selected.get(index).get("at"))-ms(selected.get(index-1).get("at")));
            episodes.add(map("episodeId",episodeId,"facilityId",object(input.get("period")).get("facilityId"),"studentId",input.get("studentId"),"sessionId",session(first),"reason",raw.reason(),
                "firstObservedAt",first.get("at"),"lastObservedAt",last.get("at"),"captureIds",selected.stream().map(row->submission(row).get("captureId")).toList(),"maxObservedGapMs",maxGap,
                "policyVersion",policy==null?null:policy.get("version"),"status",rule!=null&&qualityAllowed&&selected.size()>=countValue(rule.get("minObservations"))&&span>=countValue(rule.get("minSpanMs"))?"candidate":"limited","evidenceRefs",evidence(selected)));
            episodeRows.put(episodeId,selected);originPeriods.put(episodeId,periodKey(input,origin.get("at")));
        }
        episodes.sort((a,b)->{int c=localeCompare(text(a,"firstObservedAt"),text(b,"firstObservedAt"));if(c==0)c=localeCompare(text(a,"reason"),text(b,"reason"));return c!=0?c:localeCompare(text(a,"episodeId"),text(b,"episodeId"));});
        var findings=new ArrayList<Map<String,Object>>();
        if(policy!=null&&qualityAllowed)for(String reason:REASONS){
            var candidates=episodes.stream().filter(ep->Objects.equals(ep.get("reason"),reason)&&Objects.equals(ep.get("status"),"candidate")).toList();var rule=object(object(policy.get("rules")).get(reason));
            var periods=new TreeSet<String>();for(var ep:candidates)periods.add(originPeriods.get(text(ep,"episodeId")));
            if(candidates.size()>=countValue(rule.get("minEpisodesForRepeat"))&&periods.size()>=countValue(rule.get("minPeriodsForRepeat"))){
                var episodeIds=candidates.stream().map(ep->ep.get("episodeId")).toList();var refs=new ArrayList<Map<String,Object>>();for(var ep:candidates)refs.addAll(episodeRows.get(text(ep,"episodeId")));
                findings.add(map("findingId",digestId("finding",policy.get("version"),"repeated_across_periods",reason,episodeIds),"reason",reason,"kind","repeated_across_periods","episodeIds",episodeIds,"periodKeys",new ArrayList<>(periods),"evidenceRefs",evidence(refs)));
            }else for(var episode:candidates){
                if(ms(episode.get("lastObservedAt"))-ms(episode.get("firstObservedAt"))<countValue(rule.get("prolongedSpanMs")))continue;
                var selectedPeriods=new TreeSet<String>();for(var row:episodeRows.get(text(episode,"episodeId")))selectedPeriods.add(periodKey(input,row.get("at")));
                findings.add(map("findingId",digestId("finding",policy.get("version"),"single_prolonged",reason,episode.get("episodeId")),"reason",reason,"kind","single_prolonged","episodeIds",List.of(episode.get("episodeId")),"periodKeys",new ArrayList<>(selectedPeriods),"evidenceRefs",episode.get("evidenceRefs")));
            }
        }
        return map("absence",absence,"episodes",episodes,"findings",findings,"limitations",limitations);
    }
}

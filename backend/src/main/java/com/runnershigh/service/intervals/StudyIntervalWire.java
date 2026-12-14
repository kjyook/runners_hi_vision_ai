package com.runnershigh.service.intervals;

import com.runnershigh.service.aggregation.AggregationSupport;
import com.runnershigh.service.aggregation.StudyReadModels;
import com.runnershigh.service.observations.ObservationFailure;
import com.runnershigh.service.observations.ObservationWire;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** study-interval.ts wire and arithmetic. No database, session, model-quality or clock authority. */
public final class StudyIntervalWire {
    public static final long INTERVAL_MS = 900_000;
    public static final int MAX_RUNS = 2_048, MAX_SAMPLES = 2_048, MAX_CANDIDATES = 3, MAX_BYTES = 524_288;
    public static final String POST_PATH = "/api/study-intervals";
    public static final String[] FACTORS = {"person_visible","phone_interaction","head_down","reading_or_writing","desk_resting"};
    public static final String[] REASONS = {"absence_observed","phone_interaction_observed","desk_resting_observed"};
    private static final String[] HEADER = {"schemaVersion","mode","batchId","intervalId","revision","previousRevisionHash",
            "scope","period","window","policy","clock","coverage","sessionState","candidates","limitations"};
    private static final String[] BATCH = java.util.stream.Stream.concat(Arrays.stream(HEADER),java.util.stream.Stream.of("runs","summary")).toArray(String[]::new);
    private static final String[] RENEWED_BATCH = java.util.stream.Stream.concat(Arrays.stream(BATCH),java.util.stream.Stream.of("renewal")).toArray(String[]::new);
    private static final String[] RUN = {"firstAt","stepMs","firstSlotOrdinal","count","status","code","captured","received",
            "targetEligible","compatible","authorizedPhoneStudy","contiguousToPrevious","historyOriginKnown","exclusionReasons"};
    private static final String[] BOOLEANS = {"captured","received","targetEligible","compatible","authorizedPhoneStudy","contiguousToPrevious","historyOriginKnown"};
    private static final String[] COUNTS = {"capturesReceived","observationsReceived","targetCaptures","presenceKnown","seated","absent",
            "unknownPresence","failed","skipped","pending","missingExpected","excluded","inconsistent"};
    private StudyIntervalWire() {}
    private static void require(boolean condition) { if(!condition)throw new ObservationFailure("invalid_shape","studyInterval"); }
    private static boolean integer(Object v,long min,long max){return count(v,min)&&countValue(v)<=max;}
    private static long n(Map<String,Object> v,String key){return countValue(v.get(key));}
    private static String s(Map<String,Object> v,String key){return (String)v.get(key);}
    private static boolean flag(Map<String,Object> v,String key){return Boolean.TRUE.equals(v.get(key));}
    private static boolean schema(Object v){return integer(v,1,1);}
    private static boolean known(Object v){return member(v,"yes","no");}
    private static Object bounded(Object raw,int depth,int[] nodes){
        require(++nodes[0]<=160_000&&depth<=12);
        if(raw==null||raw instanceof Boolean)return raw;
        if(raw instanceof String text){
            require(text.length()<=2_048);
            for(int i=0;i<text.length();i++){char c=text.charAt(i);
                if(Character.isHighSurrogate(c)){require(++i<text.length()&&Character.isLowSurrogate(text.charAt(i)));}
                else require(!Character.isLowSurrogate(c));
            }return text;
        }
        if(raw instanceof Number number){require(Double.isFinite(number.doubleValue()));return freeze(raw);}
        if(raw instanceof Map<?,?> map){
            require(map.size()<=64);var result=new LinkedHashMap<String,Object>();
            for(var entry:map.entrySet()){require(entry.getKey() instanceof String);result.put((String)entry.getKey(),bounded(entry.getValue(),depth+1,nodes));}
            return Collections.unmodifiableMap(result);
        }
        if(raw instanceof List<?> list){
            require(list.size()<=MAX_RUNS);var result=new ArrayList<Object>();
            for(var item:list)result.add(bounded(item,depth+1,nodes));
            return Collections.unmodifiableList(result);
        }
        throw new ObservationFailure("invalid_shape","studyInterval");
    }
    /** Detached JSON data and strict public shape; caller performs original identity/time authorization. */
    public static Map<String,Object> batch(Object input){
        try {
            var value=object(bounded(input,0,new int[]{0}));
            require(keys(value,BATCH)||keys(value,RENEWED_BATCH));header(value);
            require(canonical(value).getBytes(StandardCharsets.UTF_8).length<=MAX_BYTES);
            require(value.get("runs") instanceof List<?>);
            var runs=records(value.get("runs"));require(runs.size()<=MAX_RUNS);
            Map<String,Object> previous=null;long total=0;Long lastAnalysisOrdinal=null;
            for(var run:runs){
                run(run,value);
                if(previous!=null)require(compare(run.get("firstAt"),lastAt(previous))>0);
                if(run.get("firstSlotOrdinal")!=null){require(lastAnalysisOrdinal==null||n(run,"firstSlotOrdinal")>lastAnalysisOrdinal);lastAnalysisOrdinal=n(run,"firstSlotOrdinal")+n(run,"count")-1;}
                total+=n(run,"count");require(total<=MAX_SAMPLES);previous=run;
            }
            require(canonical(value.get("summary")).equals(canonical(summarize(value,runs))));
            return value;
        } catch(ObservationFailure invalid){throw invalid;}
        catch(RuntimeException invalid){throw new ObservationFailure("invalid_shape","studyInterval");}
    }
    private static void header(Map<String,Object> value){
        require(schema(value.get("schemaVersion"))&&Objects.equals(value.get("mode"),"interval-v1")
                &&id(value.get("batchId"))&&id(value.get("intervalId"))&&count(value.get("revision"),1)
                &&(n(value,"revision")==1?value.get("previousRevisionHash")==null:hash(value.get("previousRevisionHash"))));
        var scope=object(value.get("scope"));
        require(keys(scope,"facilityId","studentId","deviceId","sessionId","captureStreamId","planId","policyReceiptId")
                &&scope.values().stream().allMatch(com.runnershigh.service.observations.ObservationValues::id));
        var period=StudyReadModels.period(value.get("period"));var window=object(value.get("window"));
        require(keys(window,"start","end")&&instant(window.get("start"))&&instant(window.get("end"))
                &&compare(window.get("start"),window.get("end"))<0
                &&Objects.equals(scope.get("facilityId"),period.get("facilityId"))
                &&compare(window.get("start"),period.get("start"))>=0&&compare(window.get("end"),period.get("end"))<=0
                &&ms(period.get("end"))-ms(period.get("start"))<=172_800_000);
        long bucket=(ms(window.get("start"))-ms(period.get("start")))/INTERVAL_MS;
        require(ms(window.get("end"))<=ms(period.get("start"))+(bucket+1)*INTERVAL_MS);
        var policy=object(value.get("policy"));
        require(keys(policy,"aggregationVersion","samplingPolicyVersion","analysisScheduleVersion","cadenceMs","qualityPeriodMinutes","model")
                &&Arrays.stream(new String[]{"aggregationVersion","samplingPolicyVersion","analysisScheduleVersion"}).allMatch(k->version(policy.get(k)))
                &&integer(policy.get("cadenceMs"),1,INTERVAL_MS)&&integer(policy.get("qualityPeriodMinutes"),1,1_440)
                &&(policy.get("model")==null||ObservationWire.isModel(policy.get("model"))));
        var clock=object(value.get("clock"));
        require(keys(clock,"clockSyncId","clockUncertaintyMs")&&(clock.get("clockSyncId")==null
                ?clock.get("clockUncertaintyMs")==null:id(clock.get("clockSyncId"))&&number(clock.get("clockUncertaintyMs"),0,INTERVAL_MS)));
        var coverage=object(value.get("coverage"));
        require((keys(coverage,"expectedObservations","expectedCapturedObservations","coveredPresenceObservations")
                ||keys(coverage,"expectedObservations","expectedCapturedObservations","coveredPresenceObservations","expectedFirstSlotOrdinal"))
                &&(coverage.get("expectedObservations")==null||integer(coverage.get("expectedObservations"),0,MAX_SAMPLES))
                &&integer(coverage.get("expectedCapturedObservations"),0,MAX_SAMPLES)
                &&integer(coverage.get("coveredPresenceObservations"),0,MAX_SAMPLES)
                &&n(coverage,"coveredPresenceObservations")<=n(coverage,"expectedCapturedObservations")
                &&(coverage.get("expectedObservations")==null||n(coverage,"expectedCapturedObservations")<=n(coverage,"expectedObservations")));
        if(coverage.containsKey("expectedFirstSlotOrdinal"))require(coverage.get("expectedObservations")!=null
                &&count(coverage.get("expectedFirstSlotOrdinal"),0)
                &&n(coverage,"expectedFirstSlotOrdinal")<=MAX-Math.max(0,n(coverage,"expectedObservations")-1));
        if(value.containsKey("renewal")){
            var renewal=object(value.get("renewal"));
            require(keys(renewal,"previousCaptureStreamId","previousPlanId","previousPlanStoppedAt")
                    &&id(renewal.get("previousCaptureStreamId"))&&id(renewal.get("previousPlanId"))
                    &&!Objects.equals(renewal.get("previousCaptureStreamId"),scope.get("captureStreamId"))
                    &&!Objects.equals(renewal.get("previousPlanId"),scope.get("planId"))
                    &&instant(renewal.get("previousPlanStoppedAt"))
                    &&compare(renewal.get("previousPlanStoppedAt"),window.get("start"))<=0
                    &&coverage.containsKey("expectedFirstSlotOrdinal")&&n(coverage,"expectedFirstSlotOrdinal")==0
                    &&n(coverage,"expectedObservations")>0);
        }
        require(member(value.get("sessionState"),"observed","not_started","end_unknown","unresolved")&&value.get("candidates") instanceof List<?>);
        require(value.get("limitations") instanceof List<?>);var limitations=strings(value.get("limitations"));
        require(limitations.size()<=32&&new HashSet<>(limitations).size()==limitations.size()
                &&limitations.stream().allMatch(com.runnershigh.service.observations.ObservationValues::version)
                &&limitations.equals(limitations.stream().sorted().toList()));
        var candidates=records(value.get("candidates"));require(candidates.size()<=MAX_CANDIDATES);
        var seen=new HashSet<String>();
        for(var candidate:candidates){
            require(keys(candidate,"evidenceId","captureId","contentHash","mimeType","byteSize","capturedAt","reason","episodeKey")
                    &&id(candidate.get("evidenceId"))&&id(candidate.get("captureId"))&&hash(candidate.get("contentHash"))
                    &&Objects.equals(candidate.get("mimeType"),"image/jpeg")&&integer(candidate.get("byteSize"),1,16_777_216)
                    &&instant(candidate.get("capturedAt"))&&compare(candidate.get("capturedAt"),window.get("start"))>=0
                    &&compare(candidate.get("capturedAt"),window.get("end"))<0&&member(candidate.get("reason"),REASONS));
            require(candidate.get("episodeKey") instanceof String);String episode=s(candidate,"episodeKey");
            require(!episode.isEmpty()&&episode.length()<=1_024&&episode.chars().noneMatch(c->c<32||c==127));
            require(seen.add(candidate.get("captureId")+":"+candidate.get("contentHash")));
        }
    }
    private static long periodOrdinal(Map<String,Object> header,Object at){
        return (ms(at)-ms(object(header.get("period")).get("start")))/(n(object(header.get("policy")),"qualityPeriodMinutes")*60_000);
    }
    private static void run(Map<String,Object> run,Map<String,Object> header){
        require(keys(run,RUN)&&instant(run.get("firstAt"))&&integer(run.get("stepMs"),0,INTERVAL_MS)
                &&(run.get("firstSlotOrdinal")==null||count(run.get("firstSlotOrdinal"),0))&&integer(run.get("count"),1,MAX_SAMPLES)
                &&(n(run,"count")>1?n(run,"stepMs")>0:n(run,"stepMs")==0)
                &&(run.get("firstSlotOrdinal")==null||n(run,"firstSlotOrdinal")<=MAX-n(run,"count")+1)
                &&member(run.get("status"),"eligible","unknown","inconsistent","failed","skipped","pending","excluded","missing")
                &&Arrays.stream(BOOLEANS).allMatch(k->run.get(k) instanceof Boolean)
                &&(run.get("code")==null||integer(run.get("code"),0,242))
                &&run.get("exclusionReasons") instanceof List<?>);
        var exclusions=strings(run.get("exclusionReasons"));require(exclusions.size()<=32&&new HashSet<>(exclusions).size()==exclusions.size()
                &&exclusions.stream().allMatch(com.runnershigh.service.observations.ObservationValues::version)
                &&exclusions.equals(exclusions.stream().sorted().toList()));
        boolean nonanalysis=flag(run,"captured")&&exclusions.contains("not_analysis_target");
        require(nonanalysis?run.get("firstSlotOrdinal")==null&&!flag(run,"targetEligible")&&Objects.equals(run.get("status"),"excluded")
                &&!flag(run,"contiguousToPrevious")&&!flag(run,"historyOriginKnown"):run.get("firstSlotOrdinal")!=null);
        var window=object(header.get("window"));long last=ms(run.get("firstAt"))+n(run,"stepMs")*(n(run,"count")-1);
        require(ms(run.get("firstAt"))>=ms(window.get("start"))&&last<ms(window.get("end"))
                &&periodOrdinal(header,run.get("firstAt"))==periodOrdinal(header,iso(last)));
        require(object(header.get("policy")).get("model")!=null||run.get("code")==null&&!flag(run,"compatible"));
        // Same inconsistency boundary as the preserved preparation.ts, before counting presence/absence.
        if(Objects.equals(run.get("status"),"eligible")&&run.get("code")!=null){
            var decoded=factors(n(run,"code"));
            require(!Objects.equals(decoded.get("person_visible"),"no")||Arrays.stream(FACTORS).skip(1).noneMatch(k->Objects.equals(decoded.get(k),"yes")));
        }
        require(!(flag(run,"received")&&!flag(run,"captured")));
        require(!Objects.equals(run.get("status"),"missing")||!flag(run,"captured")&&!flag(run,"received")&&run.get("code")==null);
        require(Objects.equals(run.get("status"),"missing")||flag(run,"captured"));
        require(!Objects.equals(run.get("status"),"eligible")||flag(run,"received")&&flag(run,"compatible")&&flag(run,"targetEligible")&&run.get("code")!=null);
        require(flag(run,"received")||run.get("code")==null);
        require(!flag(run,"historyOriginKnown")||flag(run,"targetEligible")&&flag(run,"captured")&&!flag(run,"contiguousToPrevious"));
    }
    public static String lastAt(Map<String,Object> run){return iso(ms(run.get("firstAt"))+n(run,"stepMs")*(n(run,"count")-1));}
    public static Map<String,Object> factors(long code){
        require(code>=0&&code<=242);var result=new LinkedHashMap<String,Object>();
        for(String key:FACTORS){long digit=code%3;result.put(key,digit==0?"yes":digit==1?"no":"unknown");code/=3;}
        return copy(result);
    }
    private static boolean valid(Map<String,Object> run){
        return flag(run,"captured")&&flag(run,"received")&&flag(run,"targetEligible")&&flag(run,"compatible")
                &&Objects.equals(run.get("status"),"eligible")&&run.get("code")!=null;
    }
    private static Map<String,Object> ratio(long numerator,long denominator){return map("numerator",numerator,"denominator",denominator,"value",denominator==0?null:(double)numerator/denominator);}
    private static Map<String,Object> metricRuns(List<Map<String,Object>> runs){
        long[] numerators=new long[5],denominators=new long[5];
        for(var run:runs){
            if(!valid(run))continue;var factors=factors(n(run,"code"));long count=n(run,"count");
            if(!known(factors.get("person_visible")))continue;denominators[0]+=count;
            if(!Objects.equals(factors.get("person_visible"),"yes"))continue;numerators[0]+=count;
            for(int i=1;i<5;i++){if(!known(factors.get(FACTORS[i])))continue;denominators[i]+=count;if(Objects.equals(factors.get(FACTORS[i]),"yes"))numerators[i]+=count;}
        }
        var result=new LinkedHashMap<String,Object>();for(int i=0;i<5;i++)result.put(FACTORS[i],ratio(numerators[i],denominators[i]));
        return copy(result);
    }
    private static boolean studyPositive(Map<String,Object> factors){
        return Objects.equals(factors.get("reading_or_writing"),"yes")&&Objects.equals(factors.get("phone_interaction"),"no")&&Objects.equals(factors.get("desk_resting"),"no");
    }
    private static Map<String,Object> joint(List<Map<String,Object>> runs,List<String> readable,java.util.function.Predicate<Map<String,Object>> positive,boolean excludePhone){
        long numerator=0,denominator=0;
        for(var run:runs){
            if(!valid(run)||excludePhone&&flag(run,"authorizedPhoneStudy"))continue;var factors=factors(n(run,"code"));
            if(!Objects.equals(factors.get("person_visible"),"yes")||readable.stream().anyMatch(k->!known(factors.get(k))))continue;
            denominator+=n(run,"count");if(positive.test(factors))numerator+=n(run,"count");
        }
        return ratio(numerator,denominator);
    }
    private static long positiveCount(List<Map<String,Object>> runs){
        long result=0;for(var run:runs)if(valid(run)&&!flag(run,"authorizedPhoneStudy")){
            var factors=factors(n(run,"code"));if(Objects.equals(factors.get("person_visible"),"yes")&&studyPositive(factors))result+=n(run,"count");
        }return result;
    }
    /** Internal checked arithmetic; does not infer authority from client summary values. */
    static Map<String,Object> summarize(Map<String,Object> header,List<Map<String,Object>> runs){
        var counts=new LinkedHashMap<String,Long>();for(String key:COUNTS)counts.put(key,0L);
        var unknown=new LinkedHashMap<String,Long>();for(String key:FACTORS)unknown.put(key,0L);
        var exclusions=new TreeMap<String,Long>();var periods=new TreeMap<Long,List<Map<String,Object>>>();
        for(var run:runs){
            long count=n(run,"count");var factors=run.get("code")==null?null:factors(n(run,"code"));
            if(flag(run,"captured")){
                add(counts,"capturesReceived",count);if(flag(run,"received"))add(counts,"observationsReceived",count);if(flag(run,"targetEligible"))add(counts,"targetCaptures",count);
                if(member(run.get("status"),"failed","skipped","pending","excluded","inconsistent"))add(counts,s(run,"status"),count);
                if(flag(run,"targetEligible")&&member(run.get("status"),"eligible","unknown")&&factors!=null&&Objects.equals(factors.get("person_visible"),"unknown"))add(counts,"unknownPresence",count);
                for(String reason:strings(run.get("exclusionReasons")))add(exclusions,reason,count);
                if(flag(run,"received")&&flag(run,"authorizedPhoneStudy"))add(exclusions,"focus_authorized_phone_study",count);
            }
            if(Objects.equals(run.get("status"),"missing"))add(counts,"missingExpected",count);
            if(valid(run)&&factors!=null&&known(factors.get("person_visible"))){
                add(counts,"presenceKnown",count);
                if(Objects.equals(factors.get("person_visible"),"no"))add(counts,"absent",count);
                else{add(counts,"seated",count);for(String key:FACTORS)if(!key.equals("person_visible")&&Objects.equals(factors.get(key),"unknown"))add(unknown,key,count);}
            }
            if(flag(run,"targetEligible"))periods.computeIfAbsent(periodOrdinal(header,run.get("firstAt")),ignored->new ArrayList<>()).add(run);
        }
        unknown.put("person_visible",counts.get("unknownPresence"));var periodMetrics=new ArrayList<Map<String,Object>>();
        for(var entry:periods.entrySet()){
            long presence=0;for(var run:entry.getValue())if(valid(run)&&known(factors(n(run,"code")).get("person_visible")))presence+=n(run,"count");
            periodMetrics.add(map("periodKey",object(header.get("period")).get("serviceDate")+":period:"+entry.getKey(),
                    "metrics",metricRuns(entry.getValue()),"presenceKnown",presence,"positiveStudyObservations",positiveCount(entry.getValue())));
        }
        var coverage=object(header.get("coverage"));Object expected=coverage.get("expectedObservations");
        return map("counts",counts,"metrics",metricRuns(runs),
                "captureCoverage",expected==null?null:ratio(n(coverage,"expectedCapturedObservations"),countValue(expected)),
                "presenceCoverage",expected==null?null:ratio(n(coverage,"coveredPresenceObservations"),countValue(expected)),
                "absenceRatio",ratio(counts.get("absent"),counts.get("presenceKnown")),
                "jointStudyObservation",joint(runs,List.of("reading_or_writing","phone_interaction","desk_resting"),StudyIntervalWire::studyPositive,true),
                "headWithReading",joint(runs,List.of("head_down","reading_or_writing"),f->Objects.equals(f.get("head_down"),"yes")&&Objects.equals(f.get("reading_or_writing"),"yes"),false),
                "headWithResting",joint(runs,List.of("head_down","desk_resting"),f->Objects.equals(f.get("head_down"),"yes")&&Objects.equals(f.get("desk_resting"),"yes"),false),
                "factorUnknownCounts",unknown,"exclusionCounts",exclusions,"periodMetrics",periodMetrics);
    }
    private static void add(Map<String,Long> values,String key,long amount){values.put(key,values.getOrDefault(key,0L)+amount);}
    public static Map<String,Object> receipt(Object raw){
        var value=object(bounded(raw,0,new int[]{0}));require(keys(value,"schemaVersion","batchId","intervalId","revision","contentHash","receivedAt")
                &&schema(value.get("schemaVersion"))&&id(value.get("batchId"))&&id(value.get("intervalId"))&&count(value.get("revision"),1)
                &&hash(value.get("contentHash"))&&instant(value.get("receivedAt")));return value;
    }
    public static Map<String,Object> result(Object raw){
        try{
            var value=object(bounded(raw,0,new int[]{0}));
            if(keys(value,"status","receipt")&&member(value.get("status"),"accepted","duplicate")){receipt(value.get("receipt"));return value;}
            require(keys(value,"status","reason"));
            require(switch(s(value,"status")){
                case "conflict"->member(value.get("reason"),"identity_conflict","content_conflict","revision_conflict","overlapping_interval","input_mode_conflict");
                case "rejected"->member(value.get("reason"),"invalid_payload","unauthorized","device_denied","unverified_time","unsupported_policy","outside_session");
                case "retryable_error"->member(value.get("reason"),"dependency_failure","capacity_exceeded");default->false;});
            return value;
        }catch(ObservationFailure invalid){throw invalid;}catch(RuntimeException invalid){throw new ObservationFailure("invalid_shape","studyIntervalResult");}
    }
    /** Canonical hash of the detached, validated body; changing request whitespace cannot change identity. */
    public static String contentHash(Object raw){return AggregationSupport.manifestHash(batch(raw));}
}

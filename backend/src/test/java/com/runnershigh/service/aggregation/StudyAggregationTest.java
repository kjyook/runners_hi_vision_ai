package com.runnershigh.service.aggregation;

import com.runnershigh.service.observations.ObservationFailure;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Actual preserved TypeScript oracle, not expected values reconstructed from the Java implementation. */
class StudyAggregationTest {
    static Map<String,Object> corpus()throws Exception{return object(json(Files.readString(Path.of("src/test/resources/aggregation-golden.json"))));}
    static Object invoke(String kind,List<?> args){return switch(kind){
        case "aggregate"->StudyAggregator.aggregate(args.get(0));
        case "validate"->AggregationInput.validate(args.get(0));
        case "prepare"->AggregationPreparation.prepare(object(args.get(0)),(String)args.get(1));
        case "episodes"->AggregationEpisodes.analyze(object(args.get(0)));
        case "metrics"->AggregationMetrics.aggregate(object(args.get(0)),object(args.get(1)));
        case "period"->{try{yield map("ok",true,"value",StudyReadModels.period(args.get(0)));}catch(ObservationFailure invalid){yield map("ok",false,"issues",invalid.issues());}}
        case "roster"->StudyReadModels.roster(args.get(0),args.get(1));
        case "replay"->StudySessionReplay.replay(args.get(0),args.get(1));
        case "focus"->StudyReadModels.focus(args.get(0));
        case "canonical"->canonical(args.get(0));
        case "manifest"->manifestHash(args.get(0));
        default->throw new IllegalArgumentException("unsupported_oracle_kind");};}
    static String difference(Object expected,Object actual,String path){
        if(Objects.equals(expected,actual))return null;
        if(expected instanceof Map<?,?> a&&actual instanceof Map<?,?> b){if(!a.keySet().equals(b.keySet()))return path+" keys "+a.keySet()+" / "+b.keySet();for(Object k:a.keySet()){String found=difference(a.get(k),b.get(k),path+"."+k);if(found!=null)return found;}}
        else if(expected instanceof List<?> a&&actual instanceof List<?> b){if(a.size()!=b.size())return path+" list-size "+a.size()+" / "+b.size();for(int i=0;i<a.size();i++){String found=difference(a.get(i),b.get(i),path+"["+i+"]");if(found!=null)return found;}}
        return path+" expected="+String.valueOf(expected)+" actual="+String.valueOf(actual);
    }
    @Test void allActualTypescriptGoldenCasesAgree()throws Exception {
        var cases=records(corpus().get("cases"));assertEquals(239,cases.size());var failures=new ArrayList<String>();
        for(var c:cases){try{Object actual=invoke((String)c.get("kind"),(List<?>)c.get("args"));if(c.containsKey("throws")){failures.add(c.get("name")+" expected exception but returned");continue;}String difference=difference(freeze(c.get("expected")),freeze(actual),"result");if(difference!=null)failures.add(c.get("name")+" "+c.get("kind")+" "+difference);}
            catch(RuntimeException failure){if(!c.containsKey("throws"))failures.add(c.get("name")+" unexpected "+failure.getClass().getSimpleName()+":"+failure.getMessage());else if(!Objects.equals(object(c.get("throws")).get("message"),failure.getMessage()))failures.add(c.get("name")+" exception message "+failure.getMessage());}}
        assertTrue(failures.isEmpty(),()->String.join("\n",failures.stream().map(s->s.length()>2000?s.substring(0,2000):s).limit(20).toList()));
    }
    @Test void canonicalNumbersAndIdentityOrderingFollowActualNodeSemantics(){
        assertEquals("1e-7",canonical(0.0000001));assertEquals("1e+21",canonical(1e21));assertEquals("0",canonical(-0.0));assertEquals("0.000001",canonical(0.000001));assertEquals("{\"a\":1,\"b\":2}",canonical(map("b",2,"a",1.0)));
        var ids=new ArrayList<>(List.of("A_","a-","a_","ab","aB","Ab","A-b","a_B"));ids.sort(AggregationSupport::localeCompare);assertEquals(List.of("a_","A_","a_B","a-","A-b","ab","aB","Ab"),ids);
        var refs=new ArrayList<>(List.of("[\"a\",\"0\"]","[\"a_b\",\"0\"]","[\"a-b\",\"0\"]"));refs.sort(AggregationSupport::localeCompare);assertEquals(List.of("[\"a_b\",\"0\"]","[\"a-b\",\"0\"]","[\"a\",\"0\"]"),refs);
    }
    @Test void validatedInputAndOutputDoNotRetainCallerAliases()throws Exception {
        var c=records(corpus().get("cases")).stream().filter(v->v.get("kind").equals("aggregate")&&Objects.equals(object(v.get("expected")).get("status"),"available")).findFirst().orElseThrow();
        var raw=object(json(encode(((List<?>)c.get("args")).get(0))));var checked=AggregationInput.validate(raw);assertEquals(true,checked.get("ok"));var detached=object(checked.get("value"));var output=StudyAggregator.aggregate(raw);
        object(raw.get("policy")).put("version","later_mutation");assertNotEquals("later_mutation",object(detached.get("policy")).get("version"));assertThrows(UnsupportedOperationException.class,()->detached.put("secret","private"));assertThrows(UnsupportedOperationException.class,()->output.put("status","forged"));
    }
    @Test void nonJsonAndCyclesFailWithoutLeakingPrivateValues()throws Exception {
        var c=records(corpus().get("cases")).stream().filter(v->v.get("kind").equals("aggregate")&&Objects.equals(object(v.get("expected")).get("status"),"available")).findFirst().orElseThrow();
        var raw=object(json(encode(((List<?>)c.get("args")).get(0))));var cycle=new LinkedHashMap<String,Object>();cycle.put("private_path",cycle);raw.put("rosterPages",List.of(cycle));var result=StudyAggregator.aggregate(raw);assertEquals("invalid_input",result.get("status"));assertFalse(result.toString().contains("private_path"));
        assertThrows(IllegalArgumentException.class,()->snapshot(cycle));assertThrows(RuntimeException.class,()->snapshot(new Object()));assertThrows(IllegalArgumentException.class,()->StudyReadModels.ratio(1,0));assertNull(StudyReadModels.ratio(0,0).get("value"));
    }
    @Test void actualNodeNumericAndFullAggregationHashRegressionsAgree()throws Exception {
        var cases=records(object(json(Files.readString(Path.of("src/test/resources/aggregation-numeric-golden.json")))).get("cases"));assertEquals(28,cases.size());
        for(var c:cases){Object actual=invoke((String)c.get("kind"),(List<?>)c.get("args"));String diff=difference(freeze(c.get("expected")),freeze(actual),"result");assertNull(diff,()->c.get("name")+" "+diff);}
        assertEquals("5e-324",canonical(Double.MIN_VALUE));assertEquals("1e-323",canonical(2*Double.MIN_VALUE));
    }

}

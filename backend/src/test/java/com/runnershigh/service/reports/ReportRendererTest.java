package com.runnershigh.service.reports;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Actual preserved TypeScript outputs and explicit structured-trace checks, no model verdicts. */
class ReportRendererTest {
    static List<Map<String,Object>> cases()throws Exception{return records(object(json(Files.readString(Path.of("src/test/resources/report-golden.json")))).get("cases"));}
    static String diff(Object a,Object b,String path){if(Objects.equals(a,b))return null;if(a instanceof Map<?,?> x&&b instanceof Map<?,?> y){if(!x.keySet().equals(y.keySet()))return path+" keys "+x.keySet()+" / "+y.keySet();for(Object key:x.keySet()){String found=diff(x.get(key),y.get(key),path+"."+key);if(found!=null)return found;}}else if(a instanceof List<?> x&&b instanceof List<?> y){if(x.size()!=y.size())return path+" list size "+x.size()+" / "+y.size();for(int i=0;i<x.size();i++){String found=diff(x.get(i),y.get(i),path+"["+i+"]");if(found!=null)return found;}}return path+" expected "+a+" actual "+b;}
    static Map<String,Object> renderCase(Map<String,Object> c){var args=(List<?>)c.get("args");return ReportRenderer.render(object(args.get(0)),object(args.get(1)));}
    @Test void allActualTypeScriptRenderAndScheduleOutputsAgree()throws Exception {
        var all=cases();assertEquals(101,all.size());var failures=new ArrayList<String>();
        for(var c:all){try{var args=(List<?>)c.get("args");Object actual=c.get("kind").equals("render")?renderCase(c):ReportSchedule.plan(args.get(0),args.get(1),args.get(2));if(c.containsKey("throws")){failures.add(c.get("name")+" expected throw");continue;}String found=diff(freeze(c.get("expected")),freeze(actual),"result");if(found!=null)failures.add(c.get("name")+" "+found);}catch(RuntimeException failed){if(!c.containsKey("throws")||!Objects.equals(failed.getMessage(),object(c.get("throws")).get("message")))failures.add(c.get("name")+" unexpected "+failed);}}
        assertTrue(failures.isEmpty(),()->String.join("\n",failures.stream().map(s->s.length()>1500?s.substring(0,1500):s).limit(20).toList()));
    }
    private static Object resolve(Object root,String path){
        var tokens=Pattern.compile("([A-Za-z][A-Za-z0-9_]*)(?:\\[([A-Za-z][A-Za-z0-9_]*)=(\"(?:[^\"\\\\]|\\\\.)*\")\\])?").matcher(path);Object value=root;int through=0;
        while(tokens.find()){assertEquals(through,tokens.start());assertTrue(object(value).containsKey(tokens.group(1)),path);value=object(value).get(tokens.group(1));if(tokens.group(2)!=null){Object expected=json(tokens.group(3));var matches=records(value).stream().filter(row->Objects.equals(row.get(tokens.group(2)),expected)).toList();assertEquals(1,matches.size(),path);value=matches.getFirst();}through=tokens.end();if(through<path.length()){assertEquals('.',path.charAt(through));through++;tokens.region(through,path.length());}}
        assertEquals(path.length(),through,path);return value;
    }
    @Test void everySentenceFactPathResolvesInsideCompleteStoredDocument()throws Exception {
        for(var c:cases())if(c.get("kind").equals("render")&&!c.containsKey("throws")){
            var aggregate=object(((List<?>)c.get("args")).getFirst());var content=renderCase(c);var stored=map("facts",aggregate.get("facts"),"content",content);
            for(var line:records(content.get("sentences"))){assertTrue(((List<?>)line.get("factPaths")).size()+((List<?>)line.get("findingIds")).size()+((List<?>)line.get("episodeIds")).size()>0);for(String path:strings(line.get("factPaths")))resolve(stored,path);}
        }
    }
    @Test void outputIsDetachedAndDoesNotMutateOrBorrowCallerCollections()throws Exception {
        var c=cases().stream().filter(v->v.get("kind").equals("render")&&!v.containsKey("throws")).findFirst().orElseThrow();var args=(List<?>)json(encode(c.get("args")));var aggregate=object(args.get(0));String before=canonical(aggregate);var result=ReportRenderer.render(aggregate,object(args.get(1)));assertEquals(before,canonical(aggregate));String rendered=canonical(result);object(aggregate.get("facts")).put("quality","forged");assertEquals(rendered,canonical(result));assertThrows(UnsupportedOperationException.class,()->result.put("summary","forged"));
    }
    @Test void unsupportedPeriodContextCannotInventTimelineRanges()throws Exception {
        var c=cases().stream().filter(v->v.get("kind").equals("render")&&!v.containsKey("throws")).findFirst().orElseThrow();var aggregate=object(((List<?>)c.get("args")).get(0));for(Object value:List.of(0,-1,0.5,MAX))assertEquals("invalid_report_period_context",assertThrows(IllegalArgumentException.class,()->ReportRenderer.render(aggregate,map("periodMinutes",value))).getMessage());
    }
    @Test void lowFocusAndHeadDirectionDoNotCreateSleepOrMoralVerdicts()throws Exception {
        for(var c:cases())if(c.get("kind").equals("render")&&!c.containsKey("throws")){var rendered=renderCase(c);String text=String.join("\n",records(rendered.get("sentences")).stream().map(v->(String)v.get("text")).toList());assertFalse(text.contains("불성실"));assertFalse(text.contains("분 수면"));assertFalse(text.contains("평소"));assertFalse(text.contains("공부하지"));}
    }
}

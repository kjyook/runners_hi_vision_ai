package com.runnershigh.service.observations;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Pure fixture transaction only. These tests do not prove real login, registration or persistence. */
class ObservationIntakeKernelTest {
    static Map<String,Object> fixture() throws Exception {
        try(var input=ObservationIntakeKernelTest.class.getResourceAsStream("/observation-golden.json")){
            assertNotNull(input);return object(json(new String(input.readAllBytes(),StandardCharsets.UTF_8)));
        }
    }
    static class Memory implements ObservationTransaction {
        String account,now;int writes;Integer failAfter;
        boolean commandEvent,commandSession;
        LinkedHashMap<String,Map<String,Object>> captures=new LinkedHashMap<>(),observations=new LinkedHashMap<>(),events=new LinkedHashMap<>();
        LinkedHashMap<String,String> aliases=new LinkedHashMap<>();
        Memory fork(){var m=new Memory();m.account=account;m.now=now;m.captures.putAll(captures);m.observations.putAll(observations);m.events.putAll(events);m.aliases.putAll(aliases);m.commandEvent=commandEvent;m.commandSession=commandSession;return m;}
        void write(){if(failAfter!=null&&++writes>=failAfter)throw new IllegalStateException("Injected fixture write failure");}
        public String accountId(){return account;}
        public String receivedAt(){return now;}
        public Map<String,Object> getCapture(String id){return captures.get(id);}
        public void putCapture(Map<String,Object> r){captures.put((String)object(r.get("submission")).get("captureId"),copy(r));write();}
        public Map<String,Object> getObservation(String id){return observations.get(aliases.getOrDefault(id,id));}
        public Map<String,Object> getObservationRevision(String id,long revision){return observations.values().stream().filter(o->{var s=object(object(o.get("revision")).get("submission"));return Objects.equals(s.get("captureId"),id)&&countValue(s.get("analysisRevision"))==revision;}).findFirst().orElse(null);}
        public List<Map<String,Object>> listCaptureObservations(String id){return observations.values().stream().filter(o->Objects.equals(object(object(o.get("revision")).get("submission")).get("captureId"),id)).toList();}
        public void putObservation(Map<String,Object> r){observations.put((String)object(object(r.get("revision")).get("submission")).get("observationId"),copy(r));write();}
        public void putObservationAlias(String id,String canonical){aliases.put(id,canonical);write();}
        static String eventKey(String id,long revision){return encode(List.of(id,revision));}
        public Map<String,Object> getSessionEvent(String id,long revision){return events.get(eventKey(id,revision));}
        public List<Map<String,Object>> listEventRevisions(String id){return events.values().stream().filter(e->Objects.equals(e.get("eventId"),id)).toList();}
        public List<Map<String,Object>> listSessionEvents(String id){return events.values().stream().filter(e->Objects.equals(e.get("sessionId"),id)).toList();}
        public void putSessionEvent(Map<String,Object> r){events.put(eventKey((String)r.get("eventId"),countValue(r.get("eventRevision"))),copy(r));write();}
        public boolean isCommandOwnedEvent(String id){return commandEvent;}
        public boolean isCommandOwnedSession(String id){return commandSession;}
        static List<Object> entries(Map<String,?> map){return map.entrySet().stream().map(e->(Object)List.of(e.getKey(),e.getValue())).toList();}
        Map<String,Object> snapshot(){return map("captures",entries(captures),"observations",entries(observations),"aliases",entries(aliases),"events",entries(events));}
    }
    static class FixtureAssessments implements ObservationAssessments {
        Object compatibility;
        FixtureAssessments(Object value){compatibility=value;}
        public Object assessCapture(Map<String,Object> s,Map<String,Object> context){return map("scope",pick(s,"facilityId","studentId","deviceId"),"captureId",s.get("captureId"),"capturedAt",s.get("capturedAt"),"sessionId",s.get("sessionId"),"associationStatus",s.get("sessionId")==null?"outside_session":"matched","assignmentRevision",s.get("sessionId")==null?null:"assignment-fixture-v1","timeTrust","unverified");}
        public Object assessSessionEvent(Map<String,Object> s,Map<String,Object> context){return map("scope",pick(s,"facilityId","studentId","deviceId"),"eventId",s.get("eventId"),"sessionId",s.get("sessionId"),"occurredAt",s.get("occurredAt"),"timeTrust","unverified");}
        public Object assessCompatibility(Map<String,Object> s){return compatibility;}
    }
    static Map<String,Object> call(ObservationIntakeKernel kernel,String kind,Object input,Memory tx){return switch(kind){case "capture"->kernel.ingestCapture(input,tx);case "observation"->kernel.ingestObservation(input,tx);case "event"->kernel.ingestSessionEvent(input,tx);default->throw new IllegalArgumentException(kind);};}
    @Test void originalTypescriptEightTracesAndThirtySixSteps() throws Exception {
        int traces=0,steps=0;
        for(Object raw:(List<?>)fixture().get("intakeCases")){
            var trace=object(raw);var memory=new Memory();traces++;
            for(Object stepRaw:(List<?>)trace.get("steps")){
                var step=object(stepRaw);String label=trace.get("name")+"/"+steps++;var state=object(step.get("fixtureState"));
                var tx=memory.fork();tx.account=(String)step.get("accountId");tx.now=(String)step.get("now");
                tx.failAfter=step.get("failAfterWrites")==null?null:((Number)step.get("failAfterWrites")).intValue();
                var kernel=new ObservationIntakeKernel(new FixtureAssessments(state.get("compatibility")));
                Map<String,Object> actual;
                // Fixture gateway reproduces only the supplied device decision; it never asserts actual authority.
                if(!Objects.equals(state.get("deviceStatus"),"verified"))actual=map("status","rejected","reason",Objects.equals(state.get("deviceStatus"),"denied")?"device_denied":"device_unverified");
                else try{
                    actual=call(kernel,(String)step.get("kind"),step.get("input"),tx);
                    if(Boolean.TRUE.equals(step.get("failBeforeCommit")))throw new IllegalStateException("Injected fixture commit failure");
                    memory=tx;
                }catch(RuntimeException failure){actual=map("status","retryable_error","reason","dependency_failure");}
                assertEquals(freeze(step.get("expected")),actual,label+" result");
                assertEquals(freeze(step.get("expectedRepositorySnapshot")),memory.snapshot(),label+" committed state");
            }
        }
        assertEquals(8,traces);assertEquals(36,steps);
    }
    static Map<String,Object> firstInput(String kind) throws Exception {
        for(Object raw:(List<?>)fixture().get("intakeCases"))for(Object step:(List<?>)object(raw).get("steps"))if(Objects.equals(object(step).get("kind"),kind))return copy(object(step).get("input"));
        throw new IllegalStateException();
    }
    static Memory context(){var tx=new Memory();tx.account="student-account-a";tx.now="2026-11-03T03:00:00.000Z";return tx;}
    @Test void serverCommandEventAndSessionCannotBeForkedButExactReplayIsAllowed() throws Exception {
        var kernel=new ObservationIntakeKernel(new FixtureAssessments("unverified"));var event=firstInput("event");
        var tx=context();assertEquals("accepted",kernel.ingestSessionEvent(event,tx).get("status"));
        tx.commandEvent=true;tx.commandSession=true;var before=tx.snapshot();
        assertEquals("duplicate",kernel.ingestSessionEvent(event,tx).get("status"));
        var revision=new LinkedHashMap<>(event);revision.put("eventRevision",2);
        assertEquals(map("status","conflict","reason","identity_conflict"),kernel.ingestSessionEvent(revision,tx));
        var sibling=new LinkedHashMap<>(event);sibling.put("eventId","new-event");sibling.put("sequence",2);
        tx.commandEvent=false;
        assertEquals(map("status","conflict","reason","identity_conflict"),kernel.ingestSessionEvent(sibling,tx));
        assertEquals(before,tx.snapshot());
        tx.commandEvent=true;tx.commandSession=false;
        assertEquals(map("status","conflict","reason","identity_conflict"),kernel.ingestSessionEvent(revision,tx));
    }
    @Test void malformedProviderAndRepositoryResponsesEscapeForRollback() throws Exception {
        var envelope=firstInput("observation");var tx=context();
        assertThrows(IllegalStateException.class,()->new ObservationIntakeKernel(new FixtureAssessments(null)).ingestObservation(envelope,tx));
        assertEquals(map("captures",List.of(),"observations",List.of(),"aliases",List.of(),"events",List.of()),tx.snapshot());
        var badTx=new Memory(){@Override public Map<String,Object> getCapture(String id){return map("submission",map());}};badTx.account=tx.account;badTx.now=tx.now;
        assertThrows(ObservationFailure.class,()->new ObservationIntakeKernel(new FixtureAssessments("compatible")).ingestCapture(firstInput("capture"),badTx));
        assertThrows(NullPointerException.class,()->new ObservationIntakeKernel(null));
    }
}

package com.runnershigh.service.reports;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Original TypeScript port scripts plus actual Java engine/memory-transaction tests. No DB or server. */
class ReportPublicationEngineTest {
    static Map<String,Object> golden()throws Exception{return object(json(Files.readString(Path.of("src/test/resources/report-publication-golden.json"))));}
    static String diff(Object expected,Object actual,String path){if(Objects.equals(expected,actual))return null;if(expected instanceof Map<?,?> a&&actual instanceof Map<?,?> b){if(!a.keySet().equals(b.keySet()))return path+" keys "+a.keySet()+" / "+b.keySet();for(Object k:a.keySet()){String d=diff(a.get(k),b.get(k),path+"."+k);if(d!=null)return d;}}else if(expected instanceof List<?> a&&actual instanceof List<?> b){if(a.size()!=b.size())return path+" size "+a.size()+" / "+b.size();for(int i=0;i<a.size();i++){String d=diff(a.get(i),b.get(i),path+"["+i+"]");if(d!=null)return d;}}return path+" expected="+expected+" actual="+actual;}
    static void same(Object expected,Object actual){String d=diff(freeze(expected),freeze(actual),"value");assertNull(d,()->d==null?"":d.substring(0,Math.min(1800,d.length())));}
    static final class Script {
        final List<Map<String,Object>> events;int index;
        Script(Object events){this.events=records(events);}
        synchronized Map<String,Object> take(String name,Object args){assertTrue(index<events.size(),"unexpected port "+name);var event=events.get(index++);assertEquals(name,event.get("name"),"port order");same(event.get("args"),args);return event;}
        Object response(Map<String,Object> event){if(event.containsKey("throws")||!event.containsKey("result"))throw new IllegalStateException("scripted_dependency_failure");return snapshot(event.get("result"));}
        Object call(String name,Object...args){return response(take(name,Arrays.asList(args)));}
        void done(){assertEquals(events.size(),index,"unconsumed ports");}
    }
    static final class ScriptRepository implements ReportPublicationRepository {
        final Script script;final String facility,date;
        ScriptRepository(Script script,String facility,String date){this.script=script;this.facility=facility;this.date=date;}
        public Map<String,Object> getLatest(String f,String d){Object result=script.call("getLatest",f,d);return result==null?null:object(result);}
        public Map<String,Object> getRevision(String f,String d,long revision){Object result=script.call("getRevision",f,d,revision);return result==null?null:object(result);}
        // Original TypeScript traces predate durable day-state metadata.
        public void recordRosterUnavailable(String f,String d,String policyHash){assertEquals(facility,f);assertEquals(date,d);assertTrue(hash(policyHash));}
        public List<Map<String,Object>> listPendingEvidence(String f,String d){return records(script.call("listPendingEvidence",f,d));}
        public List<Map<String,Object>> listPendingEvidenceSelections(String f,String d){return records(script.call("listPendingEvidenceSelections",f,d));}
        public void recordEvidenceDispatch(String f,String d,List<Map<String,Object>> records){assertEquals(facility,f);assertEquals(date,d);script.call("recordEvidenceDispatch",records);}
        public <T>T transaction(String f,String d,Function<Transaction,T>operation){var event=script.take("transaction",List.of(f,d));var children=new Script(event.get("children"));var tx=new Transaction(){
            Map<String,Object> read(String name,Object...args){Object result=children.call(name,args);return result==null?null:object(result);}
            public Map<String,Object> getLatest(){return read("getLatest");}public Map<String,Object> getSlot(String slot){return read("getSlot",slot);}public Map<String,Object> getRevision(long revision){return read("getRevision",revision);}
            public void putBundle(Map<String,Object> bundle,List<Map<String,Object>> intents){children.call("putBundle",bundle,intents);}public void putSlot(Map<String,Object> slot){children.call("putSlot",slot);}public Map<String,Object> getEvidenceSelection(String id){return read("getEvidenceSelection",id);}public void putEvidenceSelection(Map<String,Object> state){children.call("putEvidenceSelection",state);}public void putEvidenceIntent(Map<String,Object> intent){children.call("putEvidenceIntent",intent);}
        };
            final T result;try{result=operation.apply(tx);}catch(RuntimeException failed){children.done();assertTrue(event.containsKey("throws"),"unexpected transaction exception "+failed);throw failed;}children.done();if(event.containsKey("throws"))throw new IllegalStateException("scripted_commit_failure");assertEquals(true,event.get("committed"));return result;
        }
    }
    @Test void allOriginalTypescriptPublicationAndDispatchTracesAgree()throws Exception {
        var cases=records(golden().get("cases"));assertEquals(82,cases.size());var errors=new ArrayList<String>();
        for(var c:cases)try(var calls=new ReportEvidenceCalls(1)){
            var args=(List<?>)c.get("args");String facility,date;if(c.get("kind").equals("run")){var period=object(object(object(args.getFirst()).get("schedule")).get("period"));facility=(String)period.get("facilityId");date=(String)period.get("serviceDate");}else{facility=(String)args.get(0);date=(String)args.get(1);}
            var script=new Script(c.get("events"));var clock=new Clock(){public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId ignored){return this;}public Instant instant(){return Instant.parse((String)script.call("clock"));}};
            var evidence=new ReportPublicationEngine.Evidence(){public Object resolveMetadata(List<Map<String,Object>> values,ReportEvidenceCalls.Cancellation token){return script.call("metadata",values);}public Object dispatch(List<Map<String,Object>> values,ReportEvidenceCalls.Cancellation token){return script.call("dispatch",values);}};
            var engine=new ReportPublicationEngine(new ReportPublicationEngine.Ports(clock,query->script.call("input",query),new ScriptRepository(script,facility,date),evidence),calls);
            Object result=c.get("kind").equals("run")?engine.run(args.get(0)):engine.dispatchPending(facility,date,((Number)args.get(2)).longValue(),args.size()<4||Boolean.TRUE.equals(args.get(3)));script.done();same(c.get("expected"),result);
        }catch(RuntimeException|AssertionError failed){errors.add(c.get("name")+": "+failed.getClass().getSimpleName()+" "+failed.getMessage());}
        assertTrue(errors.isEmpty(),()->String.join("\n",errors.stream().limit(20).toList()));
    }
    static class Memory implements ReportPublicationRepository {
        Map<String,Map<String,Object>> bundles=new LinkedHashMap<>(),slots=new LinkedHashMap<>(),intents=new LinkedHashMap<>(),work=new LinkedHashMap<>();int failWrite=-1;boolean failCommit,failDispatch,inside;
        static String key(Object...values){return canonical(Arrays.asList(values));}
        Map<String,Object> latest(Map<String,Map<String,Object>> values,String f,String d){return values.values().stream().filter(v->{var p=object(object(object(v.get("facility")).get("roster")).get("period"));return Objects.equals(p.get("facilityId"),f)&&Objects.equals(p.get("serviceDate"),d);}).max(Comparator.comparingLong(v->countValue(object(v.get("facility")).get("revision")))).orElse(null);}
        public synchronized Map<String,Object> getLatest(String f,String d){return latest(bundles,f,d);}public synchronized Map<String,Object> getRevision(String f,String d,long r){return bundles.get(key(f,d,r));}
        public synchronized <T>T transaction(String f,String d,Function<Transaction,T>op){assertFalse(inside);inside=true;var b=new LinkedHashMap<>(bundles);var s=new LinkedHashMap<>(slots);var i=new LinkedHashMap<>(intents);var w=new LinkedHashMap<>(work);var writes=new AtomicInteger();
            Runnable write=()->{if(failWrite>=0&&writes.incrementAndGet()>=failWrite)throw new IllegalStateException("fixture_write_failure");};
            var tx=new Transaction(){public Map<String,Object> getLatest(){return latest(b,f,d);}public Map<String,Object> getRevision(long r){return b.get(key(f,d,r));}public Map<String,Object> getSlot(String slot){return s.get(key(f,d,slot));}
                public void putBundle(Map<String,Object> bundle,List<Map<String,Object>> added){String k=key(f,d,object(bundle.get("facility")).get("revision"));assertFalse(b.containsKey(k));for(var ignored:records(bundle.get("reports")))write.run();for(var intent:added){assertFalse(i.containsKey(intent.get("intentId")));i.put((String)intent.get("intentId"),map("intent",intent,"status","pending","requestId",null,"attempts",0,"lastAttemptAt",null));write.run();}b.put(k,copy(bundle));write.run();}
                public void putSlot(Map<String,Object> slot){String k=key(f,d,slot.get("slot"));assertFalse(s.containsKey(k));s.put(k,copy(slot));write.run();}
                public Map<String,Object> getEvidenceSelection(String id){return w.get(id);}public void putEvidenceSelection(Map<String,Object> state){String id=(String)object(state.get("work")).get("workId");if(w.containsKey(id))assertEquals(w.get(id).get("work"),state.get("work"));w.put(id,copy(state));write.run();}
                public void putEvidenceIntent(Map<String,Object> intent){String id=(String)intent.get("intentId");assertFalse(i.containsKey(id));i.put(id,map("intent",intent,"status","pending","requestId",null,"attempts",0,"lastAttemptAt",null));write.run();}
            };
            try{T result=op.apply(tx);if(failCommit)throw new IllegalStateException("fixture_commit_failure");bundles=b;slots=s;intents=i;work=w;return result;}finally{inside=false;}
        }
        public synchronized void recordRosterUnavailable(String f,String d,String policyHash){}
        public synchronized List<Map<String,Object>> listPendingEvidence(String f,String d){return intents.values().stream().filter(entry->Objects.equals(entry.get("status"),"pending")).map(entry->object(entry.get("intent"))).filter(intent->Objects.equals(intent.get("facilityId"),f)&&Objects.equals(intent.get("serviceDate"),d)).toList();}
        public synchronized List<Map<String,Object>> listPendingEvidenceSelections(String f,String d){return work.values().stream().filter(state->{var wrk=object(state.get("work"));return Objects.equals(wrk.get("facilityId"),f)&&Objects.equals(wrk.get("serviceDate"),d)&&records(state.get("resolutions")).stream().anyMatch(res->res.get("status").equals("pending_metadata"));}).toList();}
        public synchronized void recordEvidenceDispatch(String f,String d,List<Map<String,Object>> records){if(failDispatch)throw new IllegalStateException("fixture_dispatch_record_failure");for(var record:records){var old=intents.get(record.get("intentId"));assertNotNull(old);var intent=object(old.get("intent"));assertEquals(f,intent.get("facilityId"));assertEquals(d,intent.get("serviceDate"));if(!Objects.equals(old.get("status"),"pending"))continue;intents.put((String)record.get("intentId"),map("intent",intent,"status",record.get("status"),"requestId",record.get("requestId"),"attempts",countValue(old.get("attempts"))+1,"lastAttemptAt",record.get("attemptedAt")));}}
    }
    static final class MutableClock extends Clock {volatile Instant at=Instant.parse("2026-11-03T13:00:00.000Z");public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId ignored){return this;}public Instant instant(){return at;}}
    static class Fixture implements AutoCloseable {
        final Memory repo=new Memory();final MutableClock clock=new MutableClock();final ReportEvidenceCalls calls=new ReportEvidenceCalls(2);final ReportPublicationEngine engine;final Map<String,Object> schedule;Map<String,Object> input;final Map<String,Object> evidencePolicy;volatile String metadataMode="valid";volatile boolean offline;final List<List<Map<String,Object>>> dispatched=Collections.synchronizedList(new ArrayList<>());
        Fixture()throws Exception{var cases=records(golden().get("cases"));var first=cases.getFirst();schedule=copy(object(((List<?>)first.get("args")).get(0)).get("schedule"));input=copy(records(first.get("events")).stream().filter(e->e.get("name").equals("input")).findFirst().orElseThrow().get("result"));evidencePolicy=copy(object(((List<?>)cases.stream().filter(c->c.get("kind").equals("run")&&object(((List<?>)c.get("args")).get(0)).get("evidencePolicy")!=null).findFirst().orElseThrow().get("args")).getFirst()).get("evidencePolicy"));
            engine=new ReportPublicationEngine(new ReportPublicationEngine.Ports(clock,query->change(input,"dataCutoff",query.get("dataCutoff")),repo,new ReportPublicationEngine.Evidence(){
                public Object resolveMetadata(List<Map<String,Object>> candidates,ReportEvidenceCalls.Cancellation token){assertFalse(repo.inside);if(metadataMode.equals("missing"))return List.of();return candidates.stream().map(candidate->map("facilityId",candidate.get("facilityId"),"studentId",candidate.get("studentId"),"captureId",metadataMode.equals("wrong_capture")?"wrong":candidate.get("captureId"),"deviceId",candidate.get("deviceId"),"evidenceId",candidate.get("evidenceId"),"contentHash",candidate.get("contentHash"),"byteSize",100,"mimeType","image/jpeg")).toList();}
                public Object dispatch(List<Map<String,Object>> intents,ReportEvidenceCalls.Cancellation token){assertFalse(repo.inside);dispatched.add(intents);if(offline)throw new IllegalStateException("offline");return intents.stream().map(intent->map("intentId",intent.get("intentId"),"status","request_registered","requestId","request-"+intent.get("intentId"))).toList();}
            }),calls);
        }
        Map<String,Object> request(String slot,Object policy){return map("schedule",schedule,"slot",slot,"evidencePolicy",policy);}Map<String,Object> run(String slot,Object policy){return engine.run(request(slot,policy));}
        public void close(){calls.close();}
    }
    static Map<String,Object> change(Map<String,Object> value,Object...fields){var m=new LinkedHashMap<>(value);for(int i=0;i<fields.length;i+=2)m.put((String)fields[i],fields[i+1]);return copy(m);}
    @Test void duplicateAndUnchangedSupplementNeverRewritePublishedBody()throws Exception {try(var f=new Fixture()){var first=f.run("first_22",null);assertEquals("published",first.get("status"));var body=first.get("bundle");assertEquals("duplicate",f.run("first_22",null).get("status"));f.clock.at=Instant.parse("2026-11-03T17:00:00.000Z");var second=f.run("supplement_02",null);assertEquals("unchanged",second.get("status"));assertEquals(body,second.get("bundle"));assertEquals(1,f.repo.bundles.size());assertEquals(2,f.repo.slots.size());assertEquals(0,f.repo.intents.size());}}
    @Test void failedAtomicPublicationLeavesNoFragmentsAndRetryPublishesOnce()throws Exception {for(boolean commit:new boolean[]{true,false})try(var f=new Fixture()){f.repo.failCommit=commit;f.repo.failWrite=commit?-1:3;assertEquals("retryable_error",f.run("first_22",f.evidencePolicy).get("status"));assertTrue(f.repo.bundles.isEmpty());assertTrue(f.repo.slots.isEmpty());assertTrue(f.repo.intents.isEmpty());assertTrue(f.repo.work.isEmpty());assertTrue(f.dispatched.isEmpty());f.repo.failCommit=false;f.repo.failWrite=-1;assertEquals("published",f.run("first_22",f.evidencePolicy).get("status"));assertEquals(1,f.repo.bundles.size());}}
    @Test void pendingMetadataCanRecoverOriginalIntentsWithoutNewRevisionOrRenewedBudget()throws Exception {try(var f=new Fixture()){f.metadataMode="missing";var first=f.run("first_22",f.evidencePolicy);assertEquals("published",first.get("status"));var body=first.get("bundle");assertTrue(f.repo.intents.isEmpty());assertFalse(f.repo.work.isEmpty());f.metadataMode="valid";f.engine.dispatchPending("facility-a","2026-11-03",1000,true);assertEquals(2,f.repo.intents.size());var ids=Set.copyOf(f.repo.intents.keySet());f.engine.dispatchPending("facility-a","2026-11-03",1000,true);assertEquals(ids,f.repo.intents.keySet());assertEquals(1,f.repo.bundles.size());assertEquals(body,f.repo.getLatest("facility-a","2026-11-03"));}}
    @Test void wrongCaptureMetadataCannotBecomeAnEvidenceIntent()throws Exception {try(var f=new Fixture()){f.metadataMode="wrong_capture";var first=f.run("first_22",f.evidencePolicy);assertEquals("published",first.get("status"));assertTrue(f.repo.intents.isEmpty());assertTrue(f.dispatched.isEmpty());assertTrue(records(object(first.get("bundle")).get("evidenceSelections")).stream().anyMatch(s->Objects.equals(s.get("status"),"metadata_unavailable")));}}
    @Test void lostDispatchAcknowledgementUsesSameIntentIdsAndNeverClaimsPhotoAcquisition()throws Exception {try(var f=new Fixture()){f.offline=true;var first=f.run("first_22",f.evidencePolicy);assertEquals("published",first.get("status"));assertFalse(f.repo.intents.isEmpty());var ids=Set.copyOf(f.repo.intents.keySet());f.offline=false;f.engine.dispatchPending("facility-a","2026-11-03",1000,true);assertEquals(ids,f.repo.intents.keySet());assertEquals(f.dispatched.get(0),f.dispatched.get(1));assertFalse(canonical(first).contains("storageStatus"));}}
    @Test void delayedFirstRecoveryKeepsSlotCutoffAndShowsRecoveredRevision()throws Exception {try(var f=new Fixture()){f.clock.at=Instant.parse("2026-11-03T17:00:00.000Z");var result=f.run("supplement_02",null);assertTrue(result.containsKey("recoveredFirst"));assertEquals("delayed_first",object(object(result.get("recoveredFirst")).get("metadata")).get("publicationKind"));assertEquals("2026-11-03T13:00:00.000Z",object(object(result.get("recoveredFirst")).get("facility")).get("dataCutoff"));assertEquals("unchanged",result.get("status"));}}
    @Test void explicitPolicyChangeRequiresCommandRatherThanSilentSupplement()throws Exception {try(var f=new Fixture()){assertEquals("published",f.run("first_22",null).get("status"));f.input=change(f.input,"policy",change(object(f.input.get("policy")),"version","different-policy"));f.clock.at=Instant.parse("2026-11-03T17:00:00.000Z");assertEquals("policy_change_requires_command",f.run("supplement_02",null).get("status"));assertEquals(1,f.repo.bundles.size());}}
    @Test void concurrentFirstRetriesPublishOneAtomicRevision()throws Exception {try(var f=new Fixture()){var executor=Executors.newFixedThreadPool(4);try{var futures=new ArrayList<Future<Map<String,Object>>>();for(int i=0;i<4;i++)futures.add(executor.submit(()->f.run("first_22",null)));int published=0;for(var future:futures){var result=future.get(5,TimeUnit.SECONDS);if(Objects.equals(result.get("status"),"published"))published++;else assertEquals("duplicate",result.get("status"));}assertEquals(1,published);assertEquals(1,f.repo.bundles.size());assertEquals(1,f.repo.slots.size());}finally{executor.shutdownNow();}}}
}

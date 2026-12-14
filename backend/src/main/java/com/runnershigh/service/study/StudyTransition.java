package com.runnershigh.service.study;

import java.util.Map;
import static com.runnershigh.service.study.StudyWire.*;

/** Pure producer transition. Authentication and the idempotency ledger belong to StudyService. */
public final class StudyTransition {
    private StudyTransition() {}
    public record Outcome(Map<String,Object> result,Map<String,Object> state,Map<String,Object> event,Map<String,Object> receipt) {
        public boolean applied() { return event!=null; }
    }
    public static Outcome decide(Map<String,Object> stateInput,Map<String,Object> commandInput,String now,Map<String,Object> priorInput,String accountId,String newSessionId,String newEventId) {
        var state=state(stateInput);var command=command(commandInput);var current=snapshot(state,now);
        if(!scope(state).equals(scope(command)))throw StudyFailure.dependency();
        if(priorInput!=null) {
            var prior=stored(priorInput);var receipt=object(prior.get("receipt"));
            if(!id(accountId).equals(prior.get("accountId"))||!command.equals(prior.get("command")))return conflict("idempotency_conflict",current);
            if(count(receipt.get("appliedRevision"),1)>count(state.get("revision"),0))throw StudyFailure.dependency();
            return new Outcome(success("duplicate",receipt,current),null,null,receipt);
        }
        return apply(state,command,now,newSessionId,newEventId);
    }
    public static Outcome apply(Map<String,Object> stateInput,Map<String,Object> commandInput,String now,String newSessionId,String newEventId) {
        var state=state(stateInput);var command=command(commandInput);var current=snapshot(state,now);
        if(!scope(state).equals(scope(command)))throw StudyFailure.dependency();
        if(!state.get("revision").equals(command.get("expectedRevision")))return conflict("revision_conflict",current);
        var old=state.get("session")==null?null:object(state.get("session"));String kind=text(command,"kind");
        if(kind.equals("start")) {
            if(old!=null&&!old.get("state").equals("ended"))return conflict("invalid_transition",current);
        } else {
            if(old==null||!old.get("sessionId").equals(command.get("sessionId")))return conflict("session_conflict",current);
            if(old.get("state").equals("ended")||(kind.equals("pause")&&!old.get("state").equals("active"))
                    ||(kind.equals("resume")&&!old.get("state").equals("paused")))return conflict("invalid_transition",current);
            if(!kind.equals("end")&&(!old.get("deviceId").equals(command.get("deviceId"))||!old.get("writerInstanceId").equals(command.get("clientInstanceId"))))return conflict("writer_conflict",current);
        }
        if(count(state.get("revision"),0)>=MAX||(old!=null&&!kind.equals("start")&&count(old.get("lastSequence"),1)>=MAX))throw StudyFailure.dependency();
        Map<String,Object> session;
        if(kind.equals("start"))session=map("sessionId",id(newSessionId),"deviceId",command.get("deviceId"),"writerInstanceId",command.get("clientInstanceId"),"state","active","lastSequence",1L,"startedAt",now,"updatedAt",now,"endedAt",null);
        else session=map("sessionId",old.get("sessionId"),"deviceId",old.get("deviceId"),"writerInstanceId",old.get("writerInstanceId"),"state",kind.equals("pause")?"paused":kind.equals("resume")?"active":"ended","lastSequence",count(old.get("lastSequence"),1)+1,"startedAt",old.get("startedAt"),"updatedAt",now,"endedAt",kind.equals("end")?now:null);
        var next=state(map("schemaVersion",1L,"facilityId",state.get("facilityId"),"studentId",state.get("studentId"),"revision",count(state.get("revision"),0)+1,"session",session));
        var event=event(map("schemaVersion",1L,"eventId",id(newEventId),"sessionId",session.get("sessionId"),"facilityId",state.get("facilityId"),"studentId",state.get("studentId"),"deviceId",session.get("deviceId"),"sequence",session.get("lastSequence"),"eventRevision",1L,"kind",kind,"occurredAt",now,"receivedAt",now,"reason",map("origin","manual","code","student_command"),"clockSyncId","server-study-command","clockUncertaintyMs",0L,"timeTrust","verified"));
        var receipt=receipt(map("commandId",command.get("commandId"),"appliedRevision",next.get("revision"),"sessionId",session.get("sessionId"),"eventId",event.get("eventId")));
        return new Outcome(success("applied",receipt,snapshot(next,now)),next,event,receipt);
    }
    public static Map<String,Object> success(String status,Map<String,Object> receipt,Map<String,Object> snapshot) {
        return map("status",status,"commandId",receipt.get("commandId"),"appliedRevision",receipt.get("appliedRevision"),"sessionId",receipt.get("sessionId"),"eventId",receipt.get("eventId"),"snapshot",snapshot);
    }
    private static Outcome conflict(String reason,Map<String,Object> snapshot) { return new Outcome(map("status","conflict","reason",reason,"snapshot",snapshot),null,null,null); }
    /** Reconstruct every historical command-owned event, including ended sessions. */
    public static Map<String,Object> reconstruct(Map<String,Object> previous,Map<String,Object> storedInput,Map<String,Object> eventInput) {
        try {
            var stored=stored(storedInput);var command=object(stored.get("command"));var receipt=object(stored.get("receipt"));var event=event(eventInput);
            var base=previous==null?initial(command):previous;
            var expected=apply(base,command,text(event,"occurredAt"),text(receipt,"sessionId"),text(receipt,"eventId"));
            if(!expected.applied()||!expected.receipt().equals(receipt)||!expected.event().equals(event))throw StudyFailure.dependency();
            return expected.state();
        } catch(RuntimeException failure) { throw StudyFailure.dependency(); }
    }
}

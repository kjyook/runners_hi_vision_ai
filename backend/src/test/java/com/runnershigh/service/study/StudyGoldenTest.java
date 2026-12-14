package com.runnershigh.service.study;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.study.StudyWire.*;

/** Expected values come from the existing TypeScript service, never from Java output. */
class StudyGoldenTest {
    private static Map<String,Object> fixture;
    @BeforeAll static void load() throws Exception {
        try(var input=StudyGoldenTest.class.getResourceAsStream("/study-golden.json")) {
            assertNotNull(input);fixture=object(json(new String(input.readAllBytes(),StandardCharsets.UTF_8)));
        }
    }
    static void same(Object expected,Object actual) { assertEquals(json(encode(expected)),json(encode(actual))); }
    @TestFactory Stream<DynamicTest> transitionAndIdempotencyGolden() {
        var all=new ArrayList<Map<String,Object>>();for(String group:List.of("cases","serviceCases"))for(Object value:(List<?>)fixture.get(group))all.add(object(value));
        return all.stream().map(c->DynamicTest.dynamicTest(text(c,"name"),()->{
            StudyTransition.Outcome outcome=null;Map<String,Object> actual;
            try {
                var prior=c.get("prior")==null?null:object(c.get("prior"));
                outcome=StudyTransition.decide(state(c.get("initialState")),command(c.get("command")),text(c,"now"),prior,"student-account-a",text(c,"sessionId"),text(c,"eventId"));actual=outcome.result();
            }catch(StudyFailure failure){actual=failure(failure.getMessage());}
            same(c.get("expected"),actual);
            same(c.get("expectedState"),outcome!=null&&outcome.applied()?outcome.state():c.get("initialState"));
            same(c.get("expectedEvents"),outcome!=null&&outcome.applied()?List.of(outcome.event()):List.of());
        }));
    }
    @TestFactory Stream<DynamicTest> wireGolden() {
        return ((List<?>)fixture.get("wireCases")).stream().map(StudyWire::object).map(c->DynamicTest.dynamicTest(text(c,"name"),()->{
            boolean accepted;
            try {
                Object value=json(text(c,"rawJson"));
                switch(text(c,"kind")) {
                    case "query"->query(value);case "command"->command(value);case "state"->state(value);case "snapshot"->snapshot(value);case "event"->event(value);default->throw new AssertionError("unknown fixture kind");
                }
                accepted=true;
            }catch(StudyFailure expected){accepted=false;}
            assertEquals(c.get("expectedOk"),accepted);
        }));
    }
    @Test void valuesAreDeeplyDetachedAndImmutable() {
        var original=new LinkedHashMap<String,Object>(object(((List<?>)fixture.get("cases")).getFirst()));var input=new LinkedHashMap<>(object(original.get("command")));var value=command(input);input.put("studentId","changed");
        assertEquals("student-a",value.get("studentId"));assertThrows(UnsupportedOperationException.class,()->value.put("deviceId","other"));
        var outcome=StudyTransition.apply(state(original.get("initialState")),value,text(original,"now"),text(original,"sessionId"),text(original,"eventId"));
        assertThrows(UnsupportedOperationException.class,()->object(outcome.state().get("session")).put("state","ended"));
    }
    @Test void serverEventHistoryChecksEveryProducerField() {
        var c=object(((List<?>)fixture.get("cases")).getFirst());var outcome=StudyTransition.apply(state(c.get("initialState")),command(c.get("command")),text(c,"now"),text(c,"sessionId"),text(c,"eventId"));
        var stored=stored(map("accountId","student-account-a","command",command(c.get("command")),"receipt",outcome.receipt()));
        same(outcome.state(),StudyTransition.reconstruct(null,stored,outcome.event()));
        var tampered=new LinkedHashMap<>(outcome.event());tampered.put("reason",map("origin","automatic","code","other"));assertThrows(StudyFailure.class,()->StudyTransition.reconstruct(null,stored,tampered));
    }
    @Test void matchingPriorCannotBypassStateScopeValidation() {
        var fixture=object(((List<?>)StudyGoldenTest.fixture.get("serviceCases")).getFirst());var foreign=new LinkedHashMap<>(state(fixture.get("initialState")));foreign.put("studentId","other");
        var failure=assertThrows(StudyFailure.class,()->StudyTransition.decide(state(foreign),command(fixture.get("command")),text(fixture,"now"),object(fixture.get("prior")),"student-account-a",text(fixture,"sessionId"),text(fixture,"eventId")));
        assertEquals("dependency_failure",failure.getMessage());
    }
}

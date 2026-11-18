package com.runnershigh.service.access;

import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;

class ConcurrentObservationAuthorizationTest {
    final ConcurrentObservationAuthorization authorization=new ConcurrentObservationAuthorization(new JdbcTemplate(),new ConcurrentObservationAuthorization.Limits(128,512,129));
    @TestFactory Stream<DynamicTest> preservesThirtySixApprovedObservationDecisionsWithoutTeacherAssignmentAuthority(){
        var cases=GoldenFixture.CASES.stream().filter(c->"observation.write".equals(c.request().action())&&c.request().studentId()!=null).toList();assertEquals(36,cases.size());
        return cases.stream().map(c->DynamicTest.dynamicTest(c.name(),()->{var full=GoldenFixture.snapshot(c);var selected=new AccessSnapshot(full.directoryVersion(),full.accountId(),full.accountStatus(),full.facilityId(),full.facilityStatus(),full.facilityName(),full.students(),full.memberships(),List.of());var expected=AccessPolicy.decide(full,c.request().action(),c.request().facilityId(),c.request().studentId(),Instant.parse(c.now()));var actual=authorization.decide(selected,c.request().facilityId(),c.request().studentId(),Instant.parse(c.now()));assertEquals(expected,actual);if(actual instanceof AccessDecision.Allowed allowed){var scope=assertInstanceOf(AccessDecision.StudentsScope.class,allowed.scope());assertEquals(List.of(c.request().studentId()),scope.studentIds());}}));
    }
    @Test void sameAccountHistoricalOtherStudentAndOtherAccountSameStudentAmbiguityFailClosed(){
        var from=Instant.parse("2026-11-01T00:00:00Z");var one=new AccessSnapshot.Membership("m1","a","student","s1",from,null);
        for(var other:List.of(new AccessSnapshot.Membership("m2","a","student","s2",from,null),new AccessSnapshot.Membership("m3","b","student","s1",from,null))){var snapshot=new AccessSnapshot("directory-v1","a","active","f","active","Facility",List.of(new AccessSnapshot.Student("s1","active"),new AccessSnapshot.Student("s2","active")),List.of(one,other),List.of());assertThrows(IllegalArgumentException.class,()->AccessPolicy.validateSnapshot(snapshot));assertThrows(DataIntegrityViolationException.class,()->authorization.decide(snapshot,"f","s1",from));}
    }
    @Test void historicalReferenceAndMalformedSelectedRowsFailClosed(){var now=Instant.parse("2026-11-18T00:00:00Z");var missing=new AccessSnapshot("directory-v1","a","active","f","active","Facility",List.of(new AccessSnapshot.Student("s1","active")),List.of(new AccessSnapshot.Membership("m","a","student","missing-historical-student",now.minusSeconds(3600),now.minusSeconds(60))),List.of());assertThrows(DataIntegrityViolationException.class,()->authorization.decide(missing,"f","s1",now));var badStatus=new AccessSnapshot("directory-v1","a","active","f","active","Facility",List.of(new AccessSnapshot.Student("s1","unexpected")),List.of(),List.of());assertThrows(DataIntegrityViolationException.class,()->authorization.decide(badStatus,"f","s1",now));}
    @Test void boundedDecisionAndTeacherGraphCannotBecomeAnAuthorizationBypass(){var now=Instant.parse("2026-11-18T00:00:00Z");var snapshot=new AccessSnapshot("directory-v1","a","active","f","active","Facility",List.of(new AccessSnapshot.Student("s1","active"),new AccessSnapshot.Student("s2","active")),List.of(new AccessSnapshot.Membership("m","a","student","s1",now.minusSeconds(60),null)),List.of());var tiny=new ConcurrentObservationAuthorization(new JdbcTemplate(),new ConcurrentObservationAuthorization.Limits(1,1,1));assertThrows(DataIntegrityViolationException.class,()->tiny.decide(snapshot,"f","s1",now));var teacherGraph=new AccessSnapshot(snapshot.directoryVersion(),snapshot.accountId(),snapshot.accountStatus(),snapshot.facilityId(),snapshot.facilityStatus(),snapshot.facilityName(),snapshot.students(),snapshot.memberships(),List.of(new AccessSnapshot.Assignment("assignment","a","s2",now.minusSeconds(60),null)));assertThrows(DataIntegrityViolationException.class,()->authorization.decide(teacherGraph,"f","s1",now));assertThrows(IllegalArgumentException.class,()->new ConcurrentObservationAuthorization.Limits(0,512,129));}
}

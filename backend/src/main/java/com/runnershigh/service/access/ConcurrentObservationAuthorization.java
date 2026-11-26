package com.runnershigh.service.access;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Internal authorization for one student's concurrent observation.write only. No principal/session
 * authentication is performed here: the caller retains the real Directory/SessionBound boundary.
 * Current rows are loaded on each call. A bounded account/student historical closure replaces a
 * facility-wide snapshot; teacher assignments cannot grant this action and are deliberately separate.
 */
final class ConcurrentObservationAuthorization {
    record Limits(int actorMemberships,int relatedMemberships,int students) {
        Limits {
            if(actorMemberships<1||relatedMemberships<actorMemberships||relatedMemberships>2048
                    ||students<1||students>2048)throw new IllegalArgumentException("invalid_observation_authority_limits");
        }
    }
    private static final String COLUMNS="membership_id,account_id,role,student_id,valid_from,valid_until";
    private static final RowMapper<AccessSnapshot.Membership> MEMBERSHIP=(row,index)->new AccessSnapshot.Membership(
            row.getString("membership_id"),row.getString("account_id"),row.getString("role"),row.getString("student_id"),time(row,"valid_from"),time(row,"valid_until"));
    private final JdbcTemplate jdbc;
    private final Limits limits;
    ConcurrentObservationAuthorization(JdbcTemplate jdbc,Limits limits){this.jdbc=Objects.requireNonNull(jdbc);this.limits=Objects.requireNonNull(limits);}
    private static DataIntegrityViolationException unavailable(){return new DataIntegrityViolationException("Authoritative identity records are unavailable");}
    private static void require(boolean valid){if(!valid)throw unavailable();}
    private static Instant time(ResultSet row,String name)throws SQLException {var value=row.getTimestamp(name,Calendar.getInstance(TimeZone.getTimeZone("UTC")));return value==null?null:value.toInstant();}
    private static String placeholders(int size){require(size>0&&size<=2048);return String.join(",",Collections.nCopies(size,"?"));}
    private static List<Object> args(String facility,Collection<String> keys,int limit){var values=new ArrayList<Object>();values.add(facility);values.addAll(keys);values.add(limit);return values;}
    private List<AccessSnapshot.Membership> forAccount(String account,String facility,int maximum){
        var rows=jdbc.query("SELECT "+COLUMNS+" FROM rhv_access_grant FORCE INDEX(ix_membership_account) WHERE grant_kind='membership' AND account_id=? AND facility_id=? LIMIT ?",MEMBERSHIP,account,facility,maximum+1);require(rows.size()<=maximum);return rows;
    }
    private List<AccessSnapshot.Membership> forAccounts(Set<String> accounts,String facility){
        if(accounts.isEmpty())return List.of();
        var rows=jdbc.query("SELECT "+COLUMNS+" FROM rhv_access_grant FORCE INDEX(ix_membership_account) WHERE grant_kind='membership' AND facility_id=? AND account_id IN ("+placeholders(accounts.size())+") LIMIT ?",MEMBERSHIP,args(facility,accounts,limits.relatedMemberships()+1).toArray());require(rows.size()<=limits.relatedMemberships());return rows;
    }
    private List<AccessSnapshot.Membership> forStudents(Set<String> students,String facility){
        if(students.isEmpty())return List.of();
        // The grant kind, facility and student index keeps the lookup bounded.
        var rows=jdbc.query("SELECT "+COLUMNS+" FROM rhv_access_grant WHERE grant_kind='membership' AND facility_id=? AND student_id IN ("+placeholders(students.size())+") LIMIT ?",MEMBERSHIP,args(facility,students,limits.relatedMemberships()+1).toArray());require(rows.size()<=limits.relatedMemberships());return rows;
    }
    private static void membership(AccessSnapshot.Membership value){
        require(AccessPolicy.validId(value.membershipId())&&AccessPolicy.validId(value.accountId())
                &&value.role()!=null&&Set.of("student","teacher","facility_admin").contains(value.role())
                &&value.validFrom()!=null&&(value.validUntil()==null||value.validFrom().isBefore(value.validUntil()))
                &&("student".equals(value.role())?AccessPolicy.validId(value.studentId()):value.studentId()==null));
    }
    private void add(Map<String,AccessSnapshot.Membership> all,List<AccessSnapshot.Membership> rows,Set<String> accounts,Set<String> students){
        for(var row:rows){membership(row);var previous=all.putIfAbsent(row.membershipId(),row);require(previous==null||previous.equals(row));accounts.add(row.accountId());if(row.studentId()!=null)students.add(row.studentId());}
        require(all.size()<=limits.relatedMemberships()&&accounts.size()<=limits.relatedMemberships()&&students.size()<=limits.students());
    }
    private List<AccessSnapshot.Membership> closure(String actor,String facility,String requested,Set<String> studentIds){
        var all=new LinkedHashMap<String,AccessSnapshot.Membership>();var accountIds=new LinkedHashSet<String>();accountIds.add(actor);studentIds.add(requested);
        var loadedAccounts=new HashSet<String>();loadedAccounts.add(actor);var loadedStudents=new HashSet<String>();
        add(all,forAccount(actor,facility,limits.actorMemberships()),accountIds,studentIds);
        while(true){
            var accountFrontier=new LinkedHashSet<>(accountIds);accountFrontier.removeAll(loadedAccounts);
            var studentFrontier=new LinkedHashSet<>(studentIds);studentFrontier.removeAll(loadedStudents);
            if(accountFrontier.isEmpty()&&studentFrontier.isEmpty())break;
            // Each key is consumed once. Each membership appears at most once per account/student index.
            loadedAccounts.addAll(accountFrontier);loadedStudents.addAll(studentFrontier);
            add(all,forAccounts(accountFrontier,facility),accountIds,studentIds);
            add(all,forStudents(studentFrontier,facility),accountIds,studentIds);
        }
        return List.copyOf(all.values());
    }
    private List<AccessSnapshot.Student> students(Set<String> ids,String facility){
        var values=new ArrayList<Object>();values.add(facility);values.addAll(ids);values.add(limits.students()+1);
        var rows=jdbc.query("SELECT student_id,status FROM rhv_student WHERE facility_id=? AND student_id IN ("+placeholders(ids.size())+") LIMIT ?",(row,index)->new AccessSnapshot.Student(row.getString(1),row.getString(2)),values.toArray());require(rows.size()<=limits.students());return rows;
    }
    /** Indexed overlap probes include every historical interval, not merely the effective-at-now rows. */
    private void noOutsideOverlap(String facility,List<AccessSnapshot.Membership> rows){
        if(rows.isEmpty())return;var values=new ArrayList<Object>();values.add(facility);rows.forEach(row->values.add(row.membershipId()));
        String anchors="anchor.facility_id=? AND anchor.membership_id IN ("+placeholders(rows.size())+")";
        String overlap=" AND (anchor.valid_until IS NULL OR other.valid_from<anchor.valid_until) AND (other.valid_until IS NULL OR anchor.valid_from<other.valid_until)";
        var accountConflict=jdbc.query("SELECT anchor.membership_id FROM rhv_access_grant anchor WHERE anchor.grant_kind='membership' AND "+anchors+" AND EXISTS(SELECT 1 FROM rhv_access_grant other FORCE INDEX(ix_membership_account) WHERE other.grant_kind='membership' AND other.account_id=anchor.account_id AND other.facility_id=anchor.facility_id AND other.role=anchor.role AND other.membership_id<>anchor.membership_id"+overlap+") LIMIT 1",(row,index)->row.getString(1),values.toArray());require(accountConflict.isEmpty());
        var studentConflict=jdbc.query("SELECT anchor.membership_id FROM rhv_access_grant anchor WHERE anchor.grant_kind='membership' AND "+anchors+" AND anchor.role='student' AND EXISTS(SELECT 1 FROM rhv_access_grant other WHERE other.grant_kind='membership' AND other.student_id=anchor.student_id AND other.facility_id=anchor.facility_id AND other.role='student' AND other.membership_id<>anchor.membership_id"+overlap+") LIMIT 1",(row,index)->row.getString(1),values.toArray());require(studentConflict.isEmpty());
    }
    /** Pure bounded decision boundary, shared with the old policy. It can never return a facility/other-student grant. */
    AccessDecision decide(AccessSnapshot selected,String facility,String student,Instant now){
        require(selected.memberships().size()<=limits.relatedMemberships()&&selected.students().size()<=limits.students()&&selected.assignments().isEmpty());
        try{
            var result=AccessPolicy.decide(selected,"observation.write",facility,student,now);
            if(result instanceof AccessDecision.Allowed allowed)require(allowed.scope() instanceof AccessDecision.StudentsScope scope&&scope.facilityId().equals(facility)&&scope.studentIds().equals(List.of(student)));
            return result;
        }catch(IllegalArgumentException invalid){throw unavailable();}
    }
    /** Package-private caller must first authenticate principal/session. IDs alone are not an external credential. */
    AccessDecision authorizeLocked(String accountId,String facilityId,String studentId,Instant now){
        if(!AccessPolicy.validRequest("observation.write",facilityId,studentId,now))return AccessDecision.deny("invalid_request");
        if(!AccessPolicy.validId(accountId))return AccessDecision.deny("unauthenticated");
        try(var boundary=new Boundary(jdbc)){
            var revision=jdbc.query("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0 FOR SHARE",(row,index)->row.getLong(1));require(revision.size()==1&&revision.getFirst()>0);
            var account=jdbc.query("SELECT status FROM rhv_account WHERE account_id=? LIMIT 2",(row,index)->row.getString(1),accountId);require(account.size()<=1);
            var facility=jdbc.query("SELECT status,display_name FROM rhv_facility WHERE facility_id=? LIMIT 2",(row,index)->new String[]{row.getString(1),row.getString(2)},facilityId);require(facility.size()<=1);
            var studentIds=new LinkedHashSet<String>();var memberships=closure(accountId,facilityId,studentId,studentIds);var students=students(studentIds,facilityId);
            var selected=new AccessSnapshot("directory-v"+revision.getFirst(),accountId,account.isEmpty()?null:account.getFirst(),facilityId,facility.isEmpty()?null:facility.getFirst()[0],facility.isEmpty()?null:facility.getFirst()[1],students,memberships,List.of());
            noOutsideOverlap(facilityId,memberships);var result=decide(selected,facilityId,studentId,now);boundary.check();return result;
        }
    }
    private static final class Presence extends DataSourceTransactionManager {Presence(DataSource source){super(source);}boolean active(){return isExistingTransaction(doGetTransaction());}}
    private static final class Boundary implements AutoCloseable {
        final JdbcTemplate jdbc;final DataSource source;final ConnectionHolder holder;final Connection connection;final Thread thread=Thread.currentThread();
        Boundary(JdbcTemplate jdbc){this.jdbc=jdbc;source=jdbc.getDataSource();require(source!=null);var resource=TransactionSynchronizationManager.getResource(source);require(resource instanceof ConnectionHolder);holder=(ConnectionHolder)resource;connection=holder.getConnection();check();}
        void check(){require(thread==Thread.currentThread()&&jdbc.getDataSource()==source&&TransactionSynchronizationManager.isActualTransactionActive()&&!TransactionSynchronizationManager.isCurrentTransactionReadOnly()&&TransactionSynchronizationManager.getResource(source)==holder&&holder.isSynchronizedWithTransaction()&&new Presence(source).active());try{require(holder.getConnection()==connection&&!connection.getAutoCommit()&&connection.getTransactionIsolation()==Connection.TRANSACTION_READ_COMMITTED);}catch(SQLException invalid){throw unavailable();}}
        @Override public void close(){check();}
    }
}

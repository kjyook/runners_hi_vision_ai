package com.runnershigh.service.study;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.devices.DeviceService;
import com.runnershigh.service.reports.EndReportWork;
import com.runnershigh.service.shared.ServiceTime;
import jakarta.servlet.http.HttpSession;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import static com.runnershigh.service.study.StudyWire.*;

@Service
public final class StudyService {
    /** Server-generated queue payload. It carries no cookie, device proof, password, or bearer session ID. */
    public record EndAdmission(Map<String, Object> command, String sessionPrimaryId, String sessionKeyHash,
                               String accountId, long authVersion, Instant issuedAt, Instant admittedAt) {
        public EndAdmission {
            command = endCommand(command);
            id(accountId);
            Objects.requireNonNull(issuedAt);
            Objects.requireNonNull(admittedAt);
        }

        @Override public String toString() { return "EndAdmission"; }
    }

    private final SessionBoundTransactions transactions;
    private final DeviceService devices;
    private final MysqlStudyRepository repository;
    private final Supplier<String> ids;
    private final EndReportWork reports;
    @Autowired public StudyService(SessionBoundTransactions transactions,DeviceService devices,MysqlStudyRepository repository,
            ObjectProvider<EndReportWork> reports) {
        this(transactions,devices,repository,()->UUID.randomUUID().toString(),reports.getIfAvailable());
    }
    public StudyService(SessionBoundTransactions transactions,DeviceService devices,MysqlStudyRepository repository) {
        this(transactions,devices,repository,()->UUID.randomUUID().toString(),null);
    }
    StudyService(SessionBoundTransactions transactions,DeviceService devices,MysqlStudyRepository repository,Supplier<String> ids) {
        this(transactions,devices,repository,ids,null);
    }
    private StudyService(SessionBoundTransactions transactions,DeviceService devices,MysqlStudyRepository repository,
            Supplier<String> ids,EndReportWork reports) {
        this.transactions=transactions;this.devices=devices;this.repository=repository;this.ids=ids;this.reports=reports;
    }
    public Map<String,Object> read(AccountPrincipal actor,HttpSession session,String proof,Object input) {
        var query=query(input);
        return transactions.execute(actor,session,"study.write",text(query,"facilityId"),text(query,"studentId"),ctx->{
            devices.authorizeCurrent(ctx,text(query,"facilityId"),text(query,"studentId"),text(query,"deviceId"),proof);
            var state=repository.readState(scope(query));if(state==null)state=initial(query);
            return map("status","ok","snapshot",snapshot(state,now(ctx)));
        });
    }
    public Map<String,Object> command(AccountPrincipal actor,HttpSession session,String proof,Object input) {
        var command=StudyWire.command(input);
        return transactions.execute(actor,session,"study.write",text(command,"facilityId"),text(command,"studentId"),ctx->{
            devices.authorizeCurrent(ctx,text(command,"facilityId"),text(command,"studentId"),text(command,"deviceId"),proof);
            return apply(ctx, actor.accountId(), command, null);
        });
    }

    public EndAdmission prepareEnd(AccountPrincipal actor, HttpSession session, String proof, Object input) {
        var command = endCommand(input);
        String facility = text(command, "facilityId"), student = text(command, "studentId");
        return transactions.executeConcurrent(actor, session, "study.write", facility, student, ctx -> {
            devices.authorizeCurrent(ctx, facility, student, text(command, "deviceId"), proof);
            return new EndAdmission(command, ctx.endAdmissionSessionPrimaryId(), ctx.sessionKeyHash(),
                    actor.accountId(), actor.authVersion(), actor.issuedAt(), Instant.parse(now(ctx)));
        });
    }

    public Map<String, Object> applyQueuedEnd(EndAdmission admission) {
        var command = admission.command();
        String facility = text(command, "facilityId"), student = text(command, "studentId");
        return transactions.executeQueuedStudyEnd(admission.accountId(), admission.authVersion(), admission.issuedAt(),
                admission.sessionPrimaryId(), admission.sessionKeyHash(), facility, student, ctx -> {
                    devices.recheckQueuedStudyEnd(ctx, facility, student, text(command, "deviceId"), admission.authVersion());
                    return apply(ctx, admission.accountId(), command, instant(ServiceTime.format(admission.admittedAt())));
                });
    }

    /** Polling may observe a receipt or a current conflict. It never applies the command. */
    public Map<String, Object> endReceipt(AccountPrincipal actor, HttpSession session, String proof, Object input) {
        var command = endCommand(input);
        String facility = text(command, "facilityId"), student = text(command, "studentId");
        return transactions.executeConcurrent(actor, session, "study.write", facility, student, ctx -> {
            devices.authorizeCurrent(ctx, facility, student, text(command, "deviceId"), proof);
            var state = currentState(command);
            var prior = repository.readCommand(text(command, "commandId"));
            // IDs in a hypothetical transition are discarded with the preview.
            var outcome = StudyTransition.decide(state, command, now(ctx), prior, actor.accountId(),
                    text(command, "sessionId"), text(command, "commandId"));
            return outcome.applied() ? null : outcome.result();
        });
    }

    private Map<String, Object> apply(SessionBoundTransactions.Context ctx, String accountId,
                                      Map<String, Object> command, String admittedAt) {
        String observedAt = now(ctx);
        var state = currentState(command);
        if (admittedAt != null) observedAt = now(ctx);
        var prior = repository.readCommand(text(command, "commandId"));
        snapshot(state, observedAt);
        String transitionAt = observedAt;
        if (admittedAt != null) {
            if (admittedAt.compareTo(observedAt) > 0) throw StudyFailure.dependency();
            Object current = state.get("session");
            // Duplicate and conflict snapshots must stay readable even after later session events.
            if (prior == null && (current == null || text(object(current), "updatedAt").compareTo(admittedAt) <= 0)) {
                transitionAt = admittedAt;
            }
        }
        var outcome = StudyTransition.decide(state, command, transitionAt, prior, accountId, ids.get(), ids.get());
        if (outcome.applied()) {
            repository.append(outcome.state(), outcome.event(), stored(map("accountId", accountId, "command", command,
                    "receipt", outcome.receipt())));
            if (reports != null && "end".equals(outcome.event().get("kind"))) reports.schedule(ctx, outcome.event());
            return StudyTransition.success("applied", outcome.receipt(), snapshot(outcome.state(), now(ctx)));
        }
        if (!transitionAt.equals(observedAt) && "conflict".equals(outcome.result().get("status"))) {
            return map("status", "conflict", "reason", outcome.result().get("reason"), "snapshot", snapshot(state, observedAt));
        }
        return outcome.result();
    }

    private Map<String, Object> currentState(Map<String, Object> command) {
        var state = repository.readState(scope(command));
        return state == null ? initial(command) : state;
    }

    private static Map<String, Object> endCommand(Object input) {
        var command = StudyWire.command(input);
        if (!"end".equals(command.get("kind"))) throw StudyFailure.invalid();
        return command;
    }

    private String now(SessionBoundTransactions.Context ctx) {
        try { return instant(ServiceTime.format(ctx.now())); }catch(RuntimeException failure){throw StudyFailure.dependency();}
    }
}

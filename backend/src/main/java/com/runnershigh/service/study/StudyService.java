package com.runnershigh.service.study;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.devices.DeviceService;
import com.runnershigh.service.shared.ServiceTime;
import jakarta.servlet.http.HttpSession;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import static com.runnershigh.service.study.StudyWire.*;

@Service
public final class StudyService {
    private final SessionBoundTransactions transactions;
    private final DeviceService devices;
    private final MysqlStudyRepository repository;
    private final Supplier<String> ids;
    @Autowired public StudyService(SessionBoundTransactions transactions,DeviceService devices,MysqlStudyRepository repository) { this(transactions,devices,repository,()->UUID.randomUUID().toString()); }
    StudyService(SessionBoundTransactions transactions,DeviceService devices,MysqlStudyRepository repository,Supplier<String> ids) { this.transactions=transactions;this.devices=devices;this.repository=repository;this.ids=ids; }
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
            String now=now(ctx);var state=repository.readState(scope(command));if(state==null)state=initial(command);
            snapshot(state,now);var prior=repository.readCommand(text(command,"commandId"));
            var outcome=StudyTransition.decide(state,command,now,prior,actor.accountId(),ids.get(),ids.get());
            if(outcome.applied()) {
                repository.append(outcome.state(),outcome.event(),stored(map("accountId",actor.accountId(),"command",command,"receipt",outcome.receipt())));
                return StudyTransition.success("applied",outcome.receipt(),snapshot(outcome.state(),now(ctx)));
            }
            return outcome.result();
        });
    }
    private String now(SessionBoundTransactions.Context ctx) {
        try { return instant(ServiceTime.format(ctx.now())); }catch(RuntimeException failure){throw StudyFailure.dependency();}
    }
}

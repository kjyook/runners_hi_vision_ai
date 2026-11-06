package com.runnershigh.service.access;

import com.runnershigh.service.auth.*;
import java.time.*;
import java.util.function.LongSupplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/** Authentication/authorization fixtures only; the actual DirectoryTransactions and journal execute unchanged. */
public final class RosterHistoryDirectoryFixture {
    private RosterHistoryDirectoryFixture(){}
    public static DirectoryTransactions create(JdbcTemplate jdbc,PlatformTransactionManager manager,Clock clock,LongSupplier revision){
        var access=new AccessService(jdbc,manager){@Override AccessDecision authorizeLocked(String account,String action,String facility,String student,Instant now){return AccessDecision.facility(account,"directory-v"+revision.getAsLong(),facility);}};
        var accounts=new AuthAccountRepository(jdbc){@Override public boolean isCurrent(AccountPrincipal principal){return true;}};
        return new DirectoryTransactions(jdbc,access,accounts,new AuthPolicy(Duration.ofHours(10),10,Duration.ofMinutes(1),100,1),clock,manager);
    }
}

package com.runnershigh.service.reports;

import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Real bounded Java workers with synthetic functions only; no HTTP, database or external provider. */
class ReportEvidenceCallsTest {
    @Test void explicitBudgetAndTimeoutAreRequiredAndCloseIsIdempotent(){
        assertThrows(IllegalArgumentException.class,()->new ReportEvidenceCalls(0));try(var calls=new ReportEvidenceCalls(1)){
            assertThrows(IllegalArgumentException.class,()->calls.run(0,t->"value"));assertThrows(IllegalArgumentException.class,()->calls.run(2147483648L,t->"value"));assertEquals("value",calls.run(1000,t->{assertFalse(t.isCancelled());return "value";}));
            calls.close();calls.close();assertThrows(IllegalStateException.class,()->calls.run(1000,t->"unreachable"));
        }
    }
    @Test void timedOutNoncooperativeWorkKeepsSlotUntilActualExit()throws Exception {
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var finished=new CountDownLatch(1);var token=new AtomicReference<ReportEvidenceCalls.Cancellation>();var clients=Executors.newSingleThreadExecutor();
        try(var calls=new ReportEvidenceCalls(1)){
            var first=clients.submit(()->calls.run(100,c->{token.set(c);entered.countDown();try{while(release.getCount()!=0)try{release.await();}catch(InterruptedException ignored){}}finally{finished.countDown();}return "late_value";}));
            assertTrue(entered.await(1,TimeUnit.SECONDS));assertThrows(ExecutionException.class,()->first.get(2,TimeUnit.SECONDS));assertTrue(token.get().isCancelled());
            var invoked=new AtomicBoolean();assertThrows(IllegalStateException.class,()->calls.run(1000,c->{invoked.set(true);return "must_not_queue";}));assertFalse(invoked.get());
            release.countDown();assertTrue(finished.await(1,TimeUnit.SECONDS));long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(1);boolean recovered=false;
            while(System.nanoTime()<deadline&&!recovered)try{assertEquals("next",calls.run(1000,c->"next"));recovered=true;}catch(IllegalStateException busy){java.util.concurrent.locks.LockSupport.parkNanos(1_000_000);}
            assertTrue(recovered,"slot must recover after provider actually exits");
        }finally{release.countDown();clients.shutdownNow();}
    }
    @Test void closeInterruptsAwaitingCallerWithoutFreeingLiveProviderSlot()throws Exception {
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var clients=Executors.newSingleThreadExecutor();var calls=new ReportEvidenceCalls(1);
        try{
            var future=clients.submit(()->calls.run(30000,c->{entered.countDown();while(release.getCount()!=0)try{release.await();}catch(InterruptedException ignored){}return "late";}));
            assertTrue(entered.await(1,TimeUnit.SECONDS));calls.close();assertThrows(ExecutionException.class,()->future.get(1,TimeUnit.SECONDS));assertThrows(IllegalStateException.class,()->calls.run(1000,c->"never"));
        }finally{release.countDown();calls.close();clients.shutdownNow();}
    }
    @Test void consecutiveCompletedCallsCanImmediatelyReuseTheSameWorker(){
        try(var calls=new ReportEvidenceCalls(1)){
            for(int i=0;i<1000;i++)assertEquals("completed",calls.run(1000,c->"completed"));
        }
    }
    @Test void providerFailureIsSanitizedAndItsSlotIsReusable(){try(var calls=new ReportEvidenceCalls(1)){
        var error=assertThrows(IllegalStateException.class,()->calls.run(1000,c->{throw new IllegalStateException("private/path/student");}));assertEquals("evidence_call_failed",error.getMessage());assertNull(error.getCause());
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(1);boolean done=false;while(!done&&System.nanoTime()<deadline)try{assertEquals(7,calls.run(1000,c->7));done=true;}catch(IllegalStateException busy){java.util.concurrent.locks.LockSupport.parkNanos(1_000_000);}assertTrue(done);
    }}
}

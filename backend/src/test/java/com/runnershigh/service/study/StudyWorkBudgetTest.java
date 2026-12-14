package com.runnershigh.service.study;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.async.CallableProcessingInterceptor;
import org.springframework.web.context.request.async.WebAsyncTask;
import static org.junit.jupiter.api.Assertions.*;

class StudyWorkBudgetTest {
    static final String PREFIX=StudyBodyFilter.class.getName();
    StudyPolicy policy(){return new StudyPolicy(8192,1,Duration.ofSeconds(1));}
    com.runnershigh.service.devices.DevicePolicy devices(){return new com.runnershigh.service.devices.DevicePolicy(Duration.ofDays(7),Duration.ofMinutes(10),Duration.ofDays(1),20,10000,10000,10000,8192,"RHV_DEVICE_LOCAL",false);}
    @Test void executorIsPrivateBoundedAndRejectsInsteadOfQueuingMoreWork()throws Exception {
        assertFalse(Executor.class.isAssignableFrom(StudyWorkBudget.class));var budget=new StudyWorkBudget(policy());var started=new CountDownLatch(1);var release=new CountDownLatch(1);var ended=new CountDownLatch(1);
        try {
            budget.executor().execute(()->{started.countDown();try{release.await();}catch(InterruptedException stop){Thread.currentThread().interrupt();}finally{ended.countDown();}});assertTrue(started.await(2,TimeUnit.SECONDS));
            assertThrows(org.springframework.core.task.TaskRejectedException.class,()->budget.executor().execute(()->fail("must not queue")));
        }finally{release.countDown();assertTrue(ended.await(2,TimeUnit.SECONDS));budget.close();}
        assertThrows(org.springframework.core.task.TaskRejectedException.class,()->budget.executor().execute(()->fail("closed")));
    }
    @Test void controllerUsesRemainingDeadlineAndExplicit503TimeoutAndErrorCallbacks()throws Exception {
        var budget=new StudyWorkBudget(policy());try {
            var request=new MockHttpServletRequest();request.setAttribute(PREFIX+".body",Map.of());request.setAttribute(PREFIX+".deadline",System.nanoTime()+TimeUnit.SECONDS.toNanos(1));
            var task=new StudyController(null,devices(),budget).read(null,request);assertSame(budget.executor(),task.getExecutor());assertTrue(task.getTimeout()>0&&task.getTimeout()<=1000);
            var method=WebAsyncTask.class.getDeclaredMethod("getInterceptor");method.setAccessible(true);var interceptor=(CallableProcessingInterceptor)method.invoke(task);
            var timeout=(ResponseEntity<?>)interceptor.handleTimeout(null,task.getCallable());assertEquals(503,timeout.getStatusCode().value());assertEquals(StudyWire.failure("dependency_failure"),timeout.getBody());
            var error=(ResponseEntity<?>)interceptor.handleError(null,task.getCallable(),new IllegalStateException("fixture"));assertEquals(503,error.getStatusCode().value());
        }finally{budget.close();}
    }
    @Test void expiredOrMissingBodyDeadlineNeverStartsDomainWork() {
        var budget=new StudyWorkBudget(policy());try {
            var request=new MockHttpServletRequest();request.setAttribute(PREFIX+".body",Map.of());var controller=new StudyController(null,devices(),budget);
            assertThrows(StudyFailure.class,()->controller.command(null,request));request.setAttribute(PREFIX+".deadline",System.nanoTime()-1);assertThrows(StudyFailure.class,()->controller.command(null,request));
        }finally{budget.close();}
    }
}

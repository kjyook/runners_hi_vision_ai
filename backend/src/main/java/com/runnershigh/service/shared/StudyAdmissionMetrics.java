package com.runnershigh.service.shared;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Pattern;
import org.apache.catalina.AccessLog;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.dao.DataAccessException;
import org.springframework.jmx.export.annotation.ManagedAttribute;
import org.springframework.jmx.export.annotation.ManagedResource;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** Count the final HTTP status once, after asynchronous dispatch and session persistence. */
@Component
@ManagedResource
public class StudyAdmissionMetrics implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {
    public enum Reason { slots_full, executor_rejected, deadline_exceeded, publish_failed, db_unavailable, other }
    private static final String ATTRIBUTE = StudyAdmissionMetrics.class.getName() + ".reason";
    private static final Pattern RECEIPT_PATH = Pattern.compile("/api/study-intervals/deliveries/[^/]+");
    private final Map<String, LongAdder> counts = new ConcurrentHashMap<>();

    public static void mark(HttpServletRequest request, Reason reason) {
        request.setAttribute(ATTRIBUTE, reason);
    }

    public static void markCurrent(Reason reason) {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            mark(attributes.getRequest(), reason);
        }
    }

    public static void markFailure(Throwable failure) {
        for (int i = 0; failure != null && i < 32; i++, failure = failure.getCause()) {
            if (failure instanceof java.util.concurrent.RejectedExecutionException) {
                markCurrent(Reason.executor_rejected);
                return;
            }
            if (failure instanceof DataAccessException || failure instanceof TransactionException) {
                markCurrent(Reason.db_unavailable);
                return;
            }
        }
    }

    @ManagedAttribute
    public Map<String, Long> getCounts() {
        var snapshot = new TreeMap<String, Long>();
        counts.forEach((key, count) -> snapshot.put(key, count.sum()));
        return snapshot;
    }

    @Override public void customize(TomcatServletWebServerFactory factory) {
        factory.addContextValves(new CompletedRequests());
    }

    private final class CompletedRequests extends ValveBase implements AccessLog {
        CompletedRequests() { super(true); }

        @Override public void invoke(Request request, Response response) throws IOException, ServletException {
            getNext().invoke(request, response);
        }

        @Override public void log(Request request, Response response, long elapsed) {
            if (response.getStatus() != 503) return;
            String path = request.getRequestURI();
            String operation;
            if ("POST".equals(request.getMethod()) && ("/api/study-intervals".equals(path)
                    || "/api/study-intervals/sync".equals(path))) operation = "submit";
            else if ("GET".equals(request.getMethod()) && RECEIPT_PATH.matcher(path).matches()) operation = "receipt";
            else if ("POST".equals(request.getMethod()) && "/api/study/session/end".equals(path)) operation = "end";
            else return;
            var reason = request.getAttribute(ATTRIBUTE) instanceof Reason known ? known : Reason.other;
            counts.computeIfAbsent(operation + "." + reason.name(), key -> new LongAdder()).increment();
        }

        @Override public void setRequestAttributesEnabled(boolean enabled) {}
        @Override public boolean getRequestAttributesEnabled() { return false; }
    }
}

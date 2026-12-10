package com.runnershigh.service.auth;

import com.runnershigh.service.shared.StudyAdmissionMetrics;
import com.runnershigh.service.shared.StudyAdmissionMetrics.Reason;

import java.io.IOException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

/** Runs outside Spring Session so a failed session read or commit cannot become login success. */
final class SessionStoreFailureFilter extends OncePerRequestFilter {
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        // Auth JSON/204 responses are small. Hold their body until Spring Session finishes committing.
        // Other API responses may eventually stream evidence and must not be buffered here.
        var buffered = request.getServletPath().startsWith("/api/auth/")
                ? new ContentCachingResponseWrapper(response) : null;
        try {
            chain.doFilter(request, buffered == null ? response : buffered);
            if (buffered != null) buffered.copyBodyToResponse();
        } catch (RuntimeException | ServletException failure) {
            if (!isStoreFailure(failure) || response.isCommitted()) throw failure;
            StudyAdmissionMetrics.mark(request, Reason.db_unavailable);
            response.reset();
            response.setHeader("X-Content-Type-Options", "nosniff");
            AuthResponses.error(response, 503, "temporarily_unavailable");
        }
    }

    private boolean isStoreFailure(Throwable failure) {
        for (int depth = 0; failure != null && depth < 32; depth++, failure = failure.getCause()) {
            if (failure instanceof DataAccessException || failure instanceof TransactionException) return true;
        }
        return false;
    }
}

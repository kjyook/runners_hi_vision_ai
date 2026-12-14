package com.runnershigh.service.auth;

import java.io.IOException;
import jakarta.servlet.http.HttpServletResponse;

final class AuthResponses {
    private AuthResponses() {}
    static void error(HttpServletResponse response, int status, String code) throws IOException {
        response.setStatus(status);
        response.setHeader("Cache-Control", "no-store");
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        // Codes are internal literals, never user/exception text.
        response.getWriter().write("{\"code\":\"" + code + "\"}");
    }
    static void empty(HttpServletResponse response) {
        response.setStatus(204); response.setHeader("Cache-Control", "no-store");
    }
}

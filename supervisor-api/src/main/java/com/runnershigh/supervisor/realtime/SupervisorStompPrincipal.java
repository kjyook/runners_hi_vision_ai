package com.runnershigh.supervisor.realtime;

import com.runnershigh.supervisor.auth.AuthPrincipal;
import java.security.Principal;

public record SupervisorStompPrincipal(AuthPrincipal principal) implements Principal {

    @Override
    public String getName() {
        return "supervisor-" + principal.supervisorId();
    }
}

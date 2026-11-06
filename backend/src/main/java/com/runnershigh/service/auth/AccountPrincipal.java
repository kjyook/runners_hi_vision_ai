package com.runnershigh.service.auth;

import java.io.Serial;
import java.io.Serializable;
import java.security.Principal;
import java.time.Instant;

/** Provider-verified identity; never contains credentials or cached role grants. */
public record AccountPrincipal(String accountId, String loginId, long authVersion, Instant issuedAt)
        implements Principal, Serializable {
    @Serial private static final long serialVersionUID = 1L;
    @Override public String getName() { return accountId; }
}

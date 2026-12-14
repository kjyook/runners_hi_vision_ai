package com.runnershigh.service.auth;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.InternalAuthenticationServiceException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

@Component
public class AccountAuthenticationProvider implements AuthenticationProvider {
    static final Pattern LOGIN_ID = Pattern.compile("[a-z0-9][a-z0-9._-]{2,63}");
    private final AuthAccountRepository accounts;
    private final PasswordEncoder encoder;
    private final Clock clock;
    private final String dummyHash;
    public AccountAuthenticationProvider(AuthAccountRepository accounts, PasswordEncoder encoder, Clock clock) {
        this.accounts = accounts; this.encoder = encoder; this.clock = clock;
        this.dummyHash = encoder.encode(java.util.UUID.randomUUID().toString());
    }
    @Override public Authentication authenticate(Authentication authentication) {
        String username = authentication.getName();
        Object credentials = authentication.getCredentials();
        if (username == null || !LOGIN_ID.matcher(username).matches() || !(credentials instanceof String password)
                || password.isEmpty() || password.getBytes(StandardCharsets.UTF_8).length > 72)
            throw new BadCredentialsException("invalid_credentials");
        try {
            var account = accounts.byLoginId(username).orElse(null);
            String hash = account == null ? dummyHash : account.passwordHash();
            boolean matched;
            try { matched = encoder.matches(password, hash); }
            catch (IllegalArgumentException invalidStoredHash) { matched = false; }
            if (account == null || !matched || !"active".equals(account.status()))
                throw new BadCredentialsException("invalid_credentials");
            var principal = new AccountPrincipal(account.accountId(), account.loginId(), account.authVersion(), clock.instant());
            if (!accounts.isCurrent(principal)) throw new BadCredentialsException("invalid_credentials");
            return UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of());
        } catch (DataAccessException unavailable) {
            throw new InternalAuthenticationServiceException("authentication_unavailable");
        }
    }
    @Override public boolean supports(Class<?> authentication) {
        return UsernamePasswordAuthenticationToken.class.isAssignableFrom(authentication);
    }
}

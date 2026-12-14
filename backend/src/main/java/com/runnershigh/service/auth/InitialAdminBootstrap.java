package com.runnershigh.service.auth;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.UUID;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** Explicit empty-install startup mode; no HTTP bootstrap and no embedded/default credentials. */
@Component
@ConditionalOnProperty(name = "rhv.bootstrap.enabled", havingValue = "true")
public class InitialAdminBootstrap implements ApplicationRunner {
    private final Environment environment; private final AuthAccountRepository accounts;
    private final PasswordEncoder encoder; private final TransactionTemplate transaction; private final Clock clock;
    public InitialAdminBootstrap(Environment environment, AuthAccountRepository accounts, PasswordEncoder encoder,
            org.springframework.transaction.PlatformTransactionManager manager, Clock clock) {
        this.environment = environment; this.accounts = accounts; this.encoder = encoder;
        this.transaction = new TransactionTemplate(manager); this.clock = clock;
    }
    @Override public void run(ApplicationArguments arguments) {
        bootstrap(environment.getProperty("RHV_BOOTSTRAP_LOGIN_ID"), environment.getProperty("RHV_BOOTSTRAP_PASSWORD"),
                environment.getProperty("RHV_BOOTSTRAP_FACILITY_ID"), environment.getProperty("RHV_BOOTSTRAP_FACILITY_NAME"));
    }
    void bootstrap(String loginId, String password, String facilityId, String facilityName) {
        if (loginId == null || !AccountAuthenticationProvider.LOGIN_ID.matcher(loginId).matches()
                || password == null || password.length() < 12 || password.getBytes(StandardCharsets.UTF_8).length > 72
                || facilityId == null || !facilityId.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
                || facilityName == null || facilityName.isBlank() || facilityName.length() > 200
                || facilityName.chars().anyMatch(c -> c < 32 || c == 127))
            throw new IllegalArgumentException("invalid_bootstrap_inputs");
        String hash = encoder.encode(password);
        transaction.executeWithoutResult(status -> accounts.insertInitial(UUID.randomUUID().toString(), loginId, hash,
                facilityId, facilityName, UUID.randomUUID().toString(), clock.instant(), clock));
    }
}

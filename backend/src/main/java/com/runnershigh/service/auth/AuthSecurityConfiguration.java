package com.runnershigh.service.auth;

import java.time.Clock;
import java.util.Map;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.InternalAuthenticationServiceException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.session.web.http.SessionRepositoryFilter;

@Configuration(proxyBeanMethods = false)
public class AuthSecurityConfiguration {
    @Bean FilterRegistrationBean<SessionStoreFailureFilter> sessionStoreFailureBoundary() {
        var registration = new FilterRegistrationBean<>(new SessionStoreFailureFilter());
        registration.setOrder(SessionRepositoryFilter.DEFAULT_ORDER - 1);
        return registration;
    }
    @Bean PasswordEncoder accountPasswordEncoder() {
        return new DelegatingPasswordEncoder("bcrypt", Map.of("bcrypt", new BCryptPasswordEncoder(12)));
    }
    @Bean SecurityFilterChain serviceSecurity(HttpSecurity http, AccountAuthenticationProvider provider,
            AuthAccountRepository accounts, AuthPolicy policy, Clock clock) throws Exception {
        var csrf = new HttpSessionCsrfTokenRepository(); csrf.setHeaderName("X-CSRF-TOKEN");
        http.authenticationProvider(provider)
            .csrf(c -> c.csrfTokenRepository(csrf))
            .httpBasic(AbstractHttpConfigurer::disable)
            .requestCache(AbstractHttpConfigurer::disable)
            .sessionManagement(c -> c.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED).sessionFixation(f -> f.changeSessionId()))
            .authorizeHttpRequests(c -> c.requestMatchers("/api/auth/csrf").permitAll()
                .requestMatchers("/api/auth/login", "/api/auth/logout").permitAll()
                .requestMatchers("/api/**").authenticated().anyRequest().denyAll())
            .formLogin(c -> c.loginPage("/").loginProcessingUrl("/api/auth/login")
                .successHandler((request, response, auth) -> AuthResponses.empty(response))
                .failureHandler((request, response, error) -> {
                    if (error instanceof InternalAuthenticationServiceException) AuthResponses.error(response, 503, "temporarily_unavailable");
                    else AuthResponses.error(response, 401, "invalid_credentials");
                }))
            .logout(c -> c.logoutUrl("/api/auth/logout").invalidateHttpSession(true).clearAuthentication(true)
                .deleteCookies("RHV_SESSION").logoutSuccessHandler((request, response, auth) -> AuthResponses.empty(response)))
            .exceptionHandling(c -> c.authenticationEntryPoint((request, response, error) -> AuthResponses.error(response, 401, "unauthenticated"))
                .accessDeniedHandler((request, response, error) -> AuthResponses.error(response, 403,
                        error instanceof CsrfException ? "csrf_rejected" : "forbidden")))
            .addFilterAfter(new CurrentAccountFilter(accounts, policy, clock), SecurityContextHolderFilter.class)
            .addFilterBefore(new LoginAdmissionFilter(policy, clock), CsrfFilter.class);
        return http.build();
    }
}

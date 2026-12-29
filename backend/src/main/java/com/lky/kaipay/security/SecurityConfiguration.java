package com.lky.kaipay.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.common.api.ErrorResponse;
import com.lky.kaipay.common.exception.ErrorCode;
import com.lky.kaipay.common.observability.FailureDiagnostics;
import com.lky.kaipay.sharedstate.SharedLimits;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.InternalAuthenticationServiceException;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.web.filter.CorsFilter;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.core.env.Environment;
import org.springframework.boot.convert.DurationStyle;

import java.io.IOException;

@Slf4j
@Configuration
public class SecurityConfiguration {
    @Bean public PasswordEncoder passwordEncoder() { return new BoundedBcryptPasswordEncoder(); }
    @Bean public DaoAuthenticationProvider authenticationProvider(DemoIdentityStore identities, PasswordEncoder encoder) {
        var provider = new DaoAuthenticationProvider(identities);
        provider.setPasswordEncoder(encoder);
        // Disabled users must take the same password-work path as bad/unknown users.
        // Preserve all account-state checks, but perform them only after verification.
        provider.setPreAuthenticationChecks(user -> {});
        provider.setPostAuthenticationChecks(user -> {
            if (!user.isEnabled() || !user.isAccountNonLocked() || !user.isAccountNonExpired()
                    || !user.isCredentialsNonExpired()) {
                throw new org.springframework.security.authentication.BadCredentialsException("Invalid credentials");
            }
        });
        return provider;
    }
    @Bean public ClientAddress clientAddress(Environment environment) {
        return new ClientAddress(environment.getProperty("kaipay.security.trusted-proxy", ""));
    }
    /** Without the shared count sign-in is refused, because its limit is what slows down guessing passwords. */
    @Bean public LoginAdmission loginAdmission(Environment environment, ObjectProvider<SharedLimits> shared) {
        String prefix = "kaipay.security.login.";
        return new LoginAdmission(environment.getProperty(prefix + "peer-attempts", Integer.class, 10),
                environment.getProperty(prefix + "total-attempts", Integer.class, 120),
                environment.getProperty(prefix + "concurrent-attempts", Integer.class, 4),
                environment.getProperty(prefix + "peer-capacity", Integer.class, 4096),
                DurationStyle.detectAndParse(environment.getProperty(prefix + "window", "1m")),
                shared.getIfAvailable(() -> SharedLimits.NONE), "login", true);
    }
    @Bean public SecurityFilterChain securityFilterChain(HttpSecurity http, DemoIdentityStore identities,
                                                        ObjectMapper mapper, LoginAdmission admission,
                                                        ClientAddress address,
                                                        ObjectProvider<DemoSandboxes> demo) throws Exception {
        // Only on the public demo server. Everywhere else its route is refused like any unknown one.
        DemoSandboxes sandboxes = demo.getIfAvailable();
        http.cors(cors -> {})
            .csrf(csrf -> csrf.csrfTokenRepository(new HttpSessionCsrfTokenRepository())
                    .csrfTokenRequestHandler(new XorCsrfTokenRequestAttributeHandler()))
            .authorizeHttpRequests(auth -> auth
                    .requestMatchers(HttpMethod.GET, "/v1/auth/csrf").permitAll()
                    .requestMatchers(HttpMethod.POST, "/v1/auth/login", "/v1/auth/logout").permitAll()
                    // Anonymous on purpose: the person has no account yet. InvitationFormFilter owns its format.
                    .requestMatchers(HttpMethod.POST, InvitationFormFilter.PATH).permitAll()
                    .requestMatchers(HttpMethod.POST, DemoModeFilter.START).access((user, request) -> new AuthorizationDecision(sandboxes != null))
                    .requestMatchers(HttpMethod.GET, "/v1/auth/me").authenticated()
                    .requestMatchers(HttpMethod.GET, "/v1/events/dlt", "/v1/events/outbox", "/v1/events/unfinished").hasRole("ADMIN")
                    .requestMatchers(HttpMethod.GET, "/v1/ledger/journals", "/v1/ledger/journals/*").hasAnyRole("MERCHANT", "ADMIN")
                    .requestMatchers(HttpMethod.GET, "/v1/payments", "/v1/payments/*", "/v1/payments/*/refunds",
                            "/v1/ledger/balance", "/v1/merchants/balance").hasRole("MERCHANT")
                    .requestMatchers(HttpMethod.GET, "/v1/webhooks/endpoint", "/v1/webhooks/deliveries",
                            "/v1/webhooks/deliveries/*").hasRole("MERCHANT")
                    .requestMatchers(HttpMethod.GET, "/v1/reconciliation/runs", "/v1/reconciliation/runs/*",
                            "/v1/reconciliation/runs/*/observations").hasRole("MERCHANT")
                    .requestMatchers(HttpMethod.GET, "/v1/admin/reconciliation/runs", "/v1/admin/reconciliation/runs/*",
                            "/v1/admin/reconciliation/runs/*/observations").hasRole("ADMIN")
                    .requestMatchers(HttpMethod.GET, "/v1/payouts", "/v1/payouts/*", "/v1/payouts/*/items").hasRole("MERCHANT")
                    .requestMatchers(HttpMethod.GET, "/v1/admin/payouts", "/v1/admin/payouts/*",
                            "/v1/admin/payouts/*/items").hasRole("ADMIN")
                    .requestMatchers(HttpMethod.POST, "/v1/payments", "/v1/payments/*/capture", "/v1/payments/*/refunds").hasRole("MERCHANT")
                    .requestMatchers(HttpMethod.GET, "/v1/merchant-integration", "/v1/merchant-integration/callback",
                            "/v1/merchant-integration/return-url").hasRole("MERCHANT")
                    .requestMatchers(HttpMethod.POST, "/v1/merchant-integration/keys",
                            "/v1/merchant-integration/keys/*/revoke", "/v1/merchant-integration/callback",
                            "/v1/merchant-integration/callback/secret", "/v1/merchant-integration/callback/activate",
                            "/v1/merchant-integration/callback/test", "/v1/merchant-integration/callback/rotate",
                            "/v1/merchant-integration/callback/withdraw", "/v1/merchant-integration/callback/disable",
                            "/v1/merchant-integration/return-url", "/v1/merchant-integration/return-url/*/withdraw",
                            "/v1/merchant-integration/return-url/*/remove").hasRole("MERCHANT")
                    .requestMatchers(HttpMethod.GET, "/v1/onboarding/applications", "/v1/onboarding/applications/*").hasRole("MERCHANT")
                    .requestMatchers(HttpMethod.POST, "/v1/onboarding/applications", "/v1/onboarding/applications/*/resubmit",
                            "/v1/onboarding/applications/*/withdraw").hasRole("MERCHANT")
                    .requestMatchers(HttpMethod.GET, "/v1/admin/onboarding/applications",
                            "/v1/admin/onboarding/applications/*").hasRole("ADMIN")
                    .requestMatchers(HttpMethod.GET, "/v1/admin/invitations", "/v1/admin/callbacks", "/v1/admin/return-urls").hasRole("ADMIN")
                    // The only administrator routes that change anything: application reviews, invitations, and reviews of
                    // callbacks and return addresses.
                    .requestMatchers(HttpMethod.POST, "/v1/admin/onboarding/applications/*/start-review",
                            "/v1/admin/onboarding/applications/*/request-changes", "/v1/admin/onboarding/applications/*/recommend",
                            "/v1/admin/onboarding/applications/*/approve", "/v1/admin/onboarding/applications/*/reject").hasRole("ADMIN")
                    .requestMatchers(HttpMethod.POST, "/v1/admin/invitations", "/v1/admin/invitations/*/cancel").hasRole("ADMIN")
                    .requestMatchers(HttpMethod.POST, "/v1/admin/callbacks/*/approve", "/v1/admin/callbacks/*/reject",
                            "/v1/admin/callbacks/*/revoke").hasRole("ADMIN")
                    .requestMatchers(HttpMethod.POST, "/v1/admin/return-urls/*/approve", "/v1/admin/return-urls/*/reject",
                            "/v1/admin/return-urls/*/revoke").hasRole("ADMIN")
                    .anyRequest().denyAll())
            .formLogin(login -> login.loginPage("/v1/auth/login").loginProcessingUrl("/v1/auth/login")
                    .successHandler((request, response, authentication) -> {
                        // Dao provider's credential erasure removes password; replace immutable principal too.
                        if (authentication.getPrincipal() instanceof DemoPrincipal principal) {
                            var clean = org.springframework.security.authentication.UsernamePasswordAuthenticationToken
                                    .authenticated(principal.withoutPassword(), null, authentication.getAuthorities());
                            var context = org.springframework.security.core.context.SecurityContextHolder.getContext();
                            context.setAuthentication(clean);
                            new org.springframework.security.web.context.HttpSessionSecurityContextRepository()
                                    .saveContext(context, request, response);
                        }
                        SecurityDiagnostics.record(SecurityDiagnostics.Event.LOGIN_SUCCEEDED, authentication, null);
                        response.setStatus(204);
                    })
                    .failureHandler((request, response, exception) -> {
                        // Not for a wrong password or an unknown user. Spring's own log of it is off, because it contains the SQL.
                        if (exception instanceof InternalAuthenticationServiceException) {
                            log.warn("The user of a sign-in could not be looked up: {}", FailureDiagnostics.summary(exception.getCause()));
                        }
                        // The user could not be looked up, so nobody checked the password. Every username gets this answer.
                        boolean outage = exception.getCause() instanceof DataAccessResourceFailureException;
                        SecurityDiagnostics.record(outage ? SecurityDiagnostics.Event.LOGIN_UNAVAILABLE
                                : SecurityDiagnostics.Event.LOGIN_FAILED, null, null);
                        org.springframework.security.core.context.SecurityContextHolder.clearContext();
                        var session = request.getSession(false);
                        if (session != null) session.invalidate();
                        if (outage) unavailable(mapper, request, response);
                        else error(mapper, request, response, ErrorCode.UNAUTHORIZED);
                    }))
            .logout(logout -> logout.logoutUrl("/v1/auth/logout").invalidateHttpSession(true)
                    .deleteCookies("JSESSIONID").logoutSuccessHandler((request, response, authentication) -> {
                        SecurityDiagnostics.record(SecurityDiagnostics.Event.LOGOUT_SUCCEEDED, authentication, null);
                        response.setStatus(204);
                    }))
            .exceptionHandling(exceptions -> exceptions
                    .authenticationEntryPoint((request, response, exception) -> {
                        SecurityDiagnostics.record(SecurityDiagnostics.Event.REQUEST_UNAUTHORIZED, null, null);
                        error(mapper, request, response, ErrorCode.UNAUTHORIZED);
                    })
                    .accessDeniedHandler((request, response, exception) -> {
                        boolean authenticated = authenticated();
                        SecurityDiagnostics.record(authenticated ? SecurityDiagnostics.Event.REQUEST_DENIED
                                        : SecurityDiagnostics.Event.REQUEST_UNAUTHORIZED,
                                org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication(), null);
                        error(mapper, request, response, authenticated ? ErrorCode.FORBIDDEN : ErrorCode.UNAUTHORIZED);
                    }))
            .sessionManagement(session -> session.sessionFixation(fixation -> fixation.changeSessionId()))
            .requestCache(cache -> cache.disable())
            .httpBasic(basic -> basic.disable());
        http.addFilterBefore(new SessionIdentityFilter(identities,
                (request, response) -> unavailable(mapper, request, response)), CsrfFilter.class);
        http.addFilterBefore(new com.lky.kaipay.integration.IntegrationCredentialDestinationFilter(mapper), CsrfFilter.class);
        http.addFilterBefore(new InvitationFormFilter(mapper), CsrfFilter.class);
        http.addFilterBefore(new LoginAddressFilter(mapper), CsrfFilter.class);
        http.addFilterBefore(new LoginAdmissionFilter(admission, address, mapper), UsernamePasswordAuthenticationFilter.class);
        if (sandboxes != null) {
            http.addFilterAfter(new DemoModeFilter(mapper), CorsFilter.class);
            http.addFilterAfter(new DemoSandboxFilter(sandboxes, mapper), CsrfFilter.class);
            http.logout(logout -> logout.addLogoutHandler((request, response, authentication) -> {
                if (authentication != null && authentication.getPrincipal() instanceof DemoPrincipal visitor) sandboxes.end(visitor.id());
            }));
        }
        return http.build();
    }
    private static boolean authenticated() {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.isAuthenticated() && auth.getPrincipal() instanceof DemoPrincipal;
    }
    private static void unavailable(ObjectMapper mapper, HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setHeader("Retry-After", "5");
        error(mapper, request, response, ErrorCode.TEMPORARILY_UNAVAILABLE);
    }
    private static void error(ObjectMapper mapper, HttpServletRequest request, HttpServletResponse response,
                              ErrorCode code) throws IOException {
        response.setStatus(code.status().value());
        response.setContentType("application/json");
        mapper.writeValue(response.getOutputStream(), ErrorResponse.of(code, switch (code) {
            case UNAUTHORIZED -> "Authentication required or invalid credentials";
            case TEMPORARILY_UNAVAILABLE -> "KaiPay is temporarily unavailable; try again in a few seconds";
            default -> "Access denied";
        }, request.getRequestURI()));
    }
}

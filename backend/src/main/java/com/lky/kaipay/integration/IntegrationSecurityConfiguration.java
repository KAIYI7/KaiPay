package com.lky.kaipay.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.security.ClientAddress;
import com.lky.kaipay.sharedstate.SharedLimits;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.context.NullSecurityContextRepository;

@Configuration
@EnableConfigurationProperties(IntegrationProperties.class)
public class IntegrationSecurityConfiguration {
    @Bean @Order(1)
    SecurityFilterChain integrationSecurity(HttpSecurity http, IntegrationProperties properties, IntegrationKeyStore keys,
                                             ObjectMapper mapper, ClientAddress address,
                                             ObjectProvider<SharedLimits> shared) throws Exception {
        stateless(http.securityMatcher("/v1/integrations/**"))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.PUT, "/v1/integrations/checkouts/*").hasAuthority("INTEGRATION_SIMULATION")
                        .requestMatchers(HttpMethod.PUT, "/v1/integrations/payments/*").hasAuthority("INTEGRATION_SIMULATION")
                        .requestMatchers(HttpMethod.GET, "/v1/integrations/payments/*").hasAuthority("INTEGRATION_SIMULATION")
                        .anyRequest().denyAll())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, failure) -> IntegrationErrors.write(mapper, response, 401, "UNAUTHORIZED"))
                        .accessDeniedHandler((request, response, failure) -> IntegrationErrors.write(mapper, response, 403, "FORBIDDEN")))
                .addFilterBefore(new IntegrationAuthenticationFilter(properties, keys::find, mapper, address,
                        shared.getIfAvailable(() -> SharedLimits.NONE)), UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    /** The payer's page. The token of one link is all it accepts, and it opens nothing else. */
    @Bean @Order(2)
    SecurityFilterChain payerSecurity(HttpSecurity http, CheckoutPage page, ObjectMapper mapper, ClientAddress address,
                                      ObjectProvider<SharedLimits> shared) throws Exception {
        stateless(http.securityMatcher("/v1/checkout", "/v1/checkout/**"))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.GET, "/v1/checkout").hasAuthority(PayerFilter.AUTHORITY)
                        .requestMatchers(HttpMethod.POST, "/v1/checkout/pay").hasAuthority(PayerFilter.AUTHORITY)
                        .anyRequest().denyAll())
                .exceptionHandling(errors -> errors
                        .accessDeniedHandler((request, response, failure) -> IntegrationErrors.write(mapper, response, 404, "CHECKOUT_NOT_FOUND")))
                .addFilterBefore(new PayerFilter(page, mapper, address, shared.getIfAvailable(() -> SharedLimits.NONE)), UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    /**
     * No session, cookie or sign-in form: each request stands for itself. Without none(), Spring would still give the
     * session of a cookie beside the token a new ID, and so sign out the merchant who uses the same browser.
     */
    private static HttpSecurity stateless(HttpSecurity http) throws Exception {
        return http.cors(cors -> cors.disable())
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS)
                        .sessionFixation(fixation -> fixation.none()))
                .securityContext(context -> context.securityContextRepository(new NullSecurityContextRepository()))
                .requestCache(cache -> cache.disable())
                .formLogin(login -> login.disable()).httpBasic(basic -> basic.disable()).logout(logout -> logout.disable());
    }
}

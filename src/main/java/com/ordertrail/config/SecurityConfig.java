package com.ordertrail.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtDecoders;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;

import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;

/**
 * Stateless OAuth2 resource server. Every call except /health and /ready needs a JWT bearer token, and each
 * endpoint needs its own scope, so a carrier's webhook token can post events but cannot run scans or read reports.
 * Tokens come from the company's identity provider (OT_JWT_ISSUER_URI, e.g. Amazon Cognito); for local runs an
 * HS256 shared secret (OT_JWT_SECRET, at least 32 bytes) can be used instead.
 */
@Configuration
@ConditionalOnWebApplication
public class SecurityConfig {
    public static final String EVENTS_WRITE = "SCOPE_events:write";
    public static final String ORDERS_WRITE = "SCOPE_orders:write";
    public static final String ORDERS_READ = "SCOPE_orders:read";
    public static final String SCANS_RUN = "SCOPE_scans:run";

    @Bean
    SecurityFilterChain api(HttpSecurity http) throws Exception {
        http.csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a
                        .requestMatchers(HttpMethod.GET, "/health", "/ready").permitAll()
                        .requestMatchers("/error").permitAll()
                        .requestMatchers(HttpMethod.POST, "/events").hasAuthority(EVENTS_WRITE)
                        .requestMatchers(HttpMethod.POST, "/orders").hasAuthority(ORDERS_WRITE)
                        .requestMatchers(HttpMethod.POST, "/orders/*/cancel").hasAuthority(ORDERS_WRITE)
                        .requestMatchers(HttpMethod.POST, "/scans").hasAuthority(SCANS_RUN)
                        .requestMatchers(HttpMethod.GET, "/orders/*", "/alerts", "/reports/sla").hasAuthority(ORDERS_READ)
                        .anyRequest().denyAll())
                .oauth2ResourceServer(o -> o.jwt(Customizer.withDefaults()));
        return http.build();
    }

    @Bean
    JwtDecoder jwtDecoder(OrderTrailProperties props) {
        OrderTrailProperties.Security s = props.security();
        NimbusJwtDecoder decoder;
        OAuth2TokenValidator<Jwt> base;
        if (s.issuerUri() != null && !s.issuerUri().isBlank()) {
            decoder = (NimbusJwtDecoder) JwtDecoders.fromIssuerLocation(s.issuerUri());
            base = JwtValidators.createDefaultWithIssuer(s.issuerUri());
        } else {
            byte[] key = s.jwtSecret() == null ? new byte[0] : s.jwtSecret().getBytes(StandardCharsets.UTF_8);
            if (key.length < 32) {
                throw new IllegalStateException("set OT_JWT_ISSUER_URI, or OT_JWT_SECRET with at least 32 bytes");
            }
            decoder = NimbusJwtDecoder.withSecretKey(new SecretKeySpec(key, "HmacSHA256"))
                    .macAlgorithm(MacAlgorithm.HS256).build();
            base = JwtValidators.createDefault();   // exp / nbf with 60 s clock skew
        }
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(base, audience(s.audience())));
        return decoder;
    }

    static OAuth2TokenValidator<Jwt> audience(String expected) {
        OAuth2Error wrong = new OAuth2Error("invalid_token", "token audience must include " + expected, null);
        return jwt -> jwt.getAudience() != null && jwt.getAudience().contains(expected)
                ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(wrong);
    }
}

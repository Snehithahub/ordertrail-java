package com.ordertrail;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;

/** Real HS256 tokens for tests, so the full decoder (signature, expiry, audience, scopes) is exercised. */
public final class Tokens {
    public static final String SECRET = "test-secret-test-secret-test-secret-0123456789";

    private Tokens() {
    }

    public static String bearer(String scopes) {
        return "Bearer " + sign(scopes, "ordertrail", Duration.ofMinutes(5), SECRET);
    }

    public static String sign(String scopes, String audience, Duration ttl, String secret) {
        try {
            Instant now = Instant.now();
            JWTClaimsSet claims = new JWTClaimsSet.Builder().subject("carrier-test").audience(audience)
                    .claim("scope", scopes).issueTime(Date.from(now)).expirationTime(Date.from(now.plus(ttl))).build();
            SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
            jwt.sign(new MACSigner(secret.getBytes(StandardCharsets.UTF_8)));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}

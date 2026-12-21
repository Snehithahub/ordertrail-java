package com.ordertrail.tools;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;

/**
 * Local development only: prints an HS256 token signed with OT_JWT_SECRET. In production tokens come from the
 * identity provider (OT_JWT_ISSUER_URI) and the shared secret is not set.
 * Usage: scripts/dev-token.sh "events:write orders:read" [minutes]
 */
public final class DevToken {
    public static void main(String[] args) throws Exception {
        String secret = System.getenv("OT_JWT_SECRET");
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            System.err.println("set OT_JWT_SECRET (at least 32 bytes)");
            System.exit(2);
        }
        String scopes = args.length > 0 ? args[0] : "orders:read";
        long minutes = args.length > 1 ? Long.parseLong(args[1]) : 60;
        Instant now = Instant.now();
        JWTClaimsSet claims = new JWTClaimsSet.Builder().subject("dev").audience(
                        System.getenv().getOrDefault("OT_JWT_AUDIENCE", "ordertrail"))
                .claim("scope", scopes).issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(minutes * 60))).build();
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        jwt.sign(new MACSigner(secret.getBytes(StandardCharsets.UTF_8)));
        System.out.println(jwt.serialize());
    }
}

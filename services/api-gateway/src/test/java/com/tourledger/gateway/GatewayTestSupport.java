package com.tourledger.gateway;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.springframework.test.context.DynamicPropertyRegistry;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;

/**
 * Stands in for Keycloak and the backend services. Tokens are real RS256 JWTs signed with a key whose public half is
 * served as the realm JWKS, so the gateway runs its production validation path (signature, iss, aud, exp).
 */
abstract class GatewayTestSupport {

    static final String ISSUER = "http://keycloak.test/realms/tourledger";
    static final String AUDIENCE = "tourledger-api";

    static final WireMockServer keycloak = new WireMockServer(options().dynamicPort());
    static final WireMockServer backend = new WireMockServer(options().dynamicPort());
    static final RSAKey signingKey;
    static final RSAKey foreignKey;

    static {
        try {
            signingKey = new RSAKeyGenerator(2048).keyID("realm-key").generate();
            foreignKey = new RSAKeyGenerator(2048).keyID("realm-key").generate();   // same kid, wrong key
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
        keycloak.start();
        backend.start();
        keycloak.stubFor(get(urlPathEqualTo("/realms/tourledger/protocol/openid-connect/certs"))
                .willReturn(okJson(new JWKSet(signingKey.toPublicJWK()).toString())));
    }

    static void commonProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> ISSUER);
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri",
                () -> keycloak.baseUrl() + "/realms/tourledger/protocol/openid-connect/certs");
        registry.add("BOOKING_SERVICE_URL", backend::baseUrl);
        registry.add("PAYMENT_SERVICE_URL", backend::baseUrl);
        registry.add("LEDGER_SERVICE_URL", backend::baseUrl);
    }

    static String token(String customer, String... roles) {
        return token(signingKey, customer, AUDIENCE, Instant.now().plus(Duration.ofMinutes(5)), roles);
    }

    static String token(RSAKey key, String customer, String audience, Instant expiresAt, String... roles) {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .subject(UUID.randomUUID().toString())
                .audience(audience)
                .issueTime(Date.from(Instant.now().minusSeconds(5)))
                .expirationTime(Date.from(expiresAt))
                .claim("preferred_username", customer)
                .claim("realm_access", Map.of("roles", List.of(roles)))
                .build();
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }
}

/**
 * Edge security (ADR-0016): the gateway is the only component that sees access tokens. It validates the Keycloak JWT
 * (signature from the realm's JWKS, issuer, audience, expiry), enforces coarse role rules per route, strips any
 * identity header a client tries to send and forwards the caller's identity as {@code X-Customer-Id} /
 * {@code X-User-Roles}. Services do fine-grained ownership checks with those headers.
 */
package com.tourledger.gateway.security;

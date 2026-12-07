# ADR-0016: Authentication at the edge: Keycloak JWTs validated by the gateway, identity forwarded as headers

- **Status:** Accepted
- **Date:** 2026-12-06

## Context
Until Phase 5 anyone who could reach a service could book, read or cancel any booking. Customers are travel
agencies; operations staff need wider access (payments, ledger, saga admin). We need:

- a real identity provider (login, password policy, token lifetimes, key rotation), not home-made auth;
- one place where tokens are checked, so six services don't each get it slightly wrong;
- per-customer data isolation: agency 7 must never see agency 42's bookings, even by guessing ids.

## Decision
1. **Keycloak is the identity provider** (realm `tourledger`, compose port 8180, realm imported from
   `infra/keycloak/tourledger-realm.json`). Realm roles `customer` and `ops`. For this project the username is the
   customer (agency) id, `agency-42`. A real deployment would map a `customer_id` user attribute into the token.
2. **The gateway is an OAuth2 resource server** (Spring Security, WebFlux). It validates every request's bearer JWT
   locally:
   - the signature, against the realm JWKS (cached, refetched when an unknown `kid` appears, so key rotation needs no
     restart);
   - `iss`, `exp`/`nbf`;
   - `aud` = `tourledger-api`, added by an audience mapper on the client. A token issued for another API of the same
     realm is refused.

   No call to Keycloak per request.
3. **Coarse rules at the edge, fine rules in the service.**
   - The gateway decides by path and role:
     - `customer` may use tours (read) and bookings.
     - `ops` additionally gets payments, the ledger (published as `/api/v1/ledger/**` and rewritten), saga admin and
       tour creation.
     - Every other path is `denyAll`: a new route is closed until a rule opens it.
   - The service decides by data: booking-service checks that the booking belongs to the caller. A foreign booking
     answers **404, not 403**, so ids cannot be probed. A customer cannot book in another customer's name (403), and
     listing is scoped to the caller whatever `customerId` they pass.
4. **Identity propagation by headers, tokens stay at the edge.**
   - The gateway first removes any `X-Customer-Id` / `X-User-Roles` the client sent (anti-spoofing).
   - It then sets them from the validated token: `preferred_username`, and the realm roles the platform knows.
   - It removes the `Authorization` header before forwarding. Services never parse tokens.
   - A request without these headers did not come through the gateway: it is an internal call (service to service,
     tests), trusted because only the gateway is exposed. Phase 8 enforces that with Kubernetes NetworkPolicies.
5. **Correlation id at the edge.** Every request gets `X-Correlation-Id`:
   - the client's own value, if it is sane (`[A-Za-z0-9._:-]{8,64}`), otherwise a new UUID;
   - forwarded to the service and returned to the client, also on 401/403/429 (it is a WebFilter that runs before
     security).

## Alternatives considered
| Option | Why not |
|---|---|
| Every service is a resource server and validates the JWT | Six copies of issuer/audience/role mapping config to keep in sync; every service needs the JWKS. Still the right next step for zero-trust (mTLS + JWT per hop); the header contract keeps that migration local to each service. |
| Forward the token (token relay) | Services would hold customer tokens they could replay elsewhere; a token leaked from logs of any service is a full credential. Headers are only meaningful inside the trusted network. |
| Opaque tokens + introspection | One Keycloak round trip per request: latency and a hard runtime dependency on Keycloak. JWT validation is local. |
| Spring Authorization Server / home-made login | We would own password storage, MFA, brute-force protection, key rotation. Keycloak is the de facto open-source IdP. |
| API keys per agency | No expiry, no user identity, no standard tooling; still useful later for machine-to-machine integrations (client credentials is the OAuth answer). |
| 403 for foreign bookings | Confirms that the id exists. 404 reveals nothing. |

## Consequences
- ➕ Token validation lives in one place and is tested against real RS256 tokens:
  - forged signature, expired token, wrong audience and garbage are all 401;
  - spoofed identity headers are overwritten;
  - the token is not forwarded;
  - customers get 403 on ops routes;
  - unrouted paths are closed.

  A manual check against the real Keycloak container gave the same answers.
- ➕ Services stay simple and testable: an IT can act as any caller by setting two headers.
- ➖ Header trust requires that only the gateway can reach the services. Locally they are reachable on their ports
  (convenient for debugging); in Kubernetes a NetworkPolicy closes that (Phase 8).
- ➖ Revoking a token takes up to its lifetime (300 s): local validation cannot see logouts. Short-lived access
  tokens plus refresh tokens are the standard trade-off.
- ➖ Keycloak runs in dev mode (H2) in compose; production needs its own Postgres, TLS and an optimized build.

## How to defend it
> "The gateway is the only component that ever sees a token. It checks signature, issuer, audience and expiry
> locally against the realm's JWKS, applies coarse role rules per route, then strips whatever identity headers the
> client sent and sets its own from the token. Services do the data-level check, 'is this booking yours', and answer
> 404 for someone else's booking so you can't probe ids. Tokens are not forwarded, so a compromised service can't
> replay them. The price is that services must only be reachable through the gateway, which the network policy
> enforces in Kubernetes."

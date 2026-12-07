package com.tourledger.booking.adapter.in.web;

import com.tourledger.booking.domain.model.Ids.CustomerId;
import jakarta.servlet.http.HttpServletRequest;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Who is calling, as asserted by the API gateway (ADR-0016). The gateway validates the Keycloak JWT, REMOVES any
 * client-sent identity headers and sets its own:
 * <ul>
 *   <li>{@value #CUSTOMER_HEADER}: the customer (agency) the token belongs to;</li>
 *   <li>{@value #ROLES_HEADER}: comma-separated realm roles, e.g. {@code customer} or {@code ops}.</li>
 * </ul>
 * No header means the request did not come through the gateway: a service-to-service or test call inside the
 * trusted network (in Kubernetes a NetworkPolicy only admits the gateway and the platform, Phase 8). Services never
 * parse tokens themselves: one place validates, everyone else reads two headers.
 */
record Caller(String customerId, Set<String> roles) {

    static final String CUSTOMER_HEADER = "X-Customer-Id";
    static final String ROLES_HEADER = "X-User-Roles";
    static final String OPS_ROLE = "ops";

    static Caller from(HttpServletRequest request) {
        String customer = request.getHeader(CUSTOMER_HEADER);
        String roles = request.getHeader(ROLES_HEADER);
        return new Caller(customer == null || customer.isBlank() ? null : customer.strip(),
                roles == null ? Set.of() : Arrays.stream(roles.split(",")).map(String::strip)
                        .filter(r -> !r.isEmpty()).collect(Collectors.toUnmodifiableSet()));
    }

    /** A customer acting for themselves (not ops, not an internal call): sees only their own bookings. */
    boolean isCustomer() {
        return customerId != null && !roles.contains(OPS_ROLE);
    }

    boolean mayAccess(CustomerId owner) {
        return !isCustomer() || customerId.equals(owner.value());
    }
}

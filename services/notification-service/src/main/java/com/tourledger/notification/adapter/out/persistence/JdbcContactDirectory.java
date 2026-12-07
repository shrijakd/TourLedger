package com.tourledger.notification.adapter.out.persistence;

import com.tourledger.notification.application.port.out.ContactDirectory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
class JdbcContactDirectory implements ContactDirectory {

    private final JdbcClient jdbc;

    JdbcContactDirectory(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<String> emailOf(String customerId) {
        return jdbc.sql("SELECT email FROM customer_contact WHERE customer_id = :id")
                .param("id", customerId).query(String.class).optional();
    }

    @Override
    public void upsert(String customerId, String email) {
        jdbc.sql("""
                        INSERT INTO customer_contact (customer_id, email) VALUES (:id, :email)
                        ON CONFLICT (customer_id) DO UPDATE SET email = EXCLUDED.email, updated_at = now()
                        """)
                .param("id", customerId).param("email", email).update();
    }
}

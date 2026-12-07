-- Runs once, on the first start of an empty Postgres volume.
--
-- Database-per-service on ONE Postgres server (local only; see ADR-0004):
--   * each service gets its own database AND its own login role that owns it;
--   * CONNECT is revoked from PUBLIC, so booking's credentials cannot open payment_db;
--   * Kubernetes/production would use separate instances (or managed DBs) per service.
--
-- Dev-only credentials. Never reuse outside docker compose.

CREATE ROLE booking      LOGIN PASSWORD 'booking';
CREATE ROLE supplier     LOGIN PASSWORD 'supplier';
CREATE ROLE payment      LOGIN PASSWORD 'payment';
CREATE ROLE ledger       LOGIN PASSWORD 'ledger';
CREATE ROLE notification LOGIN PASSWORD 'notification';

-- Debezium reads the WAL (REPLICATION) and, per database, only the outbox table
-- (SELECT is granted by each service's Flyway migration that creates the outbox, Phase 3).
CREATE ROLE debezium LOGIN REPLICATION PASSWORD 'debezium';

CREATE DATABASE booking_db      OWNER booking;
CREATE DATABASE supplier_db     OWNER supplier;
CREATE DATABASE payment_db      OWNER payment;
CREATE DATABASE ledger_db       OWNER ledger;
CREATE DATABASE notification_db OWNER notification;

REVOKE CONNECT ON DATABASE booking_db      FROM PUBLIC;
REVOKE CONNECT ON DATABASE supplier_db     FROM PUBLIC;
REVOKE CONNECT ON DATABASE payment_db      FROM PUBLIC;
REVOKE CONNECT ON DATABASE ledger_db       FROM PUBLIC;
REVOKE CONNECT ON DATABASE notification_db FROM PUBLIC;

-- Only the services that own an outbox are captured by Debezium.
GRANT CONNECT ON DATABASE booking_db TO debezium;
GRANT CONNECT ON DATABASE payment_db TO debezium;
GRANT CONNECT ON DATABASE ledger_db  TO debezium;

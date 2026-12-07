-- Demo allotments for every day of 2027, matching the demo tour seeded in booking-service (EU-CLASSIC-27).
-- Repeatable migration: re-applied when this file changes; ON CONFLICT keeps live counters intact.
-- Disable with spring.flyway.locations=classpath:db/migration (tests do).
INSERT INTO inventory (supplier_id, product_code, service_date, supplier_type, capacity)
SELECT p.supplier_id, p.product_code, d::date, p.supplier_type, p.capacity
FROM (VALUES
        ('HTL-PAR-001', 'DBL-STD',     'HOTEL',    500),
        ('HTL-PAR-002', 'SUITE',       'HOTEL',      2),   -- scarce on purpose: demo of optimistic locking
        ('BUS-FR-42',   'COACH-49',    'COACH',     50),
        ('GDE-PAR-3',   'HALF-DAY-EN', 'GUIDE',     50),
        ('LOUVRE',      'ADULT',       'ENTRANCE', 5000),
        ('RST-PAR-9',   'GROUP-MENU',  'RESTAURANT', 400),
        ('TRN-EUROSTAR','PAR-BRU-2ND', 'TRAIN',   2000),
        ('HTL-BRU-010', 'DBL-STD',     'HOTEL',    500),
        ('GDE-BRU-7',   'FULL-DAY-EN', 'GUIDE',     50),
        ('BUS-BE-11',   'COACH-49',    'COACH',     50)
     ) AS p(supplier_id, product_code, supplier_type, capacity)
CROSS JOIN generate_series(DATE '2027-01-01', DATE '2027-12-31', INTERVAL '1 day') AS d
ON CONFLICT (supplier_id, product_code, service_date) DO NOTHING;

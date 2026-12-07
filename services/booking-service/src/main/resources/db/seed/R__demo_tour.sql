-- Demo tour with fixed ids so the README quick start can be copy-pasted.
-- Matches the demo allotments seeded in supplier-service.
INSERT INTO tour (id, code, name, start_date, end_date)
VALUES ('7f3c0000-0000-4000-8000-000000000001', 'EU-CLASSIC-27', 'European Classics: Paris & Brussels',
        DATE '2027-05-03', DATE '2027-05-08')
ON CONFLICT (id) DO NOTHING;

INSERT INTO city_segment (id, tour_id, position, city, country_code, start_date, end_date)
VALUES ('7f3c0000-0000-4000-8000-0000000000a1', '7f3c0000-0000-4000-8000-000000000001', 0, 'Paris', 'FR',
        DATE '2027-05-03', DATE '2027-05-06'),
       ('7f3c0000-0000-4000-8000-0000000000b1', '7f3c0000-0000-4000-8000-000000000001', 1, 'Brussels', 'BE',
        DATE '2027-05-06', DATE '2027-05-08')
ON CONFLICT (id) DO NOTHING;

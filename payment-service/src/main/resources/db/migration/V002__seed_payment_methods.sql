INSERT INTO payment_methods (uid, code, name, provider_method) VALUES
    ('00000000-0000-0000-0000-000000000001', 'BANK_TRANSFER', 'Bank transfer', 'BANK_TRANSFER'),
    ('00000000-0000-0000-0000-000000000002', 'CARD', 'Bank card', 'CARD');

-- an empty country is the rule for every country; a rule with the country wins over it
INSERT INTO payment_method_rules (payment_method_uid, currency_code, country_alpha3, min_amount, max_amount) VALUES
    ('00000000-0000-0000-0000-000000000002', 'UAH', NULL, 10.00, 10000.00),
    ('00000000-0000-0000-0000-000000000002', 'UAH', 'UKR', 10.00, 5000.00),
    ('00000000-0000-0000-0000-000000000002', 'USD', NULL, 1.00, 10000.00),
    ('00000000-0000-0000-0000-000000000002', 'EUR', NULL, 1.00, 10000.00),
    ('00000000-0000-0000-0000-000000000001', 'UAH', 'UKR', 100.00, 100000.00),
    ('00000000-0000-0000-0000-000000000001', 'USD', NULL, 10.00, 100000.00);

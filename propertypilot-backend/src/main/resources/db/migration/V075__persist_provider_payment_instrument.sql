ALTER TABLE payments ADD COLUMN provider_payment_method VARCHAR(80);

ALTER TABLE payments
    ADD CONSTRAINT ck_payments_provider_payment_method
        CHECK (provider_payment_method IS NULL OR length(btrim(provider_payment_method)) > 0);

COMMENT ON COLUMN payments.provider_payment_method IS
    'Provider-reported payment instrument, distinct from the legacy application payment_method classification.';

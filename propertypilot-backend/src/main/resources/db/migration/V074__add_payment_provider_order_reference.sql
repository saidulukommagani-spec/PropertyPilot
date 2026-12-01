ALTER TABLE payments
    ADD COLUMN provider_order_id VARCHAR(255),
    ADD COLUMN provider_order_status VARCHAR(24) NOT NULL DEFAULT 'NOT_APPLICABLE';

ALTER TABLE payments
    ADD CONSTRAINT ck_payments_provider_order_status
        CHECK (provider_order_status IN ('NOT_APPLICABLE', 'CREATING', 'READY', 'UNKNOWN'));

CREATE UNIQUE INDEX uq_payments_provider_order_id
    ON payments (provider, provider_order_id)
    WHERE provider_order_id IS NOT NULL;

COMMENT ON COLUMN payments.provider_order_id IS
    'Provider-issued order reference, distinct from the eventual provider payment transaction ID.';
COMMENT ON COLUMN payments.provider_order_status IS
    'Durable order-creation state; UNKNOWN/CREATING requires reconciliation and must not be blindly retried.';

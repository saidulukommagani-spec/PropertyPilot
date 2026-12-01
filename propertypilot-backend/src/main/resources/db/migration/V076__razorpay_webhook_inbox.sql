CREATE TABLE razorpay_webhook_inbox (
    inbox_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    provider VARCHAR(40) NOT NULL,
    provider_event_id VARCHAR(255) NOT NULL,
    event_type VARCHAR(120),
    payload_sha256 BYTEA NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    processing_status VARCHAR(20) NOT NULL,
    attempt_count INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ,
    lease_token UUID,
    lease_expires_at TIMESTAMPTZ,
    payment_id UUID REFERENCES payments(payment_id) ON DELETE RESTRICT,
    provider_order_id VARCHAR(255),
    provider_payment_id VARCHAR(255),
    amount_minor_units BIGINT,
    currency_code VARCHAR(3),
    provider_status VARCHAR(32),
    provider_captured BOOLEAN,
    safe_error_code VARCHAR(64),
    processing_started_at TIMESTAMPTZ,
    processed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_razorpay_webhook_provider_event UNIQUE(provider, provider_event_id),
    CONSTRAINT ck_razorpay_webhook_provider CHECK (provider = 'RAZORPAY'),
    CONSTRAINT ck_razorpay_webhook_event_id CHECK (length(btrim(provider_event_id)) > 0),
    CONSTRAINT ck_razorpay_webhook_hash CHECK (octet_length(payload_sha256) = 32),
    CONSTRAINT ck_razorpay_webhook_status CHECK (processing_status IN
        ('RECEIVED','PROCESSING','RETRY','PROCESSED','IGNORED','DEAD_LETTER','QUARANTINED')),
    CONSTRAINT ck_razorpay_webhook_attempts CHECK (attempt_count >= 0),
    CONSTRAINT ck_razorpay_webhook_amount CHECK (amount_minor_units IS NULL OR amount_minor_units >= 0),
    CONSTRAINT ck_razorpay_webhook_currency CHECK (currency_code IS NULL OR currency_code ~ '^[A-Z]{3}$'),
    CONSTRAINT ck_razorpay_webhook_lease CHECK (
        (processing_status = 'PROCESSING' AND lease_token IS NOT NULL AND lease_expires_at IS NOT NULL)
        OR (processing_status <> 'PROCESSING' AND lease_token IS NULL AND lease_expires_at IS NULL)
    ),
    CONSTRAINT ck_razorpay_webhook_retry_due CHECK (processing_status <> 'RETRY' OR next_attempt_at IS NOT NULL),
    CONSTRAINT ck_razorpay_webhook_updated CHECK (updated_at >= created_at)
);

CREATE INDEX idx_razorpay_webhook_inbox_due
    ON razorpay_webhook_inbox (processing_status, next_attempt_at, received_at, inbox_id)
    WHERE processing_status IN ('RECEIVED','RETRY');
CREATE INDEX idx_razorpay_webhook_inbox_expired_lease
    ON razorpay_webhook_inbox (lease_expires_at, inbox_id)
    WHERE processing_status = 'PROCESSING';
CREATE INDEX idx_razorpay_webhook_inbox_payment
    ON razorpay_webhook_inbox (payment_id)
    WHERE payment_id IS NOT NULL;
CREATE INDEX idx_razorpay_webhook_inbox_provider_payment
    ON razorpay_webhook_inbox (provider, provider_payment_id)
    WHERE provider_payment_id IS NOT NULL;

CREATE TABLE razorpay_webhook_receipt_conflicts (
    conflict_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    provider VARCHAR(40) NOT NULL,
    provider_event_id VARCHAR(255) NOT NULL,
    original_inbox_id UUID NOT NULL REFERENCES razorpay_webhook_inbox(inbox_id) ON DELETE RESTRICT,
    original_payload_sha256 BYTEA NOT NULL,
    conflicting_payload_sha256 BYTEA NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    safe_error_code VARCHAR(64) NOT NULL,
    CONSTRAINT uq_razorpay_webhook_receipt_conflict UNIQUE
        (provider, provider_event_id, conflicting_payload_sha256),
    CONSTRAINT ck_razorpay_webhook_conflict_provider CHECK (provider = 'RAZORPAY'),
    CONSTRAINT ck_razorpay_webhook_conflict_original_hash CHECK (octet_length(original_payload_sha256) = 32),
    CONSTRAINT ck_razorpay_webhook_conflict_hash CHECK (octet_length(conflicting_payload_sha256) = 32),
    CONSTRAINT ck_razorpay_webhook_conflict_distinct CHECK (original_payload_sha256 <> conflicting_payload_sha256),
    CONSTRAINT ck_razorpay_webhook_conflict_error CHECK (length(btrim(safe_error_code)) > 0)
);

CREATE INDEX idx_razorpay_webhook_conflicts_event
    ON razorpay_webhook_receipt_conflicts (provider, provider_event_id, received_at DESC);

CREATE TABLE razorpay_webhook_inbox_audit (
    audit_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    inbox_id UUID NOT NULL REFERENCES razorpay_webhook_inbox(inbox_id) ON DELETE RESTRICT,
    conflict_id UUID REFERENCES razorpay_webhook_receipt_conflicts(conflict_id) ON DELETE RESTRICT,
    action_code VARCHAR(40) NOT NULL,
    previous_status VARCHAR(20),
    resulting_status VARCHAR(20) NOT NULL,
    actor_type VARCHAR(16) NOT NULL,
    actor_user_id UUID REFERENCES users(user_id) ON DELETE SET NULL,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    attempt_count INTEGER NOT NULL DEFAULT 0,
    safe_outcome_code VARCHAR(64) NOT NULL,
    payload_sha256 BYTEA,
    reason TEXT,
    previous_payment_status VARCHAR(30),
    resulting_payment_status VARCHAR(30),
    CONSTRAINT ck_razorpay_webhook_audit_action CHECK (action_code IN ('RECEIVED','QUARANTINED','IGNORED','RECEIPT_CONFLICT')),
    CONSTRAINT ck_razorpay_webhook_audit_state CHECK (
        previous_status IS NULL OR previous_status IN
        ('RECEIVED','PROCESSING','RETRY','PROCESSED','IGNORED','DEAD_LETTER','QUARANTINED')),
    CONSTRAINT ck_razorpay_webhook_audit_result CHECK (resulting_status IN
        ('RECEIVED','PROCESSING','RETRY','PROCESSED','IGNORED','DEAD_LETTER','QUARANTINED')),
    CONSTRAINT ck_razorpay_webhook_audit_actor CHECK (actor_type IN ('SYSTEM','ADMIN')),
    CONSTRAINT ck_razorpay_webhook_audit_attempts CHECK (attempt_count >= 0),
    CONSTRAINT ck_razorpay_webhook_audit_hash CHECK (payload_sha256 IS NULL OR octet_length(payload_sha256) = 32),
    CONSTRAINT ck_razorpay_webhook_audit_conflict CHECK (action_code <> 'RECEIPT_CONFLICT' OR conflict_id IS NOT NULL)
);

CREATE INDEX idx_razorpay_webhook_audit_inbox_time
    ON razorpay_webhook_inbox_audit (inbox_id, occurred_at, audit_id);

CREATE OR REPLACE FUNCTION prevent_razorpay_webhook_audit_mutation()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION 'razorpay_webhook_inbox_audit records are append-only';
END;
$$;

CREATE TRIGGER trg_razorpay_webhook_audit_prevent_update
BEFORE UPDATE ON razorpay_webhook_inbox_audit
FOR EACH ROW EXECUTE FUNCTION prevent_razorpay_webhook_audit_mutation();

CREATE TRIGGER trg_razorpay_webhook_audit_prevent_delete
BEFORE DELETE ON razorpay_webhook_inbox_audit
FOR EACH ROW EXECUTE FUNCTION prevent_razorpay_webhook_audit_mutation();

COMMENT ON TABLE razorpay_webhook_inbox IS
    'Durable, deduplicated Razorpay webhook receipts; stores normalized facts and body digest, never the raw body.';
COMMENT ON TABLE razorpay_webhook_receipt_conflicts IS
    'Signed duplicate Razorpay event IDs whose exact-body digest conflicts with the original durable receipt.';
COMMENT ON TABLE razorpay_webhook_inbox_audit IS
    'Append-only audit trail for Razorpay webhook receipt, quarantine and conflict events.';

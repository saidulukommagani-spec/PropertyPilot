ALTER TABLE services
    ADD COLUMN advance_payment_percentage NUMERIC(5,2);

ALTER TABLE services
    ADD CONSTRAINT ck_services_advance_payment_percentage
        CHECK (advance_payment_percentage IS NULL OR advance_payment_percentage BETWEEN 0 AND 100);

ALTER TABLE pricing_estimates
    ADD COLUMN advance_payment_percentage NUMERIC(5,2),
    ADD COLUMN required_advance_amount NUMERIC(15,2);

ALTER TABLE pricing_estimates
    ADD CONSTRAINT ck_estimates_advance_snapshot
        CHECK (
            (advance_payment_percentage IS NULL AND required_advance_amount IS NULL)
            OR (advance_payment_percentage BETWEEN 0 AND 100
                AND required_advance_amount >= 0
                AND required_advance_amount <= total_amount)
        );

ALTER TABLE invoices ALTER COLUMN issued_at DROP NOT NULL;

-- Draft invoices are not issued tax/commercial documents. Earlier schema defaults
-- populated issued_at even for drafts, so normalize those rows to the lifecycle rule.
UPDATE invoices SET issued_at = NULL, due_at = NULL WHERE status = 'DRAFT';

ALTER TABLE invoices
    ADD CONSTRAINT ck_invoices_issued_after_draft
        CHECK ((status IN ('DRAFT', 'CANCELLED') AND issued_at IS NULL)
            OR (status = 'CANCELLED' AND issued_at IS NOT NULL)
            OR (status <> 'DRAFT' AND issued_at IS NOT NULL));

CREATE OR REPLACE FUNCTION prevent_accepted_quote_price_changes()
RETURNS TRIGGER AS $$
BEGIN
    IF OLD.status = 'ACCEPTED' AND (
        NEW.subtotal IS DISTINCT FROM OLD.subtotal
        OR NEW.discount_amount IS DISTINCT FROM OLD.discount_amount
        OR NEW.tax_amount IS DISTINCT FROM OLD.tax_amount
        OR NEW.total_amount IS DISTINCT FROM OLD.total_amount
        OR NEW.currency_code IS DISTINCT FROM OLD.currency_code
        OR NEW.calculation_snapshot IS DISTINCT FROM OLD.calculation_snapshot
        OR NEW.advance_payment_percentage IS DISTINCT FROM OLD.advance_payment_percentage
        OR NEW.required_advance_amount IS DISTINCT FROM OLD.required_advance_amount
    ) THEN
        RAISE EXCEPTION 'Accepted quote pricing and advance terms are immutable';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_accepted_quote_pricing_immutable
BEFORE UPDATE ON pricing_estimates
FOR EACH ROW EXECUTE FUNCTION prevent_accepted_quote_price_changes();

ALTER TABLE payments ADD COLUMN provider_checkout_url TEXT;

package com.propertypilot.infrastructure.persistence.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.util.UUID;

/** PostgreSQL receipt writes use ON CONFLICT so duplicate delivery never aborts the transaction. */
@Repository
public class RazorpayWebhookReceiptStore {
    private final JdbcTemplate jdbc;
    public RazorpayWebhookReceiptStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public UUID insertReceipt(String eventId, byte[] digest, String eventType, String status,
                              String errorCode, String paymentId, String orderId, String providerPaymentId,
                              Long amount, String currency, String providerStatus, Boolean captured) {
        return jdbc.query("""
                INSERT INTO razorpay_webhook_inbox
                    (provider, provider_event_id, event_type, payload_sha256, processing_status,
                     safe_error_code, payment_id, provider_order_id, provider_payment_id,
                     amount_minor_units, currency_code, provider_status, provider_captured)
                VALUES ('RAZORPAY', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (provider, provider_event_id) DO NOTHING
                RETURNING inbox_id
                """, rs -> rs.next() ? rs.getObject(1, UUID.class) : null,
                eventId, eventType, digest, status, errorCode,
                paymentId == null ? null : UUID.fromString(paymentId), orderId, providerPaymentId,
                amount, currency, providerStatus, captured);
    }

    public ExistingReceipt findReceipt(String eventId) {
        return jdbc.queryForObject("""
                SELECT inbox_id, payload_sha256 FROM razorpay_webhook_inbox
                WHERE provider='RAZORPAY' AND provider_event_id=?
                """, (rs, row) -> new ExistingReceipt(rs.getObject(1, UUID.class), rs.getBytes(2)), eventId);
    }

    public String findStatus(UUID inboxId) {
        return jdbc.queryForObject("SELECT processing_status FROM razorpay_webhook_inbox WHERE inbox_id=?",
                String.class, inboxId);
    }

    public UUID insertConflict(String eventId, UUID inboxId, byte[] originalDigest, byte[] conflictingDigest) {
        return jdbc.query("""
                INSERT INTO razorpay_webhook_receipt_conflicts
                    (provider, provider_event_id, original_inbox_id, original_payload_sha256,
                     conflicting_payload_sha256, safe_error_code)
                VALUES ('RAZORPAY', ?, ?, ?, ?, 'EVENT_ID_PAYLOAD_CONFLICT')
                ON CONFLICT (provider, provider_event_id, conflicting_payload_sha256) DO NOTHING
                RETURNING conflict_id
                """, rs -> rs.next() ? rs.getObject(1, UUID.class) : null,
                eventId, inboxId, originalDigest, conflictingDigest);
    }

    public void appendAudit(UUID inboxId, UUID conflictId, String action, String previousState,
                            String resultingState, String safeCode, byte[] digest) {
        jdbc.update("""
                INSERT INTO razorpay_webhook_inbox_audit
                    (inbox_id, conflict_id, action_code, previous_status, resulting_status,
                     actor_type, attempt_count, safe_outcome_code, payload_sha256)
                VALUES (?, ?, ?, ?, ?, 'SYSTEM', 0, ?, ?)
                """, inboxId, conflictId, action, previousState, resultingState, safeCode, digest);
    }

    public record ExistingReceipt(UUID id, byte[] digest) { }
}

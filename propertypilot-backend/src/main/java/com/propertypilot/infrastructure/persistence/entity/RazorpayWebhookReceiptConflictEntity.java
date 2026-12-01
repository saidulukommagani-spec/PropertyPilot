package com.propertypilot.infrastructure.persistence.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import java.time.OffsetDateTime;
import java.util.UUID;

@Entity
@Table(name = "razorpay_webhook_receipt_conflicts",
        uniqueConstraints = @UniqueConstraint(name = "uq_razorpay_webhook_receipt_conflict",
                columnNames = {"provider", "provider_event_id", "conflicting_payload_sha256"}))
public class RazorpayWebhookReceiptConflictEntity {
    @Id @GeneratedValue(strategy = GenerationType.UUID) @Column(name = "conflict_id") private UUID conflictId;
    @Column(name = "provider", nullable = false, length = 40) private String provider;
    @Column(name = "provider_event_id", nullable = false, length = 255) private String providerEventId;
    @Column(name = "original_inbox_id", nullable = false) private UUID originalInboxId;
    @JdbcTypeCode(SqlTypes.VARBINARY) @Column(name = "original_payload_sha256", nullable = false, columnDefinition = "bytea") private byte[] originalPayloadSha256;
    @JdbcTypeCode(SqlTypes.VARBINARY) @Column(name = "conflicting_payload_sha256", nullable = false, columnDefinition = "bytea") private byte[] conflictingPayloadSha256;
    @Column(name = "received_at", nullable = false) private OffsetDateTime receivedAt;
    @Column(name = "safe_error_code", nullable = false, length = 64) private String safeErrorCode;
    protected RazorpayWebhookReceiptConflictEntity() { }
}

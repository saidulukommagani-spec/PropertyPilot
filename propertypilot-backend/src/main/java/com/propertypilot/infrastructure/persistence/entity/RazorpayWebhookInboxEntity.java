package com.propertypilot.infrastructure.persistence.entity;

import com.propertypilot.domain.enums.RazorpayWebhookInboxStatus;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.OffsetDateTime;
import java.util.UUID;

@Entity
@Table(name = "razorpay_webhook_inbox",
        uniqueConstraints = @UniqueConstraint(name = "uq_razorpay_webhook_provider_event",
                columnNames = {"provider", "provider_event_id"}))
public class RazorpayWebhookInboxEntity {
    @Id @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "inbox_id") private UUID inboxId;
    @Column(name = "provider", nullable = false, length = 40) private String provider;
    @Column(name = "provider_event_id", nullable = false, length = 255) private String providerEventId;
    @Column(name = "event_type", length = 120) private String eventType;
    @JdbcTypeCode(SqlTypes.VARBINARY) @Column(name = "payload_sha256", nullable = false, columnDefinition = "bytea")
    private byte[] payloadSha256;
    @Column(name = "received_at", nullable = false) private OffsetDateTime receivedAt;
    @Enumerated(EnumType.STRING) @Column(name = "processing_status", nullable = false, length = 20)
    private RazorpayWebhookInboxStatus processingStatus;
    @Column(name = "attempt_count", nullable = false) private int attemptCount;
    @Column(name = "next_attempt_at") private OffsetDateTime nextAttemptAt;
    @Column(name = "lease_token") private UUID leaseToken;
    @Column(name = "lease_expires_at") private OffsetDateTime leaseExpiresAt;
    @Column(name = "payment_id") private UUID paymentId;
    @Column(name = "provider_order_id", length = 255) private String providerOrderId;
    @Column(name = "provider_payment_id", length = 255) private String providerPaymentId;
    @Column(name = "amount_minor_units") private Long amountMinorUnits;
    @Column(name = "currency_code", length = 3) private String currencyCode;
    @Column(name = "provider_status", length = 32) private String providerStatus;
    @Column(name = "provider_captured") private Boolean providerCaptured;
    @Column(name = "safe_error_code", length = 64) private String safeErrorCode;
    @Column(name = "processing_started_at") private OffsetDateTime processingStartedAt;
    @Column(name = "processed_at") private OffsetDateTime processedAt;
    @Column(name = "created_at", nullable = false) private OffsetDateTime createdAt;
    @Column(name = "updated_at", nullable = false) private OffsetDateTime updatedAt;
    protected RazorpayWebhookInboxEntity() { }
}

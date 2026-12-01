package com.propertypilot.infrastructure.persistence.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import java.time.OffsetDateTime;
import java.util.UUID;

@Entity
@Table(name = "razorpay_webhook_inbox_audit")
public class RazorpayWebhookInboxAuditEntity {
    @Id @GeneratedValue(strategy = GenerationType.UUID) @Column(name = "audit_id") private UUID auditId;
    @Column(name = "inbox_id", nullable = false) private UUID inboxId;
    @Column(name = "conflict_id") private UUID conflictId;
    @Column(name = "action_code", nullable = false, length = 40) private String actionCode;
    @Column(name = "previous_status", length = 20) private String previousStatus;
    @Column(name = "resulting_status", nullable = false, length = 20) private String resultingStatus;
    @Column(name = "actor_type", nullable = false, length = 16) private String actorType;
    @Column(name = "actor_user_id") private UUID actorUserId;
    @Column(name = "occurred_at", nullable = false) private OffsetDateTime occurredAt;
    @Column(name = "attempt_count", nullable = false) private int attemptCount;
    @Column(name = "safe_outcome_code", nullable = false, length = 64) private String safeOutcomeCode;
    @JdbcTypeCode(SqlTypes.VARBINARY) @Column(name = "payload_sha256", columnDefinition = "bytea") private byte[] payloadSha256;
    @Column(columnDefinition = "text") private String reason;
    @Column(name = "previous_payment_status", length = 30) private String previousPaymentStatus;
    @Column(name = "resulting_payment_status", length = 30) private String resultingPaymentStatus;
    protected RazorpayWebhookInboxAuditEntity() { }
}

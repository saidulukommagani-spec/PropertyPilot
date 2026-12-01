package com.propertypilot.application.service.impl;

import com.propertypilot.application.dto.RazorpayWebhookEnvelope;
import com.propertypilot.domain.enums.RazorpayWebhookInboxStatus;
import com.propertypilot.infrastructure.payment.RazorpayWebhookSignatureVerifier;
import com.propertypilot.infrastructure.persistence.repository.RazorpayWebhookReceiptStore;
import com.propertypilot.web.exception.BusinessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

@Service
public class RazorpayWebhookIngressService {
    private final RazorpayWebhookSignatureVerifier signatureVerifier;
    private final RazorpayWebhookEnvelopeParser parser;
    private final RazorpayWebhookReceiptStore receiptStore;

    public RazorpayWebhookIngressService(RazorpayWebhookSignatureVerifier signatureVerifier,
                                         RazorpayWebhookEnvelopeParser parser,
                                         RazorpayWebhookReceiptStore receiptStore) {
        this.signatureVerifier = signatureVerifier;
        this.parser = parser;
        this.receiptStore = receiptStore;
    }

    /** The transaction commits before the proxied call returns to the controller. */
    @Transactional
    public void receive(byte[] rawBody, String signature, String eventId) {
        signatureVerifier.verify(rawBody, signature);
        validateEventId(eventId);
        byte[] digest = sha256(rawBody);
        RazorpayWebhookEnvelope envelope = parser.parse(rawBody);
        String status = envelope.malformed() ? RazorpayWebhookInboxStatus.QUARANTINED.name()
                : envelope.supported() ? RazorpayWebhookInboxStatus.RECEIVED.name()
                : RazorpayWebhookInboxStatus.IGNORED.name();
        String errorCode = envelope.malformed() ? "MALFORMED_ENVELOPE"
                : envelope.supported() ? null : "UNSUPPORTED_EVENT";

        UUID insertedId = receiptStore.insertReceipt(eventId, digest, envelope.eventType(), status, errorCode,
                null, envelope.providerOrderId(), envelope.providerPaymentId(), envelope.amountMinorUnits(),
                envelope.currencyCode(), envelope.providerStatus(), envelope.captured());
        if (insertedId != null) {
            String action = envelope.malformed() ? "QUARANTINED" : envelope.supported() ? "RECEIVED" : "IGNORED";
            receiptStore.appendAudit(insertedId, null, action, null, status, errorCode == null ? action : errorCode, digest);
            return;
        }

        RazorpayWebhookReceiptStore.ExistingReceipt original = receiptStore.findReceipt(eventId);
        if (MessageDigest.isEqual(original.digest(), digest)) return;

        UUID conflictId = receiptStore.insertConflict(eventId, original.id(), original.digest(), digest);
        if (conflictId != null) {
            receiptStore.appendAudit(original.id(), conflictId, "RECEIPT_CONFLICT", statusOfOriginal(original.id()),
                    statusOfOriginal(original.id()), "EVENT_ID_PAYLOAD_CONFLICT", digest);
        }
    }

    private String statusOfOriginal(UUID inboxId) {
        return receiptStore.findStatus(inboxId);
    }

    private void validateEventId(String eventId) {
        if (eventId == null || eventId.isBlank() || eventId.length() > 255
                || !eventId.matches("[A-Za-z0-9._:-]+")) {
            throw new BusinessException("Invalid Razorpay event ID");
        }
    }

    private static byte[] sha256(byte[] body) {
        try { return MessageDigest.getInstance("SHA-256").digest(body); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}

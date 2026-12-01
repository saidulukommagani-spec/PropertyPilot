package com.propertypilot.application.service.impl;

import com.propertypilot.application.dto.PaymentResponse;
import com.propertypilot.application.dto.PaymentSettlementEvent;
import com.propertypilot.application.service.PaymentProviderGateway;
import com.propertypilot.application.service.ServiceRequestService;
import com.propertypilot.domain.enums.BillingEntityType;
import com.propertypilot.domain.enums.InvoiceStatus;
import com.propertypilot.domain.enums.InvoiceType;
import com.propertypilot.domain.enums.PaymentStatus;
import com.propertypilot.infrastructure.persistence.entity.InvoiceEntity;
import com.propertypilot.infrastructure.persistence.entity.PaymentEntity;
import com.propertypilot.infrastructure.persistence.repository.CustomerSubscriptionRepository;
import com.propertypilot.infrastructure.persistence.repository.InvoiceRepository;
import com.propertypilot.infrastructure.persistence.repository.PaymentRepository;
import com.propertypilot.web.exception.BusinessException;
import com.propertypilot.web.exception.ResourceNotFoundException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.UUID;

/** The single transactional writer for verified payment settlement effects. */
@Service
public class PaymentSettlementCoordinator {
    private final PaymentRepository payments;
    private final InvoiceRepository invoices;
    private final CustomerSubscriptionRepository subscriptions;
    private final ServiceRequestService serviceRequests;

    public PaymentSettlementCoordinator(PaymentRepository payments, InvoiceRepository invoices,
            CustomerSubscriptionRepository subscriptions, ServiceRequestService serviceRequests) {
        this.payments = payments;
        this.invoices = invoices;
        this.subscriptions = subscriptions;
        this.serviceRequests = serviceRequests;
    }

    @Transactional
    public PaymentResponse settleEvent(PaymentSettlementEvent event) {
        if ("RAZORPAY".equalsIgnoreCase(event.provider()))
            throw new BusinessException("Razorpay settlement requires verified Checkout confirmation");
        var priorEvent = payments.findByProviderEventId(event.eventId());
        if (priorEvent.isPresent()) {
            PaymentEntity prior = priorEvent.get();
            if (!matches(prior, event)) throw new BusinessException("Settlement event id was already used with different payment facts");
            return PaymentResponseMapper.map(prior);
        }
        UUID invoiceId = payments.findInvoiceIdByProviderAndProviderPaymentId(event.provider(), event.providerPaymentId())
                .orElseThrow(() -> new ResourceNotFoundException("Pending payment not found"));
        InvoiceEntity invoice = invoices.findByIdForUpdate(invoiceId)
                .orElseThrow(() -> new ResourceNotFoundException("Invoice not found"));
        PaymentEntity payment = payments.findByProviderAndProviderPaymentIdForUpdate(event.provider(), event.providerPaymentId())
                .orElseThrow(() -> new ResourceNotFoundException("Pending payment not found"));
        if (event.eventId().equals(payment.getProviderEventId())) {
            if (!matches(payment, event)) throw new BusinessException("Settlement event id was already used with different payment facts");
            return PaymentResponseMapper.map(payment);
        }
        assertFacts(invoice, payment, event.invoiceId(), event.amount(), event.currencyCode());
        if (payment.getPaymentStatus() != PaymentStatus.PENDING) throw new BusinessException("Only pending payments can be settled");
        if ("FAILED".equalsIgnoreCase(event.status()) && (event.failureReason() == null || event.failureReason().isBlank())) {
            throw new BusinessException("A failed settlement event must include a failure reason");
        }
        payment.setProviderEventId(event.eventId());
        payment.setPaymentDate(event.settledAt());
        if (isSuccess(event.status())) {
            persistSuccess(invoice, payment, event.settledAt(), null);
        } else if ("FAILED".equalsIgnoreCase(event.status())) {
            payment.setPaymentStatus(PaymentStatus.FAILED);
            payment.setFailureReason(event.failureReason());
        } else {
            throw new BusinessException("Unsupported settlement status");
        }
        try { payments.saveAndFlush(payment); }
        catch (DataIntegrityViolationException exception) { throw new BusinessException("Settlement event was already processed"); }
        invoices.save(invoice);
        applyPostSettlement(invoice, payment, event.settledAt());
        return PaymentResponseMapper.map(payment);
    }

    @Transactional
    public PaymentResponse settleCapturedCheckout(UUID paymentId, PaymentProviderGateway.ProviderPayment facts) {
        UUID invoiceId = payments.findInvoiceIdByPaymentId(paymentId).orElse(null);
        if (invoiceId == null) {
            if (payments.existsById(paymentId)) throw new BusinessException("Payment has no invoice");
            throw new ResourceNotFoundException("Payment not found");
        }
        InvoiceEntity invoice = invoices.findByIdForUpdate(invoiceId)
                .orElseThrow(() -> new ResourceNotFoundException("Invoice not found"));
        PaymentEntity payment = payments.findByPaymentIdForUpdate(paymentId)
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found"));
        if (!"RAZORPAY".equalsIgnoreCase(payment.getProvider())
                || payment.getProviderOrderStatus() != com.propertypilot.domain.enums.ProviderOrderStatus.READY
                || !Objects.equals(payment.getProviderOrderId(), facts.orderId())
                || (payment.getProviderPaymentId() != null
                    && !Objects.equals(payment.getProviderPaymentId(), facts.id()))
                || !Objects.equals(payment.getAmount().movePointRight(2).longValueExact(), facts.amountMinorUnits())
                || !"INR".equalsIgnoreCase(payment.getCurrencyCode())
                || !"INR".equalsIgnoreCase(facts.currencyCode())
                || !"captured".equalsIgnoreCase(facts.status()) || !facts.captured()) {
            throw new BusinessException("Verified Razorpay payment does not match the local payment intent");
        }
        if (payment.getPaymentStatus() == PaymentStatus.SUCCESS && payment.getSettledAt() != null) {
            if (!Objects.equals(payment.getProviderPaymentMethod(), normalizeMethod(facts.method())))
                throw new BusinessException("Captured payment replay has conflicting provider facts");
            return PaymentResponseMapper.map(payment);
        }
        if (payment.getPaymentStatus() != PaymentStatus.PENDING)
            throw new BusinessException("Only pending payments can be settled");
        assertFacts(invoice, payment, invoiceId, payment.getAmount(), payment.getCurrencyCode());
        payment.setProviderPaymentMethod(normalizeMethod(facts.method()));
        OffsetDateTime settledAt = OffsetDateTime.now();
        persistSuccess(invoice, payment, settledAt, facts.id());
        payments.saveAndFlush(payment);
        invoices.save(invoice);
        applyPostSettlement(invoice, payment, settledAt);
        return PaymentResponseMapper.map(payment);
    }

    @Transactional
    public PaymentResponse markProviderFailed(UUID paymentId, String orderId,
            PaymentProviderGateway.ProviderPayment facts) {
        PaymentEntity preflight = payments.findById(paymentId)
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found"));
        UUID invoiceId = preflight.getInvoice().getInvoiceId();
        InvoiceEntity invoice = invoices.findByIdForUpdate(invoiceId).orElseThrow();
        PaymentEntity payment = payments.findByPaymentIdForUpdate(paymentId).orElseThrow();
        if (payment.getPaymentStatus() == PaymentStatus.FAILED) {
            if (!Objects.equals(payment.getProviderPaymentId(), facts.id())
                    || !Objects.equals(payment.getProviderPaymentMethod(), normalizeMethod(facts.method())))
                throw new BusinessException("Failed payment replay has conflicting provider facts");
            return PaymentResponseMapper.map(payment);
        }
        if (payment.getPaymentStatus() != PaymentStatus.PENDING) throw new BusinessException("Only pending payments can fail");
        if (!"RAZORPAY".equalsIgnoreCase(payment.getProvider())
                || payment.getProviderOrderStatus() != com.propertypilot.domain.enums.ProviderOrderStatus.READY
                || !Objects.equals(payment.getProviderOrderId(), orderId)
                || !Objects.equals(payment.getProviderOrderId(), preflight.getProviderOrderId())
                || !Objects.equals(payment.getAmount().movePointRight(2).longValueExact(), facts.amountMinorUnits())
                || !Objects.equals(payment.getCurrencyCode(), facts.currencyCode())
                || !Objects.equals(orderId, facts.orderId())
                || !"failed".equalsIgnoreCase(facts.status()) || facts.captured())
            throw new BusinessException("Payment Order changed during verification");
        payment.setProviderPaymentId(facts.id());
        payment.setProviderPaymentMethod(normalizeMethod(facts.method()));
        payment.setPaymentStatus(PaymentStatus.FAILED);
        payment.setFailureReason("Razorpay reported payment failed");
        payments.saveAndFlush(payment);
        return PaymentResponseMapper.map(payment);
    }

    private void persistSuccess(InvoiceEntity invoice, PaymentEntity payment, OffsetDateTime settledAt,
            String providerPaymentId) {
        BigDecimal total = invoice.getInvoiceAmount().add(invoice.getTaxAmount());
        BigDecimal priorSettled = payments.sumVerifiedSettledAmountByInvoiceAndCurrency(
                invoice.getInvoiceId(), PaymentStatus.SUCCESS, invoice.getCurrencyCode());
        if (priorSettled.add(payment.getAmount()).compareTo(total) > 0)
            throw new BusinessException("Settlement exceeds the invoice balance");
        payment.setPaymentStatus(PaymentStatus.SUCCESS);
        payment.setSettledAt(settledAt);
        payment.setPaymentDate(settledAt);
        if (providerPaymentId != null) payment.setProviderPaymentId(providerPaymentId);
        BigDecimal newSettled = priorSettled.add(payment.getAmount());
        boolean draftServiceInvoice = invoice.getStatus() == InvoiceStatus.DRAFT
                && invoice.getEntityType() == BillingEntityType.SERVICE_REQUEST;
        if (!draftServiceInvoice) {
            if (newSettled.compareTo(total) >= 0) {
                invoice.setStatus(InvoiceStatus.PAID); invoice.setPaidAt(settledAt);
            } else if (invoice.getDueAt() != null && invoice.getDueAt().isBefore(OffsetDateTime.now())) {
                invoice.setStatus(InvoiceStatus.OVERDUE);
            } else invoice.setStatus(InvoiceStatus.PARTIALLY_PAID);
        }
    }

    private void applyPostSettlement(InvoiceEntity invoice, PaymentEntity payment, OffsetDateTime settledAt) {
        if (payment.getPaymentStatus() == PaymentStatus.SUCCESS
                && invoice.getEntityType() == BillingEntityType.SERVICE_REQUEST && invoice.getStatus() == InvoiceStatus.DRAFT)
            serviceRequests.advancePaymentSettled(invoice.getEntityId());
        if (invoice.getStatus() == InvoiceStatus.PAID && invoice.getEntityType() == BillingEntityType.SUBSCRIPTION
                && invoice.getInvoiceType() == InvoiceType.SUBSCRIPTION_FEE) {
            subscriptions.findById(invoice.getEntityId()).ifPresent(subscription -> {
                if ("PENDING".equalsIgnoreCase(subscription.getStatus())
                        && subscription.getCustomer().getCustomerId().equals(invoice.getCustomer().getCustomerId())) {
                    subscription.setStatus("ACTIVE"); subscriptions.save(subscription);
                }
            });
        }
    }

    private static void assertFacts(InvoiceEntity invoice, PaymentEntity payment, UUID invoiceId,
            BigDecimal amount, String currency) {
        if (!invoice.getInvoiceId().equals(invoiceId) || payment.getInvoice() == null
                || !payment.getInvoice().getInvoiceId().equals(invoice.getInvoiceId())
                || payment.getAmount().compareTo(amount) != 0
                || !payment.getCurrencyCode().trim().equalsIgnoreCase(currency.trim()))
            throw new BusinessException("Settlement facts do not match the registered payment");
    }

    private static boolean isSuccess(String status) {
        return "SUCCEEDED".equalsIgnoreCase(status) || "SUCCESS".equalsIgnoreCase(status);
    }

    private static boolean matches(PaymentEntity payment, PaymentSettlementEvent event) {
        PaymentStatus expected = isSuccess(event.status()) ? PaymentStatus.SUCCESS
                : "FAILED".equalsIgnoreCase(event.status()) ? PaymentStatus.FAILED : null;
        return expected != null && event.eventId().equals(payment.getProviderEventId())
                && payment.getProvider() != null && payment.getProvider().trim().equalsIgnoreCase(event.provider().trim())
                && Objects.equals(payment.getProviderPaymentId(), event.providerPaymentId())
                && payment.getInvoice() != null && payment.getInvoice().getInvoiceId().equals(event.invoiceId())
                && payment.getAmount().compareTo(event.amount()) == 0
                && payment.getCurrencyCode().trim().equalsIgnoreCase(event.currencyCode().trim())
                && expected == payment.getPaymentStatus() && event.settledAt().equals(payment.getPaymentDate())
                && (expected != PaymentStatus.SUCCESS || event.settledAt().equals(payment.getSettledAt()))
                && Objects.equals(payment.getFailureReason(), event.failureReason());
    }

    private static String normalizeMethod(String method) {
        if (method == null || method.isBlank() || method.length() > 80) return null;
        return method.trim().toUpperCase(java.util.Locale.ROOT);
    }
}

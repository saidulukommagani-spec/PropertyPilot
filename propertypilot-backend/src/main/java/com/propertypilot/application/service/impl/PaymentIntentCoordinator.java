package com.propertypilot.application.service.impl;

import com.propertypilot.application.dto.CreatePaymentRequest;
import com.propertypilot.application.dto.PaymentResponse;
import com.propertypilot.application.service.PaymentProviderGateway;
import com.propertypilot.application.service.ServiceRequestService;
import com.propertypilot.domain.enums.BillingEntityType;
import com.propertypilot.domain.enums.InvoiceStatus;
import com.propertypilot.domain.enums.PaymentStatus;
import com.propertypilot.domain.enums.ProviderOrderStatus;
import com.propertypilot.infrastructure.persistence.entity.InvoiceEntity;
import com.propertypilot.infrastructure.persistence.entity.PaymentEntity;
import com.propertypilot.infrastructure.persistence.repository.InvoiceRepository;
import com.propertypilot.infrastructure.persistence.repository.PaymentRepository;
import com.propertypilot.security.SecurityService;
import com.propertypilot.web.exception.BusinessException;
import com.propertypilot.web.exception.ResourceNotFoundException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.hibernate.exception.ConstraintViolationException;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

/** Short database transactions around an external order call; no invoice lock is held over network I/O. */
@Service
public class PaymentIntentCoordinator {
    private static final String IDEMPOTENCY_KEY_CONSTRAINT = "uq_payments_idempotency_key";
    private final PaymentRepository paymentRepository;
    private final InvoiceRepository invoiceRepository;
    private final SecurityService securityService;
    private final PaymentProviderGateway gateway;
    private final ServiceRequestService serviceRequestService;

    public PaymentIntentCoordinator(PaymentRepository paymentRepository, InvoiceRepository invoiceRepository,
            SecurityService securityService, PaymentProviderGateway gateway,
            ServiceRequestService serviceRequestService) {
        this.paymentRepository = paymentRepository;
        this.invoiceRepository = invoiceRepository;
        this.securityService = securityService;
        this.gateway = gateway;
        this.serviceRequestService = serviceRequestService;
    }

    @Transactional
    public Reservation reserve(UUID invoiceId, CreatePaymentRequest request) {
        InvoiceEntity invoice = invoiceRepository.findByIdForUpdate(invoiceId)
                .orElseThrow(() -> new ResourceNotFoundException("Invoice not found"));
        securityService.validateInvoiceAccess(invoice);
        if (request.getIdempotencyKey() == null || request.getIdempotencyKey().isBlank()) {
            throw new BusinessException("A stable idempotency key is required");
        }
        if (request.getAmount() == null || request.getAmount().signum() <= 0) {
            throw new BusinessException("Payment amount must be greater than zero");
        }
        BigDecimal amount;
        try {
            amount = request.getAmount().setScale(2, java.math.RoundingMode.UNNECESSARY);
        } catch (ArithmeticException invalidPrecision) {
            throw new BusinessException("Payment amount cannot exceed two currency decimal places");
        }

        var existing = paymentRepository.findByIdempotencyKey(request.getIdempotencyKey());
        if (existing.isPresent()) {
            PaymentEntity prior = existing.get();
            if (prior.getInvoice() == null || !prior.getInvoice().getInvoiceId().equals(invoiceId)
                    || prior.getCustomer() == null
                    || !prior.getCustomer().getCustomerId().equals(invoice.getCustomer().getCustomerId())
                    || prior.getAmount().compareTo(amount) != 0
                    || !prior.getCurrencyCode().equalsIgnoreCase(invoice.getCurrencyCode())
                    || prior.getProvider() == null
                    || !prior.getProvider().equalsIgnoreCase(gateway.providerName())) {
                throw new BusinessException("Idempotency key was already used with different payment facts");
            }
            return new Reservation(PaymentResponseMapper.map(prior), prior.getPaymentId(), null,
                    prior.getAmount(), prior.getCurrencyCode(), false);
        }

        boolean serviceAdvanceDraft = invoice.getStatus() == InvoiceStatus.DRAFT
                && invoice.getEntityType() == BillingEntityType.SERVICE_REQUEST;
        if (!serviceAdvanceDraft && invoice.getStatus() != InvoiceStatus.SENT
                && invoice.getStatus() != InvoiceStatus.PARTIALLY_PAID
                && invoice.getStatus() != InvoiceStatus.OVERDUE) {
            throw new BusinessException("Invoice is not open for payment");
        }
        BigDecimal total = invoice.getInvoiceAmount().add(invoice.getTaxAmount());
        BigDecimal settled = paymentRepository.sumVerifiedSettledAmountByInvoiceAndCurrency(
                invoiceId, PaymentStatus.SUCCESS, invoice.getCurrencyCode());
        BigDecimal pending = paymentRepository.sumAmountByInvoiceAndStatus(invoiceId, PaymentStatus.PENDING);
        BigDecimal allocated = settled.add(pending);
        if (amount.add(allocated).compareTo(total) > 0) {
            throw new BusinessException("Payment amount exceeds the outstanding invoice balance");
        }
        if (serviceAdvanceDraft) {
            serviceRequestService.validateAdvancePaymentRequest(invoice.getEntityId(), amount, allocated);
        }
        gateway.validateOrder(amount, invoice.getCurrencyCode());

        PaymentEntity payment = new PaymentEntity();
        payment.setCustomer(invoice.getCustomer());
        payment.setInvoice(invoice);
        payment.setEntityType(invoice.getEntityType());
        payment.setEntityId(invoice.getEntityId());
        payment.setAmount(amount);
        payment.setCurrencyCode(invoice.getCurrencyCode());
        // The Checkout instrument is selected by the customer at the provider and recorded only
        // after independent provider verification. The legacy request field is not authoritative.
        payment.setPaymentMethod(null);
        payment.setProvider(gateway.providerName());
        payment.setPaymentDate(OffsetDateTime.now());
        payment.setPaymentStatus(PaymentStatus.PENDING);
        payment.setIdempotencyKey(request.getIdempotencyKey());
        payment.setProviderOrderStatus(ProviderOrderStatus.CREATING);

        PaymentEntity saved;
        try {
            saved = paymentRepository.saveAndFlush(payment);
        } catch (DataIntegrityViolationException exception) {
            if (isIdempotencyKeyConstraintViolation(exception)) {
                BusinessException collision = new BusinessException(
                        "Payment intent already exists; retry with the same idempotency key");
                collision.initCause(exception);
                throw collision;
            }
            throw exception;
        }
        // 'pp-' + canonical UUID is 39 ASCII characters, stable and within Razorpay's 40-character receipt limit.
        String receipt = "pp-" + saved.getPaymentId();
        return new Reservation(PaymentResponseMapper.map(saved), saved.getPaymentId(), receipt,
                amount, invoice.getCurrencyCode(), true);
    }

    @Transactional
    public PaymentResponse orderCreated(UUID paymentId, PaymentProviderGateway.CheckoutSession order) {
        PaymentEntity payment = paymentRepository.findByPaymentIdForUpdate(paymentId)
                .orElseThrow(() -> new ResourceNotFoundException("Payment intent not found"));
        if (payment.getProviderOrderStatus() != ProviderOrderStatus.CREATING
                || order == null || order.providerOrderId() == null || order.providerOrderId().isBlank()
                || !payment.getProvider().equals(order.provider())
                || order.amountMinorUnits() <= 0
                || payment.getAmount().movePointRight(2).longValueExact() != order.amountMinorUnits()
                || !payment.getCurrencyCode().equalsIgnoreCase(order.currencyCode())) {
            throw new BusinessException("Provider Order does not match the reserved payment intent");
        }
        payment.setProviderOrderId(order.providerOrderId());
        payment.setProviderOrderStatus(ProviderOrderStatus.READY);
        return PaymentResponseMapper.map(paymentRepository.saveAndFlush(payment));
    }

    @Transactional
    public void markOrderUnknown(UUID paymentId) {
        paymentRepository.findByPaymentIdForUpdate(paymentId).ifPresent(payment -> {
            if (payment.getProviderOrderStatus() == ProviderOrderStatus.CREATING) {
                payment.setProviderOrderStatus(ProviderOrderStatus.UNKNOWN);
                paymentRepository.saveAndFlush(payment);
            }
        });
    }

    public record Reservation(PaymentResponse response, UUID paymentId, String receipt,
                              BigDecimal amount, String currencyCode, boolean createOrder) { }

    static boolean isIdempotencyKeyConstraintViolation(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof ConstraintViolationException constraintViolation
                    && IDEMPOTENCY_KEY_CONSTRAINT.equals(constraintViolation.getConstraintName())) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return false;
    }
}

package com.propertypilot.application.service.impl;

import com.propertypilot.application.dto.CreatePaymentRequest;
import com.propertypilot.application.dto.PaymentResponse;
import com.propertypilot.application.service.PaymentService;
import com.propertypilot.application.service.PaymentProviderGateway;
import com.propertypilot.application.service.ServiceRequestService;
import com.propertypilot.domain.enums.InvoiceStatus;
import com.propertypilot.domain.enums.PaymentStatus;
import com.propertypilot.infrastructure.persistence.entity.InvoiceEntity;
import com.propertypilot.infrastructure.persistence.entity.PaymentEntity;
import com.propertypilot.infrastructure.persistence.repository.InvoiceRepository;
import com.propertypilot.infrastructure.persistence.repository.PaymentRepository;
import com.propertypilot.infrastructure.persistence.repository.CustomerSubscriptionRepository;
import com.propertypilot.web.exception.BusinessException;
import com.propertypilot.web.exception.ResourceNotFoundException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import com.propertypilot.security.SecurityService;
import com.propertypilot.security.PaymentSettlementVerifier;
import com.propertypilot.application.dto.PaymentSettlementEvent;
import com.propertypilot.application.dto.RazorpayCheckoutConfirmationRequest;
import com.propertypilot.application.dto.RazorpayCheckoutConfirmationResponse;
import org.springframework.web.server.ResponseStatusException;

@Service
public class PaymentServiceImpl
        implements PaymentService {

    private final SecurityService securityService;

    private final PaymentRepository
            paymentRepository;

    private final InvoiceRepository
            invoiceRepository;
    private final PaymentSettlementVerifier settlementVerifier;
    private final CustomerSubscriptionRepository customerSubscriptionRepository;
    private final PaymentProviderGateway paymentProviderGateway;
    private final ServiceRequestService serviceRequestService;
    private final PaymentIntentCoordinator paymentIntentCoordinator;
    private final PaymentSettlementCoordinator paymentSettlementCoordinator;

    @Autowired
    public PaymentServiceImpl(
            PaymentRepository paymentRepository,
            InvoiceRepository invoiceRepository,
            SecurityService securityService,
            PaymentSettlementVerifier settlementVerifier,
            CustomerSubscriptionRepository customerSubscriptionRepository,
            PaymentProviderGateway paymentProviderGateway,
            ServiceRequestService serviceRequestService,
            PaymentIntentCoordinator paymentIntentCoordinator,
            PaymentSettlementCoordinator paymentSettlementCoordinator) {

        this.paymentRepository =
                paymentRepository;

        this.invoiceRepository =
                invoiceRepository;
        this.securityService = securityService;
        this.settlementVerifier = settlementVerifier;
        this.customerSubscriptionRepository = customerSubscriptionRepository;
        this.paymentProviderGateway = paymentProviderGateway;
        this.serviceRequestService = serviceRequestService;
        this.paymentIntentCoordinator = paymentIntentCoordinator;
        this.paymentSettlementCoordinator = paymentSettlementCoordinator;
    }

    /** Retained for focused unit tests that construct the service directly. */
    public PaymentServiceImpl(PaymentRepository paymentRepository, InvoiceRepository invoiceRepository,
            SecurityService securityService, PaymentSettlementVerifier settlementVerifier,
            CustomerSubscriptionRepository customerSubscriptionRepository,
            PaymentProviderGateway paymentProviderGateway, ServiceRequestService serviceRequestService) {
        this(paymentRepository, invoiceRepository, securityService, settlementVerifier,
                customerSubscriptionRepository, paymentProviderGateway, serviceRequestService,
                new PaymentIntentCoordinator(paymentRepository, invoiceRepository, securityService,
                        paymentProviderGateway, serviceRequestService),
                new PaymentSettlementCoordinator(paymentRepository, invoiceRepository,
                        customerSubscriptionRepository, serviceRequestService));
    }

    @Override
    public PaymentResponse recordPayment(
            UUID invoiceId,
            CreatePaymentRequest request) {
        PaymentIntentCoordinator.Reservation reservation = paymentIntentCoordinator.reserve(invoiceId, request);
        if (!reservation.createOrder()) return checkoutFields(reservation.response());
        try {
            PaymentProviderGateway.CheckoutSession order = paymentProviderGateway.createOrder(
                    reservation.paymentId(), reservation.receipt(), reservation.amount(), reservation.currencyCode());
            return checkoutFields(paymentIntentCoordinator.orderCreated(reservation.paymentId(), order));
        } catch (RuntimeException providerOrPersistenceFailure) {
            try {
                paymentIntentCoordinator.markOrderUnknown(reservation.paymentId());
            } catch (RuntimeException ignored) {
                // The committed CREATING state is also treated as reconciliation-required after interruption.
            }
            if (providerOrPersistenceFailure instanceof ResponseStatusException statusException) {
                throw statusException;
            }
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Payment order status is unknown and requires reconciliation");
        }
    }

    @Override
    @Transactional
    public PaymentResponse confirmSettlement(String rawBody, String signature) {
        PaymentSettlementEvent event = settlementVerifier.verify(rawBody, signature);
        if (event.eventId() == null || event.eventId().isBlank()
                || event.provider() == null || event.provider().isBlank()
                || event.providerPaymentId() == null || event.providerPaymentId().isBlank()
                || event.invoiceId() == null || event.amount() == null || event.currencyCode() == null
                || event.settledAt() == null || event.status() == null) {
            throw new BusinessException("Settlement event is missing required fields");
        }
        return paymentSettlementCoordinator.settleEvent(event);
    }

    @Override
    public RazorpayCheckoutConfirmationResponse confirmRazorpayCheckout(UUID paymentId,
            RazorpayCheckoutConfirmationRequest request) {
        PaymentEntity payment = paymentRepository.findByPaymentIdWithInvoiceAndCustomer(paymentId)
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found"));
        securityService.validateInvoiceAccess(payment.getInvoice());
        if (!"RAZORPAY".equalsIgnoreCase(payment.getProvider()))
            throw new BusinessException("Payment is not a Razorpay Checkout intent");
        if (payment.getProviderOrderStatus() == com.propertypilot.domain.enums.ProviderOrderStatus.CREATING
                || payment.getProviderOrderStatus() == com.propertypilot.domain.enums.ProviderOrderStatus.UNKNOWN)
            return new RazorpayCheckoutConfirmationResponse(RazorpayCheckoutConfirmationResponse.Outcome.PENDING,
                    mapPayment(payment));
        String expectedOrderId = payment.getProviderOrderId();
        if (payment.getProviderOrderStatus() != com.propertypilot.domain.enums.ProviderOrderStatus.READY
                || expectedOrderId == null || expectedOrderId.isBlank())
            throw new BusinessException("Razorpay Order is not ready for confirmation");
        if (!expectedOrderId.equals(request.razorpayOrderId())
                || !paymentProviderGateway.verifyCheckoutSignature(expectedOrderId,
                        request.razorpayPaymentId(), request.razorpaySignature()))
            return new RazorpayCheckoutConfirmationResponse(RazorpayCheckoutConfirmationResponse.Outcome.REJECTED,
                    mapPayment(payment), "Razorpay Checkout confirmation was rejected");
        PaymentProviderGateway.ProviderPayment providerPayment;
        try {
            providerPayment = paymentProviderGateway.fetchPayment(request.razorpayPaymentId());
        } catch (com.propertypilot.infrastructure.payment.RazorpayProviderException unavailable) {
            return new RazorpayCheckoutConfirmationResponse(RazorpayCheckoutConfirmationResponse.Outcome.PENDING,
                    mapPayment(payment));
        }
        if (providerPayment == null || !request.razorpayPaymentId().equals(providerPayment.id())
                || !expectedOrderId.equals(providerPayment.orderId())
                || providerPayment.amountMinorUnits() != payment.getAmount().movePointRight(2).longValueExact()
                || !"INR".equalsIgnoreCase(providerPayment.currencyCode()))
            return new RazorpayCheckoutConfirmationResponse(RazorpayCheckoutConfirmationResponse.Outcome.REJECTED,
                    mapPayment(payment), "Razorpay Payment facts do not match the local payment intent");
        if ("failed".equalsIgnoreCase(providerPayment.status()) && !providerPayment.captured()) {
            PaymentResponse failed = paymentSettlementCoordinator.markProviderFailed(paymentId,
                    expectedOrderId, providerPayment);
            return new RazorpayCheckoutConfirmationResponse(RazorpayCheckoutConfirmationResponse.Outcome.FAILED, failed);
        }
        if (!"captured".equalsIgnoreCase(providerPayment.status()) || !providerPayment.captured())
            return new RazorpayCheckoutConfirmationResponse(RazorpayCheckoutConfirmationResponse.Outcome.PENDING,
                    mapPayment(payment));
        PaymentResponse settled = paymentSettlementCoordinator.settleCapturedCheckout(paymentId, providerPayment);
        return new RazorpayCheckoutConfirmationResponse(RazorpayCheckoutConfirmationResponse.Outcome.SUCCESS, settled);
    }

    private PaymentResponse checkoutFields(PaymentResponse response) {
        if ("RAZORPAY".equalsIgnoreCase(response.getProvider())
                && "READY".equals(response.getProviderOrderStatus())
                && response.getProviderOrderId() != null)
            response.setPublicKeyId(paymentProviderGateway.publicKeyId());
        return response;
    }

    @Override
    @Transactional(readOnly = true)
    public PaymentResponse getPayment(
            UUID paymentId) {

        PaymentEntity payment =
                paymentRepository
                        .findById(paymentId)
                        .orElseThrow(() ->
                                new ResourceNotFoundException(
                                        "Payment not found"));
        securityService.validateInvoiceAccess(payment.getInvoice());

        return mapPayment(
                payment);
    }

    @Override
    @Transactional(readOnly = true)
    public List<PaymentResponse> getAllPayments() {
        securityService.validateAdminAccess();
        return paymentRepository.findAllWithDisplayDetails().stream().map(this::mapPayment).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<PaymentResponse>
    getPaymentsByInvoice(
            UUID invoiceId) {

        securityService.validateInvoiceAccess(invoiceRepository.findById(invoiceId)
                .orElseThrow(() -> new ResourceNotFoundException("Invoice not found")));

        return paymentRepository
                .findByInvoice_InvoiceId(
                        invoiceId)
                .stream()
                .map(this::mapPayment)
                .toList();
    }

    private PaymentResponse mapPayment(
            PaymentEntity entity) {
        return PaymentResponseMapper.map(entity);
    }

    private boolean matchesSettlementEvent(PaymentEntity payment, PaymentSettlementEvent event) {
        PaymentStatus expectedStatus;
        if ("SUCCEEDED".equalsIgnoreCase(event.status()) || "SUCCESS".equalsIgnoreCase(event.status())) {
            expectedStatus = PaymentStatus.SUCCESS;
        } else if ("FAILED".equalsIgnoreCase(event.status())) {
            expectedStatus = PaymentStatus.FAILED;
        } else {
            return false;
        }
        return event.eventId() != null
                && event.eventId().equals(payment.getProviderEventId())
                && payment.getProvider() != null
                && payment.getProvider().trim().equalsIgnoreCase(event.provider().trim())
                && payment.getProviderPaymentId() != null
                && payment.getProviderPaymentId().equals(event.providerPaymentId())
                && payment.getInvoice() != null
                && payment.getInvoice().getInvoiceId().equals(event.invoiceId())
                && payment.getAmount() != null
                && payment.getAmount().compareTo(event.amount()) == 0
                && payment.getCurrencyCode() != null
                && payment.getCurrencyCode().trim().equalsIgnoreCase(event.currencyCode().trim())
                && expectedStatus == payment.getPaymentStatus()
                && event.settledAt().equals(payment.getPaymentDate())
                && (expectedStatus != PaymentStatus.SUCCESS || event.settledAt().equals(payment.getSettledAt()))
                && java.util.Objects.equals(payment.getFailureReason(), event.failureReason());
    }
}

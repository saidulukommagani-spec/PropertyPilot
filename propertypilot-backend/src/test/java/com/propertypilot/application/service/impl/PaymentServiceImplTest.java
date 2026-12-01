package com.propertypilot.application.service.impl;

import com.propertypilot.application.dto.CreatePaymentRequest;
import com.propertypilot.application.dto.PaymentSettlementEvent;
import com.propertypilot.application.service.PaymentProviderGateway;
import com.propertypilot.application.service.ServiceRequestService;
import com.propertypilot.domain.enums.InvoiceStatus;
import com.propertypilot.domain.enums.PaymentMethod;
import com.propertypilot.domain.enums.PaymentStatus;
import com.propertypilot.domain.enums.ProviderOrderStatus;
import com.propertypilot.infrastructure.persistence.entity.CustomerEntity;
import com.propertypilot.infrastructure.persistence.entity.InvoiceEntity;
import com.propertypilot.infrastructure.persistence.entity.PaymentEntity;
import com.propertypilot.infrastructure.persistence.entity.UserEntity;
import com.propertypilot.infrastructure.persistence.repository.InvoiceRepository;
import com.propertypilot.infrastructure.persistence.repository.PaymentRepository;
import com.propertypilot.infrastructure.persistence.repository.CustomerSubscriptionRepository;
import com.propertypilot.infrastructure.persistence.entity.CustomerSubscriptionEntity;
import com.propertypilot.security.PaymentSettlementVerifier;
import com.propertypilot.security.SecurityService;
import com.propertypilot.web.exception.BusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.hibernate.exception.ConstraintViolationException;

import java.sql.SQLException;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PaymentServiceImplTest {

    @Mock private PaymentRepository paymentRepository;
    @Mock private InvoiceRepository invoiceRepository;
    @Mock private SecurityService securityService;
    @Mock private PaymentSettlementVerifier settlementVerifier;
    @Mock private CustomerSubscriptionRepository customerSubscriptionRepository;
    @Mock private PaymentProviderGateway paymentProviderGateway;
    @Mock private ServiceRequestService serviceRequestService;

    private PaymentServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new PaymentServiceImpl(paymentRepository, invoiceRepository, securityService, settlementVerifier,
                customerSubscriptionRepository, paymentProviderGateway, serviceRequestService);
    }

    @Test
    void recordPaymentCreatesPendingPaymentWithoutSettlingInvoice() {
        InvoiceEntity invoice = openInvoice();
        CreatePaymentRequest request = paymentRequest(new BigDecimal("1000.00"));
        AtomicReference<PaymentEntity> persisted = new AtomicReference<>();
        when(invoiceRepository.findByIdForUpdate(invoice.getInvoiceId())).thenReturn(Optional.of(invoice));
        when(paymentRepository.findByIdempotencyKey(request.getIdempotencyKey())).thenReturn(Optional.empty());
        when(paymentProviderGateway.providerName()).thenReturn("PROVIDER");
        when(paymentProviderGateway.createOrder(any(UUID.class), anyString(), eq(request.getAmount()), eq("INR")))
                .thenAnswer(invocation -> new PaymentProviderGateway.CheckoutSession("PROVIDER", "order_1", 100000L, "INR"));
        when(paymentRepository.sumVerifiedSettledAmountByInvoiceAndCurrency(invoice.getInvoiceId(), PaymentStatus.SUCCESS, "INR")).thenReturn(BigDecimal.ZERO);
        when(paymentRepository.sumAmountByInvoiceAndStatus(invoice.getInvoiceId(), PaymentStatus.PENDING)).thenReturn(BigDecimal.ZERO);
        when(paymentRepository.saveAndFlush(any(PaymentEntity.class))).thenAnswer(invocation -> {
            PaymentEntity payment = invocation.getArgument(0);
            if (payment.getPaymentId() == null) payment.setPaymentId(UUID.randomUUID());
            persisted.set(payment);
            return payment;
        });
        when(paymentRepository.findByPaymentIdForUpdate(any(UUID.class)))
                .thenAnswer(invocation -> Optional.ofNullable(persisted.get()));

        var response = service.recordPayment(invoice.getInvoiceId(), request);

        assertThat(response.getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(response.getCurrencyCode()).isEqualTo("INR");
        assertThat(response.getInvoiceNumber()).isEqualTo(invoice.getInvoiceNumber());
        assertThat(response.getCustomerName()).isEqualTo(invoice.getCustomer().getUser().getFullName());
        assertThat(response.getProviderPaymentId()).isNull();
        assertThat(persisted.get().getProviderOrderId()).isEqualTo("order_1");
        assertThat(persisted.get().getProviderOrderStatus()).isEqualTo(ProviderOrderStatus.READY);
        assertThat(persisted.get().getIdempotencyKey()).isEqualTo(request.getIdempotencyKey());
        assertThat(persisted.get().getPaymentId()).isNotNull();
        verify(paymentRepository).sumVerifiedSettledAmountByInvoiceAndCurrency(invoice.getInvoiceId(), PaymentStatus.SUCCESS, "INR");
        verify(paymentRepository, never()).sumAmountByInvoiceAndStatus(invoice.getInvoiceId(), PaymentStatus.SUCCESS);
        verify(invoiceRepository, never()).save(any(InvoiceEntity.class));
    }

    @Test
    void verifiedCapturedCheckoutSettlesOnlyAfterProviderFactsMatch() {
        InvoiceEntity invoice = openInvoice();
        CreatePaymentRequest request = paymentRequest(new BigDecimal("1000.00"));
        PaymentEntity payment = pendingPayment(invoice, request);
        payment.setProvider("RAZORPAY");
        payment.setProviderPaymentId(null);
        payment.setProviderOrderId("order_123");
        when(paymentRepository.findByPaymentIdWithInvoiceAndCustomer(payment.getPaymentId()))
                .thenReturn(Optional.of(payment));
        when(paymentRepository.findInvoiceIdByPaymentId(payment.getPaymentId()))
                .thenReturn(Optional.of(invoice.getInvoiceId()));
        when(paymentRepository.findByPaymentIdForUpdate(payment.getPaymentId())).thenReturn(Optional.of(payment));
        when(invoiceRepository.findByIdForUpdate(invoice.getInvoiceId())).thenReturn(Optional.of(invoice));
        when(paymentRepository.sumVerifiedSettledAmountByInvoiceAndCurrency(invoice.getInvoiceId(), PaymentStatus.SUCCESS, "INR"))
                .thenReturn(BigDecimal.ZERO);
        when(paymentRepository.saveAndFlush(payment)).thenReturn(payment);
        when(paymentProviderGateway.verifyCheckoutSignature("order_123", "pay_123", "signature")).thenReturn(true);
        when(paymentProviderGateway.fetchPayment("pay_123")).thenReturn(new PaymentProviderGateway.ProviderPayment(
                "pay_123", "order_123", 100000L, "INR", "captured", true, "upi"));

        var result = service.confirmRazorpayCheckout(payment.getPaymentId(),
                new com.propertypilot.application.dto.RazorpayCheckoutConfirmationRequest(
                        "order_123", "pay_123", "signature"));

        assertThat(result.outcome()).isEqualTo(
                com.propertypilot.application.dto.RazorpayCheckoutConfirmationResponse.Outcome.SUCCESS);
        assertThat(payment.getPaymentStatus()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(payment.getProviderPaymentId()).isEqualTo("pay_123");
        assertThat(payment.getProviderPaymentMethod()).isEqualTo("UPI");
        assertThat(invoice.getStatus()).isEqualTo(InvoiceStatus.PAID);
        verify(paymentProviderGateway).verifyCheckoutSignature("order_123", "pay_123", "signature");
        verify(paymentProviderGateway).fetchPayment("pay_123");
    }

    @Test
    void authorizedCheckoutRemainsPendingAndDoesNotSettle() {
        InvoiceEntity invoice = openInvoice();
        PaymentEntity payment = pendingPayment(invoice, paymentRequest(new BigDecimal("1000.00")));
        payment.setProvider("RAZORPAY"); payment.setProviderPaymentId(null); payment.setProviderOrderId("order_123");
        when(paymentRepository.findByPaymentIdWithInvoiceAndCustomer(payment.getPaymentId())).thenReturn(Optional.of(payment));
        when(paymentProviderGateway.verifyCheckoutSignature("order_123", "pay_123", "signature")).thenReturn(true);
        when(paymentProviderGateway.fetchPayment("pay_123")).thenReturn(new PaymentProviderGateway.ProviderPayment(
                "pay_123", "order_123", 100000L, "INR", "authorized", false, "card"));
        var result = service.confirmRazorpayCheckout(payment.getPaymentId(),
                new com.propertypilot.application.dto.RazorpayCheckoutConfirmationRequest("order_123", "pay_123", "signature"));
        assertThat(result.outcome()).isEqualTo(
                com.propertypilot.application.dto.RazorpayCheckoutConfirmationResponse.Outcome.PENDING);
        assertThat(payment.getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);
        verify(paymentRepository, never()).saveAndFlush(any(PaymentEntity.class));
    }

    @Test
    void invalidCheckoutSignatureIsRejectedBeforeProviderFetch() {
        InvoiceEntity invoice = openInvoice();
        PaymentEntity payment = pendingPayment(invoice, paymentRequest(new BigDecimal("1000.00")));
        payment.setProvider("RAZORPAY"); payment.setProviderPaymentId(null); payment.setProviderOrderId("order_123");
        when(paymentRepository.findByPaymentIdWithInvoiceAndCustomer(payment.getPaymentId())).thenReturn(Optional.of(payment));
        when(paymentProviderGateway.verifyCheckoutSignature("order_123", "pay_123", "bad-signature")).thenReturn(false);
        var result = service.confirmRazorpayCheckout(payment.getPaymentId(),
                new com.propertypilot.application.dto.RazorpayCheckoutConfirmationRequest(
                        "order_123", "pay_123", "bad-signature"));
        assertThat(result.outcome()).isEqualTo(
                com.propertypilot.application.dto.RazorpayCheckoutConfirmationResponse.Outcome.REJECTED);
        assertThat(payment.getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);
        verify(paymentProviderGateway, never()).fetchPayment(anyString());
        verify(paymentRepository, never()).saveAndFlush(any(PaymentEntity.class));
    }

    @Test
    void getAllPaymentsRequiresOperationsAccessAndIncludesBusinessLabels() {
        InvoiceEntity invoice = openInvoice();
        PaymentEntity payment = pendingPayment(invoice, paymentRequest(new BigDecimal("1000.00")));
        when(paymentRepository.findAllWithDisplayDetails()).thenReturn(java.util.List.of(payment));

        var rows = service.getAllPayments();

        verify(securityService).validateAdminAccess();
        assertThat(rows).singleElement().satisfies(row -> {
            assertThat(row.getInvoiceNumber()).isEqualTo("INV-TEST-001");
            assertThat(row.getCustomerName()).isEqualTo("Payment Test Customer");
            assertThat(row.getCurrencyCode()).isEqualTo("INR");
        });
    }

    @Test
    void recordPaymentRejectsIdempotencyKeyReuseWithDifferentFacts() {
        InvoiceEntity invoice = openInvoice();
        CreatePaymentRequest request = paymentRequest(new BigDecimal("1000.00"));
        PaymentEntity existing = new PaymentEntity();
        existing.setInvoice(invoice);
        existing.setAmount(new BigDecimal("999.00"));
        existing.setPaymentMethod(PaymentMethod.UPI);
        when(invoiceRepository.findByIdForUpdate(invoice.getInvoiceId())).thenReturn(Optional.of(invoice));
        when(paymentRepository.findByIdempotencyKey(request.getIdempotencyKey())).thenReturn(Optional.of(existing));

        assertThatThrownBy(() -> service.recordPayment(invoice.getInvoiceId(), request))
                .isInstanceOf(BusinessException.class)
                .hasMessage("Idempotency key was already used with different payment facts");
    }

    @Test
    void recordPaymentTranslatesConcurrentIdempotencyCollision() {
        InvoiceEntity invoice = openInvoice();
        CreatePaymentRequest request = paymentRequest(new BigDecimal("100.00"));
        DataIntegrityViolationException insertFailure = integrityViolation(
                "uq_payments_idempotency_key", "23505");
        prepareNewIntentReservation(invoice, request, insertFailure);

        assertThatThrownBy(() -> service.recordPayment(invoice.getInvoiceId(), request))
                .isInstanceOf(BusinessException.class)
                .hasMessage("Payment intent already exists; retry with the same idempotency key")
                .hasCause(insertFailure);
        verify(invoiceRepository, never()).save(any(InvoiceEntity.class));
    }

    @Test
    void recordPaymentDoesNotMislabelUnrelatedUniqueConstraintViolation() {
        assertUnrelatedPaymentInsertFailureIsPreserved(integrityViolation("uq_payments_provider_id", "23505"));
    }

    @Test
    void recordPaymentDoesNotMislabelForeignKeyViolation() {
        assertUnrelatedPaymentInsertFailureIsPreserved(integrityViolation("fk_payments_customer", "23503"));
    }

    @Test
    void recordPaymentDoesNotMislabelCheckConstraintViolation() {
        assertUnrelatedPaymentInsertFailureIsPreserved(integrityViolation("ck_payments_currency", "23514"));
    }

    private void assertUnrelatedPaymentInsertFailureIsPreserved(DataIntegrityViolationException insertFailure) {
        InvoiceEntity invoice = openInvoice();
        CreatePaymentRequest request = paymentRequest(new BigDecimal("100.00"));
        prepareNewIntentReservation(invoice, request, insertFailure);

        assertThatThrownBy(() -> service.recordPayment(invoice.getInvoiceId(), request))
                .isSameAs(insertFailure);
    }

    private void prepareNewIntentReservation(InvoiceEntity invoice, CreatePaymentRequest request,
            DataIntegrityViolationException insertFailure) {
        when(invoiceRepository.findByIdForUpdate(invoice.getInvoiceId())).thenReturn(Optional.of(invoice));
        when(paymentRepository.findByIdempotencyKey(request.getIdempotencyKey())).thenReturn(Optional.empty());
        when(paymentProviderGateway.providerName()).thenReturn("PROVIDER");
        when(paymentRepository.sumVerifiedSettledAmountByInvoiceAndCurrency(invoice.getInvoiceId(),
                PaymentStatus.SUCCESS, "INR")).thenReturn(BigDecimal.ZERO);
        when(paymentRepository.sumAmountByInvoiceAndStatus(invoice.getInvoiceId(), PaymentStatus.PENDING))
                .thenReturn(BigDecimal.ZERO);
        when(paymentRepository.saveAndFlush(any(PaymentEntity.class))).thenThrow(insertFailure);
    }

    private static DataIntegrityViolationException integrityViolation(String constraintName, String sqlState) {
        ConstraintViolationException databaseFailure = new ConstraintViolationException(
                "Payment insert rejected", new SQLException("Payment insert rejected", sqlState),
                "insert into payments (...) values (...) ", constraintName);
        return new DataIntegrityViolationException("Payment insert rejected", databaseFailure);
    }

    @Test
    void repeatedInitiationWithSameKeyReturnsExistingPendingCheckoutWithoutCallingProviderAgain() {
        InvoiceEntity invoice = openInvoice();
        CreatePaymentRequest request = paymentRequest(new BigDecimal("100.00"));
        PaymentEntity existing = pendingPayment(invoice, request);
        when(invoiceRepository.findByIdForUpdate(invoice.getInvoiceId())).thenReturn(Optional.of(invoice));
        when(paymentRepository.findByIdempotencyKey(request.getIdempotencyKey())).thenReturn(Optional.of(existing));
        when(paymentProviderGateway.providerName()).thenReturn("PROVIDER");

        var response = service.recordPayment(invoice.getInvoiceId(), request);

        assertThat(response.getPaymentId()).isEqualTo(existing.getPaymentId());
        assertThat(response.getCheckoutUrl()).isEqualTo(existing.getProviderCheckoutUrl());
        verify(paymentProviderGateway, never()).createOrder(any(UUID.class), anyString(), any(BigDecimal.class), anyString());
        verify(paymentRepository, never()).saveAndFlush(any(PaymentEntity.class));
    }

    @Test
    void ambiguousProviderInitiationPersistsUnknownOrderAndDoesNotRetryOnSameKey() {
        InvoiceEntity invoice = openInvoice();
        CreatePaymentRequest request = paymentRequest(new BigDecimal("100.00"));
        AtomicReference<PaymentEntity> persisted = new AtomicReference<>();
        when(invoiceRepository.findByIdForUpdate(invoice.getInvoiceId())).thenReturn(Optional.of(invoice));
        when(paymentRepository.findByIdempotencyKey(request.getIdempotencyKey()))
                .thenAnswer(invocation -> Optional.ofNullable(persisted.get()));
        when(paymentProviderGateway.providerName()).thenReturn("PROVIDER");
        when(paymentRepository.sumVerifiedSettledAmountByInvoiceAndCurrency(invoice.getInvoiceId(),
                PaymentStatus.SUCCESS, "INR")).thenReturn(BigDecimal.ZERO);
        when(paymentRepository.sumAmountByInvoiceAndStatus(invoice.getInvoiceId(), PaymentStatus.PENDING))
                .thenReturn(BigDecimal.ZERO);
        when(paymentProviderGateway.createOrder(any(UUID.class), anyString(), eq(request.getAmount()), eq("INR")))
                .thenThrow(new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE));
        when(paymentRepository.saveAndFlush(any(PaymentEntity.class))).thenAnswer(invocation -> {
            PaymentEntity payment = invocation.getArgument(0);
            if (payment.getPaymentId() == null) payment.setPaymentId(UUID.randomUUID());
            persisted.set(payment);
            return payment;
        });
        when(paymentRepository.findByPaymentIdForUpdate(any(UUID.class)))
                .thenAnswer(invocation -> Optional.ofNullable(persisted.get()));

        assertThatThrownBy(() -> service.recordPayment(invoice.getInvoiceId(), request))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(persisted.get().getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(persisted.get().getProviderOrderStatus()).isEqualTo(ProviderOrderStatus.UNKNOWN);
        verify(paymentRepository, org.mockito.Mockito.times(2)).saveAndFlush(any(PaymentEntity.class));

        var retry = service.recordPayment(invoice.getInvoiceId(), request);
        assertThat(retry.getPaymentId()).isEqualTo(persisted.get().getPaymentId());
        verify(paymentProviderGateway, org.mockito.Mockito.times(1))
                .createOrder(any(UUID.class), anyString(), eq(request.getAmount()), eq("INR"));
    }

    @Test
    void paymentIntentRejectsFractionsBeyondCurrencyPrecisionBeforeProviderCall() {
        InvoiceEntity invoice = openInvoice();
        CreatePaymentRequest request = paymentRequest(new BigDecimal("1.001"));
        when(invoiceRepository.findByIdForUpdate(invoice.getInvoiceId())).thenReturn(Optional.of(invoice));

        assertThatThrownBy(() -> service.recordPayment(invoice.getInvoiceId(), request))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("two currency decimal places");
        verifyNoInteractions(paymentProviderGateway);
    }

    @Test
    void settlementRequiresVerifiedEventAndThenSettlesInvoice() {
        InvoiceEntity invoice = openInvoice();
        PaymentEntity payment = pendingPayment(invoice, paymentRequest(new BigDecimal("1000.00")));
        OffsetDateTime settledAt = OffsetDateTime.now();
        PaymentSettlementEvent event = new PaymentSettlementEvent(
                "event-1", "PROVIDER", "TX-1", invoice.getInvoiceId(), new BigDecimal("1000.00"),
                "INR", "SUCCEEDED", settledAt, null);
        when(settlementVerifier.verify("signed-body", "signature")).thenReturn(event);
        when(paymentRepository.findByProviderEventId("event-1")).thenReturn(Optional.empty());
        when(paymentRepository.findInvoiceIdByProviderAndProviderPaymentId("PROVIDER", "TX-1"))
                .thenReturn(Optional.of(invoice.getInvoiceId()));
        when(invoiceRepository.findByIdForUpdate(invoice.getInvoiceId())).thenReturn(Optional.of(invoice));
        when(paymentRepository.findByProviderAndProviderPaymentIdForUpdate("PROVIDER", "TX-1"))
                .thenReturn(Optional.of(payment));
        when(paymentRepository.sumVerifiedSettledAmountByInvoiceAndCurrency(invoice.getInvoiceId(), PaymentStatus.SUCCESS, "INR")).thenReturn(BigDecimal.ZERO);
        when(paymentRepository.saveAndFlush(payment)).thenReturn(payment);

        var response = service.confirmSettlement("signed-body", "signature");

        assertThat(response.getPaymentStatus()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(invoice.getStatus()).isEqualTo(InvoiceStatus.PAID);
        assertThat(invoice.getPaidAt()).isEqualTo(settledAt);
        verify(paymentRepository).sumVerifiedSettledAmountByInvoiceAndCurrency(invoice.getInvoiceId(), PaymentStatus.SUCCESS, "INR");
        verify(paymentRepository, never()).sumAmountByInvoiceAndStatus(invoice.getInvoiceId(), PaymentStatus.SUCCESS);
        verify(invoiceRepository).save(invoice);
    }

    @Test
    void genericSettlementCannotSettleRazorpayPayments() {
        PaymentSettlementEvent event = new PaymentSettlementEvent("event-rzp", "RAZORPAY", "pay_1",
                UUID.randomUUID(), BigDecimal.ONE, "INR", "SUCCESS", OffsetDateTime.now(), null);
        when(settlementVerifier.verify("signed-body", "signature")).thenReturn(event);
        assertThatThrownBy(() -> service.confirmSettlement("signed-body", "signature"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("verified Checkout confirmation");
    }

    @Test
    void partialSettlementKeepsPastDueInvoiceOverdue() {
        InvoiceEntity invoice = openInvoice();
        invoice.setStatus(InvoiceStatus.OVERDUE);
        invoice.setDueAt(OffsetDateTime.now().minusDays(1));
        CreatePaymentRequest request = paymentRequest(new BigDecimal("100.00"));
        PaymentEntity payment = pendingPayment(invoice, request);
        OffsetDateTime settledAt = OffsetDateTime.now();
        PaymentSettlementEvent event = new PaymentSettlementEvent(
                "overdue-partial-event", "PROVIDER", "TX-1", invoice.getInvoiceId(), request.getAmount(),
                "INR", "SUCCEEDED", settledAt, null);
        when(settlementVerifier.verify("signed-body", "signature")).thenReturn(event);
        when(paymentRepository.findByProviderEventId(event.eventId())).thenReturn(Optional.empty());
        when(paymentRepository.findInvoiceIdByProviderAndProviderPaymentId("PROVIDER", "TX-1"))
                .thenReturn(Optional.of(invoice.getInvoiceId()));
        when(invoiceRepository.findByIdForUpdate(invoice.getInvoiceId())).thenReturn(Optional.of(invoice));
        when(paymentRepository.findByProviderAndProviderPaymentIdForUpdate("PROVIDER", "TX-1"))
                .thenReturn(Optional.of(payment));
        when(paymentRepository.sumVerifiedSettledAmountByInvoiceAndCurrency(invoice.getInvoiceId(), PaymentStatus.SUCCESS, "INR"))
                .thenReturn(BigDecimal.ZERO);
        when(paymentRepository.saveAndFlush(payment)).thenReturn(payment);

        service.confirmSettlement("signed-body", "signature");

        assertThat(invoice.getStatus()).isEqualTo(InvoiceStatus.OVERDUE);
        assertThat(invoice.getPaidAt()).isNull();
        verify(invoiceRepository).save(invoice);
    }

    @Test
    void partialSettlementBeforeDueDateLeavesInvoicePartiallyPaid() {
        InvoiceEntity invoice = openInvoice();
        invoice.setDueAt(OffsetDateTime.now().plusDays(1));
        CreatePaymentRequest request = paymentRequest(new BigDecimal("100.00"));
        PaymentEntity payment = pendingPayment(invoice, request);
        OffsetDateTime settledAt = OffsetDateTime.now();
        PaymentSettlementEvent event = new PaymentSettlementEvent(
                "partial-event", "PROVIDER", "TX-1", invoice.getInvoiceId(), request.getAmount(),
                "INR", "SUCCEEDED", settledAt, null);
        when(settlementVerifier.verify("signed-body", "signature")).thenReturn(event);
        when(paymentRepository.findByProviderEventId(event.eventId())).thenReturn(Optional.empty());
        when(paymentRepository.findInvoiceIdByProviderAndProviderPaymentId("PROVIDER", "TX-1"))
                .thenReturn(Optional.of(invoice.getInvoiceId()));
        when(invoiceRepository.findByIdForUpdate(invoice.getInvoiceId())).thenReturn(Optional.of(invoice));
        when(paymentRepository.findByProviderAndProviderPaymentIdForUpdate("PROVIDER", "TX-1"))
                .thenReturn(Optional.of(payment));
        when(paymentRepository.sumVerifiedSettledAmountByInvoiceAndCurrency(invoice.getInvoiceId(), PaymentStatus.SUCCESS, "INR"))
                .thenReturn(BigDecimal.ZERO);
        when(paymentRepository.saveAndFlush(payment)).thenReturn(payment);

        service.confirmSettlement("signed-body", "signature");

        assertThat(invoice.getStatus()).isEqualTo(InvoiceStatus.PARTIALLY_PAID);
        assertThat(invoice.getPaidAt()).isNull();
    }

    @Test
    void repeatedSettlementEventIsIdempotentAfterPaymentLock() {
        InvoiceEntity invoice = openInvoice();
        OffsetDateTime settledAt = OffsetDateTime.now();
        PaymentEntity payment = pendingPayment(invoice, paymentRequest(new BigDecimal("1000.00")));
        payment.setProviderEventId("event-duplicate");
        payment.setPaymentDate(settledAt);
        payment.setSettledAt(settledAt);
        payment.setPaymentStatus(PaymentStatus.SUCCESS);
        PaymentSettlementEvent event = new PaymentSettlementEvent(
                "event-duplicate", "PROVIDER", "TX-1", invoice.getInvoiceId(), new BigDecimal("1000.00"),
                "INR", "SUCCEEDED", settledAt, null);
        when(settlementVerifier.verify("signed-body", "signature")).thenReturn(event);
        when(paymentRepository.findByProviderEventId(event.eventId())).thenReturn(Optional.empty());
        when(paymentRepository.findInvoiceIdByProviderAndProviderPaymentId("PROVIDER", "TX-1"))
                .thenReturn(Optional.of(invoice.getInvoiceId()));
        when(invoiceRepository.findByIdForUpdate(invoice.getInvoiceId())).thenReturn(Optional.of(invoice));
        when(paymentRepository.findByProviderAndProviderPaymentIdForUpdate("PROVIDER", "TX-1"))
                .thenReturn(Optional.of(payment));

        var response = service.confirmSettlement("signed-body", "signature");

        assertThat(response.getPaymentStatus()).isEqualTo(PaymentStatus.SUCCESS);
        verify(paymentRepository, never()).saveAndFlush(any(PaymentEntity.class));
        verify(invoiceRepository, never()).save(any(InvoiceEntity.class));
    }

    @Test
    void repeatedSettlementEventWithSameFactsIsIdempotent() {
        InvoiceEntity invoice = openInvoice();
        OffsetDateTime settledAt = OffsetDateTime.now();
        PaymentEntity payment = pendingPayment(invoice, paymentRequest(new BigDecimal("1000.00")));
        payment.setProviderEventId("event-retry");
        payment.setPaymentDate(settledAt);
        payment.setSettledAt(settledAt);
        payment.setPaymentStatus(PaymentStatus.SUCCESS);
        PaymentSettlementEvent event = new PaymentSettlementEvent(
                "event-retry", "PROVIDER", "TX-1", invoice.getInvoiceId(), new BigDecimal("1000.00"),
                "INR", "SUCCEEDED", settledAt, null);
        when(settlementVerifier.verify("signed-body", "signature")).thenReturn(event);
        when(paymentRepository.findByProviderEventId("event-retry")).thenReturn(Optional.of(payment));

        var response = service.confirmSettlement("signed-body", "signature");

        assertThat(response.getPaymentStatus()).isEqualTo(PaymentStatus.SUCCESS);
        verify(invoiceRepository, never()).findByIdForUpdate(any());
        verify(paymentRepository, never()).saveAndFlush(any());
    }

    @Test
    void settlementEventIdCollisionWithDifferentFactsIsRejected() {
        InvoiceEntity invoice = openInvoice();
        OffsetDateTime settledAt = OffsetDateTime.now();
        PaymentEntity payment = pendingPayment(invoice, paymentRequest(new BigDecimal("1000.00")));
        payment.setProviderEventId("event-collision");
        payment.setPaymentDate(settledAt);
        payment.setSettledAt(settledAt);
        payment.setPaymentStatus(PaymentStatus.SUCCESS);
        PaymentSettlementEvent collision = new PaymentSettlementEvent(
                "event-collision", "PROVIDER", "OTHER-TX", invoice.getInvoiceId(), new BigDecimal("1000.00"),
                "INR", "SUCCEEDED", settledAt, null);
        when(settlementVerifier.verify("signed-body", "signature")).thenReturn(collision);
        when(paymentRepository.findByProviderEventId("event-collision")).thenReturn(Optional.of(payment));

        assertThatThrownBy(() -> service.confirmSettlement("signed-body", "signature"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("Settlement event id was already used with different payment facts");
        verify(invoiceRepository, never()).findByIdForUpdate(any());
        verify(paymentRepository, never()).saveAndFlush(any());
    }

    @Test
    void fullySettledSubscriptionInvoiceActivatesPendingSubscription() {
        InvoiceEntity invoice = openInvoice();
        UUID subscriptionId = UUID.randomUUID();
        invoice.setEntityType(com.propertypilot.domain.enums.BillingEntityType.SUBSCRIPTION);
        invoice.setInvoiceType(com.propertypilot.domain.enums.InvoiceType.SUBSCRIPTION_FEE);
        invoice.setEntityId(subscriptionId);
        PaymentEntity payment = pendingPayment(invoice, paymentRequest(new BigDecimal("1000.00")));
        CustomerSubscriptionEntity subscription = new CustomerSubscriptionEntity();
        subscription.setCustomer(invoice.getCustomer());
        subscription.setStatus("PENDING");
        OffsetDateTime settledAt = OffsetDateTime.now();
        PaymentSettlementEvent event = new PaymentSettlementEvent(
                "subscription-event", "PROVIDER", "TX-1", invoice.getInvoiceId(), new BigDecimal("1000.00"),
                "INR", "SUCCEEDED", settledAt, null);
        when(settlementVerifier.verify("signed-body", "signature")).thenReturn(event);
        when(paymentRepository.findByProviderEventId(event.eventId())).thenReturn(Optional.empty());
        when(paymentRepository.findInvoiceIdByProviderAndProviderPaymentId("PROVIDER", "TX-1"))
                .thenReturn(Optional.of(invoice.getInvoiceId()));
        when(invoiceRepository.findByIdForUpdate(invoice.getInvoiceId())).thenReturn(Optional.of(invoice));
        when(paymentRepository.findByProviderAndProviderPaymentIdForUpdate("PROVIDER", "TX-1"))
                .thenReturn(Optional.of(payment));
        when(paymentRepository.sumVerifiedSettledAmountByInvoiceAndCurrency(invoice.getInvoiceId(), PaymentStatus.SUCCESS, "INR")).thenReturn(BigDecimal.ZERO);
        when(paymentRepository.saveAndFlush(payment)).thenReturn(payment);
        when(customerSubscriptionRepository.findById(subscriptionId)).thenReturn(Optional.of(subscription));

        service.confirmSettlement("signed-body", "signature");

        assertThat(subscription.getStatus()).isEqualTo("ACTIVE");
        verify(customerSubscriptionRepository).save(subscription);
    }

    @Test
    void paidSubscriptionRenewalInvoiceDoesNotActivatePendingPurchase() {
        InvoiceEntity invoice = openInvoice();
        UUID subscriptionId = UUID.randomUUID();
        invoice.setEntityType(com.propertypilot.domain.enums.BillingEntityType.SUBSCRIPTION);
        invoice.setInvoiceType(com.propertypilot.domain.enums.InvoiceType.SUBSCRIPTION_RENEWAL);
        invoice.setEntityId(subscriptionId);
        PaymentEntity payment = pendingPayment(invoice, paymentRequest(new BigDecimal("1000.00")));
        CustomerSubscriptionEntity subscription = new CustomerSubscriptionEntity();
        subscription.setCustomer(invoice.getCustomer());
        subscription.setStatus("PENDING");
        OffsetDateTime settledAt = OffsetDateTime.now();
        PaymentSettlementEvent event = new PaymentSettlementEvent(
                "subscription-renewal-event", "PROVIDER", "TX-1", invoice.getInvoiceId(), new BigDecimal("1000.00"),
                "INR", "SUCCEEDED", settledAt, null);
        when(settlementVerifier.verify("signed-body", "signature")).thenReturn(event);
        when(paymentRepository.findByProviderEventId(event.eventId())).thenReturn(Optional.empty());
        when(paymentRepository.findInvoiceIdByProviderAndProviderPaymentId("PROVIDER", "TX-1"))
                .thenReturn(Optional.of(invoice.getInvoiceId()));
        when(invoiceRepository.findByIdForUpdate(invoice.getInvoiceId())).thenReturn(Optional.of(invoice));
        when(paymentRepository.findByProviderAndProviderPaymentIdForUpdate("PROVIDER", "TX-1"))
                .thenReturn(Optional.of(payment));
        when(paymentRepository.sumVerifiedSettledAmountByInvoiceAndCurrency(invoice.getInvoiceId(), PaymentStatus.SUCCESS, "INR"))
                .thenReturn(BigDecimal.ZERO);
        when(paymentRepository.saveAndFlush(payment)).thenReturn(payment);
        service.confirmSettlement("signed-body", "signature");

        assertThat(invoice.getStatus()).isEqualTo(InvoiceStatus.PAID);
        assertThat(subscription.getStatus()).isEqualTo("PENDING");
        verifyNoInteractions(customerSubscriptionRepository);
    }

    private static InvoiceEntity openInvoice() {
        CustomerEntity customer = new CustomerEntity();
        customer.setCustomerId(UUID.randomUUID());
        UserEntity user = new UserEntity();
        user.setFullName("Payment Test Customer");
        customer.setUser(user);
        InvoiceEntity invoice = new InvoiceEntity();
        invoice.setInvoiceId(UUID.randomUUID());
        invoice.setInvoiceNumber("INV-TEST-001");
        invoice.setCustomer(customer);
        invoice.setStatus(InvoiceStatus.SENT);
        invoice.setInvoiceAmount(new BigDecimal("1000.00"));
        invoice.setTaxAmount(BigDecimal.ZERO);
        invoice.setCurrencyCode("INR");
        return invoice;
    }

    private static CreatePaymentRequest paymentRequest(BigDecimal amount) {
        CreatePaymentRequest request = new CreatePaymentRequest();
        request.setAmount(amount);
        request.setPaymentMethod(PaymentMethod.UPI);
        request.setProvider("PROVIDER");
        request.setProviderPaymentId("TX-1");
        request.setIdempotencyKey("invoice-payment-test-key");
        return request;
    }

    private static PaymentEntity pendingPayment(InvoiceEntity invoice, CreatePaymentRequest request) {
        PaymentEntity payment = new PaymentEntity();
        payment.setPaymentId(UUID.randomUUID());
        payment.setInvoice(invoice);
        payment.setCustomer(invoice.getCustomer());
        payment.setAmount(request.getAmount());
        payment.setCurrencyCode("INR");
        payment.setPaymentMethod(request.getPaymentMethod());
        payment.setProvider(request.getProvider());
        // This helper is used for pre-existing/settlement fixtures; new order creation is asserted separately.
        payment.setProviderPaymentId(request.getProviderPaymentId());
        payment.setProviderOrderId("order_test");
        payment.setProviderOrderStatus(ProviderOrderStatus.READY);
        payment.setIdempotencyKey(request.getIdempotencyKey());
        payment.setPaymentDate(OffsetDateTime.now());
        payment.setPaymentStatus(PaymentStatus.PENDING);
        return payment;
    }
}

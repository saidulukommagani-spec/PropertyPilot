package com.propertypilot.application.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.propertypilot.application.dto.CreateEvidenceRequest;
import com.propertypilot.application.dto.CreatePaymentRequest;
import com.propertypilot.application.dto.CreatePricingEstimateRequest;
import com.propertypilot.application.dto.CreateServiceRequestRequest;
import com.propertypilot.application.dto.CreateVisitRequest;
import com.propertypilot.application.dto.EvidenceValidationRequest;
import com.propertypilot.application.dto.PaymentResponse;
import com.propertypilot.application.dto.PaymentSettlementEvent;
import com.propertypilot.application.dto.PricingEstimateResponse;
import com.propertypilot.application.dto.ServiceRequestResponse;
import com.propertypilot.application.service.BillingService;
import com.propertypilot.application.service.EvidenceService;
import com.propertypilot.application.service.PaymentProviderGateway;
import com.propertypilot.application.service.PaymentService;
import com.propertypilot.application.service.PricingEngineService;
import com.propertypilot.application.service.QuoteService;
import com.propertypilot.application.service.ServiceRequestService;
import com.propertypilot.application.service.VisitService;
import com.propertypilot.domain.enums.PaymentMethod;
import com.propertypilot.infrastructure.persistence.entity.CustomerEntity;
import com.propertypilot.infrastructure.persistence.entity.PaymentEntity;
import com.propertypilot.infrastructure.persistence.entity.UserEntity;
import com.propertypilot.infrastructure.persistence.repository.CustomerJpaRepository;
import com.propertypilot.infrastructure.persistence.repository.UserRepository;
import com.propertypilot.security.SecurityService;
import com.propertypilot.web.exception.BusinessException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import javax.sql.DataSource;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** End-to-end persisted reconciliation of a direct-service advance and final invoice balance. */
@Testcontainers
@org.springframework.context.annotation.Import({
        DisableScheduledJobsTestConfiguration.class,
        FinancialReconciliationIT.TestGatewayConfiguration.class
})
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.task.scheduling.enabled=false",
        "propertypilot.subscription-expiry.cron=-",
        "JWT_SECRET=propertypilot-test-only-jwt-secret-value-that-is-long-enough-for-hs256",
        "propertypilot.payment.webhook-secret=propertypilot-test-only-payment-webhook-secret-value"
})
class FinancialReconciliationIT {
    private static final String WEBHOOK_SECRET = "propertypilot-test-only-payment-webhook-secret-value";
    private static final String SERVICE_TOTAL = "10000.00";
    private static final String REQUIRED_ADVANCE = "3000.00";
    private static final TimeZone ORIGINAL_TIME_ZONE = TimeZone.getDefault();
    private static final Path EVIDENCE_DIRECTORY = Path.of(System.getProperty("java.io.tmpdir"),
            "propertypilot-r1a4-" + UUID.randomUUID());

    static {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("propertypilot_r1a4_reconciliation")
            .withUsername("r1a4_test_user")
            .withPassword("r1a4_test_password");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("spring.datasource.driver-class-name", POSTGRES::getDriverClassName);
        properties.add("propertypilot.storage.evidence-directory", EVIDENCE_DIRECTORY::toString);
    }

    @Autowired private JdbcTemplate jdbc;
    @Autowired private EntityManager entityManager;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private CustomerJpaRepository customerRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private PricingEngineService pricingEngine;
    @Autowired private QuoteService quoteService;
    @Autowired private ServiceRequestService serviceRequestService;
    @Autowired private PaymentService paymentService;
    @Autowired private BillingService billingService;
    @Autowired private VisitService visitService;
    @Autowired private EvidenceService evidenceService;
    @Autowired private com.propertypilot.application.service.EvidenceStorageService evidenceStorage;

    @MockitoBean private SecurityService securityService;
    @MockitoBean private GoogleMapsDistanceService googleMapsDistanceService;

    @BeforeEach
    void prepareTestPricingConfiguration() {
        jdbc.update("UPDATE pricing_profiles SET active_flag = TRUE WHERE profile_code IN ('STANDARD', 'CUSTOMER')");
        jdbc.update("UPDATE pricing_profile_parameters p SET parameter_value = CASE p.parameter_code "
                        + "WHEN 'TRAVEL_DISTANCE_MODE' THEN 'ONE_WAY' "
                        + "WHEN 'ETA_DISCOUNT_MIN_DAYS' THEN '999' ELSE '0' END "
                        + "FROM pricing_profiles profile WHERE p.pricing_profile_id = profile.pricing_profile_id "
                        + "AND profile.profile_code IN ('STANDARD', 'CUSTOMER')");
        when(securityService.getCurrentUserId()).thenReturn(UUID.fromString("00000000-0000-0000-0000-000000000001"));
        // PricingEngineServiceImpl stays real; only the external road-distance lookup is deterministic.
        when(googleMapsDistanceService.calculateOneWayRoadDistanceKm(
                org.mockito.ArgumentMatchers.any())).thenReturn(new BigDecimal("0.000"));
    }

    @Test
    void acceptedQuoteAdvanceSettlementCompletionIssuesOneInvoiceWithRemainingBalance() throws Exception {
        Order order = createAcceptedOrder();
        assertThat(order.quote().getTotalAmount()).isEqualByComparingTo(SERVICE_TOTAL);
        assertThat(order.quote().getAdvancePaymentPercentage()).isEqualByComparingTo("30.00");
        assertThat(order.quote().getRequiredAdvanceAmount()).isEqualByComparingTo(REQUIRED_ADVANCE);
        assertQuoteSnapshot(order);

        assertThat(order.request().getStatus()).isEqualTo("PENDING_PAYMENT");
        assertThat(count("SELECT count(*) FROM invoices WHERE entity_type = 'SERVICE_REQUEST' AND entity_id = ?",
                order.request().getServiceRequestId())).isEqualTo(1);
        assertInvoice(order.invoiceId(), "DRAFT", null);
        assertThat(invoiceTotal(order.invoiceId())).isEqualByComparingTo(SERVICE_TOTAL);

        PaymentResponse advance = initiatePayment(order, new BigDecimal(REQUIRED_ADVANCE), "advance-main");
        assertThat(paymentStatus(advance.getPaymentId())).isEqualTo("PENDING");
        assertInvoice(order.invoiceId(), "DRAFT", null);
        assertThat(settledTotal(order.invoiceId())).isEqualByComparingTo("0.00");

        PaymentSettlementEvent advanceEvent = settlement(order, advance, "advance-settlement-main", "SUCCEEDED", null);
        String advanceBody = objectMapper.writeValueAsString(advanceEvent);
        assertThat(paymentService.confirmSettlement(advanceBody, sign(advanceBody)).getPaymentStatus().name())
                .isEqualTo("SUCCESS");
        assertThat(requestStatus(order.request().getServiceRequestId())).isEqualTo("PENDING_ASSIGNMENT");
        assertThat(statusTransitionCount(order.request().getServiceRequestId(), "PENDING_PAYMENT", "PENDING_ASSIGNMENT"))
                .isEqualTo(1);
        assertThat(settledTotal(order.invoiceId())).isEqualByComparingTo("3000.00");
        assertInvoice(order.invoiceId(), "DRAFT", null);

        assertThatThrownBy(() -> billingService.sendInvoice(order.invoiceId()))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("only after the service is completed");
        assertInvoice(order.invoiceId(), "DRAFT", null);

        completeRequiredFulfillment(order);
        assertThat(requestStatus(order.request().getServiceRequestId())).isEqualTo("COMPLETED");
        assertThat(assignmentStatus(order.request().getServiceRequestId())).isEqualTo("COMPLETED");
        assertThat(count("SELECT count(*) FROM visits WHERE service_request_id = ? AND status = 'COMPLETED'",
                order.request().getServiceRequestId())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM evidence WHERE service_request_id = ? AND validation_status = 'APPROVED'",
                order.request().getServiceRequestId())).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM invoices WHERE entity_type = 'SERVICE_REQUEST' AND entity_id = ?",
                order.request().getServiceRequestId())).isEqualTo(1);

        var issued = billingService.sendInvoice(order.invoiceId());
        assertThat(issued.getStatus().name()).isEqualTo("PARTIALLY_PAID");
        assertThat(issued.getIssuedAt()).isNotNull();
        assertInvoice(order.invoiceId(), "PARTIALLY_PAID", issued.getIssuedAt());
        assertThat(invoiceTotal(order.invoiceId())).isEqualByComparingTo(SERVICE_TOTAL);
        assertThat(settledTotal(order.invoiceId())).isEqualByComparingTo("3000.00");
        assertThat(outstanding(order.invoiceId())).isEqualByComparingTo("7000.00");

        PaymentResponse balance = initiatePayment(order, new BigDecimal("7000.00"), "balance-main");
        assertThat(paymentStatus(balance.getPaymentId())).isEqualTo("PENDING");
        assertThat(settledTotal(order.invoiceId())).isEqualByComparingTo("3000.00");
        PaymentSettlementEvent balanceEvent = settlement(order, balance, "balance-settlement-main", "SUCCEEDED", null);
        String balanceBody = objectMapper.writeValueAsString(balanceEvent);
        paymentService.confirmSettlement(balanceBody, sign(balanceBody));
        long historyCount = count("SELECT count(*) FROM service_request_status_history WHERE service_request_id = ?",
                order.request().getServiceRequestId());
        long successCount = count("SELECT count(*) FROM payments WHERE invoice_id = ? AND payment_status = 'SUCCESS' "
                + "AND settled_at IS NOT NULL", order.invoiceId());
        long advancePaymentVersion = scalar("SELECT version FROM payments WHERE payment_id = ?", advance.getPaymentId());
        long balancePaymentVersion = scalar("SELECT version FROM payments WHERE payment_id = ?", balance.getPaymentId());
        long invoiceVersion = scalar("SELECT version FROM invoices WHERE invoice_id = ?", order.invoiceId());

        assertThat(paymentStatus(balance.getPaymentId())).isEqualTo("SUCCESS");
        assertThat(settledTotal(order.invoiceId())).isEqualByComparingTo(SERVICE_TOTAL);
        assertThat(outstanding(order.invoiceId())).isEqualByComparingTo("0.00");
        assertThat(invoiceStatus(order.invoiceId())).isEqualTo("PAID");
        assertThat(invoicePaidAt(order.invoiceId())).isEqualTo(toPostgresTimestampPrecision(balanceEvent.settledAt()));
        assertThat(paymentCount(order.invoiceId())).isEqualTo(2);

        paymentService.confirmSettlement(balanceBody, sign(balanceBody));
        assertThat(count("SELECT count(*) FROM service_request_status_history WHERE service_request_id = ?",
                order.request().getServiceRequestId())).isEqualTo(historyCount);
        assertThat(count("SELECT count(*) FROM payments WHERE invoice_id = ? AND payment_status = 'SUCCESS' "
                + "AND settled_at IS NOT NULL", order.invoiceId())).isEqualTo(successCount);
        assertThat(scalar("SELECT version FROM payments WHERE payment_id = ?", advance.getPaymentId()))
                .isEqualTo(advancePaymentVersion);
        assertThat(scalar("SELECT version FROM payments WHERE payment_id = ?", balance.getPaymentId()))
                .isEqualTo(balancePaymentVersion);
        assertThat(scalar("SELECT version FROM invoices WHERE invoice_id = ?", order.invoiceId())).isEqualTo(invoiceVersion);
        assertThat(invoiceStatus(order.invoiceId())).isEqualTo("PAID");
        assertThat(count("SELECT count(*) FROM agent_assignments WHERE service_request_id = ?",
                order.request().getServiceRequestId())).isEqualTo(1);
    }

    @Test
    void partialAdvancePaymentsDoNotUnlockAssignmentUntilRequiredTotalSettles() throws Exception {
        Order order = createAcceptedOrder();
        PaymentResponse first = initiatePayment(order, new BigDecimal("1000.00"), "advance-part-1");
        settle(order, first, "partial-event-1", "SUCCEEDED", null);
        assertThat(requestStatus(order.request().getServiceRequestId())).isEqualTo("PENDING_PAYMENT");
        assertThat(settledTotal(order.invoiceId())).isEqualByComparingTo("1000.00");
        assertThat(statusTransitionCount(order.request().getServiceRequestId(), "PENDING_PAYMENT", "PENDING_ASSIGNMENT"))
                .isZero();

        PaymentResponse second = initiatePayment(order, new BigDecimal("2000.00"), "advance-part-2");
        settle(order, second, "partial-event-2", "SUCCEEDED", null);
        assertThat(requestStatus(order.request().getServiceRequestId())).isEqualTo("PENDING_ASSIGNMENT");
        assertThat(settledTotal(order.invoiceId())).isEqualByComparingTo(REQUIRED_ADVANCE);
        assertThat(statusTransitionCount(order.request().getServiceRequestId(), "PENDING_PAYMENT", "PENDING_ASSIGNMENT"))
                .isEqualTo(1);
        assertThat(paymentCount(order.invoiceId())).isEqualTo(2);
        assertInvoice(order.invoiceId(), "DRAFT", null);
    }

    @Test
    void failedAdvancePaymentDoesNotUnlockAssignmentOrReduceBalance() throws Exception {
        Order order = createAcceptedOrder();
        PaymentResponse payment = initiatePayment(order, new BigDecimal(REQUIRED_ADVANCE), "advance-failed");
        settle(order, payment, "failed-advance-event", "FAILED", "Provider declined the payment");

        assertThat(paymentStatus(payment.getPaymentId())).isEqualTo("FAILED");
        assertThat(requestStatus(order.request().getServiceRequestId())).isEqualTo("PENDING_PAYMENT");
        assertThat(settledTotal(order.invoiceId())).isEqualByComparingTo("0.00");
        assertThat(outstanding(order.invoiceId())).isEqualByComparingTo(SERVICE_TOTAL);
        assertThat(statusTransitionCount(order.request().getServiceRequestId(), "PENDING_PAYMENT", "PENDING_ASSIGNMENT"))
                .isZero();
        assertInvoice(order.invoiceId(), "DRAFT", null);
    }

    @Test
    void serviceInvoiceCannotIssueBeforeCompletion() {
        Order order = createAcceptedOrder();
        assertThatThrownBy(() -> billingService.sendInvoice(order.invoiceId()))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("only after the service is completed");
        assertInvoice(order.invoiceId(), "DRAFT", null);
        assertThat(requestStatus(order.request().getServiceRequestId())).isEqualTo("PENDING_PAYMENT");
        assertThat(count("SELECT count(*) FROM invoices WHERE entity_type = 'SERVICE_REQUEST' AND entity_id = ?",
                order.request().getServiceRequestId())).isEqualTo(1);
    }

    @Test
    void concurrentDistinctBalanceIntentsCannotOverCollect() throws Exception {
        Order order = createAcceptedOrder();
        PaymentResponse advance = initiatePayment(order, new BigDecimal(REQUIRED_ADVANCE), "advance-concurrent-balance");
        settle(order, advance, "advance-concurrent-balance-event", "SUCCEEDED", null);
        completeRequiredFulfillment(order);
        billingService.sendInvoice(order.invoiceId());
        assertThat(outstanding(order.invoiceId())).isEqualByComparingTo("7000.00");

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Attempt> first = executor.submit(() -> createIntentConcurrently(order, "balance-race-a", ready, start));
            Future<Attempt> second = executor.submit(() -> createIntentConcurrently(order, "balance-race-b", ready, start));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<Attempt> attempts = List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
            assertThat(attempts.stream().filter(Attempt::accepted).count()).isEqualTo(1);
            assertThat(attempts.stream().filter(Attempt::rejected).count()).isEqualTo(1);
            assertThat(attempts.stream().filter(Attempt::rejected).findFirst().orElseThrow().failure())
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("exceeds the outstanding invoice balance");
            assertThat(count("SELECT count(*) FROM payments WHERE invoice_id = ? AND payment_status = 'PENDING'",
                    order.invoiceId())).isEqualTo(1);
            assertThat(count("SELECT count(*) FROM payments WHERE invoice_id = ? AND payment_status = 'SUCCESS' "
                    + "AND settled_at IS NOT NULL", order.invoiceId())).isEqualTo(1);
            assertThat(allocatedTotal(order.invoiceId())).isEqualByComparingTo(SERVICE_TOTAL);
            assertThat(outstanding(order.invoiceId())).isEqualByComparingTo("7000.00");
            assertThat(invoiceStatus(order.invoiceId())).isEqualTo("PARTIALLY_PAID");
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void providerOrderReferencePersistsSeparatelyAndIsUniquePerProvider() {
        Order order = createAcceptedOrder();
        String firstKey = "r1a4-order-unique-a-" + UUID.randomUUID();
        PaymentResponse first = initiatePayment(order, new BigDecimal("100.00"), "order-unique-a", firstKey);
        PaymentResponse second = initiatePayment(order, new BigDecimal("100.00"), "order-unique-b");

        UUID reloadedPaymentId = jdbc.queryForObject("SELECT payment_id FROM payments WHERE idempotency_key = ?",
                UUID.class, firstKey);
        String firstOrderId = jdbc.queryForObject("SELECT provider_order_id FROM payments WHERE payment_id = ?",
                String.class, first.getPaymentId());
        assertThat(first.getPaymentId()).isNotNull();
        assertThat(reloadedPaymentId).isEqualTo(first.getPaymentId());
        assertThat(firstOrderId).isEqualTo("test-order-" + reloadedPaymentId);
        assertThat(scalar("SELECT version FROM payments WHERE payment_id = ?", first.getPaymentId())).isEqualTo(1L);

        PaymentResponse retry = paymentService.recordPayment(order.invoiceId(), paymentRequest(
                new BigDecimal("100.00"), firstKey));
        assertThat(retry.getPaymentId()).isEqualTo(first.getPaymentId());
        assertThat(jdbc.queryForObject("SELECT provider_order_id FROM payments WHERE payment_id = ?",
                String.class, retry.getPaymentId())).isEqualTo(firstOrderId);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payments WHERE idempotency_key = ?",
                Long.class, firstKey)).isEqualTo(1L);
        assertThat(scalar("SELECT version FROM payments WHERE payment_id = ?", first.getPaymentId())).isEqualTo(1L);
        assertThatThrownBy(() -> paymentService.recordPayment(order.invoiceId(), paymentRequest(
                new BigDecimal("101.00"), firstKey)))
                .isInstanceOf(BusinessException.class)
                .hasMessage("Idempotency key was already used with different payment facts");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payments WHERE idempotency_key = ?",
                Long.class, firstKey)).isEqualTo(1L);

        assertThat(firstOrderId).isEqualTo("test-order-" + first.getPaymentId());
        assertThat(jdbc.queryForObject("SELECT provider_payment_id FROM payments WHERE payment_id = ?",
                String.class, first.getPaymentId())).isNull();
        assertThat(jdbc.queryForObject("SELECT provider_order_status FROM payments WHERE payment_id = ?",
                String.class, first.getPaymentId())).isEqualTo("READY");

        jdbc.update("UPDATE payments SET provider_order_id = 'duplicate-order' WHERE payment_id = ?",
                first.getPaymentId());
        assertThatThrownBy(() -> jdbc.update(
                "UPDATE payments SET provider_order_id = 'duplicate-order' WHERE payment_id = ?",
                second.getPaymentId())).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);

        // The unique key is scoped by provider, as permitted by V074.
        jdbc.update("UPDATE payments SET provider = 'OTHER_PROVIDER', provider_order_id = 'duplicate-order' "
                + "WHERE payment_id = ?", second.getPaymentId());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payments WHERE provider_order_id = 'duplicate-order'",
                Long.class)).isEqualTo(2L);

        // Existing rows with no provider Order continue to satisfy the migration defaults.
        jdbc.update("UPDATE payments SET provider_order_id = NULL, provider_order_status = 'NOT_APPLICABLE', "
                + "provider_payment_id = NULL WHERE payment_id = ?", second.getPaymentId());
        assertThat(jdbc.queryForObject("SELECT provider_order_id FROM payments WHERE payment_id = ?",
                String.class, second.getPaymentId())).isNull();
    }

    @Test
    void paymentVersionRejectsUpdatesFromAStaleEntitySnapshot() {
        Order order = createAcceptedOrder();
        PaymentResponse created = initiatePayment(order, new BigDecimal("100.00"), "optimistic-version");
        PaymentEntity staleSnapshot = inNewTransaction(() -> entityManager.find(PaymentEntity.class,
                created.getPaymentId()));
        PaymentEntity currentSnapshot = inNewTransaction(() -> entityManager.find(PaymentEntity.class,
                created.getPaymentId()));

        assertThat(staleSnapshot.getVersion()).isEqualTo(1L);
        inNewTransaction(() -> {
            currentSnapshot.setProviderCheckoutUrl("current-snapshot-update");
            entityManager.merge(currentSnapshot);
            entityManager.flush();
            return null;
        });
        assertThat(scalar("SELECT version FROM payments WHERE payment_id = ?", created.getPaymentId()))
                .isEqualTo(2L);

        assertThatThrownBy(() -> inNewTransaction(() -> {
            staleSnapshot.setProviderCheckoutUrl("stale-snapshot-update");
            entityManager.merge(staleSnapshot);
            entityManager.flush();
            return null;
        })).isInstanceOf(jakarta.persistence.OptimisticLockException.class)
                .hasRootCauseInstanceOf(org.hibernate.StaleObjectStateException.class);
        assertThat(jdbc.queryForObject("SELECT provider_checkout_url FROM payments WHERE payment_id = ?",
                String.class, created.getPaymentId())).isEqualTo("current-snapshot-update");
        assertThat(scalar("SELECT version FROM payments WHERE payment_id = ?", created.getPaymentId()))
                .isEqualTo(2L);
    }

    private Attempt createIntentConcurrently(Order order, String key, CountDownLatch ready, CountDownLatch start) {
        ready.countDown();
        try {
            if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Concurrent start timed out");
            initiatePayment(order, new BigDecimal("7000.00"), key);
            return new Attempt(true, false, null);
        } catch (Throwable failure) {
            return new Attempt(false, failure instanceof BusinessException, failure);
        }
    }

    private void completeRequiredFulfillment(Order order) throws Exception {
        UserEntity agentUser = createUser("R1A4 Agent");
        UUID agentId = UUID.randomUUID();
        jdbc.update("INSERT INTO agents (agent_id, user_id, agent_code, status) VALUES (?, ?, ?, 'ACTIVE')",
                agentId, agentUser.getUserId(), "AGT_" + agentId.toString().replace("-", "").substring(0, 12).toUpperCase());
        serviceRequestService.assignAgentWithNotes(order.request().getServiceRequestId(), agentId,
                "R1-A4 reconciliation assignment");
        UUID assignmentId = jdbc.queryForObject("SELECT assignment_id FROM agent_assignments "
                + "WHERE service_request_id = ? AND assignment_status = 'ASSIGNED'", UUID.class,
                order.request().getServiceRequestId());
        serviceRequestService.acceptRequest(order.request().getServiceRequestId(), "Agent accepted assignment");

        var createVisit = new CreateVisitRequest();
        createVisit.setAssignmentId(assignmentId);
        OffsetDateTime scheduledAt = OffsetDateTime.now(ZoneOffset.UTC).plusSeconds(2);
        createVisit.setScheduledAt(scheduledAt);
        createVisit.setNotes("R1-A4 reconciliation visit");
        UUID visitId = visitService.createVisit(createVisit).getVisitId();
        waitUntil(scheduledAt);
        visitService.startVisit(visitId);
        visitService.completeVisit(visitId);

        UUID beforeType = evidenceTypeId("BEFORE_PHOTO");
        UUID afterType = evidenceTypeId("AFTER_PHOTO");
        createAndApproveEvidence(order, visitId, beforeType, "before.jpg");
        createAndApproveEvidence(order, visitId, afterType, "after.jpg");
    }

    private void createAndApproveEvidence(Order order, UUID visitId, UUID evidenceTypeId, String fileName)
            throws Exception {
        String key = evidenceStorage.store(new MockMultipartFile(fileName, fileName, "image/jpeg",
                new byte[] { 1, 2, 3, 4 }));
        var request = new CreateEvidenceRequest();
        request.setVisitId(visitId);
        request.setEvidenceTypeId(evidenceTypeId);
        request.setFileUrl("storage://" + key);
        request.setMediaType("image/jpeg");
        request.setFileName(fileName);
        UUID evidenceId = evidenceService.createEvidence(request).getEvidenceId();
        evidenceService.validateEvidence(evidenceId,
                new EvidenceValidationRequest("APPROVED", "Verified by reconciliation integration test"));
        evidenceStorage.delete(key);
    }

    private void waitUntil(OffsetDateTime scheduledAt) throws InterruptedException {
        long remaining;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while ((remaining = scheduledAt.toInstant().toEpochMilli() - System.currentTimeMillis()) > 0) {
            if (System.nanoTime() >= deadline) throw new IllegalStateException("Visit schedule wait timed out");
            TimeUnit.MILLISECONDS.sleep(Math.min(remaining, 50));
        }
    }

    private Order createAcceptedOrder() {
        UUID userId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        UUID propertyId = UUID.randomUUID();
        UUID serviceId = UUID.randomUUID();
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
        jdbc.update("INSERT INTO users (user_id, full_name, email, password_hash, status) "
                        + "VALUES (?, 'R1A4 Customer', ?, 'test-only-hash', 'ACTIVE')",
                userId, "r1a4-customer-" + userId + "@example.test");
        jdbc.update("INSERT INTO customers (customer_id, user_id, customer_type, status) "
                        + "VALUES (?, ?, 'INDIVIDUAL', 'ACTIVE')", customerId, userId);
        jdbc.update("INSERT INTO properties (property_id, customer_id, title, property_type, listing_status, status) "
                        + "VALUES (?, ?, 'R1-A4 Property', 'HOUSE', 'DRAFT', 'AVAILABLE')", propertyId, customerId);
        jdbc.update("INSERT INTO property_locations (property_id, address_line_1, locality_name, city, state, country_code) "
                        + "VALUES (?, '1 Test Road', 'Test Locality', 'Test City', 'Test State', 'IN')", propertyId);
        jdbc.update("INSERT INTO services (service_id, service_code, service_name, category, base_price, active_flag, "
                        + "requires_visit, visit_mandatory, requires_before_photo, requires_after_photo, requires_signature, "
                        + "requires_document_upload, requires_gps, billable, advance_payment_percentage) "
                        + "VALUES (?, ?, 'R1-A4 Inspection', 'INSPECTION', 10000, TRUE, TRUE, TRUE, TRUE, TRUE, "
                        + "FALSE, FALSE, FALSE, TRUE, 30.00)", serviceId, "R1A4_" + suffix);

        CustomerEntity customer = customerRepository.findById(customerId).orElseThrow();
        UserEntity user = userRepository.findById(userId).orElseThrow();
        when(securityService.getCurrentCustomer()).thenReturn(customer);
        when(securityService.getCurrentUser()).thenReturn(user);
        when(securityService.getCurrentUserId()).thenReturn(userId);

        CreatePricingEstimateRequest pricingRequest = new CreatePricingEstimateRequest();
        pricingRequest.setPropertyId(propertyId);
        pricingRequest.setServiceId(serviceId);
        PricingEstimateResponse quote = pricingEngine.calculateCustomerEstimate(pricingRequest);
        assertQuoteSnapshotValues(quote.getPricingEstimateId(), "ACTIVE");

        CreateServiceRequestRequest request = new CreateServiceRequestRequest();
        request.setPriority("MEDIUM");
        request.setDescription("R1-A4 end-to-end financial reconciliation");
        ServiceRequestResponse serviceRequest = quoteService.acceptAndCreateRequest(quote.getPricingEstimateId(), request);
        UUID invoiceId = jdbc.queryForObject("SELECT invoice_id FROM invoices WHERE entity_type = 'SERVICE_REQUEST' "
                + "AND entity_id = ?", UUID.class, serviceRequest.getServiceRequestId());
        return new Order(quote, serviceRequest, invoiceId, userId, customerId);
    }

    private PaymentResponse initiatePayment(Order order, BigDecimal amount, String label) {
        return initiatePayment(order, amount, label, "r1a4-" + label + "-" + UUID.randomUUID());
    }

    private PaymentResponse initiatePayment(Order order, BigDecimal amount, String label, String idempotencyKey) {
        CreatePaymentRequest request = new CreatePaymentRequest();
        request.setAmount(amount);
        request.setPaymentMethod(PaymentMethod.UPI);
        request.setIdempotencyKey(idempotencyKey);
        return paymentService.recordPayment(order.invoiceId(), request);
    }

    private CreatePaymentRequest paymentRequest(BigDecimal amount, String idempotencyKey) {
        CreatePaymentRequest request = new CreatePaymentRequest();
        request.setAmount(amount);
        request.setPaymentMethod(PaymentMethod.UPI);
        request.setIdempotencyKey(idempotencyKey);
        return request;
    }

    private <T> T inNewTransaction(Supplier<T> operation) {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return transaction.execute(status -> operation.get());
    }

    private void settle(Order order, PaymentResponse payment, String eventId, String status, String failureReason)
            throws Exception {
        PaymentSettlementEvent event = settlement(order, payment, eventId, status, failureReason);
        String body = objectMapper.writeValueAsString(event);
        paymentService.confirmSettlement(body, sign(body));
    }

    private PaymentSettlementEvent settlement(Order order, PaymentResponse payment, String eventId,
            String status, String failureReason) {
        String providerPaymentId = "test-pay-" + payment.getPaymentId();
        jdbc.update("UPDATE payments SET provider_payment_id = ? WHERE payment_id = ? AND provider_order_status = 'READY'",
                providerPaymentId, payment.getPaymentId());
        OffsetDateTime settledAt = toPostgresTimestampPrecision(OffsetDateTime.now(ZoneOffset.UTC).plusSeconds(1));
        return new PaymentSettlementEvent(eventId, payment.getProvider(), providerPaymentId,
                order.invoiceId(), payment.getAmount(), "INR", status, settledAt, failureReason);
    }

    private String sign(String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    }

    private void assertQuoteSnapshot(Order order) {
        assertQuoteSnapshotValues(order.quote().getPricingEstimateId(), "ACCEPTED");
    }

    private void assertQuoteSnapshotValues(UUID quoteId, String status) {
        assertThat(jdbc.queryForObject("SELECT status FROM pricing_estimates WHERE pricing_estimate_id = ?",
                String.class, quoteId)).isEqualTo(status);
        assertThat(jdbc.queryForObject("SELECT total_amount FROM pricing_estimates WHERE pricing_estimate_id = ?",
                BigDecimal.class, quoteId)).isEqualByComparingTo(SERVICE_TOTAL);
        assertThat(jdbc.queryForObject("SELECT advance_payment_percentage FROM pricing_estimates WHERE pricing_estimate_id = ?",
                BigDecimal.class, quoteId)).isEqualByComparingTo("30.00");
        assertThat(jdbc.queryForObject("SELECT required_advance_amount FROM pricing_estimates WHERE pricing_estimate_id = ?",
                BigDecimal.class, quoteId)).isEqualByComparingTo(REQUIRED_ADVANCE);
    }

    private void assertInvoice(UUID invoiceId, String status, OffsetDateTime issuedAt) {
        assertThat(invoiceStatus(invoiceId)).isEqualTo(status);
        assertThat(jdbc.queryForObject("SELECT issued_at FROM invoices WHERE invoice_id = ?",
                OffsetDateTime.class, invoiceId)).isEqualTo(toPostgresTimestampPrecision(issuedAt));
    }

    /** PostgreSQL stores TIMESTAMPTZ to microsecond precision, rounding incoming nanoseconds. */
    private OffsetDateTime toPostgresTimestampPrecision(OffsetDateTime timestamp) {
        return timestamp == null ? null : timestamp.plusNanos(500).truncatedTo(ChronoUnit.MICROS);
    }

    private UUID evidenceTypeId(String code) {
        return jdbc.queryForObject("SELECT evidence_type_id FROM evidence_types WHERE code = ?", UUID.class, code);
    }

    private String requestStatus(UUID id) {
        return jdbc.queryForObject("SELECT status FROM service_requests WHERE service_request_id = ?", String.class, id);
    }

    private String assignmentStatus(UUID requestId) {
        return jdbc.queryForObject("SELECT assignment_status FROM agent_assignments WHERE service_request_id = ?",
                String.class, requestId);
    }

    private String invoiceStatus(UUID id) {
        return jdbc.queryForObject("SELECT status FROM invoices WHERE invoice_id = ?", String.class, id);
    }

    private OffsetDateTime invoicePaidAt(UUID id) {
        return jdbc.queryForObject("SELECT paid_at FROM invoices WHERE invoice_id = ?", OffsetDateTime.class, id);
    }

    private String paymentStatus(UUID id) {
        return jdbc.queryForObject("SELECT payment_status FROM payments WHERE payment_id = ?", String.class, id);
    }

    private BigDecimal invoiceTotal(UUID invoiceId) {
        return jdbc.queryForObject("SELECT invoice_amount + tax_amount FROM invoices WHERE invoice_id = ?",
                BigDecimal.class, invoiceId);
    }

    private BigDecimal settledTotal(UUID invoiceId) {
        return jdbc.queryForObject("SELECT COALESCE(sum(amount), 0) FROM payments WHERE invoice_id = ? "
                + "AND payment_status = 'SUCCESS' AND settled_at IS NOT NULL AND currency_code = 'INR'",
                BigDecimal.class, invoiceId);
    }

    private BigDecimal allocatedTotal(UUID invoiceId) {
        return jdbc.queryForObject("SELECT COALESCE(sum(amount), 0) FROM payments WHERE invoice_id = ? "
                + "AND payment_status IN ('PENDING','SUCCESS') "
                + "AND (payment_status <> 'SUCCESS' OR settled_at IS NOT NULL) AND currency_code = 'INR'",
                BigDecimal.class, invoiceId);
    }

    private BigDecimal outstanding(UUID invoiceId) {
        return invoiceTotal(invoiceId).subtract(settledTotal(invoiceId));
    }

    private long count(String sql, UUID id) {
        Long result = jdbc.queryForObject(sql, Long.class, id);
        return result == null ? 0 : result;
    }

    private long scalar(String sql, UUID id) {
        return jdbc.queryForObject(sql, Long.class, id);
    }

    private long paymentCount(UUID invoiceId) {
        return count("SELECT count(*) FROM payments WHERE invoice_id = ?", invoiceId);
    }

    private long statusTransitionCount(UUID requestId, String from, String to) {
        return jdbc.queryForObject("SELECT count(*) FROM service_request_status_history WHERE service_request_id = ? "
                        + "AND previous_status = ? AND new_status = ?", Long.class, requestId, from, to);
    }

    private UserEntity createUser(String name) {
        UUID userId = UUID.randomUUID();
        jdbc.update("INSERT INTO users (user_id, full_name, email, password_hash, status) "
                        + "VALUES (?, ?, ?, 'test-only-hash', 'ACTIVE')", userId, name,
                "r1a4-" + userId + "@example.test");
        return userRepository.findById(userId).orElseThrow();
    }

    @AfterAll
    static void restoreTimeZoneAndDeleteTestEvidence() throws Exception {
        try {
            if (Files.exists(EVIDENCE_DIRECTORY)) {
                try (var paths = Files.walk(EVIDENCE_DIRECTORY)) {
                    for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(path);
                    }
                }
            }
        } finally {
            TimeZone.setDefault(ORIGINAL_TIME_ZONE);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestGatewayConfiguration {
        @Bean
        @Primary
        PaymentProviderGateway testPaymentProviderGateway(DataSource dataSource) {
            return new PaymentProviderGateway() {
                @Override public String providerName() { return "TEST_PROVIDER"; }
                @Override public CheckoutSession createOrder(UUID paymentOperationId, String receipt,
                        BigDecimal amount, String currencyCode) {
                    try (var connection = dataSource.getConnection();
                            var statement = connection.prepareStatement(
                                    "SELECT provider_order_status, version FROM payments WHERE payment_id = ?")) {
                        statement.setObject(1, paymentOperationId);
                        try (var result = statement.executeQuery()) {
                            if (!result.next() || !"CREATING".equals(result.getString("provider_order_status"))
                                    || result.getLong("version") != 0L) {
                                throw new IllegalStateException(
                                        "Payment reservation was not committed before provider invocation");
                            }
                        }
                    } catch (java.sql.SQLException exception) {
                        throw new IllegalStateException(
                                "Unable to verify committed payment reservation before provider invocation", exception);
                    }
                    return new CheckoutSession("TEST_PROVIDER", "test-order-" + paymentOperationId,
                            amount.movePointRight(2).longValueExact(), currencyCode);
                }
            };
        }
    }

    private record Order(PricingEstimateResponse quote, ServiceRequestResponse request, UUID invoiceId,
            UUID userId, UUID customerId) { }
    private record Attempt(boolean accepted, boolean rejected, Throwable failure) { }
}

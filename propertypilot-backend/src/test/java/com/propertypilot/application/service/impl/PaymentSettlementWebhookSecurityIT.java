package com.propertypilot.application.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.propertypilot.application.dto.PaymentSettlementEvent;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Verifies the signed settlement webhook through HTTP and persisted PostgreSQL state. */
@Testcontainers
@org.springframework.context.annotation.Import(DisableScheduledJobsTestConfiguration.class)
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.task.scheduling.enabled=false",
        "propertypilot.subscription-expiry.cron=-",
        "JWT_SECRET=propertypilot-test-only-jwt-secret-value-that-is-long-enough-for-hs256",
        "propertypilot.payment.webhook-secret=propertypilot-test-only-payment-webhook-secret-value"
})
@AutoConfigureMockMvc
class PaymentSettlementWebhookSecurityIT {

    private static final String WEBHOOK_SECRET = "propertypilot-test-only-payment-webhook-secret-value";
    private static final OffsetDateTime SETTLED_AT = OffsetDateTime.parse("2026-10-28T10:15:30Z");

    static {
        // Normalize the JVM zone before PostgreSQL connections are initialized.
        ORIGINAL_DEFAULT_TIME_ZONE = java.util.TimeZone.getDefault();
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"));
    }

    private static final java.util.TimeZone ORIGINAL_DEFAULT_TIME_ZONE;

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("payment_settlement_webhook_auth")
            .withUsername("payment_settlement_webhook_test_user")
            .withPassword("payment_settlement_webhook_test_password");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("spring.datasource.driver-class-name", POSTGRES::getDriverClassName);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper objectMapper;

    @Test
    void missingAndInvalidSignaturesAreRejectedWithoutChangingPaymentOrInvoice() throws Exception {
        Fixture fixture = createFixture();

        mockMvc.perform(post("/api/payments/settlement")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content(serialize(fixture.event("event-missing-signature-" + fixture.paymentId()))))
                .andExpect(status().isBadRequest());

        PaymentSettlementEvent invalidSignatureEvent = fixture.event("event-invalid-signature-" + fixture.paymentId());
        mockMvc.perform(post("/api/payments/settlement")
                        .contentType(MediaType.TEXT_PLAIN)
                        .header("X-PropertyPilot-Signature", "00".repeat(32))
                        .content(serialize(invalidSignatureEvent)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        assertPendingUnchanged(fixture);
    }

    @Test
    void validSignatureSettlesRegisteredPaymentAndExactHttpReplayDoesNotApplyEffectsTwice() throws Exception {
        Fixture fixture = createFixture();
        PaymentSettlementEvent event = fixture.event("event-valid-" + fixture.paymentId());
        String body = serialize(event);

        postSettlement(body, sign(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentStatus").value("SUCCESS"))
                .andExpect(jsonPath("$.invoiceId").value(fixture.invoiceId().toString()));

        assertThat(paymentStatus(fixture.paymentId())).isEqualTo("SUCCESS");
        assertThat(paymentEventId(fixture.paymentId())).isEqualTo(event.eventId());
        assertThat(paymentSettledAt(fixture.paymentId())).isEqualTo(event.settledAt());
        assertThat(invoiceStatus(fixture.invoiceId())).isEqualTo("PAID");
        assertThat(invoicePaidAt(fixture.invoiceId())).isEqualTo(event.settledAt());
        assertThat(count("SELECT count(*) FROM payments WHERE invoice_id = ? AND payment_status = 'SUCCESS'",
                fixture.invoiceId())).isEqualTo(1);
        long paymentVersionAfterSettlement = paymentVersion(fixture.paymentId());
        long invoiceVersionAfterSettlement = invoiceVersion(fixture.invoiceId());

        postSettlement(body, sign(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentStatus").value("SUCCESS"));

        assertThat(paymentVersion(fixture.paymentId())).isEqualTo(paymentVersionAfterSettlement);
        assertThat(invoiceVersion(fixture.invoiceId())).isEqualTo(invoiceVersionAfterSettlement);
        assertThat(count("SELECT count(*) FROM payments WHERE invoice_id = ? AND payment_status = 'SUCCESS'",
                fixture.invoiceId())).isEqualTo(1);
        assertThat(invoiceStatus(fixture.invoiceId())).isEqualTo("PAID");
    }

    @Test
    void signedEventsWithMismatchedProviderPaymentInvoiceAmountOrCurrencyAreRejectedWithoutPersistenceChanges()
            throws Exception {
        Fixture fixture = createFixture();

        PaymentSettlementEvent wrongProvider = new PaymentSettlementEvent(
                "event-wrong-provider-" + fixture.paymentId(), "OTHER_PROVIDER", fixture.providerPaymentId(),
                fixture.invoiceId(), fixture.amount(), fixture.currencyCode(), "SUCCEEDED", SETTLED_AT, null);
        postEvent(wrongProvider).andExpect(status().isNotFound());
        assertPendingUnchanged(fixture);

        PaymentSettlementEvent wrongProviderPaymentId = new PaymentSettlementEvent(
                "event-wrong-payment-id-" + fixture.paymentId(), fixture.provider(), "unregistered-payment-id",
                fixture.invoiceId(), fixture.amount(), fixture.currencyCode(), "SUCCEEDED", SETTLED_AT, null);
        postEvent(wrongProviderPaymentId).andExpect(status().isNotFound());
        assertPendingUnchanged(fixture);

        PaymentSettlementEvent wrongInvoice = new PaymentSettlementEvent(
                "event-wrong-invoice-" + fixture.paymentId(), fixture.provider(), fixture.providerPaymentId(),
                UUID.randomUUID(), fixture.amount(), fixture.currencyCode(), "SUCCEEDED", SETTLED_AT, null);
        postEvent(wrongInvoice).andExpect(status().isBadRequest());
        assertPendingUnchanged(fixture);

        PaymentSettlementEvent wrongAmount = new PaymentSettlementEvent(
                "event-wrong-amount-" + fixture.paymentId(), fixture.provider(), fixture.providerPaymentId(),
                fixture.invoiceId(), fixture.amount().subtract(new BigDecimal("1.00")), fixture.currencyCode(),
                "SUCCEEDED", SETTLED_AT, null);
        postEvent(wrongAmount).andExpect(status().isBadRequest());
        assertPendingUnchanged(fixture);

        PaymentSettlementEvent wrongCurrency = new PaymentSettlementEvent(
                "event-wrong-currency-" + fixture.paymentId(), fixture.provider(), fixture.providerPaymentId(),
                fixture.invoiceId(), fixture.amount(), "USD", "SUCCEEDED", SETTLED_AT, null);
        postEvent(wrongCurrency).andExpect(status().isBadRequest());
        assertPendingUnchanged(fixture);
    }

    private ResultActions postEvent(PaymentSettlementEvent event) throws Exception {
        String body = serialize(event);
        return postSettlement(body, sign(body));
    }

    private ResultActions postSettlement(String body, String signature) throws Exception {
        return mockMvc.perform(post("/api/payments/settlement")
                .contentType(MediaType.TEXT_PLAIN)
                .header("X-PropertyPilot-Signature", signature)
                .content(body));
    }

    private Fixture createFixture() {
        UUID userId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        UUID invoiceId = UUID.randomUUID();
        UUID paymentId = UUID.randomUUID();
        String providerPaymentId = "webhook-payment-" + paymentId;

        jdbc.update("INSERT INTO users (user_id, full_name, email, password_hash, status) "
                        + "VALUES (?, ?, ?, 'test-only-hash', 'ACTIVE')",
                userId, "Webhook Settlement Test", "payment-webhook-" + userId + "@example.test");
        jdbc.update("INSERT INTO customers (customer_id, user_id, customer_type, status) "
                        + "VALUES (?, ?, 'INDIVIDUAL', 'ACTIVE')",
                customerId, userId);
        jdbc.update("INSERT INTO invoices (invoice_id, customer_id, invoice_number, currency_code, invoice_amount, "
                        + "tax_amount, status, issued_at, due_at, entity_type, entity_id, invoice_type, description) "
                        + "VALUES (?, ?, ?, 'INR', 100.00, 0.00, 'SENT', CURRENT_TIMESTAMP, "
                        + "CURRENT_TIMESTAMP + INTERVAL '1 day', 'SERVICE_REQUEST', ?, 'SERVICE_CHARGE', ?)",
                invoiceId, customerId, "PAY-WEBHOOK-" + invoiceId, UUID.randomUUID(), "Signed webhook test invoice");
        jdbc.update("INSERT INTO payments (payment_id, customer_id, invoice_id, provider, provider_payment_id, "
                        + "idempotency_key, payment_method, currency_code, amount, payment_status, payment_date, "
                        + "entity_type, entity_id) VALUES (?, ?, ?, 'TEST_PROVIDER', ?, ?, 'UPI', 'INR', "
                        + "100.00, 'PENDING', CURRENT_TIMESTAMP, 'SERVICE_REQUEST', ?)",
                paymentId, customerId, invoiceId, providerPaymentId, "webhook-idem-" + paymentId, UUID.randomUUID());

        return new Fixture(invoiceId, paymentId, "TEST_PROVIDER", providerPaymentId,
                new BigDecimal("100.00"), "INR");
    }

    private void assertPendingUnchanged(Fixture fixture) {
        assertThat(paymentStatus(fixture.paymentId())).isEqualTo("PENDING");
        assertThat(paymentEventId(fixture.paymentId())).isNull();
        assertThat(paymentSettledAt(fixture.paymentId())).isNull();
        assertThat(paymentVersion(fixture.paymentId())).isZero();
        assertThat(invoiceStatus(fixture.invoiceId())).isEqualTo("SENT");
        assertThat(invoicePaidAt(fixture.invoiceId())).isNull();
        assertThat(invoiceVersion(fixture.invoiceId())).isZero();
        assertThat(count("SELECT count(*) FROM payments WHERE invoice_id = ? AND payment_status = 'SUCCESS'",
                fixture.invoiceId())).isZero();
    }

    private String serialize(PaymentSettlementEvent event) throws Exception {
        return objectMapper.writeValueAsString(event);
    }

    private String sign(String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    }

    private long count(String sql, Object... arguments) {
        Long result = jdbc.queryForObject(sql, Long.class, arguments);
        return result == null ? 0 : result;
    }

    private String paymentStatus(UUID paymentId) {
        return jdbc.queryForObject("SELECT payment_status FROM payments WHERE payment_id = ?", String.class, paymentId);
    }

    private String paymentEventId(UUID paymentId) {
        return jdbc.queryForObject("SELECT provider_event_id FROM payments WHERE payment_id = ?", String.class, paymentId);
    }

    private OffsetDateTime paymentSettledAt(UUID paymentId) {
        return jdbc.queryForObject("SELECT settled_at FROM payments WHERE payment_id = ?", OffsetDateTime.class, paymentId);
    }

    private String invoiceStatus(UUID invoiceId) {
        return jdbc.queryForObject("SELECT status FROM invoices WHERE invoice_id = ?", String.class, invoiceId);
    }

    private OffsetDateTime invoicePaidAt(UUID invoiceId) {
        return jdbc.queryForObject("SELECT paid_at FROM invoices WHERE invoice_id = ?", OffsetDateTime.class, invoiceId);
    }

    private long paymentVersion(UUID paymentId) {
        return jdbc.queryForObject("SELECT version FROM payments WHERE payment_id = ?", Long.class, paymentId);
    }

    private long invoiceVersion(UUID invoiceId) {
        return jdbc.queryForObject("SELECT version FROM invoices WHERE invoice_id = ?", Long.class, invoiceId);
    }

    @AfterAll
    static void restoreDefaultTimeZone() {
        java.util.TimeZone.setDefault(ORIGINAL_DEFAULT_TIME_ZONE);
    }

    private record Fixture(UUID invoiceId, UUID paymentId, String provider, String providerPaymentId,
                           BigDecimal amount, String currencyCode) {
        PaymentSettlementEvent event(String eventId) {
            return new PaymentSettlementEvent(eventId, provider, providerPaymentId, invoiceId,
                    amount, currencyCode, "SUCCEEDED", SETTLED_AT, null);
        }
    }
}

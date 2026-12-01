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

/** Verifies verified direct-service advance settlement and request eligibility in PostgreSQL. */
@Testcontainers
@org.springframework.context.annotation.Import(DisableScheduledJobsTestConfiguration.class)
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "propertypilot.subscription-expiry.cron=-",
        "JWT_SECRET=propertypilot-test-only-jwt-secret-value-that-is-long-enough-for-hs256",
        "propertypilot.payment.webhook-secret=propertypilot-test-only-payment-webhook-secret-value"
})
@AutoConfigureMockMvc
class ServiceAdvanceSettlementIT {
    private static final String WEBHOOK_SECRET = "propertypilot-test-only-payment-webhook-secret-value";
    private static final OffsetDateTime SETTLED_AT = OffsetDateTime.parse("2026-11-20T10:00:00Z");
    private static final java.util.TimeZone ORIGINAL_TIME_ZONE = java.util.TimeZone.getDefault();

    static {
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"));
    }

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("service_advance_settlement")
            .withUsername("service_advance_test_user")
            .withPassword("service_advance_test_password");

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
    void verifiedAdvanceMovesRequestToAssignmentQueueAndReplayDoesNotDuplicateHistory() throws Exception {
        Fixture fixture = createFixture();
        PaymentSettlementEvent event = new PaymentSettlementEvent(
                "advance-event-" + fixture.paymentId(), "TEST_PROVIDER", fixture.providerPaymentId(),
                fixture.invoiceId(), new BigDecimal("300.00"), "INR", "SUCCEEDED", SETTLED_AT, null);
        String body = objectMapper.writeValueAsString(event);

        postEvent(body).andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentStatus").value("SUCCESS"));

        assertThat(requestStatus(fixture.requestId())).isEqualTo("PENDING_ASSIGNMENT");
        assertThat(invoiceStatus(fixture.invoiceId())).isEqualTo("DRAFT");
        assertThat(invoiceIssuedAt(fixture.invoiceId())).isNull();
        assertThat(paymentStatus(fixture.paymentId())).isEqualTo("SUCCESS");
        assertThat(paymentSettledAt(fixture.paymentId())).isEqualTo(SETTLED_AT);
        assertThat(statusHistoryCount(fixture.requestId())).isEqualTo(1);
        assertThat(historyActors(fixture.requestId())).containsExactly((UUID) null);

        long paymentVersion = paymentVersion(fixture.paymentId());
        postEvent(body).andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentStatus").value("SUCCESS"));

        assertThat(requestStatus(fixture.requestId())).isEqualTo("PENDING_ASSIGNMENT");
        assertThat(statusHistoryCount(fixture.requestId())).isEqualTo(1);
        assertThat(paymentVersion(fixture.paymentId())).isEqualTo(paymentVersion);
    }

    private ResultActions postEvent(String body) throws Exception {
        return mockMvc.perform(post("/api/payments/settlement")
                .contentType(MediaType.TEXT_PLAIN)
                .header("X-PropertyPilot-Signature", sign(body))
                .content(body));
    }

    private Fixture createFixture() {
        UUID userId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        UUID propertyId = UUID.randomUUID();
        UUID serviceId = UUID.randomUUID();
        UUID quoteId = UUID.randomUUID();
        UUID requestId = UUID.randomUUID();
        UUID invoiceId = UUID.randomUUID();
        UUID paymentId = UUID.randomUUID();
        String providerPaymentId = "advance-" + paymentId;

        jdbc.update("INSERT INTO users (user_id, full_name, email, password_hash, status) "
                        + "VALUES (?, 'Advance Customer', ?, 'test-only-hash', 'ACTIVE')",
                userId, "service-advance-" + userId + "@example.test");
        jdbc.update("INSERT INTO customers (customer_id, user_id, customer_type, status) "
                        + "VALUES (?, ?, 'INDIVIDUAL', 'ACTIVE')", customerId, userId);
        jdbc.update("INSERT INTO properties (property_id, customer_id, title, property_type, listing_status, status) "
                        + "VALUES (?, ?, 'Advance Test Property', 'HOUSE', 'DRAFT', 'AVAILABLE')",
                propertyId, customerId);
        jdbc.update("INSERT INTO services (service_id, service_code, service_name, category, base_price, active_flag, "
                        + "requires_visit, visit_mandatory, requires_before_photo, requires_after_photo, "
                        + "requires_signature, requires_document_upload, requires_gps, billable, advance_payment_percentage) "
                        + "VALUES (?, ?, 'Advance Test Service', 'INSPECTION', 1000, TRUE, FALSE, FALSE, "
                        + "FALSE, FALSE, FALSE, FALSE, FALSE, TRUE, 30.00)",
                serviceId, "ADVANCE_" + serviceId.toString().replace("-", "").substring(0, 12).toUpperCase());
        jdbc.update("INSERT INTO pricing_estimates (pricing_estimate_id, customer_id, property_id, service_id, "
                        + "subtotal, discount_amount, tax_amount, total_amount, currency_code, calculation_snapshot, "
                        + "status, expires_at, advance_payment_percentage, required_advance_amount) "
                        + "VALUES (?, ?, ?, ?, 1000, 0, 0, 1000, 'INR', '{}'::jsonb, 'ACCEPTED', "
                        + "CURRENT_TIMESTAMP + INTERVAL '1 day', 30, 300)",
                quoteId, customerId, propertyId, serviceId);
        jdbc.update("INSERT INTO service_requests (service_request_id, customer_id, property_id, service_id, "
                        + "pricing_estimate_id, request_type, priority, status, requested_at, amount, description) "
                        + "VALUES (?, ?, ?, ?, ?, 'ADVANCE_TEST', 'MEDIUM', 'PENDING_PAYMENT', "
                        + "CURRENT_TIMESTAMP, 1000, 'Advance payment test')",
                requestId, customerId, propertyId, serviceId, quoteId);
        jdbc.update("INSERT INTO invoices (invoice_id, customer_id, invoice_number, currency_code, invoice_amount, "
                        + "tax_amount, status, issued_at, entity_type, entity_id, invoice_type, description) "
                        + "VALUES (?, ?, ?, 'INR', 1000, 0, 'DRAFT', NULL, 'SERVICE_REQUEST', ?, "
                        + "'SERVICE_CHARGE', 'Full service value with advance allocation')",
                invoiceId, customerId, "ADVANCE-" + invoiceId, requestId);
        jdbc.update("INSERT INTO payments (payment_id, customer_id, invoice_id, provider, provider_payment_id, "
                        + "idempotency_key, payment_method, currency_code, amount, payment_status, payment_date, "
                        + "entity_type, entity_id) VALUES (?, ?, ?, 'TEST_PROVIDER', ?, ?, 'UPI', 'INR', "
                        + "300, 'PENDING', CURRENT_TIMESTAMP, 'SERVICE_REQUEST', ?)",
                paymentId, customerId, invoiceId, providerPaymentId, "advance-key-" + paymentId, requestId);
        return new Fixture(requestId, invoiceId, paymentId, providerPaymentId);
    }

    private String sign(String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    }

    private String requestStatus(UUID id) {
        return jdbc.queryForObject("SELECT status FROM service_requests WHERE service_request_id = ?", String.class, id);
    }
    private String invoiceStatus(UUID id) {
        return jdbc.queryForObject("SELECT status FROM invoices WHERE invoice_id = ?", String.class, id);
    }
    private OffsetDateTime invoiceIssuedAt(UUID id) {
        return jdbc.queryForObject("SELECT issued_at FROM invoices WHERE invoice_id = ?", OffsetDateTime.class, id);
    }
    private String paymentStatus(UUID id) {
        return jdbc.queryForObject("SELECT payment_status FROM payments WHERE payment_id = ?", String.class, id);
    }
    private OffsetDateTime paymentSettledAt(UUID id) {
        return jdbc.queryForObject("SELECT settled_at FROM payments WHERE payment_id = ?", OffsetDateTime.class, id);
    }
    private long paymentVersion(UUID id) {
        return jdbc.queryForObject("SELECT version FROM payments WHERE payment_id = ?", Long.class, id);
    }
    private long statusHistoryCount(UUID id) {
        return jdbc.queryForObject("SELECT count(*) FROM service_request_status_history WHERE service_request_id = ?",
                Long.class, id);
    }
    private java.util.List<UUID> historyActors(UUID id) {
        return jdbc.query("SELECT created_by FROM service_request_status_history WHERE service_request_id = ?",
                (rs, row) -> rs.getObject(1, UUID.class), id);
    }

    @AfterAll
    static void restoreDefaultTimeZone() {
        java.util.TimeZone.setDefault(ORIGINAL_TIME_ZONE);
    }

    private record Fixture(UUID requestId, UUID invoiceId, UUID paymentId, String providerPaymentId) { }
}

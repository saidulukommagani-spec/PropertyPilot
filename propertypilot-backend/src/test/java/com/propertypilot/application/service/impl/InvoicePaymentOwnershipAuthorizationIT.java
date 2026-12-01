package com.propertypilot.application.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.propertypilot.security.JwtService;
import java.math.BigDecimal;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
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
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Exercises invoice and payment customer isolation through JWT, HTTP, and PostgreSQL. */
@Testcontainers
@org.springframework.context.annotation.Import(DisableScheduledJobsTestConfiguration.class)
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "propertypilot.subscription-expiry.cron=-",
        "JWT_SECRET=propertypilot-test-only-jwt-secret-value-that-is-long-enough-for-hs256"
})
@AutoConfigureMockMvc
class InvoicePaymentOwnershipAuthorizationIT {

    private static final TimeZone ORIGINAL_DEFAULT_TIME_ZONE = TimeZone.getDefault();

    static {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("invoice_payment_ownership_auth")
            .withUsername("invoice_payment_auth_test_user")
            .withPassword("invoice_payment_auth_test_password");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("spring.datasource.driver-class-name", POSTGRES::getDriverClassName);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JwtService jwtService;
    @Autowired private ObjectMapper objectMapper;

    @Test
    void customerCanListOwnInvoicesButCannotListAnotherCustomersInvoices() throws Exception {
        Fixture fixture = createFixture();

        mockMvc.perform(get("/api/v1/billing/customers/{customerId}/invoices", fixture.customerAId())
                        .header("Authorization", bearer(fixture.customerAEmail())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].invoiceId").value(fixture.invoiceAId().toString()))
                .andExpect(jsonPath("$[0].customerId").value(fixture.customerAId().toString()));

        mockMvc.perform(get("/api/v1/billing/customers/{customerId}/invoices", fixture.customerBId())
                        .header("Authorization", bearer(fixture.customerAEmail())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        assertThat(count("SELECT count(*) FROM invoices WHERE customer_id = ?", fixture.customerAId())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM invoices WHERE customer_id = ?", fixture.customerBId())).isEqualTo(1);
    }

    @Test
    void customerCanReadOwnPaymentAndInvoicePaymentsButCannotReadAnotherCustomersPayments() throws Exception {
        Fixture fixture = createFixture();

        mockMvc.perform(get("/api/payments/{paymentId}", fixture.paymentAId())
                        .header("Authorization", bearer(fixture.customerAEmail())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentId").value(fixture.paymentAId().toString()))
                .andExpect(jsonPath("$.invoiceId").value(fixture.invoiceAId().toString()));

        mockMvc.perform(get("/api/payments/invoice/{invoiceId}", fixture.invoiceAId())
                        .header("Authorization", bearer(fixture.customerAEmail())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].paymentId").value(fixture.paymentAId().toString()));

        mockMvc.perform(get("/api/payments/{paymentId}", fixture.paymentBId())
                        .header("Authorization", bearer(fixture.customerAEmail())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        mockMvc.perform(get("/api/payments/invoice/{invoiceId}", fixture.invoiceBId())
                        .header("Authorization", bearer(fixture.customerAEmail())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        assertThat(count("SELECT count(*) FROM payments WHERE payment_id IN (?, ?)",
                fixture.paymentAId(), fixture.paymentBId())).isEqualTo(2);
    }

    @Test
    void customerCannotInitiatePaymentForAnotherCustomersInvoice() throws Exception {
        Fixture fixture = createFixture();
        String attemptedProviderPaymentId = "AUTH-DENIED-" + UUID.randomUUID();
        long initialInvoicePayments = count("SELECT count(*) FROM payments WHERE invoice_id = ?", fixture.invoiceBId());
        long initialAttemptReferenceCount = count(
                "SELECT count(*) FROM payments WHERE provider = 'AUTH_TEST' AND provider_payment_id = ?",
                attemptedProviderPaymentId);

        mockMvc.perform(post("/api/payments/invoice/{invoiceId}", fixture.invoiceBId())
                        .header("Authorization", bearer(fixture.customerAEmail()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(Map.of(
                                "amount", new BigDecimal("100.00"),
                                "paymentMethod", "UPI",
                                "idempotencyKey", "auth-denied-" + UUID.randomUUID(),
                                "provider", "AUTH_TEST",
                                "providerPaymentId", attemptedProviderPaymentId))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        assertThat(count("SELECT count(*) FROM payments WHERE invoice_id = ?", fixture.invoiceBId()))
                .isEqualTo(initialInvoicePayments);
        assertThat(count("SELECT count(*) FROM payments WHERE provider = 'AUTH_TEST' AND provider_payment_id = ?",
                attemptedProviderPaymentId)).isEqualTo(initialAttemptReferenceCount);
    }

    private Fixture createFixture() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 16).toLowerCase();
        UUID userA = UUID.randomUUID();
        UUID userB = UUID.randomUUID();
        UUID customerA = UUID.randomUUID();
        UUID customerB = UUID.randomUUID();
        UUID invoiceA = UUID.randomUUID();
        UUID invoiceB = UUID.randomUUID();
        UUID invoiceEntityA = UUID.randomUUID();
        UUID invoiceEntityB = UUID.randomUUID();
        UUID paymentA = UUID.randomUUID();
        UUID paymentB = UUID.randomUUID();
        String emailA = "invoice-payment-a-" + suffix + "@example.test";
        String emailB = "invoice-payment-b-" + suffix + "@example.test";

        insertCustomer(userA, customerA, emailA);
        insertCustomer(userB, customerB, emailB);

        jdbc.update("INSERT INTO invoices (invoice_id, customer_id, invoice_number, currency_code, invoice_amount, "
                        + "tax_amount, status, issued_at, due_at, entity_type, entity_id, invoice_type, description) "
                        + "VALUES (?, ?, ?, 'INR', 100.00, 0.00, 'SENT', CURRENT_TIMESTAMP, "
                        + "CURRENT_TIMESTAMP + INTERVAL '30 days', 'SERVICE_REQUEST', ?, 'SERVICE_CHARGE', ?), "
                        + "(?, ?, ?, 'INR', 100.00, 0.00, 'SENT', CURRENT_TIMESTAMP, "
                        + "CURRENT_TIMESTAMP + INTERVAL '30 days', 'SERVICE_REQUEST', ?, 'SERVICE_CHARGE', ?)",
                invoiceA, customerA, "AUTH-INV-A-" + suffix, invoiceEntityA, "Auth test invoice A",
                invoiceB, customerB, "AUTH-INV-B-" + suffix, invoiceEntityB, "Auth test invoice B");

        jdbc.update("INSERT INTO payments (payment_id, customer_id, invoice_id, provider, provider_payment_id, "
                        + "idempotency_key, payment_method, currency_code, amount, payment_status, payment_date, "
                        + "entity_type, entity_id) "
                        + "VALUES (?, ?, ?, 'AUTH_TEST', ?, ?, 'UPI', 'INR', 100.00, 'PENDING', CURRENT_TIMESTAMP, "
                        + "'SERVICE_REQUEST', ?), "
                        + "(?, ?, ?, 'AUTH_TEST', ?, ?, 'UPI', 'INR', 100.00, 'PENDING', CURRENT_TIMESTAMP, "
                        + "'SERVICE_REQUEST', ?)",
                paymentA, customerA, invoiceA, "AUTH-PAY-A-" + suffix, "auth-idem-a-" + suffix, invoiceEntityA,
                paymentB, customerB, invoiceB, "AUTH-PAY-B-" + suffix, "auth-idem-b-" + suffix, invoiceEntityB);

        return new Fixture(customerA, customerB, invoiceA, invoiceB, paymentA, paymentB, emailA);
    }

    private void insertCustomer(UUID userId, UUID customerId, String email) {
        jdbc.update("INSERT INTO users (user_id, full_name, email, password_hash, status) "
                        + "VALUES (?, ?, ?, ?, 'ACTIVE')",
                userId, "Invoice Payment Authorization", email, "test-only-hash");
        jdbc.update("INSERT INTO customers (customer_id, user_id, customer_type, status) "
                        + "VALUES (?, ?, 'INDIVIDUAL', 'ACTIVE')",
                customerId, userId);
        UUID roleId = jdbc.queryForObject("SELECT role_id FROM roles WHERE role_code = 'CUSTOMER' "
                + "AND status = 'ACTIVE'", UUID.class);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", userId, roleId);
    }

    private String bearer(String email) {
        return "Bearer " + jwtService.generateToken(email, Map.of());
    }

    private long count(String sql, Object... args) {
        Long result = jdbc.queryForObject(sql, Long.class, args);
        return result == null ? 0 : result;
    }

    private record Fixture(UUID customerAId, UUID customerBId, UUID invoiceAId, UUID invoiceBId,
                           UUID paymentAId, UUID paymentBId, String customerAEmail) { }

    @AfterAll
    static void restoreDefaultTimeZone() {
        TimeZone.setDefault(ORIGINAL_DEFAULT_TIME_ZONE);
    }
}

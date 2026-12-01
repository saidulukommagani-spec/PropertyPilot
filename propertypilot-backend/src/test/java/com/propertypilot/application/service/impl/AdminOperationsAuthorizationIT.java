package com.propertypilot.application.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Verifies Admin/Operations endpoint permissions through JWT, HTTP, and PostgreSQL. */
@Testcontainers
@org.springframework.context.annotation.Import(DisableScheduledJobsTestConfiguration.class)
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "propertypilot.subscription-expiry.cron=-",
        "JWT_SECRET=propertypilot-test-only-jwt-secret-value-that-is-long-enough-for-hs256"
})
@AutoConfigureMockMvc
class AdminOperationsAuthorizationIT {

    private static final TimeZone ORIGINAL_DEFAULT_TIME_ZONE = TimeZone.getDefault();

    static {
        // Normalize before Testcontainers or Spring initializes PostgreSQL connections.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("admin_operations_authorization")
            .withUsername("admin_operations_auth_test_user")
            .withPassword("admin_operations_auth_test_password");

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

    @Test
    void adminAndOperationsCanAccessOperationsAndAgentDashboards() throws Exception {
        Identity admin = insertIdentity("ADMIN");
        Identity operations = insertIdentity("OPERATIONS");

        for (Identity identity : new Identity[] {admin, operations}) {
            mockMvc.perform(get("/api/admin/operations/dashboard")
                            .header("Authorization", bearer(identity.email())))
                    .andExpect(status().isOk());
            mockMvc.perform(get("/api/admin/operations/monitoring")
                            .header("Authorization", bearer(identity.email())))
                    .andExpect(status().isOk());
            mockMvc.perform(get("/api/admin/operations/sla")
                            .header("Authorization", bearer(identity.email())))
                    .andExpect(status().isOk());
            mockMvc.perform(get("/api/admin/agents/dashboard")
                            .header("Authorization", bearer(identity.email())))
                    .andExpect(status().isOk());
        }
    }

    @Test
    void operationsAndCustomerAreDeniedAdminOnlyRoutesAndInvoiceActions() throws Exception {
        Identity operations = insertIdentity("OPERATIONS");
        Identity customer = insertIdentity("CUSTOMER");
        UUID sentInvoiceId = insertDraftInvoice(customer.customerId());
        UUID cancelledInvoiceId = insertDraftInvoice(customer.customerId());

        mockMvc.perform(get("/api/admin/revenue")
                        .header("Authorization", bearer(operations.email())))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/billing/invoices/{invoiceId}/send", sentInvoiceId)
                        .header("Authorization", bearer(operations.email())))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/billing/invoices/{invoiceId}/cancel", cancelledInvoiceId)
                        .header("Authorization", bearer(operations.email())))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/admin/operations/dashboard")
                        .header("Authorization", bearer(customer.email())))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/admin/agents/dashboard")
                        .header("Authorization", bearer(customer.email())))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/admin/revenue")
                        .header("Authorization", bearer(customer.email())))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/billing/invoices/{invoiceId}/send", sentInvoiceId)
                        .header("Authorization", bearer(customer.email())))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/admin/operations/dashboard"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/admin/revenue"))
                .andExpect(status().isForbidden());

        assertThat(invoiceStatus(sentInvoiceId)).isEqualTo("DRAFT");
        assertThat(invoiceStatus(cancelledInvoiceId)).isEqualTo("DRAFT");
    }

    @Test
    void adminCanAccessAdminOnlyRouteAndSendOrCancelInvoices() throws Exception {
        Identity admin = insertIdentity("ADMIN");
        Identity customer = insertIdentity("CUSTOMER");
        UUID sentInvoiceId = insertDraftInvoice(customer.customerId());
        UUID cancelledInvoiceId = insertDraftInvoice(customer.customerId());

        mockMvc.perform(get("/api/admin/revenue")
                        .header("Authorization", bearer(admin.email())))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/billing/invoices/{invoiceId}/send", sentInvoiceId)
                        .header("Authorization", bearer(admin.email())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SENT"));
        mockMvc.perform(post("/api/v1/billing/invoices/{invoiceId}/cancel", cancelledInvoiceId)
                        .header("Authorization", bearer(admin.email())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        assertThat(invoiceStatus(sentInvoiceId)).isEqualTo("SENT");
        assertThat(invoiceIssuedAt(sentInvoiceId)).isNotNull();
        assertThat(invoiceStatus(cancelledInvoiceId)).isEqualTo("CANCELLED");
    }

    private Identity insertIdentity(String roleCode) {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 16).toLowerCase();
        UUID userId = UUID.randomUUID();
        UUID customerId = null;
        String email = "admin-ops-auth-" + roleCode.toLowerCase() + "-" + suffix + "@example.test";

        jdbc.update("INSERT INTO users (user_id, full_name, email, password_hash, status) "
                        + "VALUES (?, ?, ?, 'test-only-hash', 'ACTIVE')",
                userId, "Admin Operations Authorization " + suffix, email);

        if ("CUSTOMER".equals(roleCode)) {
            customerId = UUID.randomUUID();
            jdbc.update("INSERT INTO customers (customer_id, user_id, customer_type, status) "
                            + "VALUES (?, ?, 'INDIVIDUAL', 'ACTIVE')",
                    customerId, userId);
        }

        UUID roleId = jdbc.queryForObject("SELECT role_id FROM roles WHERE role_code = ? AND status = 'ACTIVE'",
                UUID.class, roleCode);
        jdbc.update("INSERT INTO user_roles (user_id, role_id, effective_from) VALUES (?, ?, CURRENT_TIMESTAMP)",
                userId, roleId);
        return new Identity(userId, customerId, email);
    }

    private UUID insertDraftInvoice(UUID customerId) {
        UUID invoiceId = UUID.randomUUID();
        String invoiceNumber = "ADMIN-OPS-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        jdbc.update("INSERT INTO invoices (invoice_id, customer_id, invoice_number, currency_code, invoice_amount, "
                        + "tax_amount, status, issued_at, invoice_type, description) "
                        + "VALUES (?, ?, ?, 'INR', ?, 0, 'DRAFT', NULL, 'SERVICE_CHARGE', ?)",
                invoiceId, customerId, invoiceNumber, new BigDecimal("100.00"), "Authorization role test invoice");
        return invoiceId;
    }

    private String bearer(String email) {
        return "Bearer " + jwtService.generateToken(email, Map.of());
    }

    private String invoiceStatus(UUID invoiceId) {
        return jdbc.queryForObject("SELECT status FROM invoices WHERE invoice_id = ?", String.class, invoiceId);
    }

    private java.time.OffsetDateTime invoiceIssuedAt(UUID invoiceId) {
        return jdbc.queryForObject("SELECT issued_at FROM invoices WHERE invoice_id = ?",
                java.time.OffsetDateTime.class, invoiceId);
    }

    @AfterAll
    static void restoreDefaultTimeZone() {
        TimeZone.setDefault(ORIGINAL_DEFAULT_TIME_ZONE);
    }

    private record Identity(UUID userId, UUID customerId, String email) { }
}

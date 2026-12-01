package com.propertypilot.application.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.propertypilot.security.JwtService;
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

/** Exercises lead and deal read isolation through JWT, HTTP, and PostgreSQL. */
@Testcontainers
@org.springframework.context.annotation.Import(DisableScheduledJobsTestConfiguration.class)
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "propertypilot.subscription-expiry.cron=-",
        "JWT_SECRET=propertypilot-test-only-jwt-secret-value-that-is-long-enough-for-hs256"
})
@AutoConfigureMockMvc
class LeadDealOwnershipAuthorizationIT {

    private static final TimeZone ORIGINAL_DEFAULT_TIME_ZONE = TimeZone.getDefault();

    static {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("lead_deal_ownership_auth")
            .withUsername("lead_deal_auth_test_user")
            .withPassword("lead_deal_auth_test_password");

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
    void leadAndLeadLinkedDealReadsAreScopedToTheLeadOwner() throws Exception {
        Fixture fixture = createFixture();

        mockMvc.perform(get("/api/v1/leads/{leadId}", fixture.leadAId())
                        .header("Authorization", bearer(fixture.customerAEmail())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.leadId").value(fixture.leadAId().toString()))
                .andExpect(jsonPath("$.customerId").value(fixture.customerAId().toString()));

        mockMvc.perform(get("/api/v1/leads/{leadId}", fixture.leadAId())
                        .header("Authorization", bearer(fixture.customerCEmail())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        mockMvc.perform(get("/api/v1/leads/{leadId}/deals", fixture.leadAId())
                        .header("Authorization", bearer(fixture.customerAEmail())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].dealId").value(fixture.dealId().toString()));

        mockMvc.perform(get("/api/v1/leads/{leadId}/deals", fixture.leadAId())
                        .header("Authorization", bearer(fixture.customerCEmail())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        assertThat(count("SELECT count(*) FROM deals WHERE deal_id = ? AND lead_id = ?",
                fixture.dealId(), fixture.leadAId())).isEqualTo(1);
    }

    @Test
    void sellerAndSelectedBuyerCanReadDealAndParticipantsButUnrelatedCustomerCannot() throws Exception {
        Fixture fixture = createFixture();

        for (String email : new String[] {fixture.customerAEmail(), fixture.customerBEmail()}) {
            mockMvc.perform(get("/api/v1/deals/{dealId}", fixture.dealId())
                            .header("Authorization", bearer(email)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.dealId").value(fixture.dealId().toString()));

            mockMvc.perform(get("/api/v1/deals/{dealId}/participants", fixture.dealId())
                            .header("Authorization", bearer(email)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[0].dealId").value(fixture.dealId().toString()));
        }

        mockMvc.perform(get("/api/v1/deals/{dealId}", fixture.dealId())
                        .header("Authorization", bearer(fixture.customerCEmail())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        mockMvc.perform(get("/api/v1/deals/{dealId}/participants", fixture.dealId())
                        .header("Authorization", bearer(fixture.customerCEmail())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        assertThat(count("SELECT count(*) FROM deal_participants WHERE deal_id = ?", fixture.dealId()))
                .isEqualTo(2);
    }

    @Test
    void assignedAgentAndOperationsCanReadLeadLinkedDealsButNotDealDetailUnderCurrentPolicy() throws Exception {
        Fixture fixture = createFixture();

        for (String email : new String[] {fixture.agentEmail(), fixture.operationsEmail()}) {
            mockMvc.perform(get("/api/v1/leads/{leadId}", fixture.leadAId())
                            .header("Authorization", bearer(email)))
                    .andExpect(status().isOk());

            mockMvc.perform(get("/api/v1/leads/{leadId}/deals", fixture.leadAId())
                            .header("Authorization", bearer(email)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[0].dealId").value(fixture.dealId().toString()));

            // Current validateDealAccess only grants Admin or customer seller/buyer access.
            mockMvc.perform(get("/api/v1/deals/{dealId}", fixture.dealId())
                            .header("Authorization", bearer(email)))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.status").value(404));

            mockMvc.perform(get("/api/v1/deals/{dealId}/participants", fixture.dealId())
                            .header("Authorization", bearer(email)))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.status").value(404));
        }
    }

    private Fixture createFixture() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12).toLowerCase();
        UUID userA = UUID.randomUUID();
        UUID userB = UUID.randomUUID();
        UUID userC = UUID.randomUUID();
        UUID agentUser = UUID.randomUUID();
        UUID operationsUser = UUID.randomUUID();
        UUID customerA = UUID.randomUUID();
        UUID customerB = UUID.randomUUID();
        UUID customerC = UUID.randomUUID();
        UUID agentId = UUID.randomUUID();
        UUID leadA = UUID.randomUUID();
        UUID leadB = UUID.randomUUID();
        UUID dealId = UUID.randomUUID();
        UUID sellerParticipantId = UUID.randomUUID();
        UUID buyerParticipantId = UUID.randomUUID();

        String emailA = "lead-deal-a-" + suffix + "@example.test";
        String emailB = "lead-deal-b-" + suffix + "@example.test";
        String emailC = "lead-deal-c-" + suffix + "@example.test";
        String agentEmail = "lead-deal-agent-" + suffix + "@example.test";
        String operationsEmail = "lead-deal-ops-" + suffix + "@example.test";

        insertUser(userA, emailA, "CUSTOMER");
        insertUser(userB, emailB, "CUSTOMER");
        insertUser(userC, emailC, "CUSTOMER");
        insertUser(agentUser, agentEmail, "AGENT");
        insertUser(operationsUser, operationsEmail, "OPERATIONS");
        jdbc.update("INSERT INTO customers (customer_id, user_id, customer_type, status) "
                        + "VALUES (?, ?, 'INDIVIDUAL', 'ACTIVE'), (?, ?, 'INDIVIDUAL', 'ACTIVE'), "
                        + "(?, ?, 'INDIVIDUAL', 'ACTIVE')",
                customerA, userA, customerB, userB, customerC, userC);
        jdbc.update("INSERT INTO agents (agent_id, user_id, agent_code, status) VALUES (?, ?, ?, 'ACTIVE')",
                agentId, agentUser, "LDA" + suffix.toUpperCase());

        jdbc.update("INSERT INTO leads (lead_id, customer_id, assigned_agent_id, source, status) "
                        + "VALUES (?, ?, ?, 'AUTH_TEST', 'NEW'), (?, ?, NULL, 'AUTH_TEST', 'NEW')",
                leadA, customerA, agentId, leadB, customerB);
        jdbc.update("INSERT INTO deals (deal_id, seller_customer_id, lead_id, deal_type, deal_status, "
                        + "deal_source, selected_buyer_id) VALUES (?, ?, ?, 'PROPERTY_SALE', 'BUYER_SELECTED', "
                        + "'LEAD', ?)",
                dealId, customerA, leadA, customerB);
        jdbc.update("INSERT INTO deal_participants (deal_participant_id, deal_id, customer_id, participant_role, "
                        + "participant_status, contact_visibility, selected_flag) "
                        + "VALUES (?, ?, ?, 'SELLER', 'ACTIVE', 'SHARED', FALSE), "
                        + "(?, ?, ?, 'BUYER', 'SELECTED', 'SHARED', TRUE)",
                sellerParticipantId, dealId, customerA, buyerParticipantId, dealId, customerB);

        return new Fixture(customerA, leadA, dealId, emailA, emailB, emailC, agentEmail, operationsEmail);
    }

    private void insertUser(UUID userId, String email, String roleCode) {
        jdbc.update("INSERT INTO users (user_id, full_name, email, password_hash, status) "
                        + "VALUES (?, ?, ?, ?, 'ACTIVE')",
                userId, "Lead Deal Authorization", email, "test-only-hash");
        UUID roleId = jdbc.queryForObject("SELECT role_id FROM roles WHERE role_code = ? AND status = 'ACTIVE'",
                UUID.class, roleCode);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", userId, roleId);
    }

    private String bearer(String email) {
        return "Bearer " + jwtService.generateToken(email, Map.of());
    }

    private long count(String sql, Object... args) {
        Long result = jdbc.queryForObject(sql, Long.class, args);
        return result == null ? 0 : result;
    }

    private record Fixture(UUID customerAId, UUID leadAId, UUID dealId, String customerAEmail,
                           String customerBEmail, String customerCEmail, String agentEmail, String operationsEmail) { }

    @AfterAll
    static void restoreDefaultTimeZone() {
        TimeZone.setDefault(ORIGINAL_DEFAULT_TIME_ZONE);
    }
}

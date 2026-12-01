package com.propertypilot.application.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.propertypilot.security.JwtService;
import java.time.OffsetDateTime;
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

/** Verifies customer service-request and visit isolation through JWT, HTTP, and PostgreSQL. */
@Testcontainers
@org.springframework.context.annotation.Import(DisableScheduledJobsTestConfiguration.class)
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "propertypilot.subscription-expiry.cron=-",
        "JWT_SECRET=propertypilot-test-only-jwt-secret-value-that-is-long-enough-for-hs256"
})
@AutoConfigureMockMvc
class CustomerServiceRequestVisitAuthorizationIT {

    private static final TimeZone ORIGINAL_DEFAULT_TIME_ZONE = TimeZone.getDefault();

    static {
        // Normalize before Testcontainers or Spring initializes PostgreSQL connections.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("customer_request_visit_auth")
            .withUsername("customer_request_visit_auth_test_user")
            .withPassword("customer_request_visit_auth_test_password");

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
    void customersCanReadOwnServiceRequestsAndCannotReadOrListAnotherCustomersRequests() throws Exception {
        Fixture fixture = createFixture();

        mockMvc.perform(get("/api/service-requests/{serviceRequestId}", fixture.requestAId())
                        .header("Authorization", bearer(fixture.customerAEmail())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.serviceRequestId").value(fixture.requestAId().toString()))
                .andExpect(jsonPath("$.customerId").value(fixture.customerAId().toString()));

        mockMvc.perform(get("/api/service-requests/customer/{customerId}", fixture.customerAId())
                        .header("Authorization", bearer(fixture.customerAEmail())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].serviceRequestId").value(fixture.requestAId().toString()));

        mockMvc.perform(get("/api/service-requests/{serviceRequestId}", fixture.requestBId())
                        .header("Authorization", bearer(fixture.customerAEmail())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        mockMvc.perform(get("/api/service-requests/customer/{customerId}", fixture.customerBId())
                        .header("Authorization", bearer(fixture.customerAEmail())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        assertThat(requestCustomer(fixture.requestAId())).isEqualTo(fixture.customerAId());
        assertThat(requestCustomer(fixture.requestBId())).isEqualTo(fixture.customerBId());
    }

    @Test
    void customersCanReadOwnVisitsAndCannotReadAnotherCustomersVisits() throws Exception {
        Fixture fixture = createFixture();

        mockMvc.perform(get("/api/v1/visits/{visitId}", fixture.visitAId())
                        .header("Authorization", bearer(fixture.customerAEmail())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.visitId").value(fixture.visitAId().toString()))
                .andExpect(jsonPath("$.serviceRequestId").value(fixture.requestAId().toString()));

        mockMvc.perform(get("/api/v1/visits/service-request/{serviceRequestId}", fixture.requestAId())
                        .header("Authorization", bearer(fixture.customerAEmail())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].visitId").value(fixture.visitAId().toString()));

        mockMvc.perform(get("/api/v1/visits/customer")
                        .header("Authorization", bearer(fixture.customerAEmail())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].visitId").value(fixture.visitAId().toString()))
                .andExpect(jsonPath("$[1]").doesNotExist());

        mockMvc.perform(get("/api/v1/visits/{visitId}", fixture.visitBId())
                        .header("Authorization", bearer(fixture.customerAEmail())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        mockMvc.perform(get("/api/v1/visits/service-request/{serviceRequestId}", fixture.requestBId())
                        .header("Authorization", bearer(fixture.customerAEmail())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        assertThat(visitRequest(fixture.visitAId())).isEqualTo(fixture.requestAId());
        assertThat(visitRequest(fixture.visitBId())).isEqualTo(fixture.requestBId());
    }

    @Test
    void customerCannotCancelAnotherCustomersRequestOrChangeItsPersistedState() throws Exception {
        Fixture fixture = createFixture();
        long historyBefore = requestHistoryCount(fixture.requestBId());

        mockMvc.perform(post("/api/service-requests/{serviceRequestId}/cancel", fixture.requestBId())
                        .header("Authorization", bearer(fixture.customerAEmail()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(Map.of("changeReason", "Customer cancellation"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        assertThat(requestStatus(fixture.requestBId())).isEqualTo("ACCEPTED");
        assertThat(assignmentStatus(fixture.assignmentBId())).isEqualTo("ACCEPTED");
        assertThat(visitStatus(fixture.visitBId())).isEqualTo("SCHEDULED");
        assertThat(requestHistoryCount(fixture.requestBId())).isEqualTo(historyBefore);
    }

    private Fixture createFixture() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
        Identity customerA = insertCustomer("a-" + suffix);
        Identity customerB = insertCustomer("b-" + suffix);
        AgentIdentity agent = insertAgent(suffix);
        UUID serviceId = insertService(suffix);
        UUID propertyAId = insertProperty(customerA.customerId(), "Customer A " + suffix);
        UUID propertyBId = insertProperty(customerB.customerId(), "Customer B " + suffix);
        UUID requestAId = insertAcceptedRequest(customerA, propertyAId, serviceId, agent, suffix + "A");
        UUID requestBId = insertAcceptedRequest(customerB, propertyBId, serviceId, agent, suffix + "B");
        UUID assignmentAId = insertAcceptedAssignment(requestAId, agent);
        UUID assignmentBId = insertAcceptedAssignment(requestBId, agent);
        UUID visitAId = insertScheduledVisit(requestAId, assignmentAId, agent);
        UUID visitBId = insertScheduledVisit(requestBId, assignmentBId, agent);

        return new Fixture(customerA.customerId(), customerA.email(), customerB.customerId(),
                requestAId, requestBId, assignmentBId, visitAId, visitBId);
    }

    private Identity insertCustomer(String label) {
        UUID userId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        String email = "customer-request-visit-" + label.toLowerCase() + "@example.test";
        insertUser(userId, "Request Visit " + label, email);
        jdbc.update("INSERT INTO customers (customer_id, user_id, customer_type, status) "
                        + "VALUES (?, ?, 'INDIVIDUAL', 'ACTIVE')", customerId, userId);
        addRole(userId, "CUSTOMER");
        return new Identity(userId, customerId, email);
    }

    private AgentIdentity insertAgent(String suffix) {
        UUID userId = UUID.randomUUID();
        UUID agentId = UUID.randomUUID();
        String email = "agent-request-visit-" + suffix.toLowerCase() + "@example.test";
        insertUser(userId, "Request Visit Agent " + suffix, email);
        addRole(userId, "AGENT");
        jdbc.update("INSERT INTO agents (agent_id, user_id, agent_code, commission_rate, status) "
                        + "VALUES (?, ?, ?, 0, 'ACTIVE')", agentId, userId, "RVA" + suffix);
        return new AgentIdentity(userId, agentId, email);
    }

    private void insertUser(UUID userId, String name, String email) {
        jdbc.update("INSERT INTO users (user_id, full_name, email, password_hash, status) "
                        + "VALUES (?, ?, ?, 'test-only-hash', 'ACTIVE')", userId, name, email);
    }

    private void addRole(UUID userId, String roleCode) {
        UUID roleId = jdbc.queryForObject(
                "SELECT role_id FROM roles WHERE role_code = ? AND status = 'ACTIVE'", UUID.class, roleCode);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", userId, roleId);
    }

    private UUID insertService(String suffix) {
        UUID serviceId = UUID.randomUUID();
        jdbc.update("INSERT INTO services (service_id, service_code, service_name, category, base_price, active_flag, "
                        + "requires_visit, visit_mandatory, requires_before_photo, requires_after_photo, "
                        + "requires_signature, requires_document_upload, requires_gps, billable) "
                        + "VALUES (?, ?, 'Authorization inspection', 'INSPECTION', 100, TRUE, TRUE, TRUE, "
                        + "FALSE, FALSE, FALSE, FALSE, FALSE, FALSE)", serviceId, "CRV_AUTH_" + suffix);
        return serviceId;
    }

    private UUID insertProperty(UUID customerId, String title) {
        UUID propertyId = UUID.randomUUID();
        jdbc.update("INSERT INTO properties (property_id, customer_id, title, property_type, listing_status, status) "
                        + "VALUES (?, ?, ?, 'HOUSE', 'DRAFT', 'AVAILABLE')", propertyId, customerId, title);
        return propertyId;
    }

    private UUID insertAcceptedRequest(Identity customer, UUID propertyId, UUID serviceId, AgentIdentity agent,
                                       String label) {
        UUID requestId = UUID.randomUUID();
        OffsetDateTime assignedAt = OffsetDateTime.now().minusHours(2);
        jdbc.update("INSERT INTO service_requests (service_request_id, customer_id, property_id, service_id, "
                        + "request_type, priority, status, requested_at, assigned_to, assigned_at, assigned_by, "
                        + "amount, description) VALUES (?, ?, ?, ?, 'PROPERTY_INSPECTION', 'MEDIUM', 'ACCEPTED', "
                        + "CURRENT_TIMESTAMP - INTERVAL '1 day', ?, ?, ?, 100, ?)",
                requestId, customer.customerId(), propertyId, serviceId, agent.agentId(), assignedAt,
                agent.userId(), "Authorization fixture " + label);
        jdbc.update("INSERT INTO service_request_status_history (service_request_id, previous_status, new_status, "
                        + "change_reason, changed_at) VALUES (?, 'NEW', 'ASSIGNED', 'Assigned for test', ?), "
                        + "(?, 'ASSIGNED', 'ACCEPTED', 'Accepted for test', ?)",
                requestId, assignedAt, requestId, assignedAt.plusMinutes(5));
        return requestId;
    }

    private UUID insertAcceptedAssignment(UUID requestId, AgentIdentity agent) {
        UUID assignmentId = UUID.randomUUID();
        OffsetDateTime assignedAt = OffsetDateTime.now().minusHours(2);
        jdbc.update("INSERT INTO agent_assignments (assignment_id, service_request_id, agent_id, assignment_status, "
                        + "assigned_at, responded_at, created_by) VALUES (?, ?, ?, 'ACCEPTED', ?, ?, ?)",
                assignmentId, requestId, agent.agentId(), assignedAt, assignedAt.plusMinutes(5), agent.userId());
        return assignmentId;
    }

    private UUID insertScheduledVisit(UUID requestId, UUID assignmentId, AgentIdentity agent) {
        UUID visitId = UUID.randomUUID();
        jdbc.update("INSERT INTO visits (visit_id, service_request_id, assignment_id, agent_id, scheduled_at, status) "
                        + "VALUES (?, ?, ?, ?, ?, 'SCHEDULED')",
                visitId, requestId, assignmentId, agent.agentId(), OffsetDateTime.now().plusDays(1));
        return visitId;
    }

    private String bearer(String email) {
        return "Bearer " + jwtService.generateToken(email, Map.of());
    }

    private UUID requestCustomer(UUID requestId) {
        return jdbc.queryForObject("SELECT customer_id FROM service_requests WHERE service_request_id = ?",
                UUID.class, requestId);
    }

    private UUID visitRequest(UUID visitId) {
        return jdbc.queryForObject("SELECT service_request_id FROM visits WHERE visit_id = ?", UUID.class, visitId);
    }

    private String requestStatus(UUID requestId) {
        return jdbc.queryForObject("SELECT status FROM service_requests WHERE service_request_id = ?",
                String.class, requestId);
    }

    private String assignmentStatus(UUID assignmentId) {
        return jdbc.queryForObject("SELECT assignment_status FROM agent_assignments WHERE assignment_id = ?",
                String.class, assignmentId);
    }

    private String visitStatus(UUID visitId) {
        return jdbc.queryForObject("SELECT status FROM visits WHERE visit_id = ?", String.class, visitId);
    }

    private long requestHistoryCount(UUID requestId) {
        Long count = jdbc.queryForObject(
                "SELECT count(*) FROM service_request_status_history WHERE service_request_id = ?", Long.class,
                requestId);
        return count == null ? 0 : count;
    }

    @AfterAll
    static void restoreDefaultTimeZone() {
        TimeZone.setDefault(ORIGINAL_DEFAULT_TIME_ZONE);
    }

    private record Identity(UUID userId, UUID customerId, String email) { }

    private record AgentIdentity(UUID userId, UUID agentId, String email) { }

    private record Fixture(UUID customerAId, String customerAEmail, UUID customerBId, UUID requestAId,
                           UUID requestBId, UUID assignmentBId, UUID visitAId, UUID visitBId) { }
}

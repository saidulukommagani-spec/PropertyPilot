package com.propertypilot.application.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.propertypilot.security.JwtService;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.Locale;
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
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Verifies agent visit and evidence isolation through JWT, HTTP, and PostgreSQL. */
@Testcontainers
@org.springframework.context.annotation.Import(DisableScheduledJobsTestConfiguration.class)
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "propertypilot.subscription-expiry.cron=-",
        "JWT_SECRET=propertypilot-test-only-jwt-secret-value-that-is-long-enough-for-hs256"
})
@AutoConfigureMockMvc
class AgentVisitEvidenceAuthorizationIT {

    private static final TimeZone ORIGINAL_DEFAULT_TIME_ZONE = TimeZone.getDefault();
    private static final Path STORAGE_ROOT = Path.of(System.getProperty("java.io.tmpdir"),
            "propertypilot-agent-evidence-auth-" + UUID.randomUUID());

    static {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("propertypilot_agent_evidence_auth")
            .withUsername("agent_evidence_auth_test_user")
            .withPassword("agent_evidence_auth_test_password");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("spring.datasource.driver-class-name", POSTGRES::getDriverClassName);
        properties.add("propertypilot.storage.evidence-directory", STORAGE_ROOT::toString);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JwtService jwtService;
    @Autowired private ObjectMapper objectMapper;

    @Test
    void eachAgentCanReadOwnVisitAndEvidenceButAgentBCannotReadAgentAResources() throws Exception {
        Fixture fixture = createFixture();
        byte[] evidenceA = uploadEvidence(fixture.agentAEmail(), fixture.visitAId(), "Agent A evidence");
        byte[] evidenceB = uploadEvidence(fixture.agentBEmail(), fixture.visitBId(), "Agent B evidence");
        UUID evidenceAId = latestEvidenceId(fixture.visitAId());
        UUID evidenceBId = latestEvidenceId(fixture.visitBId());

        mockMvc.perform(get("/api/v1/visits/{visitId}", fixture.visitAId())
                        .header("Authorization", bearer(fixture.agentAEmail())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.visitId").value(fixture.visitAId().toString()))
                .andExpect(jsonPath("$.agentId").value(fixture.agentAId().toString()));
        assertOwnEvidence(fixture.agentAEmail(), evidenceAId, evidenceA);

        mockMvc.perform(get("/api/v1/visits/{visitId}", fixture.visitBId())
                        .header("Authorization", bearer(fixture.agentBEmail())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.visitId").value(fixture.visitBId().toString()))
                .andExpect(jsonPath("$.agentId").value(fixture.agentBId().toString()));
        assertOwnEvidence(fixture.agentBEmail(), evidenceBId, evidenceB);

        mockMvc.perform(get("/api/v1/visits/{visitId}", fixture.visitAId())
                        .header("Authorization", bearer(fixture.agentBEmail())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));
        mockMvc.perform(get("/api/evidence/{evidenceId}", evidenceAId)
                        .header("Authorization", bearer(fixture.agentBEmail())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));
        mockMvc.perform(get("/api/evidence/{evidenceId}/file", evidenceAId)
                        .header("Authorization", bearer(fixture.agentBEmail())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        assertThat(evidenceCount(fixture.visitAId())).isEqualTo(1);
        assertThat(evidenceCount(fixture.visitBId())).isEqualTo(1);
    }

    @Test
    void agentCannotStartAnotherAgentsScheduledVisit() throws Exception {
        Fixture fixture = createFixture();

        mockMvc.perform(post("/api/v1/visits/{visitId}/start", fixture.scheduledVisitAId())
                        .header("Authorization", bearer(fixture.agentBEmail())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        assertThat(visitStatus(fixture.scheduledVisitAId())).isEqualTo("SCHEDULED");
        assertThat(visitStartedAt(fixture.scheduledVisitAId())).isNull();
        assertThat(assignmentStatus(fixture.scheduledAssignmentAId())).isEqualTo("ACCEPTED");
        assertThat(requestStatus(fixture.scheduledRequestAId())).isEqualTo("ACCEPTED");
    }

    private Fixture createFixture() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase(Locale.ROOT);
        UUID agentAUserId = UUID.randomUUID();
        UUID agentAId = UUID.randomUUID();
        UUID agentBUserId = UUID.randomUUID();
        UUID agentBId = UUID.randomUUID();
        String agentAEmail = "agent-a-" + suffix.toLowerCase(Locale.ROOT) + "@example.test";
        String agentBEmail = "agent-b-" + suffix.toLowerCase(Locale.ROOT) + "@example.test";
        insertAgent(agentAUserId, agentAId, agentAEmail, "A" + suffix);
        insertAgent(agentBUserId, agentBId, agentBEmail, "B" + suffix);

        UUID customerId = UUID.randomUUID();
        UUID customerUserId = UUID.randomUUID();
        jdbc.update("INSERT INTO users (user_id, full_name, email, password_hash, status) "
                        + "VALUES (?, ?, ?, 'test-only-hash', 'ACTIVE')",
                customerUserId, "Authorization fixture customer", "customer-" + suffix.toLowerCase(Locale.ROOT) + "@example.test");
        jdbc.update("INSERT INTO customers (customer_id, user_id, customer_type, status) "
                        + "VALUES (?, ?, 'INDIVIDUAL', 'ACTIVE')", customerId, customerUserId);
        UUID propertyId = UUID.randomUUID();
        jdbc.update("INSERT INTO properties (property_id, customer_id, title, property_type, listing_status, status) "
                        + "VALUES (?, ?, ?, 'HOUSE', 'DRAFT', 'AVAILABLE')",
                propertyId, customerId, "Agent authorization property " + suffix);

        UUID serviceId = UUID.randomUUID();
        jdbc.update("INSERT INTO services (service_id, service_code, service_name, category, base_price, active_flag, "
                        + "requires_visit, visit_mandatory, requires_before_photo, requires_after_photo, "
                        + "requires_signature, requires_document_upload, requires_gps, billable) "
                        + "VALUES (?, ?, 'Agent authorization inspection', 'INSPECTION', 100, TRUE, TRUE, TRUE, "
                        + "FALSE, FALSE, FALSE, FALSE, FALSE, FALSE)",
                serviceId, "AGENT_AUTH_" + suffix);

        UUID requestA = createRequest(customerId, propertyId, serviceId, agentAId, "IN_PROGRESS", suffix + "A");
        UUID assignmentA = createAssignment(requestA, agentAId, "IN_PROGRESS");
        UUID visitA = createVisit(requestA, assignmentA, agentAId, "IN_PROGRESS", false);
        UUID requestB = createRequest(customerId, propertyId, serviceId, agentBId, "IN_PROGRESS", suffix + "B");
        UUID assignmentB = createAssignment(requestB, agentBId, "IN_PROGRESS");
        UUID visitB = createVisit(requestB, assignmentB, agentBId, "IN_PROGRESS", false);
        UUID scheduledRequestA = createRequest(customerId, propertyId, serviceId, agentAId, "ACCEPTED", suffix + "C");
        UUID scheduledAssignmentA = createAssignment(scheduledRequestA, agentAId, "ACCEPTED");
        UUID scheduledVisitA = createVisit(scheduledRequestA, scheduledAssignmentA, agentAId, "SCHEDULED", true);

        return new Fixture(agentAId, agentAEmail, agentBId, agentBEmail, visitA, visitB,
                scheduledVisitA, scheduledAssignmentA, scheduledRequestA);
    }

    private void insertAgent(UUID userId, UUID agentId, String email, String agentCode) {
        jdbc.update("INSERT INTO users (user_id, full_name, email, password_hash, status) "
                        + "VALUES (?, ?, ?, 'test-only-hash', 'ACTIVE')",
                userId, "Field " + agentCode, email);
        UUID roleId = jdbc.queryForObject(
                "SELECT role_id FROM roles WHERE role_code = 'AGENT' AND status = 'ACTIVE'", UUID.class);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", userId, roleId);
        jdbc.update("INSERT INTO agents (agent_id, user_id, agent_code, commission_rate, status) "
                        + "VALUES (?, ?, ?, 0, 'ACTIVE')",
                agentId, userId, agentCode);
    }

    private UUID createRequest(UUID customerId, UUID propertyId, UUID serviceId, UUID agentId,
                              String state, String suffix) {
        UUID requestId = UUID.randomUUID();
        jdbc.update("INSERT INTO service_requests (service_request_id, customer_id, property_id, service_id, "
                        + "request_type, priority, status, requested_at, assigned_to, amount, description) "
                        + "VALUES (?, ?, ?, ?, 'AGENT_AUTH_TEST', 'MEDIUM', ?, CURRENT_TIMESTAMP, ?, 100, ?)",
                requestId, customerId, propertyId, serviceId, state, agentId, "Agent authorization " + suffix);
        return requestId;
    }

    private UUID createAssignment(UUID requestId, UUID agentId, String state) {
        UUID assignmentId = UUID.randomUUID();
        OffsetDateTime assignedAt = OffsetDateTime.now().minusHours(2);
        boolean accepted = !"ASSIGNED".equals(state);
        jdbc.update("INSERT INTO agent_assignments (assignment_id, service_request_id, agent_id, assignment_status, "
                        + "assigned_at, responded_at) VALUES (?, ?, ?, ?, ?, ?)",
                assignmentId, requestId, agentId, state, assignedAt,
                accepted ? assignedAt.plusMinutes(1) : null);
        return assignmentId;
    }

    private UUID createVisit(UUID requestId, UUID assignmentId, UUID agentId, String state, boolean future) {
        UUID visitId = UUID.randomUUID();
        OffsetDateTime scheduledAt = future ? OffsetDateTime.now().plusDays(1) : OffsetDateTime.now().minusHours(1);
        OffsetDateTime startedAt = "IN_PROGRESS".equals(state) ? scheduledAt.plusMinutes(1) : null;
        jdbc.update("INSERT INTO visits (visit_id, service_request_id, assignment_id, agent_id, scheduled_at, "
                        + "started_at, status) VALUES (?, ?, ?, ?, ?, ?, ?)",
                visitId, requestId, assignmentId, agentId, scheduledAt, startedAt, state);
        return visitId;
    }

    private byte[] uploadEvidence(String email, UUID visitId, String note) throws Exception {
        byte[] bytes = (note + " " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        MockMultipartFile file = new MockMultipartFile("file", "evidence.pdf", "application/pdf", bytes);
        mockMvc.perform(multipart("/api/evidence/upload")
                        .file(file)
                        .param("visitId", visitId.toString())
                        .param("evidenceTypeId", evidenceTypeId().toString())
                        .param("remarks", note)
                        .header("Authorization", bearer(email)))
                .andExpect(status().isCreated());
        return bytes;
    }

    private void assertOwnEvidence(String email, UUID evidenceId, byte[] expectedBytes) throws Exception {
        mockMvc.perform(get("/api/evidence/{evidenceId}", evidenceId)
                        .header("Authorization", bearer(email)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.evidenceId").value(evidenceId.toString()));

        MvcResult file = mockMvc.perform(get("/api/evidence/{evidenceId}/file", evidenceId)
                        .header("Authorization", bearer(email)))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PDF))
                .andReturn();
        assertThat(file.getResponse().getContentAsByteArray()).containsExactly(expectedBytes);
    }

    private UUID evidenceTypeId() {
        return jdbc.queryForObject("SELECT evidence_type_id FROM evidence_types WHERE code = 'DOCUMENT'", UUID.class);
    }

    private UUID latestEvidenceId(UUID visitId) {
        return jdbc.queryForObject("SELECT evidence_id FROM evidence WHERE visit_id = ? ORDER BY created_at DESC LIMIT 1",
                UUID.class, visitId);
    }

    private long evidenceCount(UUID visitId) {
        Long count = jdbc.queryForObject("SELECT count(*) FROM evidence WHERE visit_id = ?", Long.class, visitId);
        return count == null ? 0 : count;
    }

    private String visitStatus(UUID visitId) {
        return jdbc.queryForObject("SELECT status FROM visits WHERE visit_id = ?", String.class, visitId);
    }

    private OffsetDateTime visitStartedAt(UUID visitId) {
        return jdbc.queryForObject("SELECT started_at FROM visits WHERE visit_id = ?", OffsetDateTime.class, visitId);
    }

    private String assignmentStatus(UUID assignmentId) {
        return jdbc.queryForObject("SELECT assignment_status FROM agent_assignments WHERE assignment_id = ?",
                String.class, assignmentId);
    }

    private String requestStatus(UUID requestId) {
        return jdbc.queryForObject("SELECT status FROM service_requests WHERE service_request_id = ?",
                String.class, requestId);
    }

    private String bearer(String email) {
        return "Bearer " + jwtService.generateToken(email, Map.of());
    }

    @AfterAll
    static void cleanupStorageAndRestoreTimeZone() {
        try {
            if (Files.exists(STORAGE_ROOT)) {
                try (var paths = Files.walk(STORAGE_ROOT)) {
                    for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(path);
                    }
                }
            }
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        } finally {
            TimeZone.setDefault(ORIGINAL_DEFAULT_TIME_ZONE);
        }
    }

    private record Fixture(UUID agentAId, String agentAEmail, UUID agentBId, String agentBEmail,
                           UUID visitAId, UUID visitBId, UUID scheduledVisitAId,
                           UUID scheduledAssignmentAId, UUID scheduledRequestAId) { }
}

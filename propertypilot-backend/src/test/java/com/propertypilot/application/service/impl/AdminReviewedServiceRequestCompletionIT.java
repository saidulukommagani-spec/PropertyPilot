package com.propertypilot.application.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.propertypilot.application.service.ServiceRequestService;
import com.propertypilot.security.SecurityService;
import com.propertypilot.web.exception.BusinessException;
import java.util.UUID;
import java.util.TimeZone;
import java.util.Locale;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Admin review completion behavior against a disposable PostgreSQL database. */
@Testcontainers
@org.springframework.context.annotation.Import(DisableScheduledJobsTestConfiguration.class)
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.task.scheduling.enabled=false",
        "JWT_SECRET=propertypilot-test-only-jwt-secret-value-that-is-long-enough-for-hs256"
})
class AdminReviewedServiceRequestCompletionIT {

    private static final TimeZone ORIGINAL_DEFAULT_TIME_ZONE = TimeZone.getDefault();

    static {
        // PostgreSQL 17 rejects PgJDBC's legacy Asia/Calcutta startup timezone value.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("admin_completion_test")
            .withUsername("admin_completion_test_user")
            .withPassword("admin_completion_test_password");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("spring.datasource.driver-class-name", POSTGRES::getDriverClassName);
    }

    @Autowired private JdbcTemplate jdbc;
    @Autowired private ServiceRequestService serviceRequestService;
    @MockitoBean private SecurityService securityService;

    @Test
    void adminReviewRejectsRequestWhenVisitRequirementsAreMissing() {
        Fixture fixture = createFixture(true);

        assertThatThrownBy(() -> serviceRequestService.completeRequestAfterAdminReview(
                fixture.requestId(), "Reviewed"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("At least one visit is required");

        assertRequestRemainsUnderReview(fixture.requestId());
        assertThat(count("SELECT count(*) FROM service_request_status_history WHERE service_request_id = ?",
                fixture.requestId())).isZero();
        assertThat(assignmentStatus(fixture.assignmentId())).isEqualTo("IN_PROGRESS");
    }

    @Test
    void validAdminReviewCompletesRequestAssignmentAndHistory() {
        Fixture fixture = createFixture(false, true);

        serviceRequestService.completeRequestAfterAdminReview(fixture.requestId(), "Evidence approved");
        assertThatThrownBy(() -> serviceRequestService.completeRequestAfterAdminReview(
                fixture.requestId(), "Repeated approval"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("Only UNDER_REVIEW requests can be completed after admin review");

        assertThat(jdbc.queryForObject("SELECT status FROM service_requests WHERE service_request_id = ?",
                String.class, fixture.requestId())).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT completed_at FROM service_requests WHERE service_request_id = ?",
                java.time.OffsetDateTime.class, fixture.requestId())).isNotNull();
        assertThat(assignmentStatus(fixture.assignmentId())).isEqualTo("COMPLETED");
        assertThat(count("SELECT count(*) FROM service_request_status_history WHERE service_request_id = ? "
                + "AND previous_status = 'UNDER_REVIEW' AND new_status = 'COMPLETED'",
                fixture.requestId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM invoices "
                + "WHERE entity_type = 'SERVICE_REQUEST' AND entity_id = ?",
                String.class, fixture.requestId())).isEqualTo("DRAFT");
        assertThat(jdbc.queryForObject("SELECT issued_at FROM invoices "
                + "WHERE entity_type = 'SERVICE_REQUEST' AND entity_id = ?",
                java.time.OffsetDateTime.class, fixture.requestId())).isNull();
        assertThat(count("SELECT count(*) FROM invoices WHERE entity_type = 'SERVICE_REQUEST' AND entity_id = ?",
                fixture.requestId())).isEqualTo(1);
    }

    @Test
    void assignmentPersistenceFailureRollsBackRequestAndHistory() {
        Fixture fixture = createFixture(false);
        jdbc.execute("CREATE OR REPLACE FUNCTION pp_fail_admin_completion_assignment() RETURNS trigger "
                + "LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'test assignment persistence failure'; END; $$");
        jdbc.execute("CREATE TRIGGER trg_test_fail_admin_completion_assignment BEFORE UPDATE ON agent_assignments "
                + "FOR EACH ROW EXECUTE FUNCTION pp_fail_admin_completion_assignment()");

        try {
            assertThatThrownBy(() -> serviceRequestService.completeRequestAfterAdminReview(
                    fixture.requestId(), "Evidence approved"))
                    .hasMessageContaining("test assignment persistence failure");
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS trg_test_fail_admin_completion_assignment ON agent_assignments");
            jdbc.execute("DROP FUNCTION IF EXISTS pp_fail_admin_completion_assignment()");
        }

        assertRequestRemainsUnderReview(fixture.requestId());
        assertThat(assignmentStatus(fixture.assignmentId())).isEqualTo("IN_PROGRESS");
        assertThat(count("SELECT count(*) FROM service_request_status_history WHERE service_request_id = ?",
                fixture.requestId())).isZero();
    }

    private Fixture createFixture(boolean requiresVisit) {
        return createFixture(requiresVisit, false);
    }

    private Fixture createFixture(boolean requiresVisit, boolean billable) {
        UUID userId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        UUID propertyId = UUID.randomUUID();
        UUID serviceId = UUID.randomUUID();
        UUID requestId = UUID.randomUUID();
        UUID estimateId = billable ? UUID.randomUUID() : null;
        UUID agentUserId = UUID.randomUUID();
        UUID agentId = UUID.randomUUID();
        UUID assignmentId = UUID.randomUUID();

        jdbc.update("INSERT INTO users (user_id, full_name, email, password_hash, status) "
                + "VALUES (?, 'Completion Customer', ?, 'test-hash', 'ACTIVE')",
                userId, "customer-" + userId + "@example.test");
        jdbc.update("INSERT INTO customers (customer_id, user_id, customer_type, status) "
                + "VALUES (?, ?, 'INDIVIDUAL', 'ACTIVE')", customerId, userId);
        jdbc.update("INSERT INTO properties (property_id, customer_id, title, property_type, listing_status, status) "
                + "VALUES (?, ?, 'Completion Property', 'HOUSE', 'DRAFT', 'AVAILABLE')", propertyId, customerId);
        jdbc.update("INSERT INTO services (service_id, service_code, service_name, category, base_price, active_flag, "
                + "requires_visit, visit_mandatory, requires_before_photo, requires_after_photo, requires_signature, "
                + "requires_document_upload, requires_gps, billable) "
                + "VALUES (?, ?, 'Completion Test Service', 'INSPECTION', 100, TRUE, ?, ?, FALSE, FALSE, FALSE, FALSE, FALSE, ?)",
                serviceId, ("ADMIN_COMPLETION_" + serviceId.toString().replace("-", "").substring(0, 12))
                        .toUpperCase(Locale.ROOT),
                requiresVisit, requiresVisit, billable);
        if (billable) {
            jdbc.update("INSERT INTO pricing_estimates (pricing_estimate_id, customer_id, property_id, service_id, "
                    + "subtotal, discount_amount, tax_amount, total_amount, currency_code, calculation_snapshot, status, expires_at) "
                    + "VALUES (?, ?, ?, ?, 100, 0, 0, 100, 'INR', '{}'::jsonb, 'ACCEPTED', CURRENT_TIMESTAMP + INTERVAL '1 day')",
                    estimateId, customerId, propertyId, serviceId);
        }
        jdbc.update("INSERT INTO service_requests (service_request_id, customer_id, property_id, service_id, pricing_estimate_id, "
                + "request_type, priority, status, requested_at, amount, description) "
                + "VALUES (?, ?, ?, ?, ?, 'ADMIN_COMPLETION_TEST', 'MEDIUM', 'UNDER_REVIEW', CURRENT_TIMESTAMP, 100, 'test fixture')",
                requestId, customerId, propertyId, serviceId, estimateId);
        jdbc.update("INSERT INTO users (user_id, full_name, email, password_hash, status) "
                + "VALUES (?, 'Completion Agent', ?, 'test-hash', 'ACTIVE')",
                agentUserId, "agent-" + agentUserId + "@example.test");
        jdbc.update("INSERT INTO agents (agent_id, user_id, agent_code, status) VALUES (?, ?, ?, 'ACTIVE')",
                agentId, agentUserId, ("ACT" + agentId.toString().replace("-", "").substring(0, 12))
                        .toUpperCase(Locale.ROOT));
        jdbc.update("INSERT INTO agent_assignments (assignment_id, service_request_id, agent_id, assignment_status) "
                + "VALUES (?, ?, ?, 'IN_PROGRESS')", assignmentId, requestId, agentId);
        return new Fixture(requestId, assignmentId);
    }

    private void assertRequestRemainsUnderReview(UUID requestId) {
        assertThat(jdbc.queryForObject("SELECT status FROM service_requests WHERE service_request_id = ?",
                String.class, requestId)).isEqualTo("UNDER_REVIEW");
        assertThat(jdbc.queryForObject("SELECT completed_at FROM service_requests WHERE service_request_id = ?",
                java.time.OffsetDateTime.class, requestId)).isNull();
    }

    private String assignmentStatus(UUID assignmentId) {
        return jdbc.queryForObject("SELECT assignment_status FROM agent_assignments WHERE assignment_id = ?",
                String.class, assignmentId);
    }

    private long count(String sql, UUID id) {
        Long result = jdbc.queryForObject(sql, Long.class, id);
        return result == null ? 0 : result;
    }

    @AfterAll
    static void restoreDefaultTimeZone() {
        TimeZone.setDefault(ORIGINAL_DEFAULT_TIME_ZONE);
    }

    private record Fixture(UUID requestId, UUID assignmentId) { }
}

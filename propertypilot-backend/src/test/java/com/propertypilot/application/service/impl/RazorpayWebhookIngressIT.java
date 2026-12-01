package com.propertypilot.application.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.TimeZone;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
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

@Testcontainers
@org.springframework.context.annotation.Import(DisableScheduledJobsTestConfiguration.class)
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.task.scheduling.enabled=false",
        "propertypilot.payment.razorpay.webhook-secret=rz04b-a-test-webhook-secret-not-production",
        "propertypilot.payment.razorpay.webhook-max-body-bytes=1024",
        "JWT_SECRET=propertypilot-test-only-jwt-secret-value-that-is-long-enough-for-hs256"
})
@AutoConfigureMockMvc
class RazorpayWebhookIngressIT {
    private static final String SECRET = "rz04b-a-test-webhook-secret-not-production";
    private static final TimeZone ORIGINAL_ZONE = TimeZone.getDefault();
    static { TimeZone.setDefault(TimeZone.getTimeZone("UTC")); }

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("propertypilot_razorpay_webhook_ingress")
            .withUsername("webhook_ingress_test_user").withPassword("webhook_ingress_test_password");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", POSTGRES::getDriverClassName);
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    @AfterAll static void restoreZone() { TimeZone.setDefault(ORIGINAL_ZONE); }

    @Test
    void signedRawBytesAreDurablyRecordedBeforeHttp200WithoutFinancialEffects() throws Exception {
        String id = id();
        byte[] body = captured("pay_a", "order_a");
        int payments = count("payments");
        int invoices = count("invoices");
        mvc.perform(post("/api/payments/razorpay/webhook").header("X-Razorpay-Signature", sign(body))
                        .header("x-razorpay-event-id", id).contentType("application/json").content(body))
                .andExpect(status().isOk());
        assertThat(countForEvent(id)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT payload_sha256 FROM razorpay_webhook_inbox WHERE provider_event_id=?",
                byte[].class, id)).isEqualTo(MessageDigest.getInstance("SHA-256").digest(body));
        assertThat(jdbc.queryForObject("SELECT processing_status FROM razorpay_webhook_inbox WHERE provider_event_id=?",
                String.class, id)).isEqualTo("RECEIVED");
        assertThat(count("payments")).isEqualTo(payments);
        assertThat(count("invoices")).isEqualTo(invoices);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM information_schema.columns WHERE table_name IN " +
                "('razorpay_webhook_inbox','razorpay_webhook_receipt_conflicts','razorpay_webhook_inbox_audit') " +
                "AND column_name IN ('raw_payload','payload')", Integer.class)).isZero();
    }

    @Test
    void rejectsInvalidOrMissingSignatureAndMissingIdOrEmptyBody() throws Exception {
        byte[] body = captured("pay_b", "order_b");
        String missingSignatureId = id();
        mvc.perform(post("/api/payments/razorpay/webhook").header("x-razorpay-event-id", missingSignatureId).content(body))
                .andExpect(status().isBadRequest());
        String invalidSignatureId = id();
        mvc.perform(post("/api/payments/razorpay/webhook").header("X-Razorpay-Signature", "0".repeat(64))
                        .header("x-razorpay-event-id", invalidSignatureId).content(body))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/payments/razorpay/webhook").header("X-Razorpay-Signature", sign(body)).content(body))
                .andExpect(status().isBadRequest());
        byte[] empty = new byte[0];
        String emptyId = id();
        mvc.perform(post("/api/payments/razorpay/webhook").header("X-Razorpay-Signature", sign(empty))
                        .header("x-razorpay-event-id", emptyId).content(empty))
                .andExpect(status().isBadRequest());
        assertThat(countForEvent(missingSignatureId)).isZero();
        assertThat(countForEvent(invalidSignatureId)).isZero();
        assertThat(countForEvent(emptyId)).isZero();
    }

    @Test
    void quarantinesMalformedSignedEnvelopeAndIgnoresUnsupportedEvent() throws Exception {
        String malformedId = id();
        byte[] malformed = "{broken".getBytes(StandardCharsets.UTF_8);
        receive(malformedId, malformed).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT processing_status FROM razorpay_webhook_inbox WHERE provider_event_id=?", String.class, malformedId)).isEqualTo("QUARANTINED");
        assertThat(jdbc.queryForObject("SELECT safe_error_code FROM razorpay_webhook_inbox WHERE provider_event_id=?", String.class, malformedId)).isEqualTo("MALFORMED_ENVELOPE");
        assertThat(jdbc.queryForObject("SELECT event_type FROM razorpay_webhook_inbox WHERE provider_event_id=?", String.class, malformedId)).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM razorpay_webhook_inbox_audit WHERE inbox_id=(SELECT inbox_id FROM razorpay_webhook_inbox WHERE provider_event_id=?)", Integer.class, malformedId)).isEqualTo(1);
        String ignoredId = id();
        byte[] ignored = "{\"event\":\"refund.created\",\"payload\":{}}".getBytes(StandardCharsets.UTF_8);
        receive(ignoredId, ignored).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT processing_status FROM razorpay_webhook_inbox WHERE provider_event_id=?", String.class, ignoredId)).isEqualTo("IGNORED");
    }

    @Test
    void sameEventAndDigestIsIdempotentButConflictingDigestIsDurablyQuarantinedOnce() throws Exception {
        String id = id();
        byte[] first = captured("pay_c", "order_c");
        receive(id, first).andExpect(status().isOk());
        receive(id, first).andExpect(status().isOk());
        assertThat(countForEvent(id)).isEqualTo(1);
        assertThat(auditCount(id)).isEqualTo(1);
        byte[] conflict = captured("pay_other", "order_other");
        receive(id, conflict).andExpect(status().isOk());
        receive(id, conflict).andExpect(status().isOk());
        assertThat(countForEvent(id)).isEqualTo(1);
        assertThat(conflictCount(id)).isEqualTo(1);
        assertThat(auditCount(id)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT provider_payment_id FROM razorpay_webhook_inbox WHERE provider_event_id=?", String.class, id)).isEqualTo("pay_c");
    }

    @Test
    void rejectsOversizedBodiesAndProtectsOtherPaymentRoutes() throws Exception {
        byte[] tooLarge = new byte[1025];
        mvc.perform(post("/api/payments/razorpay/webhook").content(tooLarge)).andExpect(status().isPayloadTooLarge());
        mvc.perform(get("/api/payments")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/payments/razorpay/webhook/other")).andExpect(status().isUnauthorized());
        // The generic signed-settlement route remains public at the filter layer and applies its own contract.
        mvc.perform(post("/api/payments/settlement").contentType("text/plain").content("invalid"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void migrationCreatesRequiredReceiptConstraintsAndAppendOnlyAuditTrigger() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE version='076' AND success=true", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_constraint WHERE conname IN " +
                "('uq_razorpay_webhook_provider_event','ck_razorpay_webhook_hash','ck_razorpay_webhook_status'," +
                "'ck_razorpay_webhook_lease','uq_razorpay_webhook_receipt_conflict')", Integer.class)).isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_trigger WHERE tgname IN " +
                "('trg_razorpay_webhook_audit_prevent_update','trg_razorpay_webhook_audit_prevent_delete')", Integer.class)).isEqualTo(2);
    }

    @Test
    void persistenceFailureDoesNotReturnHttp200OrLeaveReceipt() throws Exception {
        String id = id();
        jdbc.execute("CREATE OR REPLACE FUNCTION fail_webhook_audit_insert() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'test persistence failure'; END $$");
        jdbc.execute("CREATE TRIGGER fail_webhook_audit_insert BEFORE INSERT ON razorpay_webhook_inbox_audit FOR EACH ROW EXECUTE FUNCTION fail_webhook_audit_insert()");
        try {
            byte[] body = captured("pay_fail", "order_fail");
            mvc.perform(post("/api/payments/razorpay/webhook").header("X-Razorpay-Signature", sign(body))
                            .header("x-razorpay-event-id", id).content(body)).andExpect(status().isInternalServerError());
            assertThat(countForEvent(id)).isZero();
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS fail_webhook_audit_insert ON razorpay_webhook_inbox_audit");
            jdbc.execute("DROP FUNCTION IF EXISTS fail_webhook_audit_insert()");
        }
    }

    private org.springframework.test.web.servlet.ResultActions receive(String id, byte[] body) throws Exception {
        return mvc.perform(post("/api/payments/razorpay/webhook").header("X-Razorpay-Signature", sign(body))
                .header("x-razorpay-event-id", id).contentType("application/json").content(body));
    }
    private int countForEvent(String id) { return jdbc.queryForObject("SELECT count(*) FROM razorpay_webhook_inbox WHERE provider='RAZORPAY' AND provider_event_id=?", Integer.class, id); }
    private int conflictCount(String id) { return jdbc.queryForObject("SELECT count(*) FROM razorpay_webhook_receipt_conflicts WHERE provider_event_id=?", Integer.class, id); }
    private int auditCount(String id) { return jdbc.queryForObject("SELECT count(*) FROM razorpay_webhook_inbox_audit WHERE inbox_id=(SELECT inbox_id FROM razorpay_webhook_inbox WHERE provider_event_id=?)", Integer.class, id); }
    private int count(String table) { return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class); }
    private static String id() { return "evt_" + java.util.UUID.randomUUID(); }
    private static byte[] captured(String paymentId, String orderId) {
        return ("{\"event\":\"payment.captured\",\"payload\":{\"payment\":{\"entity\":{" +
                "\"id\":\"" + paymentId + "\",\"order_id\":\"" + orderId + "\",\"amount\":10000," +
                "\"currency\":\"INR\",\"status\":\"captured\",\"captured\":true}}}}")
                .getBytes(StandardCharsets.UTF_8);
    }
    private static String sign(byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(body));
    }
}

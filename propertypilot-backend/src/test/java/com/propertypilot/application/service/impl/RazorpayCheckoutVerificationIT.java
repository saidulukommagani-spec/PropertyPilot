package com.propertypilot.application.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.propertypilot.application.service.PaymentProviderGateway;
import com.propertypilot.security.JwtService;
import java.math.BigDecimal;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** PostgreSQL-backed HTTP verification of Checkout with a local fake provider and real JWTs. */
@Testcontainers
@org.springframework.context.annotation.Import({DisableScheduledJobsTestConfiguration.class,
        RazorpayCheckoutVerificationIT.FakeProviderConfiguration.class})
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "propertypilot.subscription-expiry.cron=-",
        "JWT_SECRET=propertypilot-test-only-jwt-secret-value-that-is-long-enough-for-hs256"
})
@AutoConfigureMockMvc
class RazorpayCheckoutVerificationIT {
    private static final TimeZone ORIGINAL_TIME_ZONE = TimeZone.getDefault();
    private static final String EMAIL = "checkout-owner@example.test";
    private static final String OTHER_EMAIL = "checkout-other@example.test";
    static { TimeZone.setDefault(TimeZone.getTimeZone("UTC")); }

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("razorpay_checkout_verification")
            .withUsername("checkout_test_user")
            .withPassword("checkout_test_password");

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
    @Autowired private FakeProvider fakeProvider;

    @BeforeEach
    void resetProvider() {
        fakeProvider.reset();
        jdbc.update("DELETE FROM payments");
        jdbc.update("DELETE FROM invoices");
        jdbc.update("DELETE FROM customers WHERE user_id IN (SELECT user_id FROM users WHERE email IN (?, ?))", EMAIL, OTHER_EMAIL);
        jdbc.update("DELETE FROM user_roles WHERE user_id IN (SELECT user_id FROM users WHERE email IN (?, ?))", EMAIL, OTHER_EMAIL);
        jdbc.update("DELETE FROM users WHERE email IN (?, ?)", EMAIL, OTHER_EMAIL);
    }

    @Test
    void checkoutIntentReturnsPersistedOrderAndIdempotentRetryReusesIt() throws Exception {
        Fixture fixture = createFixture();
        String key = "checkout-resume-" + UUID.randomUUID();
        String body = paymentRequest(key);
        String first = mockMvc.perform(post("/api/payments/invoice/{id}", fixture.invoiceId())
                        .header("Authorization", bearer()).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.provider").value("RAZORPAY"))
                .andExpect(jsonPath("$.providerOrderId").isNotEmpty())
                .andExpect(jsonPath("$.amountMinorUnits").value(10000))
                .andExpect(jsonPath("$.currencyCode").value("INR"))
                .andExpect(jsonPath("$.publicKeyId").value("rzp_test_public"))
                .andExpect(jsonPath("$.providerOrderStatus").value("READY")).andReturn()
                .getResponse().getContentAsString();
        String retry = mockMvc.perform(post("/api/payments/invoice/{id}", fixture.invoiceId())
                        .header("Authorization", bearer()).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        assertThat(objectMapper.readTree(retry).get("paymentId").asText())
                .isEqualTo(objectMapper.readTree(first).get("paymentId").asText());
        assertThat(objectMapper.readTree(retry).get("providerOrderId").asText())
                .isEqualTo(objectMapper.readTree(first).get("providerOrderId").asText());
        assertThat(fakeProvider.orderCalls()).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM payments WHERE invoice_id = ?", fixture.invoiceId())).isEqualTo(1);
    }

    @Test
    void capturedPaymentIsIndependentlyVerifiedAndPersistedOnce() throws Exception {
        Fixture fixture = createFixture();
        String intentBody = mockMvc.perform(post("/api/payments/invoice/{id}", fixture.invoiceId())
                        .header("Authorization", bearer()).contentType(MediaType.APPLICATION_JSON)
                        .content(paymentRequest("checkout-capture-" + UUID.randomUUID())))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        var intent = objectMapper.readTree(intentBody);
        UUID paymentId = UUID.fromString(intent.get("paymentId").asText());
        String orderId = intent.get("providerOrderId").asText();
        fakeProvider.setSignatureValid(true);
        fakeProvider.setPayment(new PaymentProviderGateway.ProviderPayment(
                "pay_verified_1", orderId, 10000, "INR", "captured", true, "netbanking"));
        String callback = objectMapper.writeValueAsString(Map.of("razorpayOrderId", orderId,
                "razorpayPaymentId", "pay_verified_1", "razorpaySignature", "test-signature"));
        for (int index = 0; index < 2; index++) {
            mockMvc.perform(post("/api/payments/{id}/razorpay-confirmation", paymentId)
                            .header("Authorization", bearer()).contentType(MediaType.APPLICATION_JSON).content(callback))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("SUCCESS"));
        }
        fakeProvider.setPayment(new PaymentProviderGateway.ProviderPayment(
                "pay_verified_1", orderId, 10000, "INR", "captured", true, "upi"));
        mockMvc.perform(post("/api/payments/{id}/razorpay-confirmation", paymentId)
                        .header("Authorization", bearer()).contentType(MediaType.APPLICATION_JSON).content(callback))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Captured payment replay has conflicting provider facts"));
        assertThat(jdbc.queryForObject("SELECT payment_status FROM payments WHERE payment_id = ?", String.class, paymentId))
                .isEqualTo("SUCCESS");
        assertThat(jdbc.queryForObject("SELECT provider_payment_id FROM payments WHERE payment_id = ?", String.class, paymentId))
                .isEqualTo("pay_verified_1");
        assertThat(jdbc.queryForObject("SELECT provider_payment_method FROM payments WHERE payment_id = ?", String.class, paymentId))
                .isEqualTo("NETBANKING");
        assertThat(jdbc.queryForObject("SELECT status FROM invoices WHERE invoice_id = ?", String.class, fixture.invoiceId()))
                .isEqualTo("PAID");
        assertThat(count("SELECT count(*) FROM payments WHERE invoice_id = ? AND payment_status = 'SUCCESS'", fixture.invoiceId()))
                .isEqualTo(1);
    }

    @Test
    void invalidSignatureAndAmountMismatchDoNotSettlePayment() throws Exception {
        Fixture fixture = createFixture();
        String intentBody = mockMvc.perform(post("/api/payments/invoice/{id}", fixture.invoiceId())
                        .header("Authorization", bearer()).contentType(MediaType.APPLICATION_JSON)
                        .content(paymentRequest("checkout-reject-" + UUID.randomUUID())))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        var intent = objectMapper.readTree(intentBody);
        UUID paymentId = UUID.fromString(intent.get("paymentId").asText());
        String orderId = intent.get("providerOrderId").asText();
        String callback = objectMapper.writeValueAsString(Map.of("razorpayOrderId", orderId,
                "razorpayPaymentId", "pay_reject_1", "razorpaySignature", "test-signature"));
        mockMvc.perform(post("/api/payments/{id}/razorpay-confirmation", paymentId)
                        .header("Authorization", bearer()).contentType(MediaType.APPLICATION_JSON).content(callback))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.outcome").value("REJECTED"));
        fakeProvider.setSignatureValid(true);
        fakeProvider.setPayment(new PaymentProviderGateway.ProviderPayment(
                "pay_reject_1", orderId, 9999, "INR", "captured", true, "upi"));
        mockMvc.perform(post("/api/payments/{id}/razorpay-confirmation", paymentId)
                        .header("Authorization", bearer()).contentType(MediaType.APPLICATION_JSON).content(callback))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.outcome").value("REJECTED"));
        assertThat(jdbc.queryForObject("SELECT payment_status FROM payments WHERE payment_id = ?", String.class, paymentId))
                .isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT status FROM invoices WHERE invoice_id = ?", String.class, fixture.invoiceId()))
                .isEqualTo("SENT");
    }

    @Test
    void authorizedOnlyPaymentRemainsPending() throws Exception {
        Fixture fixture = createFixture();
        String intentBody = mockMvc.perform(post("/api/payments/invoice/{id}", fixture.invoiceId())
                        .header("Authorization", bearer()).contentType(MediaType.APPLICATION_JSON)
                        .content(paymentRequest("checkout-auth-" + UUID.randomUUID())))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        var intent = objectMapper.readTree(intentBody);
        UUID paymentId = UUID.fromString(intent.get("paymentId").asText());
        String orderId = intent.get("providerOrderId").asText();
        fakeProvider.setSignatureValid(true);
        fakeProvider.setPayment(new PaymentProviderGateway.ProviderPayment(
                "pay_authorized", orderId, 10000, "INR", "authorized", false, "card"));
        mockMvc.perform(post("/api/payments/{id}/razorpay-confirmation", paymentId)
                        .header("Authorization", bearer()).contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("razorpayOrderId", orderId,
                                "razorpayPaymentId", "pay_authorized", "razorpaySignature", "test-signature"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("PENDING"));
        assertThat(jdbc.queryForObject("SELECT payment_status FROM payments WHERE payment_id = ?", String.class, paymentId))
                .isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT status FROM invoices WHERE invoice_id = ?", String.class, fixture.invoiceId()))
                .isEqualTo("SENT");
    }

    @Test
    void anotherCustomerCannotConfirmPaymentAndLeavesPersistedStateUnchanged() throws Exception {
        Fixture fixture = createFixture();
        String intentBody = mockMvc.perform(post("/api/payments/invoice/{id}", fixture.invoiceId())
                        .header("Authorization", bearer()).contentType(MediaType.APPLICATION_JSON)
                        .content(paymentRequest("checkout-owner-" + UUID.randomUUID())))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        var intent = objectMapper.readTree(intentBody);
        UUID paymentId = UUID.fromString(intent.get("paymentId").asText());
        String callback = objectMapper.writeValueAsString(Map.of("razorpayOrderId", intent.get("providerOrderId").asText(),
                "razorpayPaymentId", "pay_owner_check", "razorpaySignature", "test-signature"));
        mockMvc.perform(post("/api/payments/{id}/razorpay-confirmation", paymentId)
                        .header("Authorization", "Bearer " + jwtService.generateToken(OTHER_EMAIL, Map.of()))
                        .contentType(MediaType.APPLICATION_JSON).content(callback))
                .andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject("SELECT payment_status FROM payments WHERE payment_id = ?", String.class, paymentId))
                .isEqualTo("PENDING");
        assertThat(fakeProvider.fetchCalls()).isZero();
    }

    @Test
    void concurrentIdenticalConfirmationsPersistOneSettlement() throws Exception {
        Fixture fixture = createFixture();
        String intentBody = mockMvc.perform(post("/api/payments/invoice/{id}", fixture.invoiceId())
                        .header("Authorization", bearer()).contentType(MediaType.APPLICATION_JSON)
                        .content(paymentRequest("checkout-concurrent-" + UUID.randomUUID())))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        var intent = objectMapper.readTree(intentBody);
        UUID paymentId = UUID.fromString(intent.get("paymentId").asText());
        String orderId = intent.get("providerOrderId").asText();
        fakeProvider.setSignatureValid(true);
        fakeProvider.setPayment(new PaymentProviderGateway.ProviderPayment(
                "pay_concurrent", orderId, 10000, "INR", "captured", true, "upi"));
        fakeProvider.blockConcurrentFetches(2);
        String callback = objectMapper.writeValueAsString(Map.of("razorpayOrderId", orderId,
                "razorpayPaymentId", "pay_concurrent", "razorpaySignature", "test-signature"));
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> first = executor.submit(() -> confirm(paymentId, callback));
            Future<Integer> second = executor.submit(() -> confirm(paymentId, callback));
            assertThat(first.get(15, TimeUnit.SECONDS)).isEqualTo(200);
            assertThat(second.get(15, TimeUnit.SECONDS)).isEqualTo(200);
        } finally {
            fakeProvider.releaseFetches();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(count("SELECT count(*) FROM payments WHERE invoice_id = ? AND payment_status='SUCCESS'", fixture.invoiceId()))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM invoices WHERE invoice_id = ?", String.class, fixture.invoiceId()))
                .isEqualTo("PAID");
    }

    @Test
    void providerReportedFailureDoesNotSettleInvoice() throws Exception {
        Fixture fixture = createFixture();
        String intentBody = mockMvc.perform(post("/api/payments/invoice/{id}", fixture.invoiceId())
                        .header("Authorization", bearer()).contentType(MediaType.APPLICATION_JSON)
                        .content(paymentRequest("checkout-failed-" + UUID.randomUUID())))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        var intent = objectMapper.readTree(intentBody);
        UUID paymentId = UUID.fromString(intent.get("paymentId").asText());
        String orderId = intent.get("providerOrderId").asText();
        fakeProvider.setSignatureValid(true);
        fakeProvider.setPayment(new PaymentProviderGateway.ProviderPayment(
                "pay_failed", orderId, 10000, "INR", "failed", false, "card"));
        mockMvc.perform(post("/api/payments/{id}/razorpay-confirmation", paymentId)
                        .header("Authorization", bearer()).contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("razorpayOrderId", orderId,
                                "razorpayPaymentId", "pay_failed", "razorpaySignature", "test-signature"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("FAILED"));
        assertThat(jdbc.queryForObject("SELECT payment_status FROM payments WHERE payment_id = ?", String.class, paymentId))
                .isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT status FROM invoices WHERE invoice_id = ?", String.class, fixture.invoiceId()))
                .isEqualTo("SENT");
    }

    private int confirm(UUID paymentId, String callback) {
        try {
            return mockMvc.perform(post("/api/payments/{id}/razorpay-confirmation", paymentId)
                            .header("Authorization", bearer()).contentType(MediaType.APPLICATION_JSON).content(callback))
                    .andReturn().getResponse().getStatus();
        } catch (Exception exception) { throw new RuntimeException(exception); }
    }

    private Fixture createFixture() {
        UUID userId = UUID.randomUUID(), customerId = UUID.randomUUID(), invoiceId = UUID.randomUUID();
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        insertCustomer(userId, customerId, EMAIL);
        insertCustomer(UUID.randomUUID(), UUID.randomUUID(), OTHER_EMAIL);
        jdbc.update("INSERT INTO invoices (invoice_id, customer_id, invoice_number, currency_code, invoice_amount, tax_amount, "
                        + "status, issued_at, due_at, entity_type, entity_id, invoice_type, description) "
                        + "VALUES (?, ?, ?, 'INR', 100.00, 0.00, 'SENT', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP + INTERVAL '30 days', "
                        + "'SERVICE_REQUEST', ?, 'SERVICE_CHARGE', 'Checkout verification fixture')",
                invoiceId, customerId, "RZP-IT-" + suffix, UUID.randomUUID());
        return new Fixture(invoiceId);
    }

    private void insertCustomer(UUID userId, UUID customerId, String email) {
        jdbc.update("INSERT INTO users (user_id, full_name, email, password_hash, status) VALUES (?, ?, ?, ?, 'ACTIVE')",
                userId, "Checkout Customer", email, "test-only-hash");
        jdbc.update("INSERT INTO customers (customer_id, user_id, customer_type, status) VALUES (?, ?, 'INDIVIDUAL', 'ACTIVE')",
                customerId, userId);
        UUID roleId = jdbc.queryForObject("SELECT role_id FROM roles WHERE role_code='CUSTOMER' AND status='ACTIVE'", UUID.class);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", userId, roleId);
    }

    private String paymentRequest(String idempotencyKey) throws Exception {
        return objectMapper.writeValueAsString(Map.of("amount", new BigDecimal("100.00"), "paymentMethod", "UPI",
                "idempotencyKey", idempotencyKey));
    }

    private String bearer() { return "Bearer " + jwtService.generateToken(EMAIL, Map.of()); }
    private long count(String sql, Object... args) { return jdbc.queryForObject(sql, Long.class, args); }

    @AfterAll static void restoreTimeZone() { TimeZone.setDefault(ORIGINAL_TIME_ZONE); }

    @TestConfiguration(proxyBeanMethods = false)
    static class FakeProviderConfiguration {
        @Bean @Primary FakeProvider fakeProvider() { return new FakeProvider(); }
    }

    static class FakeProvider implements PaymentProviderGateway {
        private final AtomicInteger orderCount = new AtomicInteger();
        private final AtomicInteger fetchCount = new AtomicInteger();
        private final AtomicReference<ProviderPayment> payment = new AtomicReference<>();
        private volatile CountDownLatch fetchArrivals;
        private volatile CountDownLatch fetchRelease;
        private volatile boolean signatureValid;
        private volatile String orderId;
        void reset() { orderCount.set(0); fetchCount.set(0); payment.set(null); signatureValid = false; orderId = null; fetchArrivals = null; fetchRelease = null; }
        int orderCalls() { return orderCount.get(); }
        int fetchCalls() { return fetchCount.get(); }
        void setSignatureValid(boolean value) { signatureValid = value; }
        void setPayment(ProviderPayment value) { payment.set(value); }
        void blockConcurrentFetches(int participants) {
            fetchArrivals = new CountDownLatch(participants);
            fetchRelease = new CountDownLatch(1);
        }
        void releaseFetches() { if (fetchRelease != null) fetchRelease.countDown(); }
        @Override public String providerName() { return "RAZORPAY"; }
        @Override public String publicKeyId() { return "rzp_test_public"; }
        @Override public void validateOrder(BigDecimal amount, String currency) { if (!"INR".equals(currency)) throw new IllegalArgumentException(); }
        @Override public CheckoutSession createOrder(UUID id, String receipt, BigDecimal amount, String currency) {
            orderCount.incrementAndGet(); orderId = "order_" + id;
            return new CheckoutSession(providerName(), orderId, amount.movePointRight(2).longValueExact(), currency);
        }
        @Override public boolean verifyCheckoutSignature(String trustedOrderId, String paymentId, String signature) {
            return signatureValid && trustedOrderId != null && trustedOrderId.equals(orderId)
                    && "test-signature".equals(signature);
        }
        @Override public ProviderPayment fetchPayment(String providerPaymentId) {
            fetchCount.incrementAndGet();
            CountDownLatch arrivals = fetchArrivals;
            CountDownLatch release = fetchRelease;
            if (arrivals != null && release != null) {
                arrivals.countDown();
                if (arrivals.getCount() == 0) release.countDown();
                try {
                    if (!arrivals.await(5, TimeUnit.SECONDS) || !release.await(5, TimeUnit.SECONDS))
                        throw new IllegalStateException("Test provider confirmation barrier timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Test provider confirmation barrier interrupted", interrupted);
                }
            }
            return payment.get();
        }
    }

    private record Fixture(UUID invoiceId) { }
}

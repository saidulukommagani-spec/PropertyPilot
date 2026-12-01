package com.propertypilot.infrastructure.payment;

import com.propertypilot.config.RazorpayProperties;
import com.propertypilot.application.service.PaymentProviderGateway;
import com.propertypilot.web.exception.BusinessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;

class RazorpayPaymentProviderGatewayTest {
    private static final String BASE_URL = "https://api.razorpay.com/v1";
    private static final String KEY_ID = "test_key_id";
    private static final String KEY_SECRET = "test_key_secret";
    private RazorpayProperties properties;
    private MockRestServiceServer server;
    private RazorpayPaymentProviderGateway gateway;

    @BeforeEach
    void setUp() {
        properties = new RazorpayProperties();
        properties.setEnabled(true);
        properties.setKeyId(KEY_ID);
        properties.setKeySecret(KEY_SECRET);
        properties.setApiBaseUrl(BASE_URL);
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        gateway = new RazorpayPaymentProviderGateway(new RazorpayApiClient(properties, builder.build()), properties);
    }

    @AfterEach
    void verifyRequests() {
        server.verify();
    }

    @Test
    void createsOrderWithBasicAuthIntegerPaiseAndStableReceiptWithoutPaymentId() {
        UUID paymentOperationId = UUID.fromString("75e138b4-2392-4c52-9994-b4fe5d4677d0");
        String receipt = "pp-" + paymentOperationId;
        String basic = Base64.getEncoder().encodeToString((KEY_ID + ":" + KEY_SECRET)
                .getBytes(StandardCharsets.UTF_8));
        server.expect(requestTo(BASE_URL + "/orders"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Basic " + basic))
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(content().json("""
                        {"amount":123456,"currency":"INR","receipt":"%s",
                         "notes":{"propertypilot_payment_id":"%s"}}
                        """.formatted(receipt, paymentOperationId)))
                .andRespond(withSuccess("""
                        {"id":"order_9A33XWu170gUtm","entity":"order","amount":123456,
                         "currency":"INR","receipt":"%s","status":"created"}
                        """.formatted(receipt), MediaType.APPLICATION_JSON));

        PaymentProviderGateway.CheckoutSession result = gateway.createOrder(paymentOperationId, receipt,
                new BigDecimal("1234.56"), "INR");

        assertThat(result.provider()).isEqualTo("RAZORPAY");
        assertThat(result.providerOrderId()).isEqualTo("order_9A33XWu170gUtm");
        assertThat(result.amountMinorUnits()).isEqualTo(123456L);
        assertThat(result.currencyCode()).isEqualTo("INR");
    }

    @Test
    void fetchesPaymentWithBasicAuthAndMapsCapturedProviderInstrument() {
        String basic = Base64.getEncoder().encodeToString((KEY_ID + ":" + KEY_SECRET)
                .getBytes(StandardCharsets.UTF_8));
        server.expect(requestTo(BASE_URL + "/payments/pay_123"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Authorization", "Basic " + basic))
                .andRespond(withSuccess("""
                        {"id":"pay_123","entity":"payment","order_id":"order_123",
                         "amount":12345,"currency":"INR","status":"captured",
                         "captured":true,"method":"netbanking"}
                        """, MediaType.APPLICATION_JSON));
        PaymentProviderGateway.ProviderPayment payment = gateway.fetchPayment("pay_123");
        assertThat(payment.id()).isEqualTo("pay_123");
        assertThat(payment.orderId()).isEqualTo("order_123");
        assertThat(payment.amountMinorUnits()).isEqualTo(12345L);
        assertThat(payment.currencyCode()).isEqualTo("INR");
        assertThat(payment.status()).isEqualTo("captured");
        assertThat(payment.captured()).isTrue();
        assertThat(payment.method()).isEqualTo("netbanking");
    }

    @Test
    void rejectsIncompletePaymentFetchResponse() {
        server.expect(requestTo(BASE_URL + "/payments/pay_incomplete"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        {"id":"pay_incomplete","entity":"payment","order_id":"order_1",
                         "amount":10000,"currency":"INR","status":"captured","captured":true}
                        """, MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> gateway.fetchPayment("pay_incomplete"))
                .isInstanceOf(RazorpayProviderException.class);
    }

    @Test
    void redactsPaymentFetchProviderErrors() {
        server.expect(requestTo(BASE_URL + "/payments/pay_error"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR)
                        .body("private provider response and credential detail"));
        assertThatThrownBy(() -> gateway.fetchPayment("pay_error"))
                .isInstanceOf(RazorpayProviderException.class)
                .hasMessage("Razorpay provider request did not return a confirmed result")
                .hasMessageNotContaining("private provider response");
    }

    @Test
    void rejectsProviderResponseMissingOrderIdWithoutExposingSecrets() {
        server.expect(requestTo(BASE_URL + "/orders"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("""
                        {"entity":"order","amount":10000,"currency":"INR","receipt":"pp-test","status":"created"}
                        """, MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> gateway.createOrder(UUID.randomUUID(), "pp-test",
                new BigDecimal("100.00"), "INR"))
                .isInstanceOf(RazorpayProviderException.class)
                .hasMessageNotContaining(KEY_SECRET);
    }

    @Test
    void rejectsMismatchedProviderOrderFacts() {
        String[] responses = {
                "{\"id\":\"order_bad_amount\",\"entity\":\"order\",\"amount\":9999,\"currency\":\"INR\",\"receipt\":\"pp-facts\",\"status\":\"created\"}",
                "{\"id\":\"order_bad_currency\",\"entity\":\"order\",\"amount\":10000,\"currency\":\"USD\",\"receipt\":\"pp-facts\",\"status\":\"created\"}",
                "{\"id\":\"order_bad_receipt\",\"entity\":\"order\",\"amount\":10000,\"currency\":\"INR\",\"receipt\":\"other\",\"status\":\"created\"}",
                "{\"id\":\"order_bad_status\",\"entity\":\"order\",\"amount\":10000,\"currency\":\"INR\",\"receipt\":\"pp-facts\",\"status\":\"paid\"}"
        };
        for (String response : responses) {
            server.expect(requestTo(BASE_URL + "/orders"))
                    .andExpect(method(HttpMethod.POST))
                    .andRespond(withSuccess(response, MediaType.APPLICATION_JSON));
        }

        for (int i = 0; i < responses.length; i++) {
            assertThatThrownBy(() -> gateway.createOrder(UUID.randomUUID(), "pp-facts",
                    new BigDecimal("100.00"), "INR"))
                    .isInstanceOf(RazorpayProviderException.class);
        }
    }

    @Test
    void redactsConnectionAndTimeoutFailures() {
        server.expect(requestTo(BASE_URL + "/orders"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withException(new java.io.IOException("simulated connection timeout " + KEY_SECRET)));

        assertThatThrownBy(() -> gateway.createOrder(UUID.randomUUID(), "pp-timeout",
                new BigDecimal("100.00"), "INR"))
                .isInstanceOf(RazorpayProviderException.class)
                .hasMessageNotContaining(KEY_SECRET);
    }

    @Test
    void mapsProviderClientAndServerFailuresToRedactedException() {
        server.expect(once(), requestTo(BASE_URL + "/orders"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(org.springframework.http.HttpStatus.BAD_REQUEST)
                        .body("sensitive-provider-response " + KEY_SECRET)
                        .contentType(MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo(BASE_URL + "/orders"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR)
                        .body("sensitive-provider-response " + KEY_SECRET)
                        .contentType(MediaType.APPLICATION_JSON));
        for (int ignored : new int[] { 1, 2 }) {
            assertThatThrownBy(() -> gateway.createOrder(UUID.randomUUID(), "pp-error",
                    new BigDecimal("100.00"), "INR"))
                    .isInstanceOf(RazorpayProviderException.class)
                    .hasMessage("Razorpay provider request did not return a confirmed result")
                    .hasMessageNotContaining(KEY_SECRET);
        }
    }

    @Test
    void amountConversionIsExactAndRejectsInvalidCurrencyPrecisionAndRange() {
        assertThat(RazorpayAmount.toPaise(new BigDecimal("1.00"), "INR")).isEqualTo(100L);
        assertThat(RazorpayAmount.toPaise(new BigDecimal("99999999999999.99"), "INR"))
                .isEqualTo(9_999_999_999_999_999L);
        assertThatThrownBy(() -> RazorpayAmount.toPaise(new BigDecimal("1.001"), "INR"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> RazorpayAmount.toPaise(new BigDecimal("0.99"), "INR"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> RazorpayAmount.toPaise(new BigDecimal("0.00"), "INR"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> RazorpayAmount.toPaise(new BigDecimal("1.00"), "USD"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> RazorpayAmount.toPaise(new BigDecimal("100000000000000000.00"), "INR"))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void enabledConfigurationRequiresCredentialsAndHttps() {
        RazorpayProperties invalid = new RazorpayProperties();
        invalid.setEnabled(true);
        assertThatThrownBy(invalid::validateForEnabledGateway)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Razorpay is enabled but API credentials are not configured");

        invalid.setKeyId(KEY_ID);
        invalid.setKeySecret(KEY_SECRET);
        invalid.setApiBaseUrl("http://api.razorpay.com/v1");
        assertThatThrownBy(invalid::validateForEnabledGateway)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Razorpay requires HTTPS and positive bounded timeouts");
    }

    @Test
    void selectsFailClosedGatewayWhenDisabledAndRazorpayWhenEnabled() {
        new ApplicationContextRunner().withUserConfiguration(GatewayConfiguration.class)
                .withPropertyValues("propertypilot.payment.razorpay.enabled=false")
                .run(context -> {
                    assertThat(context).hasSingleBean(UnconfiguredPaymentProviderGateway.class);
                    assertThat(context).doesNotHaveBean(RazorpayPaymentProviderGateway.class);
                });
        new ApplicationContextRunner().withUserConfiguration(GatewayConfiguration.class)
                .withPropertyValues("propertypilot.payment.razorpay.enabled=true",
                        "propertypilot.payment.razorpay.key-id=test-key",
                        "propertypilot.payment.razorpay.key-secret=test-secret")
                .run(context -> {
                    assertThat(context).hasSingleBean(RazorpayPaymentProviderGateway.class);
                    assertThat(context).doesNotHaveBean(UnconfiguredPaymentProviderGateway.class);
                });
        new ApplicationContextRunner().withUserConfiguration(GatewayConfiguration.class)
                .withPropertyValues("propertypilot.payment.razorpay.enabled=true")
                .run(context -> assertThat(context.getStartupFailure()).hasRootCauseMessage(
                        "Razorpay is enabled but API credentials are not configured"));
    }

    @Test
    void unconfiguredGatewayFailsClosedBeforeCreatingAnOrder() {
        UnconfiguredPaymentProviderGateway unconfigured = new UnconfiguredPaymentProviderGateway();

        assertThatThrownBy(() -> unconfigured.createOrder(UUID.randomUUID(), "pp-unconfigured",
                new BigDecimal("100.00"), "INR"))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(failure -> assertThat(((ResponseStatusException) failure).getStatusCode())
                        .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        server.verify();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(RazorpayProperties.class)
    @Import({ RazorpayApiClient.class, RazorpayPaymentProviderGateway.class, RazorpayCheckoutSignatureVerifier.class,
            UnconfiguredPaymentProviderGateway.class })
    static class GatewayConfiguration { }
}

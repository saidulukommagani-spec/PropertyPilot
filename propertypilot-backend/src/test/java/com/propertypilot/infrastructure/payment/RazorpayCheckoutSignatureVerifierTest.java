package com.propertypilot.infrastructure.payment;

import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RazorpayCheckoutSignatureVerifierTest {
    private static final String SECRET = "checkout-test-secret";
    private final RazorpayCheckoutSignatureVerifier verifier = new RazorpayCheckoutSignatureVerifier(SECRET);

    @Test
    void acceptsHmacForPersistedOrderAndPaymentIds() throws Exception {
        String signature = signature("order-local", "pay_123");
        assertThat(verifier.verify("order-local", "pay_123", signature)).isTrue();
    }

    @Test
    void rejectsIncorrectMalformedAndMissingSignature() throws Exception {
        assertThat(verifier.verify("order-local", "pay_123", signature("other-order", "pay_123"))).isFalse();
        assertThat(verifier.verify("order-local", "pay_123", "not-hex")).isFalse();
        assertThat(verifier.verify("order-local", "pay_123", "00".repeat(32))).isFalse();
    }

    @Test
    void rejectsMissingCallbackFacts() {
        assertThatThrownBy(() -> verifier.verify("order-local", "pay_123", " "))
                .isInstanceOf(com.propertypilot.web.exception.BusinessException.class);
    }

    private static String signature(String order, String payment) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal((order + "|" + payment).getBytes(StandardCharsets.UTF_8)));
    }
}

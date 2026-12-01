package com.propertypilot.infrastructure.payment;

import com.propertypilot.web.exception.BusinessException;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RazorpayWebhookSignatureVerifierTest {
    private static final String CURRENT_SECRET = "current-webhook-secret-with-at-least-32-bytes";
    private static final String PREVIOUS_SECRET = "previous-webhook-secret-with-at-least-32-bytes";
    private static final String CHECKOUT_KEY_SECRET = "checkout-api-key-secret-not-the-webhook-secret";
    private static final byte[] BODY = "{\"event\":\"payment.captured\",\"amount\":10000}".getBytes(StandardCharsets.UTF_8);

    @Test
    void acceptsSignatureFromCurrentSecret() {
        var verifier = new RazorpayWebhookSignatureVerifier(CURRENT_SECRET, PREVIOUS_SECRET);

        assertThatCode(() -> verifier.verify(BODY, sign(BODY, CURRENT_SECRET))).doesNotThrowAnyException();
    }

    @Test
    void acceptsSignatureFromPreviousSecretDuringConfiguredOverlap() {
        var verifier = new RazorpayWebhookSignatureVerifier(CURRENT_SECRET, PREVIOUS_SECRET);

        assertThatCode(() -> verifier.verify(BODY, sign(BODY, PREVIOUS_SECRET))).doesNotThrowAnyException();
    }

    @Test
    void acceptsCurrentSecretWhenPreviousSecretIsAbsent() {
        var verifier = new RazorpayWebhookSignatureVerifier(CURRENT_SECRET, null);

        assertThatCode(() -> verifier.verify(BODY, sign(BODY, CURRENT_SECRET))).doesNotThrowAnyException();
    }

    @Test
    void acceptsUppercaseHexAccordingToCaseInsensitiveHexContract() {
        var verifier = new RazorpayWebhookSignatureVerifier(CURRENT_SECRET, null);

        assertThatCode(() -> verifier.verify(BODY, sign(BODY, CURRENT_SECRET).toUpperCase(java.util.Locale.ROOT)))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsIncorrectSignature() {
        assertRejected(BODY, "00".repeat(32));
    }

    @Test
    void rejectsCheckoutKeySecretWhenItDiffersFromWebhookSecret() {
        assertRejected(BODY, sign(BODY, CHECKOUT_KEY_SECRET));
    }

    @Test
    void rejectsMissingCurrentSecret() {
        var verifier = new RazorpayWebhookSignatureVerifier(" ", PREVIOUS_SECRET);

        assertThatThrownBy(() -> verifier.verify(BODY, sign(BODY, PREVIOUS_SECRET)))
                .isInstanceOf(BusinessException.class)
                .hasMessage("Razorpay webhook verification is not configured");
    }

    @Test
    void rejectsMissingSignature() {
        assertRejected(BODY, null);
    }

    @Test
    void rejectsBlankSignature() {
        assertRejected(BODY, "   ");
    }

    @Test
    void rejectsMalformedOrNonHexSignature() {
        assertRejected(BODY, "g".repeat(64));
        assertRejected(BODY, "a".repeat(63));
        assertRejected(BODY, "sha256=" + sign(BODY, CURRENT_SECRET));
        assertRejected(BODY, " " + sign(BODY, CURRENT_SECRET));
    }

    @Test
    void rejectsEmptyAndNullBodies() {
        assertRejected(new byte[0], sign(BODY, CURRENT_SECRET));
        assertRejected(null, sign(BODY, CURRENT_SECRET));
    }

    @Test
    void rejectsModifiedRawBodyAndByteLevelWhitespaceChanges() {
        String signature = sign(BODY, CURRENT_SECRET);
        var verifier = new RazorpayWebhookSignatureVerifier(CURRENT_SECRET, null);
        byte[] modified = "{\"event\":\"payment.failed\",\"amount\":10000}".getBytes(StandardCharsets.UTF_8);
        byte[] whitespaceChanged = "{ \"event\":\"payment.captured\",\"amount\":10000}".getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> verifier.verify(modified, signature)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> verifier.verify(whitespaceChanged, signature)).isInstanceOf(BusinessException.class);
    }

    @Test
    void exceptionDoesNotExposeSecretsSignaturesOrPayload() {
        String signature = sign(BODY, CURRENT_SECRET);
        var verifier = new RazorpayWebhookSignatureVerifier(CURRENT_SECRET, PREVIOUS_SECRET);

        assertThatThrownBy(() -> verifier.verify(BODY, "00".repeat(32)))
                .isInstanceOf(BusinessException.class)
                .satisfies(exception -> {
                    String message = exception.getMessage();
                    assertThat(message).doesNotContain(CURRENT_SECRET, PREVIOUS_SECRET,
                            CHECKOUT_KEY_SECRET, signature, new String(BODY, StandardCharsets.UTF_8));
                });
    }

    private static void assertRejected(byte[] body, String signature) {
        var verifier = new RazorpayWebhookSignatureVerifier(CURRENT_SECRET, null);
        assertThatThrownBy(() -> verifier.verify(body, signature))
                .isInstanceOf(BusinessException.class)
                .hasMessage("Invalid Razorpay webhook signature");
    }

    private static String sign(byte[] body, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }
}

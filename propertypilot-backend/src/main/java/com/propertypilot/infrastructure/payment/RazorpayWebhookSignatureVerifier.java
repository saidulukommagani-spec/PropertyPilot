package com.propertypilot.infrastructure.payment;

import com.propertypilot.config.RazorpayProperties;
import com.propertypilot.web.exception.BusinessException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Verifies Razorpay webhook signatures against the original HTTP request bytes. */
@Component
public class RazorpayWebhookSignatureVerifier {
    public static final String SIGNATURE_HEADER = "X-Razorpay-Signature";
    private static final int SHA_256_HEX_LENGTH = 64;

    private final String currentSecret;
    private final String previousSecret;

    @Autowired
    public RazorpayWebhookSignatureVerifier(RazorpayProperties properties) {
        this(properties.getWebhookSecret(), properties.getWebhookPreviousSecret());
    }

    RazorpayWebhookSignatureVerifier(String currentSecret, String previousSecret) {
        this.currentSecret = currentSecret;
        this.previousSecret = previousSecret;
    }

    /** Throws a safe business error unless the signature matches a configured webhook secret. */
    public void verify(byte[] rawBody, String suppliedSignature) {
        if (currentSecret == null || currentSecret.isBlank()) {
            throw new BusinessException("Razorpay webhook verification is not configured");
        }
        if (rawBody == null || rawBody.length == 0 || suppliedSignature == null
                || suppliedSignature.isBlank() || suppliedSignature.length() != SHA_256_HEX_LENGTH) {
            throw invalidSignature();
        }

        final byte[] supplied;
        try {
            // HexFormat intentionally accepts upper and lowercase hexadecimal; whitespace and prefixes fail.
            supplied = HexFormat.of().parseHex(suppliedSignature);
        } catch (IllegalArgumentException malformed) {
            throw invalidSignature();
        }

        boolean currentMatches = MessageDigest.isEqual(sign(rawBody, currentSecret), supplied);
        boolean previousMatches = previousSecret != null && !previousSecret.isBlank()
                && MessageDigest.isEqual(sign(rawBody, previousSecret), supplied);
        if (!(currentMatches | previousMatches)) {
            throw invalidSignature();
        }
    }

    private static byte[] sign(byte[] rawBody, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(rawBody);
        } catch (Exception failure) {
            throw new BusinessException("Razorpay webhook signature verification failed");
        }
    }

    private static BusinessException invalidSignature() {
        return new BusinessException("Invalid Razorpay webhook signature");
    }
}

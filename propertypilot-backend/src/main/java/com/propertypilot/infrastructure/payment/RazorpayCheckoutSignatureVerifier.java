package com.propertypilot.infrastructure.payment;

import com.propertypilot.web.exception.BusinessException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Verifies the Standard Checkout signature against the Order ID persisted by PropertyPilot. */
@Component
public class RazorpayCheckoutSignatureVerifier {
    private final String keySecret;

    @Autowired
    public RazorpayCheckoutSignatureVerifier(com.propertypilot.config.RazorpayProperties properties) {
        this(properties.getKeySecret());
    }

    RazorpayCheckoutSignatureVerifier(String keySecret) { this.keySecret = keySecret; }

    public boolean verify(String storedOrderId, String paymentId, String signature) {
        if (keySecret == null || keySecret.isBlank() || storedOrderId == null || storedOrderId.isBlank()
                || paymentId == null || paymentId.isBlank() || signature == null || signature.isBlank()) {
            throw new BusinessException("Razorpay checkout signature fields are required");
        }
        try {
            byte[] supplied = HexFormat.of().parseHex(signature.trim());
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(keySecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] expected = mac.doFinal((storedOrderId + "|" + paymentId).getBytes(StandardCharsets.UTF_8));
            return MessageDigest.isEqual(expected, supplied);
        } catch (IllegalArgumentException malformed) {
            return false;
        } catch (Exception failure) {
            throw new BusinessException("Razorpay checkout signature could not be verified");
        }
    }
}

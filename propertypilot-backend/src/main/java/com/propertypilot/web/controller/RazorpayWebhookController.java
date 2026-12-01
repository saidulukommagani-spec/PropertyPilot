package com.propertypilot.web.controller;

import com.propertypilot.application.service.impl.RazorpayWebhookIngressService;
import com.propertypilot.config.RazorpayProperties;
import com.propertypilot.infrastructure.payment.RazorpayWebhookSignatureVerifier;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.http.HttpStatus;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

@RestController
@RequestMapping("/api/payments/razorpay/webhook")
@Tag(name = "Razorpay Webhook", description = "Signed Razorpay event receipt")
public class RazorpayWebhookController {
    private final RazorpayWebhookIngressService ingressService;
    private final RazorpayProperties properties;

    public RazorpayWebhookController(RazorpayWebhookIngressService ingressService, RazorpayProperties properties) {
        this.ingressService = ingressService;
        this.properties = properties;
    }

    @PostMapping
    @SecurityRequirements
    @Operation(summary = "Durably receive a signed Razorpay event", security = {})
    public ResponseEntity<Void> receive(HttpServletRequest request,
            @RequestHeader(value = RazorpayWebhookSignatureVerifier.SIGNATURE_HEADER, required = false) String signature,
            @RequestHeader(value = "x-razorpay-event-id", required = false) String eventId) throws IOException {
        byte[] body = readBounded(request.getInputStream(), properties.getWebhookMaxBodyBytes());
        if (body == null) return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).build();
        ingressService.receive(body, signature, eventId);
        return ResponseEntity.ok().build();
    }

    private static byte[] readBounded(ServletInputStream input, int limit) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream(Math.min(limit, 8192));
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = input.read(buffer, 0, Math.min(buffer.length, limit + 1 - total))) != -1) {
            total += read;
            if (total > limit) return null;
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }
}

package com.propertypilot.application.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Result of server-verified Razorpay Checkout confirmation")
public record RazorpayCheckoutConfirmationResponse(Outcome outcome, PaymentResponse payment, String message) {
    public RazorpayCheckoutConfirmationResponse(Outcome outcome, PaymentResponse payment) {
        this(outcome, payment, null);
    }
    public enum Outcome { SUCCESS, PENDING, FAILED, REJECTED }
}

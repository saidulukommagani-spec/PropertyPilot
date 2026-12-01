package com.propertypilot.application.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record RazorpayCheckoutConfirmationRequest(
        @NotBlank @Size(max = 255) String razorpayOrderId,
        @NotBlank @Size(max = 255) String razorpayPaymentId,
        @NotBlank @Size(max = 256) String razorpaySignature) { }

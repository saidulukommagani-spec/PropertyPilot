package com.propertypilot.application.dto;

import com.propertypilot.domain.enums.PaymentMethod;

import io.swagger.v3.oas.annotations.media.Schema;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

@Schema(
        name = "CreatePaymentRequest",
        description = "Request to record a payment against an invoice")
public class CreatePaymentRequest {

    @Schema(
            description = "Payment amount",
            example = "2500.00",
            requiredMode =
                    Schema.RequiredMode.REQUIRED)
    @NotNull(
            message = "Amount is required")
    @DecimalMin(
            value = "0.01",
            message = "Amount must be greater than zero")
    @jakarta.validation.constraints.Digits(integer = 13, fraction = 2,
            message = "Amount cannot exceed two currency decimal places")
    private BigDecimal amount;

    @Schema(
            description = "Deprecated compatibility field; Razorpay instrument is taken from verified provider data",
            example = "UPI",
            deprecated = true)
    private PaymentMethod paymentMethod;

    @NotBlank(message = "Idempotency key is required")
    @Size(max = 120, message = "Idempotency key cannot exceed 120 characters")
    private String idempotencyKey;

    @Schema(description = "Deprecated and ignored. The server selects the payment provider.", deprecated = true)
    @Size(
            max = 100,
            message =
                    "Provider cannot exceed 100 characters")
    private String provider;

    @Schema(description = "Deprecated and ignored. Provider references are created by the server-side adapter.",
            deprecated = true)
    @Size(
            max = 100,
            message =
                    "Provider payment id cannot exceed 100 characters")
    private String providerPaymentId;

    @Schema(
            description = "Remarks",
            example = "Full payment received")
    @Size(
            max = 500,
            message =
                    "Remarks cannot exceed 500 characters")
    private String remarks;

    public BigDecimal getAmount() {
        return amount;
    }

    public void setAmount(
            BigDecimal amount) {
        this.amount = amount;
    }

    public PaymentMethod getPaymentMethod() {
        return paymentMethod;
    }

    public void setPaymentMethod(
            PaymentMethod paymentMethod) {
        this.paymentMethod = paymentMethod;
    }

    public String getIdempotencyKey() { return idempotencyKey; }
    public void setIdempotencyKey(String value) { idempotencyKey = value; }

    public String getProvider() {
        return provider;
    }

    public void setProvider(
            String provider) {
        this.provider = provider;
    }

    public String getProviderPaymentId() {
        return providerPaymentId;
    }

    public void setProviderPaymentId(
            String providerPaymentId) {
        this.providerPaymentId =
                providerPaymentId;
    }

    public String getRemarks() {
        return remarks;
    }

    public void setRemarks(
            String remarks) {
        this.remarks = remarks;
    }
}

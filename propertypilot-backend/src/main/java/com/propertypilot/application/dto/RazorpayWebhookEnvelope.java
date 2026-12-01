package com.propertypilot.application.dto;

/** Normalized, non-sensitive facts extracted from a signed Razorpay webhook envelope. */
public record RazorpayWebhookEnvelope(String eventType, boolean supported, boolean malformed,
                                      String providerPaymentId, String providerOrderId,
                                      Long amountMinorUnits, String currencyCode,
                                      String providerStatus, Boolean captured) { }

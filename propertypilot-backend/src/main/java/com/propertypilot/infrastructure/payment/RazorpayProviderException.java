package com.propertypilot.infrastructure.payment;

/** Redacted provider failure; deliberately excludes provider response bodies and credentials. */
public class RazorpayProviderException extends RuntimeException {
    public RazorpayProviderException() {
        super("Razorpay provider request did not return a confirmed result");
    }
}

package com.propertypilot.application.service;

import java.math.BigDecimal;
import java.util.UUID;

/** Provider boundary for creating a provider order for a persisted local payment operation. */
public interface PaymentProviderGateway {
    /** Validate provider-specific limits before a local payment intent is committed. */
    default void validateOrder(BigDecimal amount, String currencyCode) { }

    String providerName();

    CheckoutSession createOrder(UUID paymentOperationId, String receipt,
            BigDecimal amount, String currencyCode);

    default String publicKeyId() { throw new UnsupportedOperationException("Checkout is unavailable"); }

    default boolean verifyCheckoutSignature(String storedOrderId, String paymentId, String signature) {
        throw new UnsupportedOperationException("Checkout verification is unavailable");
    }

    default ProviderPayment fetchPayment(String providerPaymentId) {
        throw new UnsupportedOperationException("Payment retrieval is unavailable");
    }

    /** An Order is not a Payment and does not indicate settlement. */
    record CheckoutSession(String provider, String providerOrderId,
            long amountMinorUnits, String currencyCode) { }

    record ProviderPayment(String id, String orderId, long amountMinorUnits, String currencyCode,
            String status, boolean captured, String method) { }
}

package com.propertypilot.infrastructure.payment;

import com.propertypilot.application.service.PaymentProviderGateway;
import com.propertypilot.domain.enums.PaymentMethod;
import org.springframework.http.HttpStatus;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.UUID;

/** Fails closed until a real provider adapter is configured. */
@Component
@ConditionalOnProperty(prefix = "propertypilot.payment.razorpay", name = "enabled", havingValue = "false", matchIfMissing = true)
public class UnconfiguredPaymentProviderGateway implements PaymentProviderGateway {
    @Override
    public String providerName() {
        return "UNCONFIGURED";
    }

    @Override
    public void validateOrder(BigDecimal amount, String currencyCode) {
        throw unavailable();
    }

    @Override
    public CheckoutSession createOrder(UUID paymentOperationId, String receipt, BigDecimal amount,
            String currencyCode) {
        throw unavailable();
    }

    private ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "Payment provider checkout is not configured");
    }
}

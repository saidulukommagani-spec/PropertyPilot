package com.propertypilot.infrastructure.payment;

import com.propertypilot.application.service.PaymentProviderGateway;
import com.propertypilot.config.RazorpayProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

@Component
@ConditionalOnProperty(prefix = "propertypilot.payment.razorpay", name = "enabled", havingValue = "true")
public class RazorpayPaymentProviderGateway implements PaymentProviderGateway {
    private static final String PROVIDER = "RAZORPAY";

    private final RazorpayApiClient apiClient;
    private final RazorpayProperties properties;
    private final RazorpayCheckoutSignatureVerifier signatureVerifier;

    @Autowired
    public RazorpayPaymentProviderGateway(RazorpayApiClient apiClient, RazorpayProperties properties,
            RazorpayCheckoutSignatureVerifier signatureVerifier) {
        properties.validateForEnabledGateway();
        this.apiClient = apiClient;
        this.properties = properties;
        this.signatureVerifier = signatureVerifier;
    }

    RazorpayPaymentProviderGateway(RazorpayApiClient apiClient, RazorpayProperties properties) {
        this(apiClient, properties, new RazorpayCheckoutSignatureVerifier(properties));
    }

    @Override
    public String providerName() {
        return PROVIDER;
    }

    @Override
    public String publicKeyId() { return properties.getKeyId(); }

    @Override
    public boolean verifyCheckoutSignature(String storedOrderId, String paymentId, String signature) {
        return signatureVerifier.verify(storedOrderId, paymentId, signature);
    }

    @Override
    public ProviderPayment fetchPayment(String providerPaymentId) {
        var response = apiClient.fetchPayment(providerPaymentId);
        if (response == null || response.id() == null || response.orderId() == null
                || response.amount() == null || response.currency() == null || response.status() == null
                || response.captured() == null || response.method() == null || response.method().isBlank()
                || response.method().length() > 80 || !"payment".equalsIgnoreCase(response.entity()))
            throw new RazorpayProviderException();
        return new ProviderPayment(response.id(), response.orderId(), response.amount(), response.currency(),
                response.status(), response.captured(), response.method());
    }

    @Override
    public void validateOrder(BigDecimal amount, String currencyCode) {
        RazorpayAmount.toPaise(amount, currencyCode);
    }

    @Override
    public CheckoutSession createOrder(UUID paymentOperationId, String receipt,
                                       BigDecimal amount, String currencyCode) {
        if (paymentOperationId == null || receipt == null || receipt.isBlank() || receipt.length() > 40
                || !receipt.chars().allMatch(character -> character >= 0x20 && character <= 0x7e)) {
            throw new com.propertypilot.web.exception.BusinessException("Razorpay receipt reference is invalid");
        }
        long paise = RazorpayAmount.toPaise(amount, currencyCode);
        String currency = currencyCode.trim().toUpperCase(java.util.Locale.ROOT);
        var response = apiClient.createOrder(new RazorpayApiClient.RazorpayOrderRequest(
                paise, currency, receipt,
                Map.of("propertypilot_payment_id", paymentOperationId.toString())));
        if (response == null || response.id() == null || response.id().isBlank()
                || !"order".equalsIgnoreCase(response.entity())
                || response.amount() == null || response.amount() != paise
                || response.currency() == null || !currency.equalsIgnoreCase(response.currency())
                || response.receipt() == null || !receipt.equals(response.receipt())
                || response.status() == null || !"created".equalsIgnoreCase(response.status())) {
            throw new RazorpayProviderException();
        }
        return new CheckoutSession(PROVIDER, response.id(), paise, currency);
    }
}

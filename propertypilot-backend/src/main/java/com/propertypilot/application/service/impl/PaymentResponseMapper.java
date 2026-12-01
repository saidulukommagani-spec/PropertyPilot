package com.propertypilot.application.service.impl;

import com.propertypilot.application.dto.PaymentResponse;
import com.propertypilot.infrastructure.persistence.entity.PaymentEntity;

final class PaymentResponseMapper {
    private PaymentResponseMapper() { }

    static PaymentResponse map(PaymentEntity entity) {
        PaymentResponse response = new PaymentResponse();
        response.setPaymentId(entity.getPaymentId());
        response.setInvoiceId(entity.getInvoice() == null ? null : entity.getInvoice().getInvoiceId());
        response.setCustomerId(entity.getCustomer().getCustomerId());
        response.setCustomerName(entity.getCustomer().getUser() == null
                ? null : entity.getCustomer().getUser().getFullName());
        response.setInvoiceNumber(entity.getInvoice() == null ? null : entity.getInvoice().getInvoiceNumber());
        response.setAmount(entity.getAmount());
        response.setCurrencyCode(entity.getCurrencyCode());
        response.setPaymentMethod(entity.getPaymentMethod());
        response.setPaymentStatus(entity.getPaymentStatus());
        response.setProvider(entity.getProvider());
        response.setCheckoutUrl(entity.getProviderCheckoutUrl());
        response.setProviderPaymentId(entity.getProviderPaymentId());
        response.setProviderOrderId(entity.getProviderOrderId());
        response.setProviderOrderStatus(entity.getProviderOrderStatus() == null ? null : entity.getProviderOrderStatus().name());
        response.setAmountMinorUnits("INR".equalsIgnoreCase(entity.getCurrencyCode())
                ? entity.getAmount().movePointRight(2).longValueExact() : null);
        response.setProviderPaymentMethod(entity.getProviderPaymentMethod());
        response.setPaymentDate(entity.getPaymentDate());
        response.setSettledAt(entity.getSettledAt());
        return response;
    }
}

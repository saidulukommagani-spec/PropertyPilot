package com.propertypilot.application.service;

import com.propertypilot.application.dto.CreatePaymentRequest;
import com.propertypilot.application.dto.PaymentResponse;
import com.propertypilot.application.dto.RazorpayCheckoutConfirmationRequest;
import com.propertypilot.application.dto.RazorpayCheckoutConfirmationResponse;

import java.util.List;
import java.util.UUID;

public interface PaymentService {

    PaymentResponse recordPayment(
            UUID invoiceId,
            CreatePaymentRequest request);

    PaymentResponse confirmSettlement(String rawBody, String signature);

    RazorpayCheckoutConfirmationResponse confirmRazorpayCheckout(UUID paymentId,
            RazorpayCheckoutConfirmationRequest request);

    PaymentResponse getPayment(
            UUID paymentId);

    List<PaymentResponse> getAllPayments();

    List<PaymentResponse>
    getPaymentsByInvoice(
            UUID invoiceId);
}

package com.propertypilot.infrastructure.payment;

import com.propertypilot.config.RazorpayProperties;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.net.http.HttpClient;
import java.util.Map;
import java.time.Duration;

/** Minimal server-side Razorpay REST client for Orders and Payment verification. */
@Component
public class RazorpayApiClient {
    private final RazorpayProperties properties;
    private final RestClient restClient;

    @Autowired
    public RazorpayApiClient(RazorpayProperties properties) {
        this(properties, createClient(properties));
    }

    RazorpayApiClient(RazorpayProperties properties, RestClient restClient) {
        this.properties = properties;
        this.restClient = restClient;
    }

    public RazorpayOrderResponse createOrder(RazorpayOrderRequest request) {
        try {
            return restClient.post()
                    .uri(properties.getApiBaseUrl() + "/orders")
                    .headers(headers -> headers.setBasicAuth(properties.getKeyId(), properties.getKeySecret()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(request)
                    .retrieve()
                    .body(RazorpayOrderResponse.class);
        } catch (RestClientException exception) {
            // Do not propagate response bodies, headers, URLs containing credentials, or secrets.
            throw new RazorpayProviderException();
        }
    }

    public RazorpayPaymentResponse fetchPayment(String paymentId) {
        if (paymentId == null || paymentId.isBlank() || paymentId.length() > 255)
            throw new RazorpayProviderException();
        try {
            return restClient.get()
                    .uri(properties.getApiBaseUrl() + "/payments/{paymentId}", paymentId)
                    .headers(headers -> headers.setBasicAuth(properties.getKeyId(), properties.getKeySecret()))
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(RazorpayPaymentResponse.class);
        } catch (RestClientException exception) {
            throw new RazorpayProviderException();
        }
    }

    private static RestClient createClient(RazorpayProperties properties) {
        properties.validateForEnabledGateway();
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(properties.getConnectTimeout())
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(properties.getReadTimeout());
        return RestClient.builder().requestFactory(requestFactory).build();
    }

    public record RazorpayOrderRequest(long amount, String currency, String receipt,
                                       Map<String, String> notes) { }

    public record RazorpayOrderResponse(String id, String entity, Long amount, String currency,
                                        String receipt, String status) { }

    public record RazorpayPaymentResponse(String id, String entity, @JsonProperty("order_id") String orderId, Long amount,
            String currency, String status, Boolean captured, String method) { }
}

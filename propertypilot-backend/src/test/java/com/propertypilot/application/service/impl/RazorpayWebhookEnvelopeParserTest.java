package com.propertypilot.application.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class RazorpayWebhookEnvelopeParserTest {
    private final RazorpayWebhookEnvelopeParser parser = new RazorpayWebhookEnvelopeParser(new ObjectMapper());

    @Test
    void extractsNormalizedFactsForSupportedPaymentEvent() {
        var result = parser.parse(("{\"event\":\"payment.captured\",\"payload\":{" +
                "\"payment\":{\"entity\":{\"id\":\"pay_1\",\"order_id\":\"order_1\"," +
                "\"amount\":10000,\"currency\":\"INR\",\"status\":\"captured\",\"captured\":true}}}}")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));

        assertThat(result.malformed()).isFalse();
        assertThat(result.supported()).isTrue();
        assertThat(result.eventType()).isEqualTo("payment.captured");
        assertThat(result.providerPaymentId()).isEqualTo("pay_1");
        assertThat(result.providerOrderId()).isEqualTo("order_1");
        assertThat(result.amountMinorUnits()).isEqualTo(10000L);
        assertThat(result.currencyCode()).isEqualTo("INR");
        assertThat(result.captured()).isTrue();
    }

    @Test
    void classifiesMalformedAndUnsupportedEnvelopesWithoutInventingFacts() {
        var malformed = parser.parse("{broken".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var unsupported = parser.parse("{\"event\":\"refund.created\",\"payload\":{}}"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));

        assertThat(malformed.malformed()).isTrue();
        assertThat(malformed.eventType()).isNull();
        assertThat(malformed.providerPaymentId()).isNull();
        assertThat(unsupported.malformed()).isFalse();
        assertThat(unsupported.supported()).isFalse();
        assertThat(unsupported.eventType()).isEqualTo("refund.created");
    }
}

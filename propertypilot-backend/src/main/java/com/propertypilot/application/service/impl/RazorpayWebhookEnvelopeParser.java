package com.propertypilot.application.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.propertypilot.application.dto.RazorpayWebhookEnvelope;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Set;

@Component
public class RazorpayWebhookEnvelopeParser {
    private static final Set<String> SUPPORTED = Set.of("payment.captured", "payment.failed", "payment.authorized");
    private final ObjectMapper mapper;
    public RazorpayWebhookEnvelopeParser(ObjectMapper mapper) { this.mapper = mapper; }

    public RazorpayWebhookEnvelope parse(byte[] rawBody) {
        try {
            JsonNode root = mapper.readTree(rawBody);
            JsonNode event = root == null ? null : root.get("event");
            if (root == null || !root.isObject() || event == null || !event.isTextual()
                    || event.asText().isBlank() || event.asText().length() > 120
                    || !root.has("payload") || !root.get("payload").isObject()) {
                return malformed();
            }
            String eventType = event.asText();
            if (!SUPPORTED.contains(eventType)) {
                return new RazorpayWebhookEnvelope(eventType, false, false, null, null, null, null, null, null);
            }
            JsonNode payment = root.path("payload").path("payment").path("entity");
            JsonNode id = payment.get("id"), orderId = payment.get("order_id"), amount = payment.get("amount");
            JsonNode currency = payment.get("currency"), status = payment.get("status"), captured = payment.get("captured");
            if (!payment.isObject() || !text(id) || id.asText().length() > 255
                    || !text(orderId) || orderId.asText().length() > 255
                    || amount == null || !amount.isIntegralNumber() || !amount.canConvertToLong()
                    || amount.longValue() < 0 || !text(currency) || !currency.asText().matches("[A-Z]{3}")
                    || !text(status) || status.asText().length() > 32
                    || (captured != null && !captured.isBoolean())) return malformed();
            boolean isCaptured = captured != null ? captured.asBoolean() : "payment.captured".equals(eventType);
            return new RazorpayWebhookEnvelope(eventType, true, false, id.asText(), orderId.asText(),
                    amount.longValue(), currency.asText(), status.asText(), isCaptured);
        } catch (IOException | RuntimeException invalid) {
            return malformed();
        }
    }

    private static boolean text(JsonNode node) { return node != null && node.isTextual() && !node.asText().isBlank(); }
    private static RazorpayWebhookEnvelope malformed() {
        return new RazorpayWebhookEnvelope(null, false, true, null, null, null, null, null, null);
    }
}

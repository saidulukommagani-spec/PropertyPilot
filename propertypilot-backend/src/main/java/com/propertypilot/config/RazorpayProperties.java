package com.propertypilot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties(prefix = "propertypilot.payment.razorpay")
public class RazorpayProperties {
    private boolean enabled;
    private String keyId = "";
    private String keySecret = "";
    private String webhookSecret = "";
    private String webhookPreviousSecret = "";
    private String apiBaseUrl = "https://api.razorpay.com/v1";
    private Duration connectTimeout = Duration.ofSeconds(5);
    private Duration readTimeout = Duration.ofSeconds(10);
    private int webhookMaxBodyBytes = 262144;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getKeyId() { return keyId; }
    public void setKeyId(String keyId) { this.keyId = keyId == null ? "" : keyId.trim(); }
    public String getKeySecret() { return keySecret; }
    public void setKeySecret(String keySecret) { this.keySecret = keySecret == null ? "" : keySecret; }
    public String getWebhookSecret() { return webhookSecret; }
    public void setWebhookSecret(String webhookSecret) { this.webhookSecret = webhookSecret == null ? "" : webhookSecret; }
    public String getWebhookPreviousSecret() { return webhookPreviousSecret; }
    public void setWebhookPreviousSecret(String webhookPreviousSecret) {
        this.webhookPreviousSecret = webhookPreviousSecret == null ? "" : webhookPreviousSecret;
    }
    public String getApiBaseUrl() { return apiBaseUrl; }
    public void setApiBaseUrl(String apiBaseUrl) { this.apiBaseUrl = apiBaseUrl == null ? "" : apiBaseUrl.trim(); }
    public Duration getConnectTimeout() { return connectTimeout; }
    public void setConnectTimeout(Duration connectTimeout) { this.connectTimeout = connectTimeout; }
    public Duration getReadTimeout() { return readTimeout; }
    public void setReadTimeout(Duration readTimeout) { this.readTimeout = readTimeout; }
    public int getWebhookMaxBodyBytes() { return webhookMaxBodyBytes; }
    public void setWebhookMaxBodyBytes(int webhookMaxBodyBytes) {
        if (webhookMaxBodyBytes < 1 || webhookMaxBodyBytes > 10_485_760) {
            throw new IllegalArgumentException("Razorpay webhook body limit must be between 1 byte and 10 MiB");
        }
        this.webhookMaxBodyBytes = webhookMaxBodyBytes;
    }

    public void validateForEnabledGateway() {
        if (!enabled) return;
        if (keyId.isBlank() || keySecret.isBlank()) {
            throw new IllegalStateException("Razorpay is enabled but API credentials are not configured");
        }
        java.net.URI uri;
        try {
            uri = java.net.URI.create(apiBaseUrl);
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("Razorpay API base URL is invalid");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getUserInfo() != null || connectTimeout == null || connectTimeout.isZero()
                || connectTimeout.isNegative() || readTimeout == null || readTimeout.isZero()
                || readTimeout.isNegative()) {
            throw new IllegalStateException("Razorpay requires HTTPS and positive bounded timeouts");
        }
    }
}

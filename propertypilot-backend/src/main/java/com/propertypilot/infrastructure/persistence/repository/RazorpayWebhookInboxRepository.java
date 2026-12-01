package com.propertypilot.infrastructure.persistence.repository;

import com.propertypilot.infrastructure.persistence.entity.RazorpayWebhookInboxEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;
import java.util.UUID;

public interface RazorpayWebhookInboxRepository extends JpaRepository<RazorpayWebhookInboxEntity, UUID> {
    Optional<RazorpayWebhookInboxEntity> findByProviderAndProviderEventId(String provider, String providerEventId);
}

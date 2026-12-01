package com.propertypilot.infrastructure.persistence.repository;

import com.propertypilot.infrastructure.persistence.entity.RazorpayWebhookInboxAuditEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.UUID;

public interface RazorpayWebhookInboxAuditRepository extends JpaRepository<RazorpayWebhookInboxAuditEntity, UUID> { }

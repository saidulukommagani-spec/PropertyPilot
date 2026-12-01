package com.propertypilot.infrastructure.persistence.repository;

import com.propertypilot.infrastructure.persistence.entity.RazorpayWebhookReceiptConflictEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.UUID;

public interface RazorpayWebhookReceiptConflictRepository extends JpaRepository<RazorpayWebhookReceiptConflictEntity, UUID> { }

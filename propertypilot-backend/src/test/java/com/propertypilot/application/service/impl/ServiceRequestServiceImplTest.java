package com.propertypilot.application.service.impl;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doThrow;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.times;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import com.propertypilot.application.dto.UpdateServiceRequestRequest;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.*;

import com.propertypilot.infrastructure.persistence.entity.Property;
import java.math.BigDecimal;

import com.propertypilot.application.dto.CreateServiceRequestRequest;
import com.propertypilot.application.dto.ServiceRequestResponse;

import com.propertypilot.application.service.BillingService;
import com.propertypilot.application.service.EligibilityEngine;
import com.propertypilot.application.service.CompletionValidationService;
import com.propertypilot.security.SecurityService;

import com.propertypilot.domain.enums.BillingEntityType;
import com.propertypilot.domain.enums.InvoiceType;
import com.propertypilot.domain.enums.ServiceRequestStatus;

import com.propertypilot.infrastructure.persistence.entity.AgentAssignmentEntity;
import com.propertypilot.infrastructure.persistence.entity.AgentEntity;
import com.propertypilot.infrastructure.persistence.entity.CustomerEntity;

import com.propertypilot.infrastructure.persistence.entity.ServiceEntity;
import com.propertypilot.infrastructure.persistence.entity.ServiceRequestEntity;
import com.propertypilot.infrastructure.persistence.entity.ServiceAssignmentEntity;
import com.propertypilot.infrastructure.persistence.entity.VisitEntity;
import com.propertypilot.infrastructure.persistence.entity.PricingEstimateEntity;
import com.propertypilot.infrastructure.persistence.entity.LeadEntity;

import com.propertypilot.infrastructure.persistence.repository.AgentAssignmentRepository;
import com.propertypilot.infrastructure.persistence.repository.AgentRepository;
import com.propertypilot.infrastructure.persistence.repository.ServiceRequestRepository;
import com.propertypilot.infrastructure.persistence.repository.ServiceRequestStatusHistoryRepository;
import com.propertypilot.infrastructure.persistence.repository.ServiceAssignmentRepository;
import com.propertypilot.infrastructure.persistence.repository.PricingEstimateRepository;
import com.propertypilot.infrastructure.persistence.repository.LeadRepository;
import com.propertypilot.infrastructure.persistence.repository.LeadActivityRepository;
import com.propertypilot.infrastructure.persistence.repository.ServiceSlaPolicyRepository;
import com.propertypilot.infrastructure.persistence.repository.VisitRepository;
import com.propertypilot.infrastructure.persistence.repository.PaymentRepository;
import com.propertypilot.infrastructure.persistence.repository.InvoiceRepository;
import com.propertypilot.infrastructure.persistence.repository.UserRepository;
import com.propertypilot.web.exception.BusinessException;
import com.propertypilot.web.exception.ResourceNotFoundException;
import org.springframework.security.access.AccessDeniedException;

import java.util.Optional;
import java.util.List;
import java.util.UUID;


    
    @ExtendWith(MockitoExtension.class)
class ServiceRequestServiceImplTest {

    @Mock
    private ServiceRequestRepository serviceRequestRepository;

    @Mock
    private ServiceRequestStatusHistoryRepository statusHistoryRepository;

    @Mock
    private PricingEstimateRepository pricingEstimateRepository;

    @Mock
    private EligibilityEngine eligibilityEngine;

    @Mock
    private AgentRepository agentRepository;

    @Mock
    private AgentAssignmentRepository agentAssignmentRepository;

    @Mock
    private BillingService billingService;

    @Mock
    private CompletionValidationService completionValidationService;

    @Mock
    private LeadRepository leadRepository;

    @Mock
    private LeadActivityRepository leadActivityRepository;

    @Mock
    private ServiceSlaPolicyRepository slaPolicyRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private SecurityService securityService;

    @Mock
    private VisitRepository visitRepository;

    @Mock
    private PaymentRepository paymentRepository;

    @Mock
    private InvoiceRepository invoiceRepository;

    @Mock
    private ServiceAssignmentRepository serviceAssignmentRepository;

    @InjectMocks
    private ServiceRequestServiceImpl service;

    @Test
    void getRequestsForCurrentAgentReturnsEmptyForAgentWithoutAssignments() {
        UUID userId = UUID.randomUUID();
        AgentEntity agent = new AgentEntity();
        agent.setAgentId(UUID.randomUUID());
        when(securityService.hasRole("AGENT")).thenReturn(true);
        when(securityService.getCurrentUserId()).thenReturn(userId);
        when(agentRepository.findByUser_UserIdAndStatus(userId, "ACTIVE")).thenReturn(Optional.of(agent));
        when(agentAssignmentRepository.findByAgent_AgentId(agent.getAgentId())).thenReturn(List.of());

        assertThat(service.getRequestsForCurrentAgent()).isEmpty();
    }

    private CustomerEntity customer() {
    CustomerEntity customer = new CustomerEntity();
    customer.setCustomerId(UUID.randomUUID());
    return customer;
}

private Property property() {
    Property property = new Property();
    property.setPropertyId(UUID.randomUUID());
    return property;
}

private ServiceEntity serviceEntity() {
    ServiceEntity service = new ServiceEntity();
    service.setServiceId(UUID.randomUUID());
    return service;
}

private ServiceRequestEntity requestEntity() {

    ServiceRequestEntity entity =
            new ServiceRequestEntity();

    entity.setServiceRequestId(
            UUID.randomUUID());

    entity.setStatus(
            ServiceRequestStatus.NEW.name());

    entity.setCustomer(
            customer());

    entity.setProperty(
            property());

    entity.setService(
            serviceEntity());

    entity.setAmount(
            new BigDecimal("500"));

    return entity;
}

private AgentEntity agent() {

    AgentEntity agent =
            new AgentEntity();

    agent.setAgentId(
            UUID.randomUUID());

    agent.setStatus(
            "ACTIVE");

    return agent;
}

private AgentAssignmentEntity assignment() {

    AgentAssignmentEntity assignment =
            new AgentAssignmentEntity();

    assignment.setAssignmentId(
            UUID.randomUUID());

    assignment.setAssignmentStatus(
            "ASSIGNED");

    return assignment;
}

private PricingEstimateEntity acceptedQuote() {
    CustomerEntity customer = customer();
    Property property = property();
    property.setCustomer(customer);
    ServiceEntity catalogService = serviceEntity();
    catalogService.setServiceCode("PROPERTY_INSPECTION");
    catalogService.setServiceName("Property inspection");
    catalogService.setActiveFlag(true);
    catalogService.setBillable(true);
    catalogService.setAdvancePaymentPercentage(new BigDecimal("30.00"));
    PricingEstimateEntity quote = new PricingEstimateEntity();
    quote.setPricingEstimateId(UUID.randomUUID());
    quote.setCustomer(customer);
    quote.setProperty(property);
    quote.setService(catalogService);
    quote.setStatus("ACCEPTED");
    quote.setAcceptedAt(java.time.OffsetDateTime.now().minusMinutes(1));
    quote.setExpiresAt(java.time.OffsetDateTime.now().plusMinutes(15));
    quote.setTotalAmount(new BigDecimal("1250.75"));
    quote.setAdvancePaymentPercentage(new BigDecimal("30.00"));
    quote.setRequiredAdvanceAmount(new BigDecimal("375.23"));
    return quote;
}

@Test
void createRequest_createsPaymentPendingRequestAndFullValueAdvanceInvoice() {
    PricingEstimateEntity quote = acceptedQuote();
    CreateServiceRequestRequest request = new CreateServiceRequestRequest();
    request.setQuoteId(quote.getPricingEstimateId());
    request.setPriority("HIGH");
    request.setDescription("Please inspect the property");
    when(pricingEstimateRepository.findByIdForUpdate(quote.getPricingEstimateId()))
            .thenReturn(Optional.of(quote));
    when(serviceRequestRepository.saveAndFlush(any())).thenAnswer(invocation -> {
        ServiceRequestEntity entity = invocation.getArgument(0);
        entity.setServiceRequestId(UUID.randomUUID());
        return entity;
    });

    ServiceRequestResponse response = service.createRequest(request);

    assertThat(response.getQuoteId()).isEqualTo(quote.getPricingEstimateId());
    assertThat(response.getCustomerId()).isEqualTo(quote.getCustomer().getCustomerId());
    assertThat(response.getPropertyId()).isEqualTo(quote.getProperty().getPropertyId());
    assertThat(response.getServiceId()).isEqualTo(quote.getService().getServiceId());
    assertThat(response.getAmount()).isEqualByComparingTo("1250.75");
    assertThat(response.getStatus()).isEqualTo(ServiceRequestStatus.PENDING_PAYMENT.name());
    assertThat(response.getRequestType()).isEqualTo("PROPERTY_INSPECTION");
    verify(serviceRequestRepository).saveAndFlush(any(ServiceRequestEntity.class));
    verify(eligibilityEngine).validateEligibility(quote.getService().getServiceId(), quote.getProperty().getPropertyId());
    verify(statusHistoryRepository).save(any());
    verify(billingService).createInvoiceForAcceptedServiceRequest(any(ServiceRequestEntity.class));
}

@Test
void verifiedAdvanceSettlementMovesPersistedRequestToAssignmentQueueWithoutUserActor() {
    PricingEstimateEntity quote = acceptedQuote();
    ServiceRequestEntity request = requestEntity();
    request.setServiceRequestId(UUID.randomUUID());
    request.setStatus(ServiceRequestStatus.PENDING_PAYMENT.name());
    request.setPricingEstimate(quote);
    var invoice = new com.propertypilot.infrastructure.persistence.entity.InvoiceEntity();
    invoice.setInvoiceId(UUID.randomUUID());
    invoice.setCurrencyCode("INR");
    when(serviceRequestRepository.findByIdForUpdate(request.getServiceRequestId())).thenReturn(Optional.of(request));
    when(invoiceRepository.findByEntityTypeAndEntityId(BillingEntityType.SERVICE_REQUEST,
            request.getServiceRequestId())).thenReturn(List.of(invoice));
    when(paymentRepository.sumVerifiedSettledAmountByInvoiceAndCurrency(invoice.getInvoiceId(),
            com.propertypilot.domain.enums.PaymentStatus.SUCCESS, "INR")).thenReturn(new BigDecimal("375.23"));
    when(serviceRequestRepository.save(request)).thenReturn(request);

    service.advancePaymentSettled(request.getServiceRequestId());

    assertThat(request.getStatus()).isEqualTo(ServiceRequestStatus.PENDING_ASSIGNMENT.name());
    org.mockito.ArgumentCaptor<com.propertypilot.infrastructure.persistence.entity.ServiceRequestStatusHistoryEntity> history =
            org.mockito.ArgumentCaptor.forClass(
                    com.propertypilot.infrastructure.persistence.entity.ServiceRequestStatusHistoryEntity.class);
    verify(statusHistoryRepository).save(history.capture());
    assertThat(history.getValue().getPreviousStatus()).isEqualTo(ServiceRequestStatus.PENDING_PAYMENT.name());
    assertThat(history.getValue().getNewStatus()).isEqualTo(ServiceRequestStatus.PENDING_ASSIGNMENT.name());
    assertThat(history.getValue().getCreatedBy()).isNull();
    verify(securityService, never()).getCurrentUserId();
}

@Test
void createRequest_capturesTheActiveSlaDeadlineAtRequestCreation() {
    PricingEstimateEntity quote = acceptedQuote();
    var policy = new com.propertypilot.infrastructure.persistence.entity.ServiceSlaPolicyEntity();
    UUID policyId = UUID.randomUUID();
    policy.setSlaPolicyId(policyId);
    policy.setCompletionMinutes(90);
    when(pricingEstimateRepository.findByIdForUpdate(quote.getPricingEstimateId())).thenReturn(Optional.of(quote));
    when(slaPolicyRepository.findByService_ServiceIdAndStatusIgnoreCaseOrderByCreatedAtDesc(
            quote.getService().getServiceId(), "ACTIVE")).thenReturn(List.of(policy));
    when(serviceRequestRepository.saveAndFlush(any())).thenAnswer(invocation -> {
        ServiceRequestEntity entity = invocation.getArgument(0);
        entity.setServiceRequestId(UUID.randomUUID());
        return entity;
    });

    CreateServiceRequestRequest request = new CreateServiceRequestRequest();
    request.setQuoteId(quote.getPricingEstimateId());
    request.setPriority("MEDIUM");
    request.setDescription("Please inspect the property");
    ServiceRequestResponse response = service.createRequest(request);

    assertThat(response.getSlaDueAt()).isNotNull();
    assertThat(response.getSlaStatus()).isEqualTo("ON_TRACK");
    assertThat(java.time.Duration.between(java.time.Instant.now().plusSeconds(90 * 60), response.getSlaDueAt()).abs().toSeconds())
            .isLessThan(5);
    org.mockito.ArgumentCaptor<ServiceRequestEntity> saved = org.mockito.ArgumentCaptor.forClass(ServiceRequestEntity.class);
    verify(serviceRequestRepository).saveAndFlush(saved.capture());
    assertThat(saved.getValue().isSlaSnapshotCaptured()).isTrue();
    assertThat(saved.getValue().getSlaPolicyIdSnapshot()).isEqualTo(policyId);

    when(serviceRequestRepository.findById(response.getServiceRequestId())).thenReturn(Optional.of(saved.getValue()));
    ServiceRequestResponse reloaded = service.getRequest(response.getServiceRequestId());
    assertThat(reloaded.getSlaDueAt()).isEqualTo(response.getSlaDueAt());
    verify(slaPolicyRepository).findByService_ServiceIdAndStatusIgnoreCaseOrderByCreatedAtDesc(
            quote.getService().getServiceId(), "ACTIVE");
}

@Test
void createRequest_withLeadPersistsLinkAndAddsLeadAuditActivity() {
    PricingEstimateEntity quote = acceptedQuote();
    LeadEntity lead = new LeadEntity();
    UUID leadId = UUID.randomUUID();
    lead.setLeadId(leadId);
    lead.setCustomer(quote.getCustomer());
    lead.setNotes("Need title verification");
    lead.setSource("CUSTOMER");
    lead.setStatus(com.propertypilot.domain.enums.LeadStatus.NEW);
    lead.setPropertyType("Apartment");
    lead.setLocation("Pune");
    CreateServiceRequestRequest request = new CreateServiceRequestRequest();
    request.setQuoteId(quote.getPricingEstimateId());
    request.setLeadId(leadId);
    request.setPriority("HIGH");
    request.setDescription("Please inspect the property");
    when(pricingEstimateRepository.findByIdForUpdate(quote.getPricingEstimateId())).thenReturn(Optional.of(quote));
    when(leadRepository.findByLeadId(leadId)).thenReturn(Optional.of(lead));
    when(serviceRequestRepository.saveAndFlush(any())).thenAnswer(invocation -> {
        ServiceRequestEntity entity = invocation.getArgument(0);
        entity.setServiceRequestId(UUID.randomUUID());
        return entity;
    });

    ServiceRequestResponse response = service.createRequest(request);

    assertThat(response.getLeadId()).isEqualTo(leadId);
    verify(leadActivityRepository).save(any());
}

@Test
void createRequest_rejectsQuoteThatIsNotAccepted() {
    PricingEstimateEntity quote = acceptedQuote();
    quote.setStatus("ACTIVE");
    CreateServiceRequestRequest request = new CreateServiceRequestRequest();
    request.setQuoteId(quote.getPricingEstimateId());
    when(pricingEstimateRepository.findByIdForUpdate(quote.getPricingEstimateId()))
            .thenReturn(Optional.of(quote));

    assertThatThrownBy(() -> service.createRequest(request))
            .isInstanceOf(BusinessException.class)
            .hasMessageContaining("accepted quote");
    verify(serviceRequestRepository, never()).saveAndFlush(any());
}

@Test
void createRequestReturnsExistingRequestForIdempotentRetry() {
    PricingEstimateEntity quote = acceptedQuote();
    ServiceRequestEntity existing = new ServiceRequestEntity();
    UUID requestId = UUID.randomUUID();
    existing.setServiceRequestId(requestId);
    existing.setPricingEstimate(quote);
    existing.setCustomer(quote.getCustomer());
    existing.setProperty(quote.getProperty());
    existing.setService(quote.getService());
    existing.setRequestType("PROPERTY_INSPECTION");
    existing.setPriority("MEDIUM");
    existing.setStatus("NEW");
    existing.setAmount(quote.getTotalAmount());
    CreateServiceRequestRequest request = new CreateServiceRequestRequest();
    request.setQuoteId(quote.getPricingEstimateId());
    when(pricingEstimateRepository.findByIdForUpdate(quote.getPricingEstimateId()))
            .thenReturn(Optional.of(quote));
    when(serviceRequestRepository.findByPricingEstimate_PricingEstimateId(quote.getPricingEstimateId()))
            .thenReturn(Optional.of(existing));

    ServiceRequestResponse response = service.createRequest(request);

    assertThat(response.getServiceRequestId()).isEqualTo(requestId);
    assertThat(response.getQuoteId()).isEqualTo(quote.getPricingEstimateId());
    verify(serviceRequestRepository, never()).saveAndFlush(any());
}

@Test
void createRequest_rejectsSelectionThatDoesNotMatchAcceptedQuote() {
    PricingEstimateEntity quote = acceptedQuote();
    quote.getService().setCategory("INSPECTION");
    CreateServiceRequestRequest request = new CreateServiceRequestRequest();
    request.setQuoteId(quote.getPricingEstimateId());
    request.setPropertyId(quote.getProperty().getPropertyId());
    request.setServiceId(UUID.randomUUID());
    request.setServiceType("INSPECTION");
    when(pricingEstimateRepository.findByIdForUpdate(quote.getPricingEstimateId())).thenReturn(Optional.of(quote));

    assertThatThrownBy(() -> service.createRequest(request))
            .isInstanceOf(BusinessException.class)
            .hasMessageContaining("does not match the selected property and service");
    verify(serviceRequestRepository, never()).saveAndFlush(any());
    verifyNoInteractions(eligibilityEngine);
}

@Test
void createRequest_rejectsServiceDeactivatedAfterQuoteAcceptance() {
    PricingEstimateEntity quote = acceptedQuote();
    quote.getService().setActiveFlag(false);
    CreateServiceRequestRequest request = new CreateServiceRequestRequest();
    request.setQuoteId(quote.getPricingEstimateId());
    when(pricingEstimateRepository.findByIdForUpdate(quote.getPricingEstimateId())).thenReturn(Optional.of(quote));

    assertThatThrownBy(() -> service.createRequest(request))
            .isInstanceOf(BusinessException.class)
            .hasMessageContaining("service is inactive");
    verify(serviceRequestRepository, never()).saveAndFlush(any());
    verifyNoInteractions(eligibilityEngine);
}


@Test
void getRequest_success() {

    ServiceRequestEntity entity =
            requestEntity();

    when(serviceRequestRepository.findById(
            entity.getServiceRequestId()))
            .thenReturn(Optional.of(entity));

    ServiceRequestResponse response =
            service.getRequest(
                    entity.getServiceRequestId());

    assertThat(response)
            .isNotNull();

    assertThat(response.getServiceRequestId())
            .isEqualTo(
                    entity.getServiceRequestId());
}

@Test
void getRequest_notFound() {

    UUID id =
            UUID.randomUUID();

    when(serviceRequestRepository.findById(id))
            .thenReturn(Optional.empty());

    assertThatThrownBy(() ->
            service.getRequest(id))
            .isInstanceOf(
                    ResourceNotFoundException.class)
            .hasMessage(
                    "Service request not found");
}

@Test
void getCustomerRequests_success() {

    UUID customerId =
            UUID.randomUUID();

    ServiceRequestEntity entity =
            requestEntity();

    when(serviceRequestRepository
            .findByCustomerWithProperty(customerId))
            .thenReturn(
                    java.util.List.of(entity));

    var responses =
            service.getCustomerRequests(customerId);

    assertThat(responses)
            .hasSize(1);

    assertThat(responses.get(0)
            .getServiceRequestId())
            .isEqualTo(
                    entity.getServiceRequestId());
}

@Test
void updateRequest_success() {

    ServiceRequestEntity entity =
            requestEntity();

    when(serviceRequestRepository.findByIdForUpdate(
            entity.getServiceRequestId()))
            .thenReturn(Optional.of(entity));

    when(serviceRequestRepository.save(any()))
            .thenAnswer(i -> i.getArgument(0));

    UpdateServiceRequestRequest request =
            new UpdateServiceRequestRequest();

    request.setPriority("HIGH");
    request.setDescription("Updated service details");

    ServiceRequestResponse response =
            service.updateRequest(
                    entity.getServiceRequestId(),
                    request);

    assertThat(response.getPriority()).isEqualTo("HIGH");
    assertThat(response.getDescription()).isEqualTo("Updated service details");
    verify(serviceRequestRepository).findByIdForUpdate(entity.getServiceRequestId());
}

@Test
void updateRequest_rejectsWorkflowChangesOutsideWorkflowActions() {
    ServiceRequestEntity entity = requestEntity();
    UpdateServiceRequestRequest request = new UpdateServiceRequestRequest();
    request.setAssignedTo(UUID.randomUUID());

    assertThatThrownBy(() -> service.updateRequest(entity.getServiceRequestId(), request))
            .isInstanceOf(BusinessException.class)
            .hasMessageContaining("Use the service request workflow actions");

    verify(serviceRequestRepository, never()).save(any());
    verify(serviceRequestRepository, never()).findByIdForUpdate(any());
}

@Test
void updateRequest_notFound() {

    UUID id =
            UUID.randomUUID();

    when(serviceRequestRepository.findByIdForUpdate(id))
            .thenReturn(Optional.empty());

    assertThatThrownBy(() ->
            service.updateRequest(
                    id,
                    new UpdateServiceRequestRequest()))
            .isInstanceOf(
                    ResourceNotFoundException.class)
            .hasMessage(
                    "Service request not found");
}

@Test
void assignRequest_success() {

    ServiceRequestEntity entity =
            requestEntity();

    UUID assignedTo =
            UUID.randomUUID();

    UUID assignedBy =
            UUID.randomUUID();

    AgentEntity agent = agent();
    UUID actorId = UUID.randomUUID();

    when(serviceRequestRepository.findByIdForUpdate(
            entity.getServiceRequestId()))
            .thenReturn(Optional.of(entity));

    when(serviceRequestRepository.save(any()))
            .thenAnswer(i -> i.getArgument(0));
    when(agentRepository.findByAgentIdAndStatus(assignedTo, "ACTIVE"))
            .thenReturn(Optional.of(agent));
    when(agentAssignmentRepository.findByServiceRequest_ServiceRequestIdAndAssignmentStatusIn(
            entity.getServiceRequestId(), List.of("ASSIGNED", "ACCEPTED", "IN_PROGRESS")))
            .thenReturn(Optional.empty());
    when(agentAssignmentRepository.save(any())).thenAnswer(i -> i.getArgument(0));
    when(securityService.getCurrentUserId()).thenReturn(actorId);

    ServiceRequestResponse response =
            service.assignRequest(
                    entity.getServiceRequestId(),
                    assignedTo,
                    assignedBy,
                    "Assigned");

    assertThat(response.getStatus())
            .isEqualTo(
                    ServiceRequestStatus.ASSIGNED.name());

    assertThat(entity.getAssignedTo()).isEqualTo(agent.getAgentId());
    assertThat(entity.getAssignedBy()).isEqualTo(actorId);
    verify(agentAssignmentRepository).save(argThat(assignment ->
            assignment.getServiceRequest() == entity
                    && assignment.getAgent() == agent
                    && "ASSIGNED".equals(assignment.getAssignmentStatus())
                    && "Assigned".equals(assignment.getAssignmentNotes())
                    && actorId.equals(assignment.getCreatedBy())));

    verify(statusHistoryRepository)
            .save(any());
}

@Test
void adminAssignmentRequiresPendingAssignmentAndWritesCanonicalAssignment() {
    ServiceRequestEntity request = requestEntity();
    request.setStatus(ServiceRequestStatus.PENDING_ASSIGNMENT.name());
    AgentEntity agent = agent();
    UUID userId = UUID.randomUUID();
    when(serviceRequestRepository.findByIdForUpdate(request.getServiceRequestId()))
            .thenReturn(Optional.of(request));
    when(agentRepository.findByUser_UserIdAndStatus(userId, "ACTIVE"))
            .thenReturn(Optional.of(agent));
    when(agentAssignmentRepository.findByServiceRequest_ServiceRequestIdAndAssignmentStatusIn(
            request.getServiceRequestId(), List.of("ASSIGNED", "ACCEPTED", "IN_PROGRESS")))
            .thenReturn(Optional.empty());
    when(agentAssignmentRepository.save(any())).thenAnswer(i -> i.getArgument(0));
    when(serviceRequestRepository.save(any())).thenAnswer(i -> i.getArgument(0));
    when(securityService.getCurrentUserId()).thenReturn(UUID.randomUUID());

    ServiceRequestResponse response = service.assignAgentForAdmin(request.getServiceRequestId(), userId);

    assertThat(response.getStatus()).isEqualTo("ASSIGNED");
    assertThat(request.getAssignedTo()).isEqualTo(agent.getAgentId());
    verify(securityService).validateAdminAccess();
    verify(agentAssignmentRepository).save(argThat(assignment ->
            assignment.getAgent() == agent && "ASSIGNED".equals(assignment.getAssignmentStatus())
                    && "Assigned by admin".equals(assignment.getAssignmentNotes())));
    verify(statusHistoryRepository).save(argThat(history ->
            "PENDING_ASSIGNMENT".equals(history.getPreviousStatus())
                    && "ASSIGNED".equals(history.getNewStatus())));
}

@Test
void adminAssignmentRejectsOtherStatusesBeforeAnyWrite() {
    ServiceRequestEntity request = requestEntity();
    when(serviceRequestRepository.findByIdForUpdate(request.getServiceRequestId()))
            .thenReturn(Optional.of(request));

    assertThatThrownBy(() -> service.assignAgentForAdmin(request.getServiceRequestId(), UUID.randomUUID()))
            .isInstanceOf(BusinessException.class)
            .hasMessageContaining("status NEW");

    verify(agentAssignmentRepository, never()).save(any());
    verify(agentAssignmentRepository, never()).saveAndFlush(any());
    verify(serviceRequestRepository, never()).save(any());
    verify(statusHistoryRepository, never()).save(any());
}

@Test
void adminAssignmentRejectsReassignmentFromAssignedState() {
    ServiceRequestEntity request = requestEntity();
    request.setStatus(ServiceRequestStatus.ASSIGNED.name());
    when(serviceRequestRepository.findByIdForUpdate(request.getServiceRequestId()))
            .thenReturn(Optional.of(request));

    assertThatThrownBy(() -> service.assignAgentForAdmin(request.getServiceRequestId(), UUID.randomUUID()))
            .isInstanceOf(BusinessException.class)
            .hasMessageContaining("status ASSIGNED");

    verify(agentAssignmentRepository, never()).save(any());
    verify(serviceRequestRepository, never()).save(any());
    verify(statusHistoryRepository, never()).save(any());
}

@Test
void assignmentRejectsQuoteBackedBillableRequestWithoutVerifiedAdvance() {
    ServiceRequestEntity request = requestEntity();
    PricingEstimateEntity quote = acceptedQuote();
    quote.setRequiredAdvanceAmount(new BigDecimal("375.23"));
    request.setPricingEstimate(quote);
    request.setService(quote.getService());
    request.setStatus(ServiceRequestStatus.PENDING_ASSIGNMENT.name());
    var invoice = new com.propertypilot.infrastructure.persistence.entity.InvoiceEntity();
    invoice.setInvoiceId(UUID.randomUUID());
    invoice.setCurrencyCode("INR");
    when(serviceRequestRepository.findByIdForUpdate(request.getServiceRequestId())).thenReturn(Optional.of(request));
    when(invoiceRepository.findByEntityTypeAndEntityId(BillingEntityType.SERVICE_REQUEST,
            request.getServiceRequestId())).thenReturn(List.of(invoice));
    when(paymentRepository.sumVerifiedSettledAmountByInvoiceAndCurrency(invoice.getInvoiceId(),
            com.propertypilot.domain.enums.PaymentStatus.SUCCESS, "INR")).thenReturn(BigDecimal.ZERO);

    assertThatThrownBy(() -> service.assignAgentWithNotes(request.getServiceRequestId(), UUID.randomUUID(), "Assign"))
            .isInstanceOf(BusinessException.class)
            .hasMessageContaining("must settle before assignment");

    verify(agentRepository, never()).findByAgentIdAndStatus(any(), any());
    verify(agentAssignmentRepository, never()).save(any());
    verify(serviceRequestRepository, never()).save(any());
}

@Test
void legacyAssignmentRejectsReassignmentWithoutPartialChanges() {
    ServiceRequestEntity request = requestEntity();
    request.setStatus(ServiceRequestStatus.ASSIGNED.name());
    when(serviceRequestRepository.findByIdForUpdate(request.getServiceRequestId()))
            .thenReturn(Optional.of(request));

    assertThatThrownBy(() -> service.assignRequest(request.getServiceRequestId(), UUID.randomUUID(),
            UUID.randomUUID(), "Legacy reassign"))
            .isInstanceOf(BusinessException.class)
            .hasMessageContaining("status ASSIGNED");

    verify(agentRepository, never()).findByAgentIdAndStatus(any(), any());
    verify(agentAssignmentRepository, never()).save(any());
    verify(serviceRequestRepository, never()).save(any());
    verify(statusHistoryRepository, never()).save(any());
}

@Test
void legacyAssignmentRetainsOperationsAuthorization() {
    ServiceRequestEntity request = requestEntity();
    when(serviceRequestRepository.findByIdForUpdate(request.getServiceRequestId()))
            .thenReturn(Optional.of(request));
    doThrow(new AccessDeniedException("Operations access required"))
            .when(securityService).validateOperationsAccess();

    assertThatThrownBy(() -> service.assignRequest(request.getServiceRequestId(), UUID.randomUUID(),
            UUID.randomUUID(), "Assignment"))
            .isInstanceOf(AccessDeniedException.class);

    verify(agentRepository, never()).findByAgentIdAndStatus(any(), any());
    verify(agentAssignmentRepository, never()).save(any());
    verify(serviceRequestRepository, never()).save(any());
    verify(statusHistoryRepository, never()).save(any());
}

@Test
void standardAssignmentRejectsInProgressWithoutReassignmentWrites() {
    ServiceRequestEntity request = requestEntity();
    request.setStatus(ServiceRequestStatus.IN_PROGRESS.name());
    when(serviceRequestRepository.findByIdForUpdate(request.getServiceRequestId()))
            .thenReturn(Optional.of(request));

    assertThatThrownBy(() -> service.assignAgent(request.getServiceRequestId(), UUID.randomUUID()))
            .isInstanceOf(BusinessException.class)
            .hasMessageContaining("status IN_PROGRESS");

    verify(agentAssignmentRepository, never()).save(any());
    verify(agentAssignmentRepository, never()).saveAndFlush(any());
    verify(serviceRequestRepository, never()).save(any());
    verify(statusHistoryRepository, never()).save(any());
}

@Test
void assignRequest_notFound() {

    UUID id =
            UUID.randomUUID();

    when(serviceRequestRepository.findByIdForUpdate(id))
            .thenReturn(Optional.empty());

    assertThatThrownBy(() ->
            service.assignRequest(
                    id,
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    "Assign"))
            .isInstanceOf(
                    ResourceNotFoundException.class)
            .hasMessage(
                    "Service request not found");
}

@Test
void assignAgent_success() {

    ServiceRequestEntity request =
            requestEntity();

    AgentEntity agent =
            agent();

    when(serviceRequestRepository.findByIdForUpdate(
            request.getServiceRequestId()))
            .thenReturn(Optional.of(request));

    when(agentRepository.findByAgentIdAndStatus(
            agent.getAgentId(),
            "ACTIVE"))
            .thenReturn(Optional.of(agent));

    when(agentAssignmentRepository
            .findByServiceRequest_ServiceRequestIdAndAssignmentStatusIn(
                    eq(request.getServiceRequestId()),
                    any()))
            .thenReturn(Optional.empty());

    when(agentAssignmentRepository.save(any()))
            .thenAnswer(i -> i.getArgument(0));

    when(serviceRequestRepository.save(any()))
            .thenAnswer(i -> i.getArgument(0));

    ServiceRequestResponse response =
            service.assignAgent(
                    request.getServiceRequestId(),
                    agent.getAgentId());

    assertThat(response.getStatus())
            .isEqualTo(
                    ServiceRequestStatus.ASSIGNED.name());
}

@Test
void assignAgent_agentNotFound() {

    ServiceRequestEntity request =
            requestEntity();

    when(serviceRequestRepository.findByIdForUpdate(
            request.getServiceRequestId()))
            .thenReturn(Optional.of(request));

    when(agentRepository.findByAgentIdAndStatus(
            any(),
            eq("ACTIVE")))
            .thenReturn(Optional.empty());

    assertThatThrownBy(() ->
            service.assignAgent(
                    request.getServiceRequestId(),
                    UUID.randomUUID()))
            .isInstanceOf(
                    ResourceNotFoundException.class)
            .hasMessage(
                    "Active agent not found");
}

@Test
void assignAgent_existingAssignment() {

    ServiceRequestEntity request =
            requestEntity();

    AgentEntity agent =
            agent();

    AgentAssignmentEntity assignment =
            assignment();

    when(serviceRequestRepository.findByIdForUpdate(
            request.getServiceRequestId()))
            .thenReturn(Optional.of(request));

    when(agentRepository.findByAgentIdAndStatus(
            agent.getAgentId(),
            "ACTIVE"))
            .thenReturn(Optional.of(agent));

    when(agentAssignmentRepository
            .findByServiceRequest_ServiceRequestIdAndAssignmentStatusIn(
                    eq(request.getServiceRequestId()),
                    any()))
            .thenReturn(Optional.of(assignment));

    assertThatThrownBy(() ->
            service.assignAgent(
                    request.getServiceRequestId(),
                    agent.getAgentId()))
            .isInstanceOf(
                    IllegalStateException.class);
}

@Test
void rejectAssignment_returnsRequestToPendingQueueAndRecordsHistory() {
    ServiceRequestEntity request = requestEntity();
    request.setStatus(ServiceRequestStatus.ASSIGNED.name());
    request.setAssignedTo(UUID.randomUUID());
    AgentAssignmentEntity activeAssignment = assignment();
    when(serviceRequestRepository.findByIdForUpdate(request.getServiceRequestId())).thenReturn(Optional.of(request));
    when(agentAssignmentRepository.findByServiceRequest_ServiceRequestIdAndAssignmentStatus(
            request.getServiceRequestId(), "ASSIGNED")).thenReturn(Optional.of(activeAssignment));
    when(serviceRequestRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    ServiceRequestResponse response = service.rejectAssignment(request.getServiceRequestId(), "Agent unavailable");

    assertThat(response.getStatus()).isEqualTo(ServiceRequestStatus.PENDING_ASSIGNMENT.name());
    assertThat(request.getAssignedTo()).isNull();
    assertThat(activeAssignment.getAssignmentStatus()).isEqualTo("REJECTED");
    verify(statusHistoryRepository).save(any());
}

@Test
void acceptRequest_success() {

    ServiceRequestEntity request =
            requestEntity();

    request.setStatus(
            ServiceRequestStatus.ASSIGNED.name());

    AgentAssignmentEntity assignment =
            assignment();

    when(serviceRequestRepository.findByIdForUpdate(
            request.getServiceRequestId()))
            .thenReturn(Optional.of(request));

    when(agentAssignmentRepository
            .findByServiceRequest_ServiceRequestIdAndAssignmentStatus(
                    request.getServiceRequestId(),
                    "ASSIGNED"))
            .thenReturn(Optional.of(assignment));

    when(serviceRequestRepository.save(any()))
            .thenAnswer(i -> i.getArgument(0));

    ServiceRequestResponse response =
            service.acceptRequest(
                    request.getServiceRequestId(),
                    "Accepted");

    assertThat(response.getStatus())
            .isEqualTo(
                    ServiceRequestStatus.ACCEPTED.name());
}

@Test
void acceptRequest_assignmentNotFound() {

    ServiceRequestEntity request =
            requestEntity();

    request.setStatus(
            ServiceRequestStatus.ASSIGNED.name());

    when(serviceRequestRepository.findByIdForUpdate(
            request.getServiceRequestId()))
            .thenReturn(Optional.of(request));

    when(agentAssignmentRepository
            .findByServiceRequest_ServiceRequestIdAndAssignmentStatus(
                    request.getServiceRequestId(),
                    "ASSIGNED"))
            .thenReturn(Optional.empty());

    assertThatThrownBy(() ->
            service.acceptRequest(
                    request.getServiceRequestId(),
                    "Accepted"))
            .isInstanceOf(
                    ResourceNotFoundException.class);
}

@Test
void startRequest_success() {

    ServiceRequestEntity request =
            requestEntity();

    request.setStatus(
            ServiceRequestStatus.ACCEPTED.name());

    AgentAssignmentEntity assignment =
            assignment();

    assignment.setAssignmentStatus(
            "ACCEPTED");

    when(serviceRequestRepository.findByIdForUpdate(
            request.getServiceRequestId()))
            .thenReturn(Optional.of(request));

    when(agentAssignmentRepository
            .findByServiceRequest_ServiceRequestIdAndAssignmentStatus(
                    request.getServiceRequestId(),
                    "ACCEPTED"))
            .thenReturn(Optional.of(assignment));

    when(serviceRequestRepository.save(any()))
            .thenAnswer(i -> i.getArgument(0));

    ServiceRequestResponse response =
            service.startRequest(
                    request.getServiceRequestId(),
                    "Started");

    assertThat(response.getStatus())
            .isEqualTo(
                    ServiceRequestStatus.IN_PROGRESS.name());
}

@Test
void startRequest_assignmentNotFound() {

    ServiceRequestEntity request =
            requestEntity();

    request.setStatus(
            ServiceRequestStatus.ACCEPTED.name());

    when(serviceRequestRepository.findByIdForUpdate(
            request.getServiceRequestId()))
            .thenReturn(Optional.of(request));

    when(agentAssignmentRepository
            .findByServiceRequest_ServiceRequestIdAndAssignmentStatus(
                    request.getServiceRequestId(),
                    "ACCEPTED"))
            .thenReturn(Optional.empty());

    assertThatThrownBy(() ->
            service.startRequest(
                    request.getServiceRequestId(),
                    "Start"))
            .isInstanceOf(
                    ResourceNotFoundException.class);
}

@Test
void completeRequest_success() {

    ServiceRequestEntity request =
            requestEntity();

    request.setStatus(
            ServiceRequestStatus.IN_PROGRESS.name());

    AgentAssignmentEntity activeAssignment = assignment();

    when(serviceRequestRepository.findByIdForUpdate(
            request.getServiceRequestId()))
            .thenReturn(Optional.of(request));

    when(agentAssignmentRepository
            .findByServiceRequest_ServiceRequestIdAndAssignmentStatus(
                    request.getServiceRequestId(), "IN_PROGRESS"))
            .thenReturn(Optional.of(activeAssignment));

    when(serviceRequestRepository.save(any()))
            .thenAnswer(i -> i.getArgument(0));

    ServiceRequestResponse response =
            service.completeRequest(
                    request.getServiceRequestId(),
                    "Completed");

    assertThat(response.getStatus())
            .isEqualTo(
                    ServiceRequestStatus.COMPLETED.name());

    assertThat(response.getCompletedAt())
            .isNotNull();
    verify(serviceRequestRepository).findByIdForUpdate(request.getServiceRequestId());
    verify(securityService).validateAssignmentAccess(activeAssignment);
    verify(securityService, never()).validateOperationsAccess();
}

@Test
void completeRequestAfterAdminReview_runsValidatedCompletionAndBillableEffects() {
    ServiceRequestEntity request = requestEntity();
    request.setStatus(ServiceRequestStatus.UNDER_REVIEW.name());
    request.setPricingEstimate(new PricingEstimateEntity());
    request.getService().setBillable(true);
    AgentAssignmentEntity activeAssignment = assignment();
    activeAssignment.setAssignmentStatus("IN_PROGRESS");
    when(serviceRequestRepository.findByIdForUpdate(request.getServiceRequestId()))
            .thenReturn(Optional.of(request));
    when(agentAssignmentRepository.findByServiceRequest_ServiceRequestIdAndAssignmentStatus(
            request.getServiceRequestId(), "IN_PROGRESS"))
            .thenReturn(Optional.of(activeAssignment));
    when(serviceRequestRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    ServiceRequestResponse response = service.completeRequestAfterAdminReview(
            request.getServiceRequestId(), "Evidence reviewed and approved");

    assertThat(response.getStatus()).isEqualTo(ServiceRequestStatus.COMPLETED.name());
    assertThat(request.getCompletedAt()).isNotNull();
    assertThat(activeAssignment.getAssignmentStatus()).isEqualTo("COMPLETED");
    assertThat(activeAssignment.getEndedAt()).isNotNull();
    verify(securityService).validateAdminAccess();
    verify(completionValidationService).validateCompletionRequirements(request);
    verify(statusHistoryRepository).save(argThat(history ->
            ServiceRequestStatus.UNDER_REVIEW.name().equals(history.getPreviousStatus())
                    && ServiceRequestStatus.COMPLETED.name().equals(history.getNewStatus())));
    verify(agentAssignmentRepository).save(activeAssignment);
    verify(billingService).createInvoiceFromCompletedServiceRequest(request);
}

@Test
void completeRequestAfterAdminReview_rejectsMissingCompletionRequirementsBeforeWrites() {
    ServiceRequestEntity request = requestEntity();
    request.setStatus(ServiceRequestStatus.UNDER_REVIEW.name());
    AgentAssignmentEntity activeAssignment = assignment();
    activeAssignment.setAssignmentStatus("IN_PROGRESS");
    when(serviceRequestRepository.findByIdForUpdate(request.getServiceRequestId()))
            .thenReturn(Optional.of(request));
    when(agentAssignmentRepository.findByServiceRequest_ServiceRequestIdAndAssignmentStatus(
            request.getServiceRequestId(), "IN_PROGRESS"))
            .thenReturn(Optional.of(activeAssignment));
    doThrow(new BusinessException("At least one completed visit is required"))
            .when(completionValidationService).validateCompletionRequirements(request);

    assertThatThrownBy(() -> service.completeRequestAfterAdminReview(
            request.getServiceRequestId(), "Review attempted"))
            .isInstanceOf(BusinessException.class)
            .hasMessage("At least one completed visit is required");

    assertThat(request.getStatus()).isEqualTo(ServiceRequestStatus.UNDER_REVIEW.name());
    assertThat(request.getCompletedAt()).isNull();
    assertThat(activeAssignment.getAssignmentStatus()).isEqualTo("IN_PROGRESS");
    verify(serviceRequestRepository, never()).save(any());
    verify(statusHistoryRepository, never()).save(any());
    verify(agentAssignmentRepository, never()).save(any());
    verifyNoInteractions(billingService);
}

@Test
void completeRequestAfterAdminReview_requiresAdminAuthorization() {
    UUID requestId = UUID.randomUUID();
    org.mockito.Mockito.doThrow(new AccessDeniedException("Admin role required"))
            .when(securityService).validateAdminAccess();

    assertThatThrownBy(() -> service.completeRequestAfterAdminReview(requestId, "Approved"))
            .isInstanceOf(AccessDeniedException.class)
            .hasMessage("Admin role required");

    verifyNoInteractions(serviceRequestRepository, agentAssignmentRepository,
            completionValidationService, statusHistoryRepository, billingService);
}

@Test
void completeRequestAfterAdminReview_repeatedAttemptCannotDuplicateEffects() {
    ServiceRequestEntity request = requestEntity();
    request.setStatus(ServiceRequestStatus.UNDER_REVIEW.name());
    request.setPricingEstimate(new PricingEstimateEntity());
    request.getService().setBillable(true);
    AgentAssignmentEntity activeAssignment = assignment();
    activeAssignment.setAssignmentStatus("IN_PROGRESS");
    when(serviceRequestRepository.findByIdForUpdate(request.getServiceRequestId()))
            .thenReturn(Optional.of(request));
    when(agentAssignmentRepository.findByServiceRequest_ServiceRequestIdAndAssignmentStatus(
            request.getServiceRequestId(), "IN_PROGRESS"))
            .thenReturn(Optional.of(activeAssignment));
    when(serviceRequestRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    service.completeRequestAfterAdminReview(request.getServiceRequestId(), "Approved");
    assertThatThrownBy(() -> service.completeRequestAfterAdminReview(
            request.getServiceRequestId(), "Approved again"))
            .isInstanceOf(BusinessException.class)
            .hasMessage("Only UNDER_REVIEW requests can be completed after admin review");

    verify(billingService, times(1)).createInvoiceFromCompletedServiceRequest(request);
    verify(statusHistoryRepository, times(1)).save(any());
    verify(agentAssignmentRepository, times(1)).save(activeAssignment);
}

@Test
void completeBillableQuotedRequest_CreatesInvoiceFromCompletedRequest() {
    ServiceRequestEntity request = requestEntity();
    request.setStatus(ServiceRequestStatus.IN_PROGRESS.name());
    request.setPricingEstimate(new PricingEstimateEntity());
    request.getService().setBillable(true);
    AgentAssignmentEntity activeAssignment = assignment();
    when(serviceRequestRepository.findByIdForUpdate(request.getServiceRequestId())).thenReturn(Optional.of(request));
    when(agentAssignmentRepository.findByServiceRequest_ServiceRequestIdAndAssignmentStatus(
            request.getServiceRequestId(), "IN_PROGRESS")).thenReturn(Optional.of(activeAssignment));
    when(serviceRequestRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    service.completeRequest(request.getServiceRequestId(), "Completed with verified evidence");

    verify(billingService).createInvoiceFromCompletedServiceRequest(request);
}

@Test
void completeRequest_invalidStatus() {

    ServiceRequestEntity request =
            requestEntity();

    request.setStatus(
            ServiceRequestStatus.NEW.name());

    when(serviceRequestRepository.findByIdForUpdate(
            request.getServiceRequestId()))
            .thenReturn(Optional.of(request));

    assertThatThrownBy(() ->
            service.completeRequest(
                    request.getServiceRequestId(),
                    "Completed"))
            .isInstanceOf(
                    BusinessException.class)
            .hasMessage(
                    "Only IN_PROGRESS requests can be completed");
}

@Test
void completeRequestIfReady_doesNotCompleteWhenEvidenceRequirementsArePending() {
    ServiceRequestEntity request = requestEntity();
    request.setStatus(ServiceRequestStatus.IN_PROGRESS.name());
    when(serviceRequestRepository.findById(request.getServiceRequestId())).thenReturn(Optional.of(request));
    when(completionValidationService.isCompletionReady(request)).thenReturn(false);

    service.completeRequestIfReady(request.getServiceRequestId(), "Visit completed");

    verify(completionValidationService).isCompletionReady(request);
    verify(completionValidationService, never()).validateCompletionRequirements(any());
    verify(agentAssignmentRepository, never())
            .findByServiceRequest_ServiceRequestIdAndAssignmentStatus(any(), any());
    verify(serviceRequestRepository, never()).save(any());
}

@Test
void completeRequestIfReady_ignoresRequestsOutsideInProgress() {
    ServiceRequestEntity request = requestEntity();
    request.setStatus(ServiceRequestStatus.ACCEPTED.name());
    when(serviceRequestRepository.findById(request.getServiceRequestId())).thenReturn(Optional.of(request));

    service.completeRequestIfReady(request.getServiceRequestId(), "Visit completed");

    verify(completionValidationService, never()).isCompletionReady(any());
    verify(agentAssignmentRepository, never())
            .findByServiceRequest_ServiceRequestIdAndAssignmentStatus(any(), any());
    verify(serviceRequestRepository, never()).save(any());
}

@Test
void cancelRequest_success() {

    ServiceRequestEntity request =
            requestEntity();

    when(serviceRequestRepository.findByIdForUpdate(
            request.getServiceRequestId()))
            .thenReturn(Optional.of(request));
    when(securityService.hasRole("CUSTOMER")).thenReturn(true);

    when(serviceRequestRepository.save(any()))
            .thenAnswer(i -> i.getArgument(0));
    when(visitRepository.findByServiceRequest_ServiceRequestId(request.getServiceRequestId()))
            .thenReturn(List.of());

    ServiceRequestResponse response =
            service.cancelRequest(
                    request.getServiceRequestId(),
                    "Cancelled");

    assertThat(response.getStatus())
            .isEqualTo(
                    ServiceRequestStatus.CANCELLED.name());
    verify(serviceRequestRepository).findByIdForUpdate(request.getServiceRequestId());
    verify(visitRepository).findByServiceRequest_ServiceRequestId(request.getServiceRequestId());
}

@org.junit.jupiter.params.ParameterizedTest
@org.junit.jupiter.params.provider.CsvSource({"ASSIGNED,ASSIGNED", "ACCEPTED,ACCEPTED", "IN_PROGRESS,IN_PROGRESS"})
void cancelRequest_cancelsActiveAssignmentForSupportedLifecycleStages(String requestStatus, String assignmentStatus) {
    ServiceRequestEntity request = requestEntity();
    request.setStatus(requestStatus);
    AgentAssignmentEntity assignment = assignment();
    assignment.setServiceRequest(request);
    assignment.setAssignmentStatus(assignmentStatus);
    when(serviceRequestRepository.findByIdForUpdate(request.getServiceRequestId())).thenReturn(Optional.of(request));
    when(securityService.hasRole("CUSTOMER")).thenReturn(true);
    when(visitRepository.findByServiceRequest_ServiceRequestId(request.getServiceRequestId())).thenReturn(List.of());
    when(agentAssignmentRepository.findByServiceRequest_ServiceRequestIdAndAssignmentStatusIn(
            eq(request.getServiceRequestId()), any())).thenReturn(Optional.of(assignment));
    when(serviceRequestRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    service.cancelRequest(request.getServiceRequestId(), "Customer cancellation");

    assertThat(request.getStatus()).isEqualTo("CANCELLED");
    assertThat(assignment.getAssignmentStatus()).isEqualTo("CANCELLED");
    assertThat(assignment.getEndedAt()).isNotNull();
    verify(agentAssignmentRepository).save(assignment);
    verify(statusHistoryRepository).save(any());
}

@Test
void cancelRequest_cancelsScheduledVisitsAndPreservesCompletedVisits() {
    ServiceRequestEntity request = requestEntity();
    VisitEntity scheduled = visit(request, "SCHEDULED");
    VisitEntity completed = visit(request, "COMPLETED");
    when(serviceRequestRepository.findByIdForUpdate(request.getServiceRequestId())).thenReturn(Optional.of(request));
    when(securityService.hasRole("CUSTOMER")).thenReturn(true);
    when(visitRepository.findByServiceRequest_ServiceRequestId(request.getServiceRequestId()))
            .thenReturn(List.of(scheduled, completed));
    when(serviceRequestRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    service.cancelRequest(request.getServiceRequestId(), "Customer cancellation");

    assertThat(scheduled.getStatus()).isEqualTo("CANCELLED");
    assertThat(scheduled.getCancellationReason()).isEqualTo("Customer cancellation");
    assertThat(scheduled.getEndedAt()).isNull();
    assertThat(completed.getStatus()).isEqualTo("COMPLETED");
    verify(visitRepository).save(scheduled);
    verify(visitRepository, never()).save(completed);
}

@Test
void cancelRequest_closesActiveLegacyAssignmentsWithoutDeletingHistory() {
    ServiceRequestEntity request = requestEntity();
    request.setStatus("ASSIGNED");
    UUID actorId = UUID.randomUUID();
    ServiceAssignmentEntity legacyAssignment = new ServiceAssignmentEntity();
    legacyAssignment.setServiceAssignmentId(UUID.randomUUID());
    legacyAssignment.setServiceRequest(request);
    legacyAssignment.setAssigneeType("AGENT");
    legacyAssignment.setAssignedAt(java.time.OffsetDateTime.now().minusMinutes(1));
    legacyAssignment.setStatus("ACTIVE");

    when(serviceRequestRepository.findByIdForUpdate(request.getServiceRequestId()))
            .thenReturn(Optional.of(request));
    when(securityService.hasRole("CUSTOMER")).thenReturn(true);
    when(securityService.getCurrentUserId()).thenReturn(actorId);
    when(visitRepository.findByServiceRequest_ServiceRequestId(request.getServiceRequestId()))
            .thenReturn(List.of());
    when(serviceAssignmentRepository.findAllByServiceRequest_ServiceRequestIdAndStatus(
            request.getServiceRequestId(), "ACTIVE"))
            .thenReturn(List.of(legacyAssignment));
    when(serviceRequestRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
    when(serviceAssignmentRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    service.cancelRequest(request.getServiceRequestId(), "Customer cancellation");

    assertThat(request.getStatus()).isEqualTo("CANCELLED");
    assertThat(legacyAssignment.getStatus()).isEqualTo("CANCELLED");
    assertThat(legacyAssignment.getUnassignedAt()).isNotNull();
    assertThat(legacyAssignment.getUpdatedBy()).isEqualTo(actorId);
    verify(serviceAssignmentRepository).save(legacyAssignment);
}

@Test
void cancelRequest_blocksWhenVisitIsInProgressWithoutChangingRequestOrChildren() {
    ServiceRequestEntity request = requestEntity();
    request.setStatus("IN_PROGRESS");
    AgentAssignmentEntity assignment = assignment();
    assignment.setAssignmentStatus("IN_PROGRESS");
    VisitEntity inProgress = visit(request, "IN_PROGRESS");
    when(serviceRequestRepository.findByIdForUpdate(request.getServiceRequestId())).thenReturn(Optional.of(request));
    when(securityService.hasRole("CUSTOMER")).thenReturn(true);
    when(visitRepository.findByServiceRequest_ServiceRequestId(request.getServiceRequestId()))
            .thenReturn(List.of(inProgress));

    assertThatThrownBy(() -> service.cancelRequest(request.getServiceRequestId(), "Customer cancellation"))
            .isInstanceOf(BusinessException.class)
            .hasMessageContaining("visit is in progress");

    assertThat(request.getStatus()).isEqualTo("IN_PROGRESS");
    assertThat(assignment.getAssignmentStatus()).isEqualTo("IN_PROGRESS");
    verify(serviceRequestRepository, never()).save(any());
    verify(agentAssignmentRepository, never()).save(any());
    verify(visitRepository, never()).save(any());
    verify(statusHistoryRepository, never()).save(any());
}

@Test
void cancelRequest_isIdempotentForAlreadyCancelledRequest() {
    ServiceRequestEntity request = requestEntity();
    request.setStatus("CANCELLED");
    when(serviceRequestRepository.findByIdForUpdate(request.getServiceRequestId())).thenReturn(Optional.of(request));
    when(securityService.hasRole("CUSTOMER")).thenReturn(true);
    when(visitRepository.findByServiceRequest_ServiceRequestId(request.getServiceRequestId())).thenReturn(List.of());

    ServiceRequestResponse response = service.cancelRequest(request.getServiceRequestId(), "Customer cancellation");

    assertThat(response.getStatus()).isEqualTo("CANCELLED");
    verify(serviceRequestRepository, never()).save(any());
    verify(statusHistoryRepository, never()).save(any());
}

@Test
void cancelRequest_rejectsMissingReasonWithoutPartialChanges() {
    ServiceRequestEntity request = requestEntity();
    when(serviceRequestRepository.findByIdForUpdate(request.getServiceRequestId())).thenReturn(Optional.of(request));
    when(securityService.hasRole("CUSTOMER")).thenReturn(true);

    assertThatThrownBy(() -> service.cancelRequest(request.getServiceRequestId(), " "))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("reason");

    verify(visitRepository, never()).findByServiceRequest_ServiceRequestId(any());
    verify(serviceRequestRepository, never()).save(any());
    verify(statusHistoryRepository, never()).save(any());
}

@Test
void cancelRequest_rejectsInvalidTransitionWithoutChangingChildren() {
    ServiceRequestEntity request = requestEntity();
    request.setStatus("PENDING_ASSIGNMENT");
    when(serviceRequestRepository.findByIdForUpdate(request.getServiceRequestId())).thenReturn(Optional.of(request));
    when(securityService.hasRole("CUSTOMER")).thenReturn(true);

    assertThatThrownBy(() -> service.cancelRequest(request.getServiceRequestId(), "Customer cancellation"))
            .isInstanceOf(BusinessException.class);

    verify(visitRepository, never()).findByServiceRequest_ServiceRequestId(any());
    verify(agentAssignmentRepository, never()).save(any());
    verify(serviceRequestRepository, never()).save(any());
    verify(statusHistoryRepository, never()).save(any());
}

@Test
void cancelRequest_visitPersistenceFailurePreventsRequestAndAssignmentWrites() {
    ServiceRequestEntity request = requestEntity();
    request.setStatus("ASSIGNED");
    VisitEntity scheduled = visit(request, "SCHEDULED");
    when(serviceRequestRepository.findByIdForUpdate(request.getServiceRequestId())).thenReturn(Optional.of(request));
    when(securityService.hasRole("CUSTOMER")).thenReturn(true);
    when(visitRepository.findByServiceRequest_ServiceRequestId(request.getServiceRequestId()))
            .thenReturn(List.of(scheduled));
    when(visitRepository.save(scheduled)).thenThrow(new IllegalStateException("visit persistence failed"));

    assertThatThrownBy(() -> service.cancelRequest(request.getServiceRequestId(), "Customer cancellation"))
            .isInstanceOf(IllegalStateException.class).hasMessage("visit persistence failed");

    assertThat(request.getStatus()).isEqualTo("ASSIGNED");
    verify(agentAssignmentRepository, never()).save(any());
    verify(serviceRequestRepository, never()).save(any());
    verify(statusHistoryRepository, never()).save(any());
}

private VisitEntity visit(ServiceRequestEntity request, String status) {
    VisitEntity visit = new VisitEntity();
    visit.setVisitId(UUID.randomUUID());
    visit.setServiceRequest(request);
    visit.setStatus(status);
    return visit;
}

@Test
void cancelRequest_rejectsAgent() {
    ServiceRequestEntity request = requestEntity();
    when(serviceRequestRepository.findByIdForUpdate(request.getServiceRequestId()))
            .thenReturn(Optional.of(request));
    when(securityService.hasRole("CUSTOMER")).thenReturn(false);

    assertThatThrownBy(() -> service.cancelRequest(request.getServiceRequestId(), "Cancel"))
            .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);

    verify(serviceRequestRepository, never()).save(any());
}





    
}




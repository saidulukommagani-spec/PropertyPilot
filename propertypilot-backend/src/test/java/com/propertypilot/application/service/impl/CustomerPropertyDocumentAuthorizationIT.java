package com.propertypilot.application.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.propertypilot.security.JwtService;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Exercises property and document ownership through real JWT, HTTP, and PostgreSQL paths. */
@Testcontainers
@org.springframework.context.annotation.Import(DisableScheduledJobsTestConfiguration.class)
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "propertypilot.subscription-expiry.cron=-",
        "JWT_SECRET=propertypilot-test-only-jwt-secret-value-that-is-long-enough-for-hs256"
})
@AutoConfigureMockMvc
class CustomerPropertyDocumentAuthorizationIT {

    private static final TimeZone ORIGINAL_DEFAULT_TIME_ZONE = TimeZone.getDefault();
    private static final Path STORAGE_ROOT = Path.of(System.getProperty("java.io.tmpdir"),
            "propertypilot-customer-document-auth-" + UUID.randomUUID());

    static {
        // Set before Testcontainers and Spring initialize PostgreSQL connections.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("propertypilot_customer_document_auth")
            .withUsername("customer_document_auth_test_user")
            .withPassword("customer_document_auth_test_password");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("spring.datasource.driver-class-name", POSTGRES::getDriverClassName);
        properties.add("propertypilot.storage.property-document-directory", STORAGE_ROOT::toString);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JwtService jwtService;
    @Autowired private ObjectMapper objectMapper;

    @Test
    void customersCanReadTheirOwnPropertyAndDocumentButNotAnotherCustomersResources() throws Exception {
        Fixture fixture = createFixture();

        mockMvc.perform(get("/api/v1/properties/{propertyId}", fixture.propertyAId())
                        .header("Authorization", bearer(fixture.customerAEmail())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.propertyId").value(fixture.propertyAId().toString()))
                .andExpect(jsonPath("$.customerId").value(fixture.customerAId().toString()));

        mockMvc.perform(get("/api/v1/documents/{documentId}", fixture.documentAId())
                        .header("Authorization", bearer(fixture.customerAEmail())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.documentId").value(fixture.documentAId().toString()))
                .andExpect(jsonPath("$.documentName").value("Customer A document"));

        MvcResult ownFile = mockMvc.perform(get("/api/v1/documents/{documentId}/file", fixture.documentAId())
                        .header("Authorization", bearer(fixture.customerAEmail())))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PDF))
                .andReturn();
        assertThat(ownFile.getResponse().getContentAsByteArray()).containsExactly(fixture.fileA());

        mockMvc.perform(get("/api/v1/properties/{propertyId}", fixture.propertyBId())
                        .header("Authorization", bearer(fixture.customerAEmail())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        mockMvc.perform(get("/api/v1/documents/{documentId}", fixture.documentBId())
                        .header("Authorization", bearer(fixture.customerAEmail())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        mockMvc.perform(get("/api/v1/documents/{documentId}/file", fixture.documentBId())
                        .header("Authorization", bearer(fixture.customerAEmail())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        assertThat(propertyOwner(fixture.propertyAId())).isEqualTo(fixture.customerAId());
        assertThat(propertyOwner(fixture.propertyBId())).isEqualTo(fixture.customerBId());
        assertThat(documentProperty(fixture.documentAId())).isEqualTo(fixture.propertyAId());
        assertThat(documentProperty(fixture.documentBId())).isEqualTo(fixture.propertyBId());
    }

    @Test
    void customerCannotArchiveAnotherCustomersDocument() throws Exception {
        Fixture fixture = createFixture();

        mockMvc.perform(patch("/api/v1/documents/{documentId}/archive", fixture.documentBId())
                        .header("Authorization", bearer(fixture.customerAEmail())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        assertThat(documentStatus(fixture.documentBId())).isEqualTo("ACTIVE");
    }

    private Fixture createFixture() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12).toLowerCase();
        Identity customerA = insertCustomer("a-" + suffix);
        Identity customerB = insertCustomer("b-" + suffix);
        byte[] fileA = ("customer-a-document-" + suffix).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] fileB = ("customer-b-document-" + suffix).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        UUID propertyA = createProperty(customerA.email(), "Customer A property " + suffix);
        UUID propertyB = createProperty(customerB.email(), "Customer B property " + suffix);
        UUID documentA = uploadDocument(customerA.email(), propertyA, "Customer A document", "a-" + suffix + ".pdf", fileA);
        UUID documentB = uploadDocument(customerB.email(), propertyB, "Customer B document", "b-" + suffix + ".pdf", fileB);
        return new Fixture(customerA.customerId(), customerB.customerId(), customerA.email(), propertyA,
                propertyB, documentA, documentB, fileA);
    }

    private Identity insertCustomer(String label) {
        UUID userId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        String email = "customer-document-" + label + "@example.test";
        jdbc.update("INSERT INTO users (user_id, full_name, email, password_hash, status) "
                        + "VALUES (?, ?, ?, ?, 'ACTIVE')",
                userId, "Document Authorization " + label, email, "test-only-hash");
        jdbc.update("INSERT INTO customers (customer_id, user_id, customer_type, status) "
                        + "VALUES (?, ?, 'INDIVIDUAL', 'ACTIVE')",
                customerId, userId);
        UUID roleId = jdbc.queryForObject(
                "SELECT role_id FROM roles WHERE role_code = 'CUSTOMER' AND status = 'ACTIVE'", UUID.class);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", userId, roleId);
        return new Identity(customerId, email);
    }

    private UUID createProperty(String email, String title) throws Exception {
        Map<String, Object> request = Map.of(
                "title", title,
                "propertyType", "HOUSE",
                "addressLine1", "12 Test Road",
                "localityName", "Test Locality",
                "city", "Hyderabad",
                "district", "Hyderabad",
                "state", "Telangana",
                "postalCode", "500001",
                "countryCode", "IN");
        MvcResult result = mockMvc.perform(post("/api/v1/properties")
                        .header("Authorization", bearer(email))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(request)))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode response = objectMapper.readTree(result.getResponse().getContentAsByteArray());
        return UUID.fromString(response.get("propertyId").asText());
    }

    private UUID uploadDocument(String email, UUID propertyId, String documentName, String fileName, byte[] bytes)
            throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", fileName, "application/pdf", bytes);
        MvcResult result = mockMvc.perform(multipart("/api/v1/properties/{propertyId}/documents/upload", propertyId)
                        .file(file)
                        .param("documentName", documentName)
                        .param("documentType", "BUILDING_PERMISSION")
                        .header("Authorization", bearer(email)))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode response = objectMapper.readTree(result.getResponse().getContentAsByteArray());
        return UUID.fromString(response.get("documentId").asText());
    }

    private String bearer(String email) {
        return "Bearer " + jwtService.generateToken(email, Map.of());
    }

    private UUID propertyOwner(UUID propertyId) {
        return jdbc.queryForObject("SELECT customer_id FROM properties WHERE property_id = ?", UUID.class, propertyId);
    }

    private UUID documentProperty(UUID documentId) {
        return jdbc.queryForObject("SELECT property_id FROM documents WHERE document_id = ?", UUID.class, documentId);
    }

    private String documentStatus(UUID documentId) {
        return jdbc.queryForObject("SELECT status FROM documents WHERE document_id = ?", String.class, documentId);
    }

    @AfterAll
    static void cleanupTestStorageAndRestoreTimeZone() {
        try {
            if (Files.exists(STORAGE_ROOT)) {
                try (var paths = Files.walk(STORAGE_ROOT)) {
                    for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(path);
                    }
                }
            }
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        } finally {
            TimeZone.setDefault(ORIGINAL_DEFAULT_TIME_ZONE);
        }
    }

    private record Identity(UUID customerId, String email) { }

    private record Fixture(UUID customerAId, UUID customerBId, String customerAEmail, UUID propertyAId,
                           UUID propertyBId, UUID documentAId, UUID documentBId, byte[] fileA) { }
}

package org.arghyam.jalsoochak.tenant.service.serviceImpl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.arghyam.jalsoochak.tenant.dto.internal.ConfigValueDTO;
import org.arghyam.jalsoochak.tenant.dto.internal.DashboardLayoutConfigDTO;
import org.arghyam.jalsoochak.tenant.dto.internal.SimpleConfigValueDTO;
import org.arghyam.jalsoochak.tenant.dto.request.SetTenantConfigRequestDTO;
import org.arghyam.jalsoochak.tenant.enums.RegionTypeEnum;
import org.arghyam.jalsoochak.tenant.enums.TenantConfigKeyEnum;
import org.arghyam.jalsoochak.tenant.enums.TenantStatusEnum;
import org.arghyam.jalsoochak.tenant.exception.InvalidConfigValueException;
import org.arghyam.jalsoochak.tenant.service.PiiEncryptionService;
import org.arghyam.jalsoochak.tenant.service.TenantManagementService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * {@code DASHBOARD_LAYOUT} through the real write and public-read paths of {@link TenantManagementService},
 * against PostgreSQL: the tenant's levels come from its {@code location_config_master_table}, and a stored
 * value is read back through the same key set {@code GET /config/public} asks for.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@DisplayName("DASHBOARD_LAYOUT write and public read (integration)")
class TenantManagementServiceDashboardLayoutIntegrationTest {

    private static final String STATE_CODE = "DL";
    private static final String SCHEMA = "tenant_dl";
    private static final String ADMIN_UUID = "8d7e7c0a-3f4b-4b7e-9a51-2f0c1d2e3f40";

    /** What {@code TenantConfigController.getPublicTenantConfigs} asks the service for. */
    private static final Set<TenantConfigKeyEnum> PUBLIC_KEYS = Arrays.stream(TenantConfigKeyEnum.values())
            .filter(TenantConfigKeyEnum::isPublic)
            .collect(Collectors.toCollection(() -> EnumSet.noneOf(TenantConfigKeyEnum.class)));

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withInitScript("sql/tenant-common-test-schema.sql");

    @DynamicPropertySource
    static void configureDataSource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @MockBean
    @SuppressWarnings("rawtypes")
    private KafkaTemplate kafkaTemplate;

    /** Suppress PII encryption startup — PiiEncryptionService requires env vars that are absent in tests. */
    @MockBean
    private PiiEncryptionService piiEncryptionService;

    @Autowired
    private TenantManagementService tenantManagementService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    private Integer tenantId;

    @BeforeEach
    void setUp() {
        tenantId = jdbcTemplate.queryForObject(
                "INSERT INTO common_schema.tenant_master_table (state_code, title, status, lgd_code) "
                        + "VALUES (?, 'Test State', ?, 1) RETURNING id",
                Integer.class, STATE_CODE, TenantStatusEnum.ACTIVE.getCode());
        jdbcTemplate.update("INSERT INTO common_schema.tenant_admin_user_master_table (uuid) VALUES (?)", ADMIN_UUID);

        // The two tenant-schema tables these paths read; the real ones come from create_tenant_schema().
        jdbcTemplate.execute("CREATE SCHEMA " + SCHEMA);
        jdbcTemplate.execute("CREATE TABLE " + SCHEMA + ".location_config_master_table ("
                + "id SERIAL PRIMARY KEY, region_type INTEGER NOT NULL, level INTEGER NOT NULL, "
                + "level_name JSONB NOT NULL)");
        jdbcTemplate.execute("CREATE TABLE " + SCHEMA + ".language_master_table ("
                + "id SERIAL PRIMARY KEY, language_name VARCHAR(255) NOT NULL, preference INTEGER, "
                + "status INTEGER NOT NULL DEFAULT 1)");
        addHierarchyLevels(RegionTypeEnum.LGD, 1, 2, 3, 4, 5);
        addHierarchyLevels(RegionTypeEnum.DEPARTMENT, 1, 2, 3, 4, 5);

        Jwt jwt = Jwt.withTokenValue("token").header("alg", "RS256").claim("sub", ADMIN_UUID).build();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(jwt, null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        jdbcTemplate.execute("DROP SCHEMA " + SCHEMA + " CASCADE");
        jdbcTemplate.update("DELETE FROM common_schema.tenant_config_master_table");
        jdbcTemplate.update("DELETE FROM common_schema.tenant_admin_user_master_table");
        jdbcTemplate.update("DELETE FROM common_schema.tenant_master_table WHERE id != 0");
    }

    @Test
    @DisplayName("A layout written through PUT /config comes back unchanged through the public read")
    void put_thenPublicRead_returnsTheDocument() throws IOException {
        JsonNode document = fixture("default-layout.json");

        tenantManagementService.setTenantConfigs(tenantId, put(document));

        assertThat(objectMapper.readTree(storedValue())).isEqualTo(document);
        assertThat(publicLayoutAsJson()).isEqualTo(document);
    }

    @Test
    @DisplayName("LGD_6 is rejected while the LGD hierarchy has five levels, and accepted once it has a sixth")
    void lgdSix_isAcceptedOnlyOnceTheHierarchyHasASixthLevel() throws IOException {
        JsonNode document = objectMapper.readTree("{\"version\": 1, \"levels\": {\"LGD_6\": {\"useDefault\": true}}}");

        assertThatThrownBy(() -> tenantManagementService.setTenantConfigs(tenantId, put(document)))
                .isInstanceOf(InvalidConfigValueException.class)
                .hasMessageContaining("levels.LGD_6: this tenant's LGD hierarchy has no level 6 (it has levels 1-5)");
        assertThat(storedRowCount()).isZero();

        addHierarchyLevels(RegionTypeEnum.LGD, 6);
        tenantManagementService.setTenantConfigs(tenantId, put(document));

        assertThat(publicLayoutAsJson()).isEqualTo(document);
    }

    @Test
    @DisplayName("A stored widget type this release doesn't know still reads, as does the rest of the public config")
    void storedUnknownWidgetType_stillReads() throws IOException {
        // As a newer release would have stored it: written around the API, which would reject it today.
        String stored = "{\"version\":1,\"levels\":{\"LGD_1\":{\"rows\":[{\"columns\":1,"
                + "\"widgets\":[{\"type\":\"FUTURE_WIDGET\",\"options\":{\"futureOption\":true}}]}]}}}";
        insertConfig(TenantConfigKeyEnum.DASHBOARD_LAYOUT, stored);
        insertConfig(TenantConfigKeyEnum.WATER_NORM, "{\"value\":\"55\"}");

        Map<TenantConfigKeyEnum, ConfigValueDTO> configs =
                tenantManagementService.getTenantConfigs(tenantId, PUBLIC_KEYS).getConfigs();

        JsonNode layout = objectMapper.valueToTree(configs.get(TenantConfigKeyEnum.DASHBOARD_LAYOUT));
        assertThat(layout).isEqualTo(objectMapper.readTree(stored));
        assertThat(((SimpleConfigValueDTO) configs.get(TenantConfigKeyEnum.WATER_NORM)).getValue()).isEqualTo("55");
    }

    private SetTenantConfigRequestDTO put(JsonNode layout) {
        return SetTenantConfigRequestDTO.builder()
                .configs(Map.of(TenantConfigKeyEnum.DASHBOARD_LAYOUT, layout))
                .build();
    }

    private JsonNode publicLayoutAsJson() {
        ConfigValueDTO layout = tenantManagementService.getTenantConfigs(tenantId, PUBLIC_KEYS)
                .getConfigs().get(TenantConfigKeyEnum.DASHBOARD_LAYOUT);
        assertThat(layout).isInstanceOf(DashboardLayoutConfigDTO.class);
        return objectMapper.valueToTree(layout);
    }

    private void addHierarchyLevels(RegionTypeEnum type, int... levels) {
        for (int level : levels) {
            jdbcTemplate.update("INSERT INTO " + SCHEMA + ".location_config_master_table "
                    + "(region_type, level, level_name) VALUES (?, ?, '[]'::jsonb)", type.getCode(), level);
        }
    }

    private void insertConfig(TenantConfigKeyEnum key, String value) {
        jdbcTemplate.update("INSERT INTO common_schema.tenant_config_master_table "
                + "(tenant_id, config_key, config_value) VALUES (?, ?, ?)", tenantId, key.name(), value);
    }

    private String storedValue() {
        return jdbcTemplate.queryForObject("SELECT config_value FROM common_schema.tenant_config_master_table "
                + "WHERE tenant_id = ? AND config_key = ?", String.class, tenantId,
                TenantConfigKeyEnum.DASHBOARD_LAYOUT.name());
    }

    private int storedRowCount() {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM common_schema.tenant_config_master_table "
                + "WHERE tenant_id = ? AND config_key = ?", Integer.class, tenantId,
                TenantConfigKeyEnum.DASHBOARD_LAYOUT.name());
        return count == null ? 0 : count;
    }

    private JsonNode fixture(String file) throws IOException {
        try (InputStream in = getClass().getResourceAsStream("/dashboard-layouts/" + file)) {
            assertThat(in).as(file).isNotNull();
            return objectMapper.readTree(in);
        }
    }
}

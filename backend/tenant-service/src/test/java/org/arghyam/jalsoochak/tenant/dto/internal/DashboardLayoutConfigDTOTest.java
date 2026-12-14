package org.arghyam.jalsoochak.tenant.dto.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;

import org.arghyam.jalsoochak.tenant.dto.internal.dashboardlayout.DashboardWidgetDTO;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Binding and serialisation of {@link DashboardLayoutConfigDTO}: what the config write path stores is
 * what was sent, and a stored value always binds back, whatever its widget types and options say.
 */
@DisplayName("DashboardLayoutConfigDTO")
class DashboardLayoutConfigDTOTest {

    private final ObjectMapper objectMapper = Jackson2ObjectMapperBuilder.json().build();

    @ParameterizedTest
    @ValueSource(strings = {"full-sample.json", "default-layout.json", "with-outage-charts-layout.json"})
    @DisplayName("a document survives bind and re-serialisation unchanged, level order included")
    void roundTrip(String file) throws IOException {
        JsonNode sent = document(file);

        DashboardLayoutConfigDTO bound = objectMapper.treeToValue(sent, DashboardLayoutConfigDTO.class);
        String stored = objectMapper.writeValueAsString(bound);

        assertThat(objectMapper.readTree(stored)).isEqualTo(sent);
        assertThat(bound.levels().keySet()).containsExactlyElementsOf(() -> sent.get("levels").fieldNames());
        assertThat(objectMapper.readValue(stored, DashboardLayoutConfigDTO.class)).isEqualTo(bound);
    }

    @Test
    @DisplayName("absent fields stay absent: nothing is stored as null")
    void nonNull() throws IOException {
        String sent = "{\"version\":1,\"levels\":{\"LGD_1\":{\"rows\":[{\"columns\":1,"
                + "\"widgets\":[{\"type\":\"KPI_SUMMARY\"}]}]},\"LGD_2\":{\"useDefault\":true}}}";

        DashboardLayoutConfigDTO bound = objectMapper.readValue(sent, DashboardLayoutConfigDTO.class);

        assertThat(objectMapper.writeValueAsString(bound)).isEqualTo(sent);
        assertThat(objectMapper.writeValueAsString(new DashboardLayoutConfigDTO(1, null))).isEqualTo("{\"version\":1}");
    }

    @Test
    @DisplayName("a widget type or option this release doesn't know still binds, so a stored value always reads")
    void unknownCatalogueValuesBind() throws IOException {
        String stored = "{\"version\":1,\"levels\":{\"LGD_9\":{\"rows\":[{\"columns\":1,\"widgets\":["
                + "{\"type\":\"RAINFALL\",\"options\":{\"source\":\"IMD\",\"days\":[1,7]}}]}]}}}";

        DashboardLayoutConfigDTO bound = objectMapper.readValue(stored, DashboardLayoutConfigDTO.class);

        DashboardWidgetDTO widget = bound.levels().get("LGD_9").rows().get(0).widgets().get(0);
        assertThat(widget.type()).isEqualTo("RAINFALL");
        assertThat(widget.options().get("source").asText()).isEqualTo("IMD");
        assertThat(objectMapper.writeValueAsString(bound)).isEqualTo(stored);
    }

    @Test
    @DisplayName("a widget's options can't be changed through the node it was built from or the one it returns")
    void optionsAreCopied() {
        ObjectNode options = objectMapper.createObjectNode().put("defaultViewBy", "TIME");
        DashboardWidgetDTO widget = new DashboardWidgetDTO("REGULARITY_PERFORMANCE", options);

        options.put("defaultViewBy", "GEOGRAPHY");
        ((ObjectNode) widget.options()).put("defaultViewBy", "GEOGRAPHY");

        assertThat(widget.options().get("defaultViewBy").asText()).isEqualTo("TIME");
    }

    private JsonNode document(String file) throws IOException {
        try (InputStream in = getClass().getResourceAsStream("/dashboard-layouts/" + file)) {
            return objectMapper.readTree(in);
        }
    }
}

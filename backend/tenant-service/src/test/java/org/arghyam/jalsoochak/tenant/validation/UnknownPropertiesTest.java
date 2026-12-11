package org.arghyam.jalsoochak.tenant.validation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Uses the mapper Spring Boot builds, which ignores unknown properties, as production does. */
@DisplayName("UnknownProperties")
class UnknownPropertiesTest {

    record Item(String name) {
    }

    record Doc(Integer version, List<Item> items) {
    }

    private final ObjectMapper objectMapper = Jackson2ObjectMapperBuilder.json().build();

    @Test
    @DisplayName("a document with only declared properties has none")
    void none() throws Exception {
        assertThat(UnknownProperties.find(objectMapper, read("{\"version\":1,\"items\":[{\"name\":\"a\"}]}"),
                Doc.class, 10)).isEmpty();
    }

    @Test
    @DisplayName("each unknown property is found with its path, and the document is left as sent")
    void paths() throws Exception {
        JsonNode raw = read("""
                {"version": 1, "colour": "red", "items": [ {"name": "a"}, {"name": "b", "size": {"w": 1}} ]}
                """);
        JsonNode sent = raw.deepCopy();

        assertThat(UnknownProperties.find(objectMapper, raw, Doc.class, 10))
                .containsExactlyInAnyOrder("colour", "items[1].size");
        assertThat(raw).isEqualTo(sent);
    }

    @Test
    @DisplayName("stops after max, each costing a re-parse")
    void capped() throws Exception {
        ObjectNode raw = objectMapper.createObjectNode().put("version", 1);
        for (int i = 0; i < 5; i++) {
            raw.put("extra" + i, i);
        }

        assertThat(UnknownProperties.find(objectMapper, raw, Doc.class, 3)).hasSize(3);
    }

    @Test
    @DisplayName("any other bind failure is thrown to the caller")
    void otherFailure() {
        assertThatThrownBy(() -> UnknownProperties.find(objectMapper, read("{\"version\":\"one\"}"), Doc.class, 10))
                .isInstanceOf(JsonProcessingException.class);
    }

    @Test
    @DisplayName("the application's mapper keeps ignoring unknown properties")
    void mapperUntouched() throws Exception {
        UnknownProperties.find(objectMapper, read("{\"colour\":\"red\"}"), Doc.class, 10);

        assertThat(objectMapper.treeToValue(read("{\"colour\":\"red\"}"), Doc.class)).isEqualTo(new Doc(null, null));
    }

    private JsonNode read(String json) throws JsonProcessingException {
        return objectMapper.readTree(json);
    }
}

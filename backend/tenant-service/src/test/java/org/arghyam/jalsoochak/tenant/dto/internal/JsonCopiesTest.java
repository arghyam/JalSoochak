package org.arghyam.jalsoochak.tenant.dto.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("JsonCopies")
class JsonCopiesTest {

    @Test
    @DisplayName("null stays null, so an absent value stays absent")
    void nullStaysNull() {
        assertThat(JsonCopies.<String>list(null)).isNull();
        assertThat(JsonCopies.<String, String>map(null)).isNull();
    }

    @Test
    @DisplayName("a list copy keeps null elements, is unmodifiable and doesn't follow its source")
    void list() {
        List<String> source = new ArrayList<>(Arrays.asList("a", null));

        List<String> copy = JsonCopies.list(source);
        source.add("c");

        assertThat(copy).containsExactly("a", null);
        assertThatThrownBy(() -> copy.add("d")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    @DisplayName("a map copy keeps order and null values, is unmodifiable and doesn't follow its source")
    void map() {
        Map<String, String> source = new LinkedHashMap<>();
        source.put("z", "1");
        source.put("a", null);
        source.put("m", "3");

        Map<String, String> copy = JsonCopies.map(source);
        source.remove("z");

        assertThat(copy).containsExactly(entry("z", "1"), entry("a", null), entry("m", "3"));
        assertThatThrownBy(() -> copy.put("b", "2")).isInstanceOf(UnsupportedOperationException.class);
    }
}

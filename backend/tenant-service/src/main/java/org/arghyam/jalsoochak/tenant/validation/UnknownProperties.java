package org.arghyam.jalsoochak.tenant.validation;

import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Finds the properties a config document has but its DTO does not declare. Spring Boot's mapper drops
 * them silently, and the stored value is re-serialised from the DTO, so a misspelt property would
 * otherwise vanish without a word.
 *
 * <p>A strict parse stops at the first one, so each is removed from a copy and the parse repeated.
 * The path comes from the exception, which Jackson builds as it unwinds; the parser's own context
 * can't be used, because Jackson replays a record's unknown properties after leaving the record.</p>
 */
final class UnknownProperties {

    private UnknownProperties() {
    }

    /**
     * @param objectMapper the application's mapper; a strict copy is made, the mapper itself is untouched
     * @param raw          the document as sent; not modified
     * @param type         the DTO {@code raw} binds to
     * @param max          the most paths to report, each costing a re-parse
     * @return the path of each unknown property, e.g. {@code daily.roles.SECTION_OFFICER.layout.header[0].size}
     * @throws JsonProcessingException if {@code raw} fails to bind for any other reason
     */
    static List<String> find(ObjectMapper objectMapper, JsonNode raw, Class<?> type, int max)
            throws JsonProcessingException {
        ObjectMapper strict = objectMapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        JsonNode remaining = raw.deepCopy();
        List<String> unknown = new ArrayList<>();
        while (unknown.size() < max) {
            try {
                strict.treeToValue(remaining, type);
                return unknown;
            } catch (UnrecognizedPropertyException e) {
                unknown.add(path(e.getPath()));
                if (!remove(remaining, e.getPath())) {
                    return unknown;
                }
            }
        }
        return unknown;
    }

    private static String path(List<JsonMappingException.Reference> references) {
        StringBuilder path = new StringBuilder();
        for (JsonMappingException.Reference reference : references) {
            if (reference.getFieldName() != null) {
                path.append(path.isEmpty() ? "" : ".").append(reference.getFieldName());
            } else {
                path.append('[').append(reference.getIndex()).append(']');
            }
        }
        return path.toString();
    }

    /** Removes the property at {@code references} from {@code root}; false if it isn't there. */
    private static boolean remove(JsonNode root, List<JsonMappingException.Reference> references) {
        if (references.isEmpty()) {
            return false;
        }
        JsonNode parent = root;
        for (JsonMappingException.Reference reference : references.subList(0, references.size() - 1)) {
            parent = reference.getFieldName() != null ? parent.get(reference.getFieldName())
                    : parent.get(reference.getIndex());
            if (parent == null) {
                return false;
            }
        }
        String property = references.get(references.size() - 1).getFieldName();
        return parent instanceof ObjectNode object && property != null && object.remove(property) != null;
    }
}

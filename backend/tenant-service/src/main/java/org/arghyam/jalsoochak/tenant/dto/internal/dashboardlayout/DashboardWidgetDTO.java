package org.arghyam.jalsoochak.tenant.dto.internal.dashboardlayout;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * One widget. Both fields are kept as sent, not as enums (see {@code DashboardLayoutConfigDTO}); the
 * validator checks them against the catalogue.
 *
 * @param type    a {@code DashboardWidgetType} name
 * @param options the widget's display options, a JSON object; absent means the widget's defaults
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record DashboardWidgetDTO(String type, JsonNode options) {
    public DashboardWidgetDTO {
        options = options == null ? null : options.deepCopy();
    }

    /** A copy: the record's own node stays as bound. */
    @Override
    public JsonNode options() {
        return options == null ? null : options.deepCopy();
    }
}

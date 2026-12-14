package org.arghyam.jalsoochak.tenant.dto.internal.dashboardlayout;

import java.util.List;

import org.arghyam.jalsoochak.tenant.dto.internal.JsonCopies;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * A row of 1 to 3 equal columns holding up to that many widgets, left to right. Below the dashboard's
 * wide breakpoint every row is one column.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record DashboardRowDTO(Integer columns, List<DashboardWidgetDTO> widgets) {
    public DashboardRowDTO {
        widgets = JsonCopies.list(widgets);
    }
}

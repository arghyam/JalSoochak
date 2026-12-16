package org.arghyam.jalsoochak.tenant.dto.internal;

import java.util.Map;

import org.arghyam.jalsoochak.tenant.dto.internal.dashboardlayout.DashboardLevelLayoutDTO;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * DTO for the {@code DASHBOARD_LAYOUT} tenant config key: which widgets the public dashboard shows at
 * each level, in what order and in which rows. The frontend reads it through the public config and draws
 * the dashboard from it.
 *
 * <p>A level left out, or given {@code "useDefault": true}, gets the frontend's built-in layout, so
 * {@code {"version": 1}} resets every level.</p>
 *
 * <p>Widget types and options are kept as text and JSON, not enums: the stored value is read back for
 * every public-config request, and a value this service doesn't know (stored by a newer release) must not
 * fail that read. The config write path binds with {@code ObjectMapper.treeToValue}, which runs no bean
 * validation and, under Spring Boot's mapper, drops unknown properties. The enforced checks are in
 * {@code DashboardLayoutValidator}.</p>
 *
 * @param version must be 1
 * @param levels  layout per level key ({@code LGD_1} … {@code DEPARTMENT_6}), in document order
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record DashboardLayoutConfigDTO(Integer version, Map<String, DashboardLevelLayoutDTO> levels)
        implements ConfigValueDTO {
    public DashboardLayoutConfigDTO {
        levels = JsonCopies.map(levels);
    }
}

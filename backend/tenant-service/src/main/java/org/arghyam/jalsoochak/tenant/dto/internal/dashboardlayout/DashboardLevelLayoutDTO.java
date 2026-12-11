package org.arghyam.jalsoochak.tenant.dto.internal.dashboardlayout;

import java.util.List;

import org.arghyam.jalsoochak.tenant.dto.internal.JsonCopies;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * One level's layout: {@code "useDefault": true} for the frontend's built-in layout of the level, or its
 * {@code rows}, top to bottom. Exactly one of the two; never a merge.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record DashboardLevelLayoutDTO(Boolean useDefault, List<DashboardRowDTO> rows) {
    public DashboardLevelLayoutDTO {
        rows = JsonCopies.list(rows);
    }
}

package org.arghyam.jalsoochak.tenant.enums.dashboardlayout;

import java.util.Arrays;
import java.util.Optional;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * The display options a widget may take, by their name in the document. Which widget takes which, and at
 * which levels, is in {@link DashboardWidgetType}.
 */
@Getter
@RequiredArgsConstructor
public enum DashboardWidgetOption {
    /** The KPI tiles shown, in order: a non-empty list of distinct {@link DashboardKpi}. Absent: all of them. */
    KPIS("kpis"),
    /** The view a chart opens in: a {@link DashboardViewBy}. Absent: geography. */
    DEFAULT_VIEW_BY("defaultViewBy"),
    /** The scale a chart takes when it enters its time view: a {@link DashboardTimeScale}. */
    DEFAULT_TIME_SCALE("defaultTimeScale");

    private final String jsonName;

    public static Optional<DashboardWidgetOption> fromJsonName(String name) {
        return Arrays.stream(values()).filter(option -> option.jsonName.equals(name)).findFirst();
    }
}

package org.arghyam.jalsoochak.tenant.enums.dashboardlayout;

import static org.arghyam.jalsoochak.tenant.enums.dashboardlayout.DashboardLevelScope.ALL_LEVELS;
import static org.arghyam.jalsoochak.tenant.enums.dashboardlayout.DashboardLevelScope.LEAF_LEVELS;
import static org.arghyam.jalsoochak.tenant.enums.dashboardlayout.DashboardLevelScope.NON_LEAF_LEVELS;
import static org.arghyam.jalsoochak.tenant.enums.dashboardlayout.DashboardWidgetOption.DEFAULT_TIME_SCALE;
import static org.arghyam.jalsoochak.tenant.enums.dashboardlayout.DashboardWidgetOption.DEFAULT_VIEW_BY;
import static org.arghyam.jalsoochak.tenant.enums.dashboardlayout.DashboardWidgetOption.KPIS;

import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;

import lombok.Getter;

/**
 * The widgets a {@code DASHBOARD_LAYOUT} config can place: where each may go (only where its data
 * exists), whether it needs a row of its own, and the options it takes at which levels.
 *
 * <p>Part of the layout catalogue, which the frontend (the renderer) defines too: a value added here must
 * be added there first, and the frontend deployed first. The document carries the type as text, so a
 * stored type this list doesn't know still binds.</p>
 */
@Getter
public enum DashboardWidgetType {
    KPI_SUMMARY(ALL_LEVELS, true, Map.of(KPIS, ALL_LEVELS)),
    /** The map with its Performance Summary; whether the map shows is still each level's map key. */
    MAP_PERFORMANCE(NON_LEAF_LEVELS, true, Map.of()),
    /** Time view only at a leaf, so {@code defaultViewBy} is not offered there. */
    REGULARITY_PERFORMANCE(ALL_LEVELS, false, Map.of(DEFAULT_VIEW_BY, NON_LEAF_LEVELS, DEFAULT_TIME_SCALE, ALL_LEVELS)),
    /** Time view only at a leaf, so {@code defaultViewBy} is not offered there. */
    QUANTITY_PERFORMANCE(ALL_LEVELS, false, Map.of(DEFAULT_VIEW_BY, NON_LEAF_LEVELS, DEFAULT_TIME_SCALE, ALL_LEVELS)),
    SUPPLY_OUTAGE_REASONS(ALL_LEVELS, false, Map.of()),
    SUPPLY_OUTAGE_DISTRIBUTION(NON_LEAF_LEVELS, false,
            Map.of(DEFAULT_VIEW_BY, NON_LEAF_LEVELS, DEFAULT_TIME_SCALE, NON_LEAF_LEVELS)),
    READING_SUBMISSION_STATUS(ALL_LEVELS, false, Map.of()),
    READING_SUBMISSION_RATE(NON_LEAF_LEVELS, false, Map.of()),
    SCHEME_STATUS(NON_LEAF_LEVELS, false, Map.of()),
    SCHEME_PERFORMANCE_TABLE(NON_LEAF_LEVELS, false, Map.of()),
    /** The pump-operator card and table of the leaf. */
    READING_COMPLIANCE(LEAF_LEVELS, true, Map.of());

    private final DashboardLevelScope levels;
    /** Needs a 1-column row of its own: the widget lays out its own columns. */
    private final boolean fullWidth;
    /** Each option the widget takes, with the levels it may be used at; in declaration order. */
    private final Map<DashboardWidgetOption, DashboardLevelScope> options;

    DashboardWidgetType(DashboardLevelScope levels, boolean fullWidth,
                        Map<DashboardWidgetOption, DashboardLevelScope> options) {
        this.levels = levels;
        this.fullWidth = fullWidth;
        this.options = options.isEmpty() ? Collections.emptyMap()
                : Collections.unmodifiableMap(new EnumMap<>(options));
    }

    /** The type named {@code name}, matched exactly; empty for any other text. */
    public static Optional<DashboardWidgetType> fromName(String name) {
        return Arrays.stream(values()).filter(type -> type.name().equals(name)).findFirst();
    }
}

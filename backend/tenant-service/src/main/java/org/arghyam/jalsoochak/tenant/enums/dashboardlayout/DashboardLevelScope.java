package org.arghyam.jalsoochak.tenant.enums.dashboardlayout;

/** The dashboard levels a widget, or one of its options, may be used at. */
public enum DashboardLevelScope {
    ALL_LEVELS,
    NON_LEAF_LEVELS,
    LEAF_LEVELS;

    public boolean includes(DashboardLevel level) {
        return switch (this) {
            case ALL_LEVELS -> true;
            case NON_LEAF_LEVELS -> !level.isLeaf();
            case LEAF_LEVELS -> level.isLeaf();
        };
    }
}

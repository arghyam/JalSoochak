package org.arghyam.jalsoochak.tenant.enums.dashboardlayout;

import java.util.Arrays;
import java.util.Optional;

import org.arghyam.jalsoochak.tenant.enums.RegionTypeEnum;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * The public dashboard levels a {@code DASHBOARD_LAYOUT} config can lay out, numbered like the levels of
 * the tenant's location hierarchy ({@code location_config_master_table}) and the map-level keys.
 *
 * <p>Levels 5 and 6 are leaves: the dashboard shows one location's schemes there, and level 6 narrows the
 * level-5 view to a single location. The national page is not a level here: its layout is fixed.</p>
 *
 * <p>Part of the layout catalogue, which the frontend (the renderer) defines too: a value added here must
 * be added there first, and the frontend deployed first.</p>
 */
@Getter
@RequiredArgsConstructor
public enum DashboardLevel {
    LGD_1(RegionTypeEnum.LGD, 1),
    LGD_2(RegionTypeEnum.LGD, 2),
    LGD_3(RegionTypeEnum.LGD, 3),
    LGD_4(RegionTypeEnum.LGD, 4),
    LGD_5(RegionTypeEnum.LGD, 5),
    LGD_6(RegionTypeEnum.LGD, 6),
    DEPARTMENT_1(RegionTypeEnum.DEPARTMENT, 1),
    DEPARTMENT_2(RegionTypeEnum.DEPARTMENT, 2),
    DEPARTMENT_3(RegionTypeEnum.DEPARTMENT, 3),
    DEPARTMENT_4(RegionTypeEnum.DEPARTMENT, 4),
    DEPARTMENT_5(RegionTypeEnum.DEPARTMENT, 5),
    DEPARTMENT_6(RegionTypeEnum.DEPARTMENT, 6);

    public static final int FIRST_LEAF_LEVEL = 5;

    private final RegionTypeEnum hierarchy;
    private final int levelNumber;

    public boolean isLeaf() {
        return levelNumber >= FIRST_LEAF_LEVEL;
    }

    /** The level whose document key is {@code key}, matched exactly; empty for any other text. */
    public static Optional<DashboardLevel> fromKey(String key) {
        return Arrays.stream(values()).filter(level -> level.name().equals(key)).findFirst();
    }

    /** The level for a hierarchy level number; empty when the dashboard has no such level. */
    public static Optional<DashboardLevel> of(RegionTypeEnum hierarchy, int levelNumber) {
        return Arrays.stream(values())
                .filter(level -> level.hierarchy == hierarchy && level.levelNumber == levelNumber)
                .findFirst();
    }
}

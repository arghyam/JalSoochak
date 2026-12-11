package org.arghyam.jalsoochak.tenant.enums.dashboardlayout;

import static org.assertj.core.api.Assertions.assertThat;

import org.arghyam.jalsoochak.tenant.enums.RegionTypeEnum;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("DashboardLevel")
class DashboardLevelTest {

    @ParameterizedTest
    @CsvSource({"LGD, 1, LGD_1", "LGD, 6, LGD_6", "DEPARTMENT, 1, DEPARTMENT_1", "DEPARTMENT, 6, DEPARTMENT_6"})
    @DisplayName("a hierarchy level number maps to its level key")
    void of(RegionTypeEnum hierarchy, int levelNumber, DashboardLevel expected) {
        assertThat(DashboardLevel.of(hierarchy, levelNumber)).contains(expected);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 7, -1})
    @DisplayName("a level number the dashboard doesn't have maps to nothing")
    void ofOutOfRange(int levelNumber) {
        assertThat(DashboardLevel.of(RegionTypeEnum.LGD, levelNumber)).isEmpty();
    }

    @Test
    @DisplayName("levels 5 and 6 are the leaves, in both hierarchies")
    void leaves() {
        assertThat(DashboardLevel.values())
                .filteredOn(DashboardLevel::isLeaf)
                .containsExactly(DashboardLevel.LGD_5, DashboardLevel.LGD_6,
                        DashboardLevel.DEPARTMENT_5, DashboardLevel.DEPARTMENT_6);
    }

    @Test
    @DisplayName("a key matches exactly, never throws")
    void fromKey() {
        assertThat(DashboardLevel.fromKey("DEPARTMENT_3")).contains(DashboardLevel.DEPARTMENT_3);
        assertThat(DashboardLevel.fromKey("department_3")).isEmpty();
        assertThat(DashboardLevel.fromKey("NATIONAL")).isEmpty();
        assertThat(DashboardLevel.fromKey(null)).isEmpty();
    }
}

package org.arghyam.jalsoochak.tenant.validation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.arghyam.jalsoochak.tenant.enums.dashboardlayout.DashboardLevel.DEPARTMENT_6;
import static org.arghyam.jalsoochak.tenant.enums.dashboardlayout.DashboardLevel.LGD_1;
import static org.arghyam.jalsoochak.tenant.enums.dashboardlayout.DashboardLevel.LGD_2;
import static org.arghyam.jalsoochak.tenant.enums.dashboardlayout.DashboardLevel.LGD_4;
import static org.arghyam.jalsoochak.tenant.enums.dashboardlayout.DashboardLevel.LGD_6;

import java.io.IOException;
import java.io.InputStream;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import org.arghyam.jalsoochak.tenant.dto.internal.DashboardLayoutConfigDTO;
import org.arghyam.jalsoochak.tenant.enums.RegionTypeEnum;
import org.arghyam.jalsoochak.tenant.enums.dashboardlayout.DashboardLevel;
import org.arghyam.jalsoochak.tenant.exception.InvalidConfigValueException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Unit tests for {@link DashboardLayoutValidator}, one group per rule of the plan's §5 (V1–V8).
 *
 * <p>Uses the mapper Spring Boot builds, which ignores unknown properties: the validator must find
 * them itself, as it has to in production.</p>
 */
@DisplayName("DashboardLayoutValidator")
class DashboardLayoutValidatorTest {

    /** Every tenant today: levels 1-5 in both hierarchies. */
    private static final Set<DashboardLevel> FIVE_AND_FIVE = EnumSet.complementOf(EnumSet.of(LGD_6, DEPARTMENT_6));
    private static final Set<DashboardLevel> ALL_LEVELS = EnumSet.allOf(DashboardLevel.class);

    private static final String LGD_1_ROW_0 = "levels.LGD_1.rows[0]";

    private final ObjectMapper objectMapper = Jackson2ObjectMapperBuilder.json().build();
    private final DashboardLayoutValidator validator = new DashboardLayoutValidator(objectMapper);

    /** Valid: LGD_1 with a KPI row, a map row and a 2-column chart row. */
    private ObjectNode validDocument() {
        return (ObjectNode) read("""
                {
                  "version": 1,
                  "levels": {
                    "LGD_1": { "rows": [
                      { "columns": 1, "widgets": [ { "type": "KPI_SUMMARY" } ] },
                      { "columns": 1, "widgets": [ { "type": "MAP_PERFORMANCE" } ] },
                      { "columns": 2, "widgets": [ { "type": "REGULARITY_PERFORMANCE" },
                                                   { "type": "QUANTITY_PERFORMANCE" } ] } ] }
                  }
                }
                """);
    }

    /** A document whose only level is {@code level}, with one row holding {@code widgets}. */
    private ObjectNode oneRow(String level, int columns, String widgetsJson) {
        return (ObjectNode) read("""
                { "version": 1, "levels": { "%s": { "rows": [ { "columns": %d, "widgets": %s } ] } } }
                """.formatted(level, columns, widgetsJson));
    }

    private List<String> problems(JsonNode raw, Set<DashboardLevel> tenantLevels) {
        DashboardLayoutConfigDTO config;
        try {
            config = objectMapper.treeToValue(raw, DashboardLayoutConfigDTO.class);
        } catch (IOException e) {
            throw new AssertionError("fixture does not bind", e);
        }
        return validator.problems(raw, config, tenantLevels);
    }

    private List<String> problems(JsonNode raw) {
        return problems(raw, FIVE_AND_FIVE);
    }

    private List<String> problemsAfter(Consumer<ObjectNode> change) {
        ObjectNode doc = validDocument();
        change.accept(doc);
        return problems(doc);
    }

    private static ObjectNode at(JsonNode root, String pointer) {
        return (ObjectNode) root.at(pointer);
    }

    private static ArrayNode rows(JsonNode root) {
        return (ArrayNode) root.at("/levels/LGD_1/rows");
    }

    private JsonNode read(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private JsonNode fixture(String file) {
        try (InputStream in = getClass().getResourceAsStream("/dashboard-layouts/" + file)) {
            return objectMapper.readTree(in);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    @Nested
    @DisplayName("valid documents")
    class Valid {

        @Test
        void validDocumentHasNoProblems() {
            assertThat(problems(validDocument())).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"version\": 1}", "{\"version\": 1, \"levels\": {}}",
                "{\"version\": 1, \"levels\": {\"LGD_2\": {\"useDefault\": true}}}"})
        @DisplayName("the resets: no levels, empty levels, useDefault")
        void resets(String json) {
            assertThat(problems(read(json))).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"default-layout.json", "with-outage-charts-layout.json"})
        @DisplayName("the ready-made documents are valid for a tenant with levels 1-5 in both hierarchies")
        void readyMade(String file) {
            assertThat(problems(fixture(file), FIVE_AND_FIVE)).isEmpty();
        }

        @Test
        @DisplayName("the full sample, every widget, option and level key, is valid for a tenant with all 12 levels")
        void fullSample() {
            assertThat(problems(fixture("full-sample.json"), ALL_LEVELS)).isEmpty();
        }

        @Test
        @DisplayName("the full sample's only problems for a 5+5-level tenant are its two level-6 keys")
        void fullSampleWithoutLevel6() {
            assertThat(problems(fixture("full-sample.json"), FIVE_AND_FIVE)).containsExactly(
                    "levels.LGD_6: this tenant's LGD hierarchy has no level 6 (it has levels 1-5)",
                    "levels.DEPARTMENT_6: this tenant's DEPARTMENT hierarchy has no level 6 (it has levels 1-5)");
        }

        @Test
        void validateAcceptsValidDocument() {
            JsonNode raw = validDocument();
            DashboardLayoutConfigDTO config = objectMapper.convertValue(raw, DashboardLayoutConfigDTO.class);

            assertThatCode(() -> validator.validate(raw, config, FIVE_AND_FIVE)).doesNotThrowAnyException();
        }
    }

    @Nested
    @DisplayName("every problem in one exception")
    class Aggregated {

        @Test
        @DisplayName("lists every problem with its path, counted")
        void many() {
            JsonNode raw = oneRow("LGD_6", 2, "[ { \"type\": \"KPI_SUMMARY\" } ]");
            DashboardLayoutConfigDTO config = objectMapper.convertValue(raw, DashboardLayoutConfigDTO.class);

            assertThatThrownBy(() -> validator.validate(raw, config, FIVE_AND_FIVE))
                    .isInstanceOf(InvalidConfigValueException.class)
                    .hasMessage("DASHBOARD_LAYOUT has 2 problems: "
                            + "levels.LGD_6: this tenant's LGD hierarchy has no level 6 (it has levels 1-5); "
                            + "levels.LGD_6.rows[0]: KPI_SUMMARY must be alone in a 1-column row");
        }

        @Test
        void one() {
            JsonNode raw = read("{\"version\": 2}");
            DashboardLayoutConfigDTO config = objectMapper.convertValue(raw, DashboardLayoutConfigDTO.class);

            assertThatThrownBy(() -> validator.validate(raw, config, FIVE_AND_FIVE))
                    .hasMessage("DASHBOARD_LAYOUT has 1 problem: version: must be 1");
        }
    }

    @Nested
    @DisplayName("V1 version and unknown properties")
    class Version {

        @Test
        void missingVersion() {
            assertThat(problemsAfter(doc -> doc.remove("version"))).containsExactly("version: is required");
        }

        @Test
        void otherVersion() {
            assertThat(problemsAfter(doc -> doc.put("version", 2))).containsExactly("version: must be 1");
        }

        @Test
        @DisplayName("a fractional version is rejected, not truncated to 1")
        void fractionalVersion() {
            assertThat(problemsAfter(doc -> doc.put("version", 1.5))).containsExactly("version: must be 1");
        }

        @Test
        @DisplayName("every unknown structure property is reported with its path; options are open")
        void unknownProperties() {
            JsonNode doc = read("""
                    { "version": 1, "theme": "dark",
                      "levels": { "LGD_1": { "rowz": [], "rows": [
                        { "columns": 1, "height": 300,
                          "widgets": [ { "type": "KPI_SUMMARY", "title": "KPIs",
                                         "options": { "kpis": ["REGULARITY"] } } ] } ] } } }
                    """);

            assertThat(problems(doc)).containsExactlyInAnyOrder(
                    "theme: unknown property",
                    "levels.LGD_1.rowz: unknown property",
                    "levels.LGD_1.rows[0].height: unknown property",
                    "levels.LGD_1.rows[0].widgets[0].title: unknown property");
        }
    }

    @Nested
    @DisplayName("V2 stored size")
    class Size {

        @Test
        @DisplayName("more than 32 KB as stored is rejected")
        void tooLarge() {
            List<String> problems = problemsAfter(doc -> at(doc, "/levels/LGD_1/rows/0/widgets/0")
                    .putObject("options").put("kpis", "x".repeat(DashboardLayoutValidator.MAX_STORED_BYTES)));

            assertThat(problems)
                    .anyMatch(p -> p.startsWith("(document): must be at most 32768 bytes as stored, but is "));
        }
    }

    @Nested
    @DisplayName("V3 level keys")
    class Levels {

        @ParameterizedTest
        @ValueSource(strings = {"NATIONAL", "LGD_7", "LGD_0", "lgd_1", "STATE", ""})
        void unknownLevel(String key) {
            JsonNode doc = read("{\"version\": 1, \"levels\": {\"" + key + "\": {\"useDefault\": true}}}");

            assertThat(problems(doc)).containsExactly(
                    "levels." + key + ": unknown level; use LGD_1 to LGD_6 or DEPARTMENT_1 to DEPARTMENT_6");
        }

        @Test
        @DisplayName("a sixth level is rejected for a tenant with five, in either hierarchy")
        void levelSixMissing() {
            JsonNode doc = read("""
                    { "version": 1,
                      "levels": { "LGD_6": { "useDefault": true }, "DEPARTMENT_6": { "useDefault": true } } }
                    """);

            assertThat(problems(doc, FIVE_AND_FIVE)).containsExactly(
                    "levels.LGD_6: this tenant's LGD hierarchy has no level 6 (it has levels 1-5)",
                    "levels.DEPARTMENT_6: this tenant's DEPARTMENT hierarchy has no level 6 (it has levels 1-5)");
        }

        @Test
        @DisplayName("a sixth level is accepted for a tenant that has one")
        void levelSixPresent() {
            JsonNode doc = oneRow("LGD_6", 1, "[ { \"type\": \"READING_COMPLIANCE\" } ]");

            assertThat(problems(doc, ALL_LEVELS)).isEmpty();
        }

        @Test
        @DisplayName("a tenant without a hierarchy of a type accepts no key of that type")
        void noHierarchy() {
            Set<DashboardLevel> lgdOnly = EnumSet.noneOf(DashboardLevel.class);
            for (DashboardLevel level : DashboardLevel.values()) {
                if (level.getHierarchy() == RegionTypeEnum.LGD) {
                    lgdOnly.add(level);
                }
            }
            JsonNode doc = read("{\"version\": 1, \"levels\": {\"DEPARTMENT_1\": {\"useDefault\": true}}}");

            assertThat(problems(doc, lgdOnly))
                    .containsExactly("levels.DEPARTMENT_1: this tenant has no DEPARTMENT hierarchy");
        }

        @Test
        @DisplayName("the message names the levels the tenant has, contiguous or not")
        void describesLevels() {
            JsonNode doc = read("{\"version\": 1, \"levels\": {\"LGD_3\": {\"useDefault\": true}}}");

            assertThat(problems(doc, EnumSet.of(LGD_1, LGD_2, LGD_4))).containsExactly(
                    "levels.LGD_3: this tenant's LGD hierarchy has no level 3 (it has levels 1, 2, 4)");
            assertThat(problems(doc, EnumSet.of(LGD_1)))
                    .containsExactly("levels.LGD_3: this tenant's LGD hierarchy has no level 3 (it has level 1)");
        }

        @Test
        @DisplayName("a missing level's rows are still checked")
        void missingLevelRowsChecked() {
            JsonNode doc = oneRow("LGD_6", 1, "[ { \"type\": \"MAP_PERFORMANCE\" } ]");

            assertThat(problems(doc, FIVE_AND_FIVE)).containsExactly(
                    "levels.LGD_6: this tenant's LGD hierarchy has no level 6 (it has levels 1-5)",
                    "levels.LGD_6.rows[0].widgets[0].type: MAP_PERFORMANCE can't be used at a leaf level (5 or 6)");
        }
    }

    @Nested
    @DisplayName("V4 level entries")
    class LevelEntries {

        private static final String ONE_OF = "levels.LGD_1: must set exactly one of \"useDefault\": true or \"rows\"";

        @ParameterizedTest
        @ValueSource(strings = {"null", "{}"})
        @DisplayName("neither useDefault nor rows")
        void neither(String entry) {
            assertThat(problems(read("{\"version\": 1, \"levels\": {\"LGD_1\": " + entry + "}}")))
                    .containsExactly(ONE_OF);
        }

        @Test
        @DisplayName("both useDefault and rows")
        void both() {
            assertThat(problemsAfter(doc -> at(doc, "/levels/LGD_1").put("useDefault", true)))
                    .containsExactly(ONE_OF);
        }

        @Test
        @DisplayName("useDefault false is an error, not a way to say 'use my rows'")
        void useDefaultFalse() {
            assertThat(problemsAfter(doc -> at(doc, "/levels/LGD_1").put("useDefault", false)))
                    .containsExactly("levels.LGD_1.useDefault: can only be true; leave it out to give \"rows\"");
        }
    }

    @Nested
    @DisplayName("V5 rows and columns")
    class Rows {

        @Test
        void noRows() {
            assertThat(problemsAfter(doc -> rows(doc).removeAll())).containsExactly(
                    "levels.LGD_1.rows: must have 1 to 20 rows, but has 0; "
                            + "use \"useDefault\": true for the built-in layout");
        }

        @Test
        void tooManyRows() {
            JsonNode doc = validDocument();
            for (int i = 0; i < 18; i++) {
                rows(doc).addObject().put("columns", 1).putArray("widgets");
            }

            assertThat(problems(doc)).startsWith(
                    "levels.LGD_1.rows: must have 1 to 20 rows, but has 21; "
                            + "use \"useDefault\": true for the built-in layout");
        }

        @Test
        void missingColumns() {
            assertThat(problemsAfter(doc -> at(doc, "/levels/LGD_1/rows/2").remove("columns")))
                    .containsExactly("levels.LGD_1.rows[2].columns: is required");
        }

        @ParameterizedTest
        @ValueSource(ints = {0, 4, -1})
        void columnsOutOfRange(int columns) {
            assertThat(problemsAfter(doc -> at(doc, "/levels/LGD_1/rows/2").put("columns", columns)))
                    .containsExactly("levels.LGD_1.rows[2].columns: must be 1, 2 or 3");
        }

        @ParameterizedTest
        @ValueSource(doubles = {1.5, 2.5, 3.5})
        @DisplayName("fractional columns are rejected, not truncated, and the widget count isn't checked against them")
        void fractionalColumns(double columns) {
            assertThat(problemsAfter(doc -> at(doc, "/levels/LGD_1/rows/2").put("columns", columns)))
                    .containsExactly("levels.LGD_1.rows[2].columns: must be 1, 2 or 3");
        }

        @Test
        @DisplayName("a whole number written as a decimal (1.0, 2.0) is accepted")
        void wholeNumbersAsDecimals() {
            assertThat(problemsAfter(doc -> {
                doc.put("version", 1.0);
                at(doc, "/levels/LGD_1/rows/2").put("columns", 2.0);
            })).isEmpty();
        }

        @Test
        void missingWidgets() {
            assertThat(problemsAfter(doc -> at(doc, "/levels/LGD_1/rows/2").remove("widgets")))
                    .containsExactly("levels.LGD_1.rows[2].widgets: is required");
        }

        @Test
        void noWidgets() {
            assertThat(problemsAfter(doc -> at(doc, "/levels/LGD_1/rows/2").putArray("widgets")))
                    .containsExactly("levels.LGD_1.rows[2].widgets: must have at least one widget");
        }

        @Test
        @DisplayName("more widgets than columns")
        void tooManyWidgets() {
            assertThat(problemsAfter(doc -> at(doc, "/levels/LGD_1/rows/2").put("columns", 1)))
                    .containsExactly("levels.LGD_1.rows[2].widgets: a 1-column row holds at most 1 widget, but has 2");
        }

        @Test
        @DisplayName("fewer widgets than columns leaves the rest of the row empty")
        void fewerWidgetsThanColumns() {
            assertThat(problemsAfter(doc -> at(doc, "/levels/LGD_1/rows/2").put("columns", 3))).isEmpty();
        }
    }

    @Nested
    @DisplayName("V6 widgets")
    class Widgets {

        @Test
        void unknownType() {
            assertThat(problems(oneRow("LGD_1", 1, "[ { \"type\": \"WEATHER\" } ]"))).containsExactly(
                    LGD_1_ROW_0 + ".widgets[0].type: unknown widget type \"WEATHER\"; use one of KPI_SUMMARY, "
                            + "MAP_PERFORMANCE, REGULARITY_PERFORMANCE, QUANTITY_PERFORMANCE, SUPPLY_OUTAGE_REASONS, "
                            + "SUPPLY_OUTAGE_DISTRIBUTION, READING_SUBMISSION_STATUS, READING_SUBMISSION_RATE, "
                            + "SCHEME_STATUS, SCHEME_PERFORMANCE_TABLE, READING_COMPLIANCE");
        }

        @Test
        @DisplayName("type names match exactly")
        void lowerCaseType() {
            assertThat(problems(oneRow("LGD_1", 1, "[ { \"type\": \"kpi_summary\" } ]")))
                    .singleElement().asString().startsWith(LGD_1_ROW_0 + ".widgets[0].type: unknown widget type");
        }

        @ParameterizedTest(name = "{0}: non-leaf {1}, leaf {2}")
        @CsvSource({
                "KPI_SUMMARY, true, true",
                "MAP_PERFORMANCE, true, false",
                "REGULARITY_PERFORMANCE, true, true",
                "QUANTITY_PERFORMANCE, true, true",
                "SUPPLY_OUTAGE_REASONS, true, true",
                "SUPPLY_OUTAGE_DISTRIBUTION, true, false",
                "READING_SUBMISSION_STATUS, true, true",
                "READING_SUBMISSION_RATE, true, false",
                "SCHEME_STATUS, true, false",
                "SCHEME_PERFORMANCE_TABLE, true, false",
                "READING_COMPLIANCE, false, true"})
        @DisplayName("each widget goes only where its data exists (plan §4.1)")
        void placement(String type, boolean nonLeaf, boolean leaf) {
            for (String level : List.of("LGD_1", "LGD_4", "DEPARTMENT_2", "LGD_5", "LGD_6", "DEPARTMENT_5",
                    "DEPARTMENT_6")) {
                boolean isLeaf = DashboardLevel.valueOf(level).isLeaf();
                List<String> problems = problems(oneRow(level, 1, "[ { \"type\": \"" + type + "\" } ]"), ALL_LEVELS);
                if (isLeaf ? leaf : nonLeaf) {
                    assertThat(problems).as(level).isEmpty();
                } else {
                    assertThat(problems).as(level).containsExactly("levels." + level + ".rows[0].widgets[0].type: "
                            + type + (leaf ? " can be used only at a leaf level (5 or 6)"
                            : " can't be used at a leaf level (5 or 6)"));
                }
            }
        }

        @Test
        @DisplayName("a widget appears at most once per level")
        void duplicate() {
            assertThat(problemsAfter(doc -> rows(doc).addObject().put("columns", 1)
                    .putArray("widgets").addObject().put("type", "REGULARITY_PERFORMANCE")))
                    .containsExactly("levels.LGD_1.rows[3].widgets[0].type: REGULARITY_PERFORMANCE is already at "
                            + "levels.LGD_1.rows[2].widgets[0]; a widget appears at most once per level");
        }

        @Test
        @DisplayName("the same widget on two levels is fine")
        void sameWidgetOtherLevel() {
            assertThat(problemsAfter(doc -> ((ObjectNode) doc.get("levels"))
                    .set("LGD_2", doc.at("/levels/LGD_1").deepCopy()))).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"KPI_SUMMARY", "MAP_PERFORMANCE"})
        @DisplayName("a full-width widget in a wider row")
        void fullWidthInWideRow(String type) {
            assertThat(problems(oneRow("LGD_1", 2, "[ { \"type\": \"" + type + "\" } ]")))
                    .containsExactly(LGD_1_ROW_0 + ": " + type + " must be alone in a 1-column row");
        }

        @Test
        @DisplayName("a full-width widget beside another, each named")
        void fullWidthWithNeighbour() {
            assertThat(problems(oneRow("LGD_5", 2,
                    "[ { \"type\": \"READING_COMPLIANCE\" }, { \"type\": \"KPI_SUMMARY\" } ]"))).containsExactly(
                    "levels.LGD_5.rows[0]: READING_COMPLIANCE must be alone in a 1-column row",
                    "levels.LGD_5.rows[0]: KPI_SUMMARY must be alone in a 1-column row");
        }

        @Test
        @DisplayName("a full-width widget in an overfull 1-column row is reported once, as the row's count")
        void fullWidthOverfullRow() {
            assertThat(problems(oneRow("LGD_1", 1,
                    "[ { \"type\": \"KPI_SUMMARY\" }, { \"type\": \"SCHEME_STATUS\" } ]"))).containsExactly(
                    LGD_1_ROW_0 + ".widgets: a 1-column row holds at most 1 widget, but has 2");
        }
    }

    @Nested
    @DisplayName("V7 options")
    class Options {

        private List<String> problemsWithOptions(String level, String type, String optionsJson) {
            return problems(oneRow(level, 1, "[ { \"type\": \"" + type + "\", \"options\": " + optionsJson + " } ]"),
                    ALL_LEVELS);
        }

        private static String optionsPath(String level) {
            return "levels." + level + ".rows[0].widgets[0].options";
        }

        @ParameterizedTest
        @ValueSource(strings = {"[]", "\"TIME\"", "1", "null"})
        @DisplayName("options must be an object")
        void notAnObject(String options) {
            assertThat(problemsWithOptions("LGD_1", "REGULARITY_PERFORMANCE", options)).containsExactly(
                    optionsPath("LGD_1") + ": must be an object; leave it out for the widget's defaults");
        }

        @Test
        @DisplayName("an empty options object is the widget's defaults, for any type")
        void emptyOptions() {
            assertThat(problemsWithOptions("LGD_1", "SCHEME_STATUS", "{}")).isEmpty();
        }

        @Test
        @DisplayName("a type without options rejects any")
        void typeWithoutOptions() {
            assertThat(problemsWithOptions("LGD_1", "SCHEME_STATUS", "{ \"defaultViewBy\": \"TIME\" }"))
                    .containsExactly(optionsPath("LGD_1") + ".defaultViewBy: SCHEME_STATUS takes no options");
        }

        @Test
        @DisplayName("an option the type doesn't take, listing those it does")
        void unknownOption() {
            assertThat(problemsWithOptions("LGD_1", "KPI_SUMMARY", "{ \"defaultViewBy\": \"TIME\", \"title\": \"x\" }"))
                    .containsExactly(
                            optionsPath("LGD_1") + ".defaultViewBy: unknown option for KPI_SUMMARY; it takes kpis",
                            optionsPath("LGD_1") + ".title: unknown option for KPI_SUMMARY; it takes kpis");
            assertThat(problemsWithOptions("LGD_1", "QUANTITY_PERFORMANCE", "{ \"kpis\": [\"REGULARITY\"] }"))
                    .containsExactly(optionsPath("LGD_1") + ".kpis: unknown option for QUANTITY_PERFORMANCE; "
                            + "it takes defaultViewBy, defaultTimeScale");
        }

        @Test
        @DisplayName("kpis: any non-empty, distinct subset, in any order, at any level")
        void kpisValid() {
            assertThat(problemsWithOptions("LGD_1", "KPI_SUMMARY",
                    "{ \"kpis\": [\"CRITICAL_SCHEMES\", \"QUANTITY_MLD\"] }")).isEmpty();
            assertThat(problemsWithOptions("DEPARTMENT_6", "KPI_SUMMARY", "{ \"kpis\": [\"REGULARITY\"] }")).isEmpty();
        }

        @Test
        void kpisNotAList() {
            assertThat(problemsWithOptions("LGD_1", "KPI_SUMMARY", "{ \"kpis\": \"REGULARITY\" }")).containsExactly(
                    optionsPath("LGD_1") + ".kpis: must be a list of KPIs from SCHEMES_SUPPLYING_WATER, "
                            + "QUANTITY_MLD, QUANTITY_LPCD, REGULARITY, CRITICAL_SCHEMES");
        }

        @Test
        void kpisEmpty() {
            assertThat(problemsWithOptions("LGD_1", "KPI_SUMMARY", "{ \"kpis\": [] }")).containsExactly(
                    optionsPath("LGD_1") + ".kpis: must list at least one KPI; leave it out for all of them");
        }

        @Test
        @DisplayName("kpis: unknown, non-text and repeated entries, each with its index")
        void kpisBadEntries() {
            String allowed = "must be one of SCHEMES_SUPPLYING_WATER, QUANTITY_MLD, QUANTITY_LPCD, REGULARITY, "
                    + "CRITICAL_SCHEMES";
            assertThat(problemsWithOptions("LGD_1", "KPI_SUMMARY",
                    "{ \"kpis\": [\"REGULARITY\", \"LPCD\", 3, null, \"REGULARITY\"] }")).containsExactly(
                    optionsPath("LGD_1") + ".kpis[1]: " + allowed,
                    optionsPath("LGD_1") + ".kpis[2]: " + allowed,
                    optionsPath("LGD_1") + ".kpis[3]: " + allowed,
                    optionsPath("LGD_1") + ".kpis[4]: REGULARITY is listed more than once");
        }

        @ParameterizedTest
        @ValueSource(strings = {"REGULARITY_PERFORMANCE", "QUANTITY_PERFORMANCE", "SUPPLY_OUTAGE_DISTRIBUTION"})
        @DisplayName("defaultViewBy and defaultTimeScale at a non-leaf level")
        void chartOptionsNonLeaf(String type) {
            assertThat(problemsWithOptions("DEPARTMENT_3", type,
                    "{ \"defaultViewBy\": \"TIME\", \"defaultTimeScale\": \"QUARTER\" }")).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"REGULARITY_PERFORMANCE", "QUANTITY_PERFORMANCE"})
        @DisplayName("at a leaf the chart is time-only: defaultTimeScale yes, defaultViewBy no")
        void chartOptionsLeaf(String type) {
            assertThat(problemsWithOptions("LGD_5", type, "{ \"defaultTimeScale\": \"WEEK\" }")).isEmpty();
            assertThat(problemsWithOptions("LGD_5", type, "{ \"defaultViewBy\": \"TIME\" }")).containsExactly(
                    optionsPath("LGD_5") + ".defaultViewBy: can't be used at a leaf level (5 or 6)");
        }

        @ParameterizedTest
        @ValueSource(strings = {"\"time\"", "\"MAP\"", "1", "null", "[\"TIME\"]"})
        void badViewBy(String value) {
            assertThat(problemsWithOptions("LGD_1", "REGULARITY_PERFORMANCE", "{ \"defaultViewBy\": " + value + " }"))
                    .containsExactly(optionsPath("LGD_1") + ".defaultViewBy: must be one of GEOGRAPHY, TIME");
        }

        @ParameterizedTest
        @ValueSource(strings = {"\"month\"", "\"HOUR\"", "7", "null"})
        void badTimeScale(String value) {
            assertThat(problemsWithOptions("LGD_1", "SUPPLY_OUTAGE_DISTRIBUTION",
                    "{ \"defaultTimeScale\": " + value + " }")).containsExactly(optionsPath("LGD_1")
                    + ".defaultTimeScale: must be one of DAY, WEEK, MONTH, QUARTER, YEAR");
        }
    }

    @Nested
    @DisplayName("V8 nulls are reported with their path")
    class Nulls {

        @Test
        void nullRow() {
            assertThat(problemsAfter(doc -> rows(doc).set(1, NullNode.getInstance())))
                    .containsExactly("levels.LGD_1.rows[1]: must not be null");
        }

        @Test
        void nullWidget() {
            assertThat(problemsAfter(doc -> ((ArrayNode) doc.at("/levels/LGD_1/rows/2/widgets"))
                    .set(0, NullNode.getInstance())))
                    .containsExactly("levels.LGD_1.rows[2].widgets[0]: must not be null");
        }

        @ParameterizedTest
        @ValueSource(booleans = {true, false})
        @DisplayName("a missing or null type")
        void nullType(boolean explicitNull) {
            assertThat(problemsAfter(doc -> {
                ObjectNode widget = at(doc, "/levels/LGD_1/rows/2/widgets/0");
                if (explicitNull) {
                    widget.putNull("type");
                } else {
                    widget.remove("type");
                }
            })).containsExactly("levels.LGD_1.rows[2].widgets[0].type: is required");
        }

        @Test
        void nullRows() {
            assertThat(problemsAfter(doc -> at(doc, "/levels/LGD_1").putNull("rows")))
                    .containsExactly("levels.LGD_1: must set exactly one of \"useDefault\": true or \"rows\"");
        }
    }
}

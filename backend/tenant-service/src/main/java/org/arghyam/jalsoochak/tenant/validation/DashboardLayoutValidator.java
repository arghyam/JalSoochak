package org.arghyam.jalsoochak.tenant.validation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.arghyam.jalsoochak.tenant.dto.internal.DashboardLayoutConfigDTO;
import org.arghyam.jalsoochak.tenant.dto.internal.dashboardlayout.DashboardLevelLayoutDTO;
import org.arghyam.jalsoochak.tenant.dto.internal.dashboardlayout.DashboardRowDTO;
import org.arghyam.jalsoochak.tenant.dto.internal.dashboardlayout.DashboardWidgetDTO;
import org.arghyam.jalsoochak.tenant.enums.RegionTypeEnum;
import org.arghyam.jalsoochak.tenant.enums.dashboardlayout.DashboardKpi;
import org.arghyam.jalsoochak.tenant.enums.dashboardlayout.DashboardLevel;
import org.arghyam.jalsoochak.tenant.enums.dashboardlayout.DashboardLevelScope;
import org.arghyam.jalsoochak.tenant.enums.dashboardlayout.DashboardTimeScale;
import org.arghyam.jalsoochak.tenant.enums.dashboardlayout.DashboardViewBy;
import org.arghyam.jalsoochak.tenant.enums.dashboardlayout.DashboardWidgetOption;
import org.arghyam.jalsoochak.tenant.enums.dashboardlayout.DashboardWidgetType;
import org.arghyam.jalsoochak.tenant.exception.InvalidConfigValueException;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Write-time validation of a {@code DASHBOARD_LAYOUT} config value. Strict, so a mistake is a 400 while
 * someone is looking at it; the frontend reads the stored value leniently and falls back to its built-in
 * layouts for anything it can't draw.
 *
 * <p>Lists every problem at once, each as {@code path: message}, in one
 * {@link InvalidConfigValueException}, so a long layout can be fixed in one pass.</p>
 */
@Component
public class DashboardLayoutValidator {

    static final int SUPPORTED_VERSION = 1;
    /** The value is public, and the national page fetches it for every tenant. */
    static final int MAX_STORED_BYTES = 32 * 1024;
    static final int MAX_ROWS = 20;
    static final int MAX_COLUMNS = 3;
    /** Enough to show the pattern of a mistake; each one costs a re-parse. */
    static final int MAX_UNKNOWN_PROPERTIES_REPORTED = 50;

    private static final String ONE_OF_USE_DEFAULT_OR_ROWS = "must set exactly one of \"useDefault\": true or \"rows\"";

    private final ObjectMapper objectMapper;

    public DashboardLayoutValidator(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * @param raw          the value as sent, for what binding silently lost: properties the DTO doesn't
     *                     declare, and the fraction of a number bound to an integer
     * @param config       the value bound from {@code raw}
     * @param tenantLevels the levels the tenant's location hierarchies have; a level key outside them is
     *                     rejected
     * @throws InvalidConfigValueException listing every problem found
     */
    public void validate(JsonNode raw, DashboardLayoutConfigDTO config, Set<DashboardLevel> tenantLevels) {
        List<String> problems = problems(raw, config, tenantLevels);
        if (!problems.isEmpty()) {
            throw new InvalidConfigValueException("DASHBOARD_LAYOUT has " + problems.size()
                    + (problems.size() == 1 ? " problem: " : " problems: ") + String.join("; ", problems));
        }
    }

    /** Every problem, each as {@code path: message}, in document order within each check. */
    List<String> problems(JsonNode raw, DashboardLayoutConfigDTO config, Set<DashboardLevel> tenantLevels) {
        List<String> problems = new ArrayList<>(unknownProperties(raw));

        if (config.version() == null) {
            problems.add("version: is required");
        } else if (config.version() != SUPPORTED_VERSION || fractional(raw.path("version"))) {
            problems.add("version: must be " + SUPPORTED_VERSION);
        }
        storedSize(config, problems);
        if (config.levels() != null) {
            JsonNode rawLevels = raw.path("levels");
            config.levels().forEach((key, layout) -> level(key, layout, rawLevels.path(key), tenantLevels, problems));
        }
        return problems;
    }

    /**
     * Whether {@code value} is a number with a fractional part. Binding truncates one to an integer without a
     * word ({@code 2.5} to {@code 2}), so the raw value is checked; {@code 2.0} is a whole number.
     */
    private static boolean fractional(JsonNode value) {
        return value.isNumber() && !value.canConvertToExactIntegral();
    }

    /** The properties the document has but the DTO does not declare; {@code options} is open and isn't searched. */
    private List<String> unknownProperties(JsonNode raw) {
        try {
            return UnknownProperties.find(objectMapper, raw, DashboardLayoutConfigDTO.class,
                            MAX_UNKNOWN_PROPERTIES_REPORTED).stream()
                    .map(path -> path + ": unknown property")
                    .toList();
        } catch (JsonProcessingException e) {
            // Not expected: the caller bound the same tree with every other check Jackson makes.
            throw new InvalidConfigValueException("DASHBOARD_LAYOUT can't be read: " + e.getOriginalMessage(), e);
        }
    }

    private void storedSize(DashboardLayoutConfigDTO config, List<String> problems) {
        int bytes;
        try {
            bytes = objectMapper.writeValueAsBytes(config).length;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("DASHBOARD_LAYOUT can't be serialised", e);
        }
        if (bytes > MAX_STORED_BYTES) {
            problems.add("(document): must be at most " + MAX_STORED_BYTES + " bytes as stored, but is " + bytes);
        }
    }

    private static void level(String key, DashboardLevelLayoutDTO layout, JsonNode rawLayout,
                              Set<DashboardLevel> tenantLevels, List<String> problems) {
        String path = "levels." + key;
        Optional<DashboardLevel> known = DashboardLevel.fromKey(key);
        if (known.isEmpty()) {
            problems.add(path + ": unknown level; use LGD_1 to LGD_6 or DEPARTMENT_1 to DEPARTMENT_6");
            return;
        }
        DashboardLevel level = known.get();
        if (!tenantLevels.contains(level)) {
            problems.add(path + ": " + missingLevel(level, tenantLevels));
        }
        if (layout == null) {
            problems.add(path + ": " + ONE_OF_USE_DEFAULT_OR_ROWS);
            return;
        }
        if (Boolean.FALSE.equals(layout.useDefault())) {
            problems.add(path + ".useDefault: can only be true; leave it out to give \"rows\"");
        } else if (Boolean.TRUE.equals(layout.useDefault()) == (layout.rows() != null)) {
            problems.add(path + ": " + ONE_OF_USE_DEFAULT_OR_ROWS);
        }
        if (layout.rows() != null) {
            rows(level, path + ".rows", layout.rows(), rawLayout.path("rows"), problems);
        }
    }

    /** {@code this tenant's LGD hierarchy has no level 6 (it has levels 1-5)} */
    private static String missingLevel(DashboardLevel level, Set<DashboardLevel> tenantLevels) {
        RegionTypeEnum hierarchy = level.getHierarchy();
        SortedSet<Integer> has = tenantLevels.stream()
                .filter(l -> l.getHierarchy() == hierarchy)
                .map(DashboardLevel::getLevelNumber)
                .collect(Collectors.toCollection(TreeSet::new));
        if (has.isEmpty()) {
            return "this tenant has no " + hierarchy + " hierarchy";
        }
        return "this tenant's " + hierarchy + " hierarchy has no level " + level.getLevelNumber()
                + " (it has " + describe(has) + ")";
    }

    /** {@code level 1}, {@code levels 1-5} or {@code levels 1, 2, 4} */
    private static String describe(SortedSet<Integer> levelNumbers) {
        if (levelNumbers.size() == 1) {
            return "level " + levelNumbers.first();
        }
        if (levelNumbers.last() - levelNumbers.first() == levelNumbers.size() - 1) {
            return "levels " + levelNumbers.first() + "-" + levelNumbers.last();
        }
        return "levels " + levelNumbers.stream().map(String::valueOf).collect(Collectors.joining(", "));
    }

    private static void rows(DashboardLevel level, String path, List<DashboardRowDTO> rows, JsonNode rawRows,
                             List<String> problems) {
        if (rows.isEmpty() || rows.size() > MAX_ROWS) {
            problems.add(path + ": must have 1 to " + MAX_ROWS + " rows, but has " + rows.size()
                    + "; use \"useDefault\": true for the built-in layout");
        }
        Map<DashboardWidgetType, String> placed = new EnumMap<>(DashboardWidgetType.class);
        for (int i = 0; i < rows.size(); i++) {
            row(level, path + "[" + i + "]", rows.get(i), rawRows.path(i), placed, problems);
        }
    }

    private static void row(DashboardLevel level, String path, DashboardRowDTO row, JsonNode rawRow,
                            Map<DashboardWidgetType, String> placed, List<String> problems) {
        if (row == null) {
            problems.add(path + ": must not be null");
            return;
        }
        Integer sentColumns = row.columns();
        boolean columnsValid = sentColumns != null && sentColumns >= 1 && sentColumns <= MAX_COLUMNS
                && !fractional(rawRow.path("columns"));
        int columns = columnsValid ? sentColumns : 0;
        if (sentColumns == null) {
            problems.add(path + ".columns: is required");
        } else if (!columnsValid) {
            problems.add(path + ".columns: must be 1, 2 or 3");
        }
        List<DashboardWidgetDTO> widgets = row.widgets();
        if (widgets == null) {
            problems.add(path + ".widgets: is required");
            return;
        }
        boolean countValid = !widgets.isEmpty() && (!columnsValid || widgets.size() <= columns);
        if (widgets.isEmpty()) {
            problems.add(path + ".widgets: must have at least one widget");
        } else if (!countValid) {
            problems.add(path + ".widgets: a " + columns + "-column row holds at most " + columns
                    + (columns == 1 ? " widget" : " widgets") + ", but has " + widgets.size());
        }
        for (int i = 0; i < widgets.size(); i++) {
            Optional<DashboardWidgetType> type = widget(level, path + ".widgets[" + i + "]", widgets.get(i), placed,
                    problems);
            // Checked only once the row's shape is valid, so one mistake isn't reported twice.
            if (type.isPresent() && type.get().isFullWidth() && columnsValid && countValid
                    && (columns != 1 || widgets.size() != 1)) {
                problems.add(path + ": " + type.get() + " must be alone in a 1-column row");
            }
        }
    }

    /** Checks one widget; its type, when known. */
    private static Optional<DashboardWidgetType> widget(DashboardLevel level, String path, DashboardWidgetDTO widget,
                                                        Map<DashboardWidgetType, String> placed,
                                                        List<String> problems) {
        if (widget == null) {
            problems.add(path + ": must not be null");
            return Optional.empty();
        }
        if (widget.type() == null) {
            problems.add(path + ".type: is required");
            return Optional.empty();
        }
        Optional<DashboardWidgetType> known = DashboardWidgetType.fromName(widget.type());
        if (known.isEmpty()) {
            problems.add(path + ".type: unknown widget type \"" + widget.type() + "\"; use one of "
                    + names(DashboardWidgetType.values()));
            return Optional.empty();
        }
        DashboardWidgetType type = known.get();
        if (!type.getLevels().includes(level)) {
            problems.add(path + ".type: " + type + " " + outOfScope(type.getLevels()));
        }
        String earlier = placed.putIfAbsent(type, path);
        if (earlier != null) {
            problems.add(path + ".type: " + type + " is already at " + earlier + "; a widget appears at most once"
                    + " per level");
        }
        options(type, level, path + ".options", widget.options(), problems);
        return known;
    }

    private static String outOfScope(DashboardLevelScope scope) {
        return switch (scope) {
            case NON_LEAF_LEVELS -> "can't be used at a leaf level (5 or 6)";
            case LEAF_LEVELS -> "can be used only at a leaf level (5 or 6)";
            case ALL_LEVELS -> throw new IllegalArgumentException("every level is in scope");
        };
    }

    private static void options(DashboardWidgetType type, DashboardLevel level, String path, JsonNode options,
                                List<String> problems) {
        if (options == null) {
            return;
        }
        if (!options.isObject()) {
            problems.add(path + ": must be an object; leave it out for the widget's defaults");
            return;
        }
        Map<DashboardWidgetOption, DashboardLevelScope> allowed = type.getOptions();
        for (Map.Entry<String, JsonNode> field : options.properties()) {
            String optionPath = path + "." + field.getKey();
            Optional<DashboardWidgetOption> option = DashboardWidgetOption.fromJsonName(field.getKey())
                    .filter(allowed::containsKey);
            if (option.isEmpty()) {
                problems.add(optionPath + ": " + (allowed.isEmpty() ? type + " takes no options"
                        : "unknown option for " + type + "; it takes " + allowed.keySet().stream()
                        .map(DashboardWidgetOption::getJsonName).collect(Collectors.joining(", "))));
                continue;
            }
            DashboardLevelScope scope = allowed.get(option.get());
            if (!scope.includes(level)) {
                problems.add(optionPath + ": " + outOfScope(scope));
                continue;
            }
            switch (option.get()) {
                case KPIS -> kpis(optionPath, field.getValue(), problems);
                case DEFAULT_VIEW_BY -> oneOf(optionPath, field.getValue(), DashboardViewBy.values(), problems);
                case DEFAULT_TIME_SCALE -> oneOf(optionPath, field.getValue(), DashboardTimeScale.values(), problems);
            }
        }
    }

    private static void kpis(String path, JsonNode value, List<String> problems) {
        if (!value.isArray()) {
            problems.add(path + ": must be a list of KPIs from " + names(DashboardKpi.values()));
            return;
        }
        if (value.isEmpty()) {
            problems.add(path + ": must list at least one KPI; leave it out for all of them");
            return;
        }
        Set<DashboardKpi> seen = EnumSet.noneOf(DashboardKpi.class);
        for (int i = 0; i < value.size(); i++) {
            String itemPath = path + "[" + i + "]";
            Optional<DashboardKpi> kpi = constant(value.get(i), DashboardKpi.values());
            if (kpi.isEmpty()) {
                problems.add(itemPath + ": must be one of " + names(DashboardKpi.values()));
            } else if (!seen.add(kpi.get())) {
                problems.add(itemPath + ": " + kpi.get() + " is listed more than once");
            }
        }
    }

    private static <E extends Enum<E>> void oneOf(String path, JsonNode value, E[] constants, List<String> problems) {
        if (constant(value, constants).isEmpty()) {
            problems.add(path + ": must be one of " + names(constants));
        }
    }

    /** The constant named by a text node, matched exactly. */
    private static <E extends Enum<E>> Optional<E> constant(JsonNode value, E[] constants) {
        return value.isTextual()
                ? Arrays.stream(constants).filter(c -> c.name().equals(value.textValue())).findFirst()
                : Optional.empty();
    }

    private static String names(Enum<?>[] constants) {
        return Arrays.stream(constants).map(Enum::name).collect(Collectors.joining(", "));
    }
}

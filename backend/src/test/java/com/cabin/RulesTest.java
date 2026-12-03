package com.cabin;

import static com.cabin.Fields.*;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class RulesTest {
    static final Path DATA = Path.of("..", "data");
    static final Path FIXTURES = DATA.resolve("03_异常与边界");

    static List<Map<String, Object>> fixture(String name) throws Exception {
        return CsvFiles.parse(Files.readString(FIXTURES.resolve(name + ".csv"))).stream().map(CsvFiles.Line::data).toList();
    }

    @Test
    void ac13PublicationAndReceiptDetermineMonth() throws Exception {
        for (var item : fixture("period_cases")) assertEquals(item.get("expected_period"), Events.period(item), str(item, "case_id"));
    }

    @Test
    void ac15ApprovedEventsPlusFullAttendance() {
        var person = row("employee_id", "EMP", "base_id", "BASE", "team_id", "TEAM", "qualification", "CREW");
        var work = row("employee_id", "EMP", "attendance_id", "ATT", "revision_id", "R1",
                "duty_days", 20, "absence_days", 0, "flight_minutes", 3600);
        var events = List.of(row("event_id", "EV1", "employee_id", "EMP", "points_snapshot", "2.00"),
                row("event_id", "EV2", "employee_id", "EMP", "points_snapshot", "-1.00"));
        var result = Scoring.monthly("2025-03", List.of(person), List.of(work), events).get(0).result();
        assertEquals("1.00", result.get("event_points"));
        assertEquals("2.00", result.get("raw_score"));
        assertEquals("102.00", result.get("total_score"));
        assertEquals(3600, result.get("flight_minutes"));
        assertThrows(Problem.class, () -> Scoring.monthly("2025-03", List.of(person), List.of(), events));
    }

    @Test
    void ac18GroupingThresholdAndOwnership() throws Exception {
        var rows = fixture("grouping_cases");
        var scored = rows.stream().map(item -> {
            item.putAll(row("total_score", "100.00", "flight_minutes", 100, "participation_status", "PARTICIPATING"));
            return new Scoring.Scored(item, List.of());
        }).toList();
        Scoring.rank(scored);
        for (var row : rows) assertEquals(row.get("expected_group"), row.get("group_code"), str(row, "employee_id"));
    }

    @Test
    void ac19And20CompetitionRanking() throws Exception {
        var fixtures = fixture("ranking_cases").stream().collect(Collectors.groupingBy(item -> str(item, "case_id")));
        fixtures.forEach((key, rows) -> {
            var expected = rows.stream().collect(Collectors.toMap(item -> str(item, "employee_id"), item -> new java.util.LinkedHashMap<>(item)));
            Scoring.rankGroup("CREW", rows);
            for (var row : rows) {
                var wanted = expected.get(str(row, "employee_id"));
                for (String field : List.of("rank_no", "group_size", "grade"))
                    assertEquals(str(wanted, field), str(row, field), key + " " + str(row, "employee_id") + " " + field);
            }
        });
    }

    @Test
    void ac23To25CycleFixtures() throws Exception {
        for (var item : fixture("aggregate_cases")) {
            String cycle = str(item, "cycle_id");
            String label = str(item, "case_id");
            var periods = Performance.months(cycle);
            var raw = str(item, "monthly_raw").split(";", -1);
            var full = str(item, "monthly_full").split(";", -1);
            var worked = str(item, "monthly_worked").split(";", -1);
            var months = new ArrayList<List<Map<String, Object>>>();
            for (int month = 0; month < periods.size(); month++) {
                if (month >= raw.length || raw[month].isEmpty() || month >= worked.length || worked[month].isEmpty()) {
                    months.add(List.of());
                    continue;
                }
                months.add(List.of(row("employee_id", "EMP", "base_id", "BASE", "team_id", "TEAM", "qualification", "CREW",
                        "period_id", periods.get(month), "raw_score", raw[month], "attendance_points", full[month], "flight_minutes", 10,
                        "participation_status", worked[month].equals("1") ? "PARTICIPATING" : "NOT_PARTICIPATING")));
            }
            if (!"YES".equals(str(item, "records_complete"))) {
                assertEquals("MISSING_MONTH", assertThrows(Problem.class, () -> Scoring.aggregate(cycle, months)).code, label);
                continue;
            }
            var result = Scoring.aggregate(cycle, months).get(0).result();
            assertEquals(str(item, "expected_work_months"), str(result, "work_months"), label);
            assertEquals(str(item, "expected_raw_sum"), str(result, "raw_sum"), label);
            assertEquals(str(item, "expected_bonus"), str(result, "bonus"), label);
            assertEquals(str(item, "expected_score"), str(result, "total_score"), label);
        }
    }

    @Test
    void ac29ClockBoundary() throws Exception {
        for (var item : fixture("publication_clock_cases")) {
            boolean open = Workflow.open(OffsetDateTime.parse(str(item, "clock_at")).toInstant(),
                    time(item, "start_at"), time(item, "end_at"));
            assertEquals("YES".equals(str(item, "expected_can_appeal")), open, str(item, "case_id"));
        }
    }

    @Test
    void ac34SpreadsheetFormulaCharactersAreEscaped() {
        String csv = CsvFiles.print(List.of(row("A", "=1+1", "B", "+text", "C", "-text", "D", "@text", "E", "-2.50")),
                List.of("A", "B", "C", "D", "E"));
        var record = CsvFiles.parse(csv).get(0).data();
        assertEquals(row("A", "'=1+1", "B", "'+text", "C", "'-text", "D", "'@text", "E", "-2.50"), record);
    }
}

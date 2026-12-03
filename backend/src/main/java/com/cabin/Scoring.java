package com.cabin;

import static com.cabin.Fields.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

final class Scoring {
    private static final BigDecimal BASE = BigDecimal.valueOf(100);

    record Scored(Map<String, Object> result, List<Map<String, Object>> sources) {}

    private Scoring() {}

    static List<Scored> monthly(String month, List<Map<String, Object>> employees, List<Map<String, Object>> attendance,
                                List<Map<String, Object>> events) {
        var attendanceByEmployee = attendance.stream().collect(Collectors.toMap(r -> str(r, "employee_id"), Function.identity()));
        var eventsByEmployee = events.stream().collect(Collectors.groupingBy(r -> str(r, "employee_id")));
        var scored = new ArrayList<Scored>();
        for (var person : employees) {
            String employee = str(person, "employee_id");
            var worked = attendanceByEmployee.get(employee);
            check(worked != null, 422, "MISSING_ATTENDANCE", "缺少 " + employee + " 的 " + month + " 考勤");
            var result = personResult(person);
            result.put("period_id", month);
            var sources = new ArrayList<Map<String, Object>>();
            boolean participates = number(worked, "duty_days") > 0;
            int bonus = participates && number(worked, "absence_days") == 0 ? 1 : 0;
            BigDecimal eventPoints = BigDecimal.ZERO;
            var effective = eventsByEmployee.getOrDefault(employee, List.of());
            for (var event : effective) {
                BigDecimal points = money(event, "points_snapshot");
                eventPoints = eventPoints.add(points);
                sources.add(row("source_type", "EVENT", "source_id", event.get("event_id"),
                        "source_revision", event.get("revision_id"), "points", decimal(points), "period_id", month,
                        "explanation", str(event, "rule_id") + " v" + str(event, "rule_version") + " · " + str(event, "description")));
            }
            sources.add(row("source_type", "ATTENDANCE", "source_id", worked.get("attendance_id"),
                    "source_revision", worked.get("revision_id"), "points", decimal(BigDecimal.valueOf(bonus)), "period_id", month,
                    "explanation", bonus == 1 ? "本月全勤" : "本月未得全勤分"));
            BigDecimal raw = eventPoints.add(BigDecimal.valueOf(bonus));
            result.putAll(row("approved_event_count", effective.size(), "event_points", decimal(eventPoints),
                    "attendance_points", decimal(BigDecimal.valueOf(bonus)), "raw_score", participates ? decimal(raw) : null,
                    "total_score", participates ? decimal(BASE.add(raw)) : null, "flight_minutes", number(worked, "flight_minutes"),
                    "participation_status", participates ? "PARTICIPATING" : "NOT_PARTICIPATING"));
            scored.add(new Scored(result, sources));
        }
        rank(scored);
        return scored;
    }

    static List<Scored> aggregate(String cycle, List<List<Map<String, Object>>> months) {
        var people = new LinkedHashMap<String, List<Map<String, Object>>>();
        for (var month : months) {
            for (var result : month) people.computeIfAbsent(str(result, "employee_id"), key -> new ArrayList<>()).add(result);
        }
        var scored = new ArrayList<Scored>();
        for (var pair : people.entrySet()) {
            var monthly = pair.getValue();
            check(monthly.size() == months.size(), 422, "MISSING_MONTH", "月份明细不完整 " + pair.getKey());
            var result = personResult(monthly.get(monthly.size() - 1));
            result.put("cycle_id", cycle);
            var sources = new ArrayList<Map<String, Object>>();
            BigDecimal raw = BigDecimal.ZERO;
            int workMonths = 0;
            int fullMonths = 0;
            int minutes = 0;
            for (var month : monthly) {
                boolean worked = "PARTICIPATING".equals(str(month, "participation_status"));
                if (worked) {
                    raw = raw.add(money(month, "raw_score"));
                    workMonths++;
                    if (money(month, "attendance_points").intValueExact() == 1) fullMonths++;
                    minutes = Math.addExact(minutes, number(month, "flight_minutes"));
                }
                sources.add(row("source_type", "MONTHLY_RESULT", "source_id", month.get("result_id"),
                        "source_revision", month.get("version_id"), "version_id", month.get("version_id"),
                        "period_id", month.get("period_id"), "points", month.get("raw_score"), "explanation", worked ? "月度裸分" : "该月未参评"));
            }
            int bonus = fullMonths == months.size() ? (months.size() == 12 ? 4 : 2) : 0;
            sources.add(row("source_type", "CYCLE_BONUS", "source_id", cycle, "source_revision", RULE_SET,
                    "points", decimal(BigDecimal.valueOf(bonus)), "explanation", "周期额外全勤分"));
            String total = workMonths == 0 ? null : decimal(BASE.add(raw.add(BigDecimal.valueOf(bonus))
                    .divide(BigDecimal.valueOf(workMonths), 2, RoundingMode.HALF_UP)));
            result.putAll(row("work_months", workMonths, "raw_sum", decimal(raw), "bonus", decimal(BigDecimal.valueOf(bonus)),
                    "total_score", total, "flight_minutes", minutes, "participation_status",
                    workMonths == 0 ? "NOT_PARTICIPATING" : "PARTICIPATING"));
            scored.add(new Scored(result, sources));
        }
        rank(scored);
        return scored;
    }

    private static Map<String, Object> personResult(Map<String, Object> person) {
        return row("employee_id", person.get("employee_id"), "base_id", person.get("base_id"), "team_id", person.get("team_id"),
                "qualification", person.get("qualification"), "rank_no", null, "group_size", null, "group_code", null, "grade", null);
    }

    static void rank(List<Scored> scored) {
        var bases = new HashMap<String, Map<String, List<Map<String, Object>>>>();
        for (var item : scored) {
            var result = item.result();
            if (!"PARTICIPATING".equals(str(result, "participation_status"))) continue;
            bases.computeIfAbsent(str(result, "base_id"), base -> new HashMap<>())
                    .computeIfAbsent(str(result, "qualification"), qualification -> new ArrayList<>()).add(result);
        }
        for (var groups : bases.values()) {
            merge(groups, "TRAINEE", "PROBATION");
            merge(groups, "PROBATION", "CREW");
            groups.forEach(Scoring::rankGroup);
        }
    }

    private static void merge(Map<String, List<Map<String, Object>>> groups, String from, String into) {
        var members = groups.get(from);
        if (members != null && members.size() < 35) {
            groups.computeIfAbsent(into, group -> new ArrayList<>()).addAll(groups.remove(from));
        }
    }

    static void rankGroup(String group, List<Map<String, Object>> results) {
        Comparator<Map<String, Object>> order = Comparator.<Map<String, Object>, BigDecimal>comparing(r -> money(r, "total_score"))
                .thenComparingInt(r -> number(r, "flight_minutes")).reversed();
        results.sort(order.thenComparing(r -> str(r, "employee_id")));
        int size = results.size();
        int rank = 0;
        Map<String, Object> previous = null;
        for (int index = 0; index < size; index++) {
            var item = results.get(index);
            if (previous == null || order.compare(previous, item) != 0) rank = index + 1;
            String grade = rank <= cutoff(size, 10) ? "A" : rank <= cutoff(size, 30) ? "B"
                    : rank <= cutoff(size, 90) ? "C" : rank <= cutoff(size, 95) ? "D" : "E";
            item.putAll(row("group_code", group, "group_size", size, "rank_no", rank, "grade", grade));
            previous = item;
        }
    }

    private static int cutoff(int size, int percent) {
        return (size * percent + 99) / 100;
    }
}

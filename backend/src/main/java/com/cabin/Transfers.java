package com.cabin;

import static com.cabin.Fields.*;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

@Service
class Transfers {
    private static final Map<String, List<String>> COLUMNS = Map.of(
            "employees", List.of("employee_id", "display_name", "base_id", "team_id", "qualification", "hire_date", "status"),
            "assignments", List.of("assignment_id", "employee_id", "home_base_id", "destination_base_id", "position_code", "start_at", "end_at", "status"),
            "events", List.of("event_id", "employee_id", "rule_id", "rule_version", "source_type", "occurred_on", "issued_on", "received_on",
                    "flight_no", "source_no", "description", "points_snapshot", "status"),
            "results", List.of("result_id", "employee_id", "period_id", "cycle_id", "base_id", "team_id", "group_code", "rank_no", "group_size", "grade",
                    "total_score", "flight_minutes", "version_id", "participation_status"));
    private final Store store;
    private final Identity identity;
    private final Personnel personnel;
    private final Events events;
    private final Performance performance;
    private final Clock clock;

    Transfers(Store store, Identity identity, Personnel personnel, Events events, Performance performance, Clock clock) {
        this.store = store;
        this.identity = identity;
        this.personnel = personnel;
        this.events = events;
        this.performance = performance;
        this.clock = clock;
    }

    Map<String, Object> importCsv(Identity.Actor actor, String kind, String mode, String contents, String trace) {
        allow(actor.role("TEAM_ASSISTANT", "DEPT_REVIEWER", "SYSTEM_ADMIN"));
        check(Set.of("PREVIEW", "COMMIT").contains(mode), 422, "INVALID_MODE", "导入模式无效");
        check(Set.of("employees", "assignments", "events", "attendance").contains(kind), 404, "NOT_FOUND", "导入类型无效");
        if (kind.equals("employees")) allow(actor.role("SYSTEM_ADMIN", "DEPT_REVIEWER"));
        else allow(actor.role("TEAM_ASSISTANT", "DEPT_REVIEWER"));
        String signature = digest(actor.id() + "|" + kind + "|" + mode + "|" + digest(contents));
        var previous = store.find("import-hashes", signature);
        if (previous.isPresent()) return previous.get();
        var rows = CsvFiles.parse(contents);
        check(!rows.isEmpty() && rows.size() <= 10000, 422, "INVALID_BATCH_SIZE", "每批须有 1 至 10000 行");
        var errors = new ArrayList<Map<String, Object>>();
        var additions = new ArrayList<Map<String, Object>>();
        var keys = new HashSet<String>();
        var rowIds = new HashSet<String>();
        for (var line : rows) {
            var value = line.data();
            try {
                String key = validateRow(actor, kind, value);
                String id = str(value, switch (kind) {
                    case "assignments" -> "assignment_id";
                    case "attendance" -> "attendance_id";
                    default -> "employee_id";
                });
                check(keys.add(key) && (id.isEmpty() || kind.equals("events") || rowIds.add(id)),
                        422, "DUPLICATE_ROW", "该业务键在文件中重复");
                var prior = existing(kind, key);
                if (prior == null) {
                    if (kind.equals("attendance")) check(store.find("attendance", id).isEmpty(), 409, "DUPLICATE_ATTENDANCE_ID", "考勤编号重复");
                    additions.add(value);
                } else {
                    check(sameFact(kind, prior, value), 409, "EXISTING_FACT_CHANGED", "已有记录请通过更正流程处理");
                }
            } catch (Problem problem) {
                errors.add(row("row_number", line.rowNumber(), "code", problem.code, "message", problem.getMessage(),
                        "field", errorField(problem.code)));
            }
        }
        String batchId = id();
        String state = errors.isEmpty() ? mode.equals("PREVIEW") ? "VALIDATED" : "COMMITTED" : "REJECTED";
        var outcome = row("batch_id", batchId, "status", state, "total_rows", rows.size(), "errors", errors,
                "new_rows", errors.isEmpty() ? additions.size() : 0,
                "skipped_rows", errors.isEmpty() ? rows.size() - additions.size() : 0, "traceId", trace);
        if ("COMMITTED".equals(state)) {
            for (var value : additions) {
                switch (kind) {
                    case "employees" -> personnel.saveEmployee(actor, "", value, trace);
                    case "assignments" -> personnel.assignment(actor, "", "WRITE", value, trace);
                    case "events" -> events.create(actor, value, trace);
                    case "attendance" -> addAttendance(value);
                    default -> throw new IllegalStateException(kind);
                }
            }
        }
        if (!"REJECTED".equals(state)) store.insert("import-hashes", signature, kind, outcome);
        identity.audit(actor, "personnel", "imports", batchId, mode, null, state, trace);
        return outcome;
    }

    private String validateRow(Identity.Actor actor, String kind, Map<String, Object> input) {
        if (!kind.equals("employees")) personnel.employee(actor, required(input, "employee_id"));
        return switch (kind) {
            case "employees" -> {
                personnel.validateEmployee(input);
                yield required(input, "employee_id");
            }
            case "assignments" -> {
                check(!input.containsKey("status"), 422, "INVALID_FIELD", "在线派驻导入需先创建草稿");
                personnel.validateAssignment(input);
                yield required(input, "assignment_id");
            }
            case "attendance" -> {
                personnel.validateAttendance(input);
                required(input, "attendance_id");
                yield required(input, "employee_id") + "|" + required(input, "period_id");
            }
            case "events" -> {
                check(List.of("status", "points_snapshot", "reviewed_by").stream().noneMatch(input::containsKey),
                        422, "INVALID_FIELD", "在线事件导入不接收审批状态及分值");
                var employee = personnel.employee(actor, required(input, "employee_id"));
                check("ACTIVE".equals(str(employee, "status")), 422, "EMPLOYEE_INACTIVE", "停用员工不能新建事件");
                events.validate(input);
                yield required(input, "source_no");
            }
            default -> throw new IllegalStateException(kind);
        };
    }

    private Map<String, Object> existing(String kind, String key) {
        return switch (kind) {
            case "events" -> store.find("event-sources", key).map(r -> store.get(kind, str(r, "event_id"))).orElse(null);
            case "attendance" -> store.find("attendance-keys", key).map(r -> store.get(kind, str(r, "attendance_id"))).orElse(null);
            default -> store.find(kind, key).orElse(null);
        };
    }

    private boolean sameFact(String kind, Map<String, Object> current, Map<String, Object> submitted) {
        var fields = switch (kind) {
            case "attendance" -> List.of("attendance_id", "employee_id", "period_id", "duty_days", "absence_days", "flight_minutes", "flight_count");
            case "events" -> COLUMNS.get(kind).stream().filter(field -> !Set.of("event_id", "status", "points_snapshot").contains(field)).toList();
            case "assignments" -> COLUMNS.get(kind).stream().filter(field -> !field.equals("status")).toList();
            default -> COLUMNS.get(kind);
        };
        return fields.stream().allMatch(field -> {
            if (kind.equals("assignments") && Set.of("start_at", "end_at").contains(field)) return time(current, field).isEqual(time(submitted, field));
            return str(current, field).equals(str(submitted, field));
        });
    }

    private String errorField(String code) {
        return switch (code) {
            case "UNKNOWN_EMPLOYEE", "EMPLOYEE_INACTIVE" -> "employee_id";
            case "UNKNOWN_ORG", "INVALID_ORG" -> "team_id";
            case "INVALID_QUALIFICATION" -> "qualification";
            case "INVALID_STATUS" -> "status";
            case "INVALID_BASE" -> "destination_base_id";
            case "INVALID_INTERVAL" -> "start_at";
            case "INVALID_ATTENDANCE" -> "duty_days";
            case "DUPLICATE_ATTENDANCE_ID" -> "attendance_id";
            case "UNKNOWN_RULE", "RULE_NOT_EFFECTIVE" -> "rule_id";
            case "INVALID_CATEGORY" -> "category";
            case "INVALID_SOURCE_TYPE" -> "source_type";
            case "INVALID_DATE" -> "occurred_on";
            case "UNKNOWN_PERIOD" -> "received_on";
            case "MISSING_ISSUED_DATE" -> "issued_on";
            case "POINTS_MISMATCH" -> "points_snapshot";
            case "DUPLICATE_SOURCE" -> "source_no";
            default -> null;
        };
    }

    private void addAttendance(Map<String, Object> value) {
        var row = personnel.attendanceRow(value);
        String id = str(row, "attendance_id");
        String period = str(row, "period_id");
        String key = str(row, "employee_id") + "|" + period;
        store.insert("attendance", id, period, row);
        store.insert("attendance-keys", key, "", row("attendance_id", id));
        store.insert("attendance-revisions", str(row, "revision_id"), id, row);
    }

    List<Map<String, Object>> offlineEventErrors(String contents) {
        var errors = new ArrayList<Map<String, Object>>();
        var seen = new HashSet<String>();
        for (var line : CsvFiles.parse(contents)) {
            try {
                var input = line.data();
                var facts = events.validate(input);
                check(money(input, "points_snapshot").compareTo(money(facts, "points_snapshot")) == 0, 422, "POINTS_MISMATCH", "分值与规则版本不符");
                String source = str(input, "source_no");
                check(seen.add(source) && store.find("event-sources", source).isEmpty(), 422, "DUPLICATE_SOURCE", "事件来源号重复");
            } catch (Problem error) {
                errors.add(row("row_number", line.rowNumber(), "code", error.code, "field", errorField(error.code), "message", error.getMessage()));
            }
        }
        return errors;
    }

    Object export(Identity.Actor actor, String kind, Map<String, Object> input, String trace) {
        check(COLUMNS.containsKey(kind), 404, "NOT_FOUND", "导出类型无效");
        check("CSV".equalsIgnoreCase(required(input, "format")), 422, "INVALID_FORMAT", "导出格式须为 CSV");
        if (!kind.equals("results")) allow(!actor.role("EMPLOYEE"));
        var filters = new LinkedHashMap<String, String>();
        Api.object(input.get("filters")).forEach((key, value) -> {
            if (value != null) filters.put(key, value.toString());
        });
        Api.checkFilters(actor, personnel, filters);
        List<Map<String, Object>> rows;
        String version = "";
        if (kind.equals("results")) {
            String period = filters.getOrDefault("period_id", filters.getOrDefault("cycle_id", ""));
            check(!period.isBlank(), 422, "REQUIRED", "绩效导出须指定月份或周期");
            var selected = performance.resolve(actor, period, filters, true);
            version = str(selected, "version_id");
            rows = performance.results(actor, selected, filters);
        } else {
            rows = Api.filterDomain(personnel.visible(actor, kind), kind, filters, store);
        }
        String id = id();
        String expires = clock.instant().plusSeconds(3600).toString();
        var task = row("task_id", id, "status", "SUCCEEDED", "status_url", "/api/v1/export-tasks/" + id,
                "download_url", "/api/v1/export-tasks/" + id + "/download", "expires_at", expires,
                "actor_id", actor.id(), "role", actor.role(), "scope", actor.scope(), "scope_id", actor.scopeId(),
                "employee", actor.employeeId(), "version_id", version.isEmpty() ? null : version,
                "kind", kind, "csv", CsvFiles.print(rows, COLUMNS.get(kind)));
        store.insert("exports", id, actor.id(), task);
        identity.audit(actor, "reporting", "exports", id, "CSV_" + kind, null, version, trace);
        return taskView(task);
    }

    Map<String, Object> exportTask(Identity.Actor actor, String id) {
        var task = store.get("exports", id);
        allow(actor.id().equals(str(task, "actor_id")) && actor.role().equals(str(task, "role"))
                && actor.scope().equals(str(task, "scope")) && actor.scopeId().equals(str(task, "scope_id"))
                && actor.employeeId().equals(str(task, "employee")));
        check(clock.instant().isBefore(Instant.parse(str(task, "expires_at"))), 410, "EXPORT_EXPIRED", "导出已过期");
        return task;
    }

    Map<String, Object> taskView(Map<String, Object> task) {
        return row("task_id", task.get("task_id"), "status", task.get("status"), "status_url", task.get("status_url"),
                "download_url", task.get("download_url"), "expires_at", task.get("expires_at"), "version_id", task.get("version_id"));
    }
}

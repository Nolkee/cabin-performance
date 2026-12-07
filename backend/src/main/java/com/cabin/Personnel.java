package com.cabin;

import static com.cabin.Fields.*;

import java.time.Clock;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

@Service
class Personnel {
    static final Set<String> QUALIFICATIONS = Set.of("MANAGER", "CABIN", "CREW", "PROBATION", "TRAINEE");
    private final Store store;
    private final Identity identity;
    private final Clock clock;

    Personnel(Store store, Identity identity, Clock clock) {
        this.store = store;
        this.identity = identity;
        this.clock = clock;
    }

    Map<String, Object> employee(String id) {
        return store.find("employees", id).orElseThrow(() -> bad("UNKNOWN_EMPLOYEE", "员工不存在 " + id));
    }

    Map<String, Object> employee(Identity.Actor actor, String id) {
        var employee = employee(id);
        allow(actor.sees(employee));
        return employee;
    }

    List<Map<String, Object>> visible(Identity.Actor actor, String kind) {
        var people = store.all("employees").stream().collect(java.util.stream.Collectors.toMap(e -> str(e, "employee_id"), e -> e));
        return store.all(kind).stream().filter(item -> {
            var employee = people.get(str(item, "employee_id"));
            return employee != null && actor.sees(employee);
        }).toList();
    }

    void validateEmployee(Map<String, Object> input) {
        required(input, "employee_id");
        required(input, "display_name");
        var base = store.find("organizations", required(input, "base_id")).orElseThrow(() -> bad("UNKNOWN_ORG", "基地不存在"));
        var team = store.find("organizations", required(input, "team_id")).orElseThrow(() -> bad("UNKNOWN_ORG", "队别不存在"));
        check("BASE".equals(str(base, "org_type")) && "TEAM".equals(str(team, "org_type")) && str(base, "org_id").equals(str(team, "parent_id")),
                422, "INVALID_ORG", "队别须属于所选基地");
        check(QUALIFICATIONS.contains(required(input, "qualification")), 422, "INVALID_QUALIFICATION", "资格无效");
        date(input, "hire_date");
        check(Set.of("ACTIVE", "INACTIVE").contains(required(input, "status")), 422, "INVALID_STATUS", "人员状态无效");
    }

    Map<String, Object> saveEmployee(Identity.Actor actor, String id, Map<String, Object> input, String trace) {
        allow(actor.role("SYSTEM_ADMIN", "DEPT_REVIEWER"));
        validateEmployee(input);
        String key = required(input, "employee_id");
        var old = id.isEmpty() ? null : employee(actor, id);
        if (old != null) {
            lock(old, input);
            check(key.equals(id), 422, "ID_MISMATCH", "员工编号不匹配");
        } else {
            check(store.find("employees", key).isEmpty(), 409, "DUPLICATE_EMPLOYEE", "员工编号已存在");
        }
        var item = row("employee_id", key, "display_name", input.get("display_name"), "base_id", input.get("base_id"),
                "team_id", input.get("team_id"), "qualification", input.get("qualification"), "hire_date", input.get("hire_date"),
                "status", input.get("status"), "version", old == null ? 0 : number(old, "version") + 1);
        store.put("employees", key, item);
        identity.audit(actor, "personnel", "employees", key, old == null ? "CREATE" : "UPDATE",
                old == null ? null : old.get("version"), item.get("version"), trace);
        return item;
    }

    Object saveOrganization(Identity.Actor actor, String id, Map<String, Object> input, String trace) {
        allow(actor.role("SYSTEM_ADMIN"));
        String key = required(input, "org_id");
        String type = required(input, "org_type");
        String name = required(input, "org_name");
        String parent = str(input, "parent_id");
        var old = id.isBlank() ? null : store.get("organizations", id);
        if (old != null) {
            lock(old, input);
            check(id.equals(key) && type.equals(str(old, "org_type")), 422, "INVALID_ORG", "组织编号及类型不可变");
        } else {
            check(store.find("organizations", key).isEmpty(), 409, "DUPLICATE_ORG", "组织编号已存在");
        }
        String requiredParent = switch (type) {
            case "COMPANY" -> "";
            case "BASE" -> "COMPANY";
            case "TEAM" -> "BASE";
            default -> throw bad("INVALID_ORG", "组织类型无效");
        };
        if (requiredParent.isEmpty()) check(parent.isEmpty(), 422, "INVALID_ORG", "公司不能指定上级");
        else check(!key.equals(parent) && requiredParent.equals(str(store.get("organizations", parent), "org_type")),
                422, "INVALID_ORG", "上级组织类型无效");
        if ("TEAM".equals(type) && old != null && !parent.equals(str(old, "parent_id"))) {
            check(store.all("employees").stream().noneMatch(e -> key.equals(str(e, "team_id"))),
                    422, "INVALID_ORG", "队别关联员工，无法迁移至其他基地");
        }
        var item = row("org_id", key, "org_type", type, "org_name", name, "parent_id", parent.isEmpty() ? null : parent,
                "version", old == null ? 0 : number(old, "version") + 1);
        store.put("organizations", key, item);
        identity.audit(actor, "personnel", "organizations", key, old == null ? "CREATE" : "UPDATE",
                old == null ? null : old.get("version"), item.get("version"), trace);
        return item;
    }

    void validateAssignment(Map<String, Object> input) {
        var employee = employee(required(input, "employee_id"));
        check("ACTIVE".equals(str(employee, "status")), 422, "EMPLOYEE_INACTIVE", "停用员工不能新建派驻");
        String home = required(input, "home_base_id");
        String destination = required(input, "destination_base_id");
        check(home.equals(str(employee, "base_id")) && !home.equals(destination)
                && "BASE".equals(str(store.get("organizations", destination), "org_type")), 422, "INVALID_BASE", "派驻基地无效");
        check(QUALIFICATIONS.contains(required(input, "position_code")), 422, "INVALID_QUALIFICATION", "派驻岗位无效");
        check(!time(input, "start_at").isAfter(time(input, "end_at")), 422, "INVALID_INTERVAL", "派驻起止时间倒置");
    }

    boolean overlaps(Map<String, Object> assignment, Map<String, Object> other) {
        return str(assignment, "employee_id").equals(str(other, "employee_id"))
                && !str(assignment, "assignment_id").equals(str(other, "assignment_id"))
                && !time(assignment, "end_at").isBefore(time(other, "start_at"))
                && !time(other, "end_at").isBefore(time(assignment, "start_at"));
    }

    Object assignment(Identity.Actor actor, String id, String action, Map<String, Object> input, String trace) {
        var old = id.isBlank() ? null : store.get("assignments", id);
        if (old != null) {
            employee(actor, str(old, "employee_id"));
            lock(old, input);
        }
        if (action.equals("WRITE")) {
            allow(actor.role("TEAM_ASSISTANT", "DEPT_REVIEWER"));
            if (old != null) {
                check(Set.of("DRAFT", "REJECTED").contains(str(old, "status")), 409, "INVALID_STATE", "仅草稿或驳回记录可编辑");
                check(id.equals(required(input, "assignment_id")), 422, "ID_MISMATCH", "派驻编号不匹配");
            } else {
                id = str(input, "assignment_id").isBlank() ? id() : str(input, "assignment_id");
                check(store.find("assignments", id).isEmpty(), 409, "DUPLICATE_ASSIGNMENT", "派驻编号已存在");
            }
            employee(actor, required(input, "employee_id"));
            validateAssignment(input);
            var item = row("assignment_id", id, "employee_id", input.get("employee_id"), "home_base_id", input.get("home_base_id"),
                    "destination_base_id", input.get("destination_base_id"), "position_code", input.get("position_code"),
                    "start_at", time(input, "start_at").toString(), "end_at", time(input, "end_at").toString(),
                    "status", "DRAFT", "created_by", actor.id(), "version", old == null ? 0 : number(old, "version") + 1);
            store.put("assignments", id, item);
            identity.audit(actor, "personnel", "assignments", id, action, old == null ? null : old.get("version"), item.get("version"), trace);
            return item;
        }
        String state = str(old, "status");
        int version = number(old, "version");
        switch (action) {
            case "submit" -> {
                allow(actor.role("TEAM_ASSISTANT", "DEPT_REVIEWER"));
                check(Set.of("DRAFT", "REJECTED").contains(state), 409, "INVALID_STATE", "当前派驻无法提交");
                old.put("submitter", actor.id());
                old.put("status", "SUBMITTED");
            }
            case "review" -> {
                allow(actor.role("TEAM_LEADER", "DEPT_REVIEWER") && !actor.id().equals(str(old, "submitter")));
                check("SUBMITTED".equals(state), 409, "INVALID_STATE", "派驻尚未提交");
                String decision = required(input, "decision");
                check(Set.of("APPROVE", "REJECT").contains(decision), 422, "INVALID_DECISION", "审核决定无效");
                if (decision.equals("APPROVE")) check(store.all("assignments").stream()
                        .filter(a -> "APPROVED".equals(str(a, "status"))).noneMatch(a -> overlaps(old, a)),
                        409, "ASSIGNMENT_CONFLICT", "生效派驻区间重叠");
                old.put("status", decision.equals("APPROVE") ? "APPROVED" : "REJECTED");
                old.put("reviewed_by", actor.id());
                old.put("reviewed_at", clock.instant().atZone(Cabin.ZONE).toOffsetDateTime().toString());
            }
            case "cancel" -> {
                allow(actor.role("TEAM_LEADER", "DEPT_REVIEWER") || (actor.role("TEAM_ASSISTANT") && actor.id().equals(str(old, "created_by")) && !state.equals("APPROVED")));
                check(!"CANCELLED".equals(state), 409, "INVALID_STATE", "派驻已取消");
                old.put("status", "CANCELLED");
            }
            default -> throw new Problem(404, "NOT_FOUND", "派驻操作不存在");
        }
        old.put("version", version + 1);
        old.put("comment", str(input, "comment"));
        store.put("assignments", id, old);
        identity.audit(actor, "personnel", "assignments", id, action, version, version + 1, trace);
        return old;
    }

    void validateAttendance(Map<String, Object> input) {
        employee(required(input, "employee_id"));
        var period = store.get("periods", required(input, "period_id"));
        long max = java.time.temporal.ChronoUnit.DAYS.between(date(period, "start_on"), date(period, "end_on")) + 1;
        int duty = number(input, "duty_days");
        int absence = number(input, "absence_days");
        check(duty >= 0 && duty <= max && absence >= 0 && absence <= max - duty
                && number(input, "flight_minutes") >= 0 && number(input, "flight_count") >= 0,
                422, "INVALID_ATTENDANCE", "考勤日数、飞行分钟或班次数值无效");
    }

    Map<String, Object> attendanceRow(Map<String, Object> input) {
        return row("attendance_id", required(input, "attendance_id"), "employee_id", required(input, "employee_id"),
                "period_id", required(input, "period_id"), "duty_days", number(input, "duty_days"),
                "absence_days", number(input, "absence_days"), "flight_minutes", number(input, "flight_minutes"),
                "flight_count", number(input, "flight_count"), "version", 0, "revision_id", id(),
                "pending_revision_id", null, "pending_input", null, "correction_status", "NONE");
    }

    Object attendance(Identity.Actor actor, String id, String command, Map<String, Object> input, String trace) {
        var current = store.get("attendance", id);
        employee(actor, str(current, "employee_id"));
        lock(current, input);
        int version = number(current, "version");
        if ("corrections".equals(command)) {
            allow(actor.role("TEAM_ASSISTANT", "DEPT_REVIEWER"));
            check(!"PENDING_REVIEW".equals(str(current, "correction_status")), 409, "PENDING_CORRECTION", "已有待审更正");
            String reason = required(input, "reason");
            var newValues = Api.object(input.get("replacement"));
            String[] fields = {"duty_days", "absence_days", "flight_minutes", "flight_count"};
            var candidate = row("employee_id", current.get("employee_id"), "period_id", current.get("period_id"), "attendance_id", id);
            for (String field : fields) candidate.put(field, number(newValues, field));
            validateAttendance(candidate);
            Workflow.validateCorrection(store, input, str(current, "employee_id"), str(current, "period_id"));
            String revision = id();
            candidate.put("reason", reason);
            candidate.put("submitted_by", actor.id());
            candidate.put("appeal_id", input.get("appeal_id"));
            store.insert("attendance-revisions", revision, id, candidate);
            current.put("pending_revision_id", revision);
            current.put("pending_input", candidate);
            current.put("correction_status", "PENDING_REVIEW");
        } else {
            allow(actor.role("TEAM_LEADER", "DEPT_REVIEWER"));
            check("PENDING_REVIEW".equals(str(current, "correction_status")), 409, "INVALID_STATE", "没有待审核的考勤更正");
            String revision = str(current, "pending_revision_id");
            var replacement = store.get("attendance-revisions", revision);
            allow(!actor.id().equals(str(replacement, "submitted_by")));
            String decision = required(input, "decision");
            check(Set.of("APPROVE", "REJECT").contains(decision), 422, "INVALID_DECISION", "审核决定无效");
            if ("APPROVE".equals(decision)) {
                for (String field : List.of("duty_days", "absence_days", "flight_minutes", "flight_count")) current.put(field, replacement.get(field));
                current.put("revision_id", revision);
                Workflow.approvedCorrection(store, identity, actor, replacement, trace, clock);
            }
            current.put("pending_revision_id", null);
            current.put("pending_input", null);
            current.put("correction_status", "APPROVE".equals(decision) ? "APPROVED" : "REJECTED");
            replacement.put("decision", decision);
            replacement.put("review_comment", str(input, "comment"));
            replacement.put("reviewed_by", actor.id());
            replacement.put("reviewed_at", clock.instant().atZone(Cabin.ZONE).toOffsetDateTime().toString());
            store.put("attendance-revisions", revision, id, replacement);
        }
        current.put("version", version + 1);
        store.put("attendance", id, current);
        identity.audit(actor, "personnel", "attendance", id, command, version, version + 1, trace);
        return current;
    }
}
